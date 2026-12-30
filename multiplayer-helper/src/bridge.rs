//! Local HTTP/JSON bridge on 127.0.0.1 for the Java mod.
//!
//! A tiny HTTP/1.1 server, so the mod can talk to it with plain
//! `java.net.HttpURLConnection` and no extra libraries.

use std::net::SocketAddr;

use serde_json::{Value, json};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::watch;

use crate::VERSION;
use crate::app::{HostStartRequest, JoinRequest, SharedApp};
use crate::saves;

const MAX_BODY: usize = 1024 * 1024;
/// 1.1.0: Maximum concurrent loopback HTTP bridge handlers (prevents task-spawn DoS).
pub const MAX_CONCURRENT_REQUESTS: usize = 32;

#[derive(Debug)]
pub struct Request {
    pub method: String,
    pub path: String,
    pub body: Vec<u8>,
    /// True when the request carries an Origin header or a Host header that is not loopback.
    pub forbidden: bool,
}

/// Localhost bridge hardening: browsers send an Origin header on cross-origin requests, and DNS
/// rebinding arrives with a foreign Host header. Only plain local requests are accepted.
/// Host may be absent (HTTP/1.0 style) or 127.0.0.1 / localhost, with an optional :port.
pub fn is_forbidden_local_request(origin_present: bool, host: Option<&str>) -> bool {
    if origin_present {
        return true;
    }
    match host {
        None => false,
        Some(h) => !is_loopback_host(h),
    }
}

/// Validates an iroh nodeId for /host/unblock: non-empty, <= 128 ASCII hex/alphanumeric/hyphen/underscore chars.
fn is_valid_node_id(node_id: &str) -> bool {
    !node_id.is_empty()
        && node_id.len() <= 128
        && node_id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

fn is_loopback_host(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    let name = match h.rsplit_once(':') {
        Some((n, port)) if !port.is_empty() && port.chars().all(|c| c.is_ascii_digit()) => n,
        _ => h.as_str(),
    };
    name == "127.0.0.1" || name == "localhost"
}

/// Binds the bridge. Port 0 picks a free port (used by tests).
pub async fn bind(port: u16) -> std::io::Result<TcpListener> {
    TcpListener::bind(SocketAddr::from(([127, 0, 0, 1], port))).await
}

/// Serves until `shutdown` changes to true.
pub async fn serve(listener: TcpListener, app: SharedApp, mut shutdown: watch::Receiver<bool>) {
    let sem = std::sync::Arc::new(tokio::sync::Semaphore::new(MAX_CONCURRENT_REQUESTS));
    loop {
        tokio::select! {
            accepted = listener.accept() => {
                if let Ok((mut stream, _)) = accepted {
                    match sem.clone().try_acquire_owned() {
                        Ok(permit) => {
                            let app = app.clone();
                            tokio::spawn(async move {
                                let _permit = permit;
                                if let Err(e) = handle(stream, app).await {
                                    tracing::debug!("local request ended: {e:#}");
                                }
                            });
                        }
                        Err(_) => {
                            crate::diag::rejection(
                                "bridge-concurrency-cap",
                                &format!("local HTTP bridge at concurrency cap {MAX_CONCURRENT_REQUESTS}"),
                            );
                            let _ = stream
                                .write_all(b"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                                .await;
                        }
                    }
                }
            }
            _ = shutdown.changed() => break,
        }
    }
}

async fn read_request(stream: &mut TcpStream) -> anyhow::Result<Request> {
    let mut buf = Vec::with_capacity(2048);
    let mut tmp = [0u8; 4096];
    let header_end = loop {
        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break pos;
        }
        if buf.len() > 64 * 1024 {
            anyhow::bail!("request headers too large");
        }
        let n = stream.read(&mut tmp).await?;
        if n == 0 {
            anyhow::bail!("connection closed");
        }
        buf.extend_from_slice(&tmp[..n]);
    };
    let head = String::from_utf8_lossy(&buf[..header_end]).to_string();
    let mut lines = head.split("\r\n");
    let request_line = lines.next().unwrap_or("");
    let mut parts = request_line.split_whitespace();
    let method = parts.next().unwrap_or("").to_ascii_uppercase();
    let path = parts.next().unwrap_or("/").to_string();
    let mut content_length = 0usize;
    let mut origin_present = false;
    let mut host: Option<String> = None;
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            let key = k.trim();
            if key.eq_ignore_ascii_case("content-length") {
                content_length = v.trim().parse().unwrap_or(0);
            } else if key.eq_ignore_ascii_case("origin") {
                origin_present = true;
            } else if key.eq_ignore_ascii_case("host") {
                host = Some(v.trim().to_string());
            }
        }
    }
    let forbidden = is_forbidden_local_request(origin_present, host.as_deref());
    if content_length > MAX_BODY {
        anyhow::bail!("request body too large");
    }
    let mut body = buf[header_end + 4..].to_vec();
    while body.len() < content_length {
        let n = stream.read(&mut tmp).await?;
        if n == 0 {
            break;
        }
        body.extend_from_slice(&tmp[..n]);
    }
    body.truncate(content_length);
    Ok(Request { method, path, body, forbidden })
}

async fn handle(mut stream: TcpStream, app: SharedApp) -> anyhow::Result<()> {
    let req = match tokio::time::timeout(std::time::Duration::from_secs(30), read_request(&mut stream)).await {
        Ok(Ok(r)) => r,
        _ => return Ok(()),
    };
    let (code, body) = if req.forbidden {
        tracing::debug!("local request rejected: browser origin or non-loopback host");
        err(403, "Forbidden")
    } else {
        route(&app, &req).await
    };
    let reason = match code {
        200 => "OK",
        403 => "Forbidden",
        400 => "Bad Request",
        404 => "Not Found",
        405 => "Method Not Allowed",
        409 => "Conflict",
        _ => "Error",
    };
    let bytes = serde_json::to_vec(&body)?;
    let head = format!(
        "HTTP/1.1 {code} {reason}\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        bytes.len()
    );
    stream.write_all(head.as_bytes()).await?;
    stream.write_all(&bytes).await?;
    stream.shutdown().await?;
    Ok(())
}

fn err(code: u16, message: &str) -> (u16, Value) {
    (code, json!({ "ok": false, "error": message }))
}

pub async fn route(app: &SharedApp, req: &Request) -> (u16, Value) {
    let path = req.path.split('?').next().unwrap_or("/").trim_end_matches('/');
    let path = if path.is_empty() { "/" } else { path };
    match (req.method.as_str(), path) {
        ("POST", "/claim") => {
            let v: Value = serde_json::from_slice(&req.body).unwrap_or(Value::Null);
            let wid = v.get("windowId").and_then(|x| x.as_str()).unwrap_or("");
            let claimed = app.try_claim(wid).await;
            (200, json!({ "ok": true, "claimed": claimed }))
        }
        ("GET", "/health") => (
            200,
            json!({ "ok": true, "status": "Online", "version": VERSION, "nodeId": app.node_id() }),
        ),
        ("GET", "/saves") => {
            let include_temp = req.path.split_once('?')
                .map(|(_, query)| query.split('&').any(|part| part == "include_temp=1"))
                .unwrap_or(false);
            let saves = if include_temp {
                saves::list_saves_for_join(&app.config.saves_dir)
            } else {
                saves::list_saves(&app.config.saves_dir)
            };
            (200, json!({ "ok": true, "saves": saves }))
        }
        ("GET", "/lobbies") => {
            let lobbies = app.lobbies().await;
            (200, json!({ "ok": true, "lobbies": lobbies }))
        }
        ("GET", "/status") => {
            let mut v = serde_json::to_value(app.status().await).unwrap_or(json!({}));
            v["ok"] = json!(true);
            (200, v)
        }
        ("POST", "/host/start") | ("POST", "/host") => {
            let body: HostStartRequest = if req.body.is_empty() {
                HostStartRequest::default()
            } else {
                match serde_json::from_slice(&req.body) {
                    Ok(b) => b,
                    Err(_) => return err(400, "The request could not be read"),
                }
            };
            match app.host_start(body).await {
                Ok(r) => {
                    let mut v = serde_json::to_value(r).unwrap_or(json!({}));
                    v["ok"] = json!(true);
                    (200, v)
                }
                Err(m) => err(409, &m),
            }
        }
        ("POST", "/host/publish") => {
            let body: crate::app::HostSaveRequest = if req.body.is_empty() {
                Default::default()
            } else {
                match serde_json::from_slice(&req.body) {
                    Ok(b) => b,
                    Err(_) => return err(400, "The request could not be read"),
                }
            };
            match app.host_publish(body).await {
                Ok(r) => {
                    let mut v = serde_json::to_value(r).unwrap_or(json!({}));
                    v["ok"] = json!(true);
                    (200, v)
                }
                Err(m) => err(409, &m),
            }
        }
        ("POST", "/host/refresh-save") => {
            let body: crate::app::HostSaveRequest = if req.body.is_empty() {
                Default::default()
            } else {
                match serde_json::from_slice(&req.body) {
                    Ok(b) => b,
                    Err(_) => return err(400, "The request could not be read"),
                }
            };
            match app.host_refresh_save(body).await {
                Ok(r) => {
                    let mut v = serde_json::to_value(r).unwrap_or(json!({}));
                    v["ok"] = json!(true);
                    (200, v)
                }
                Err(m) => err(409, &m),
            }
        }
        ("GET", "/host/pending-rider-approvals") | ("POST", "/host/pending-rider-approvals") => {
            let pending = app.pending_rider_approvals();
            let connected = app.connected_guest_node_ids();
            (200, json!({ "ok": true, "pending": pending, "connectedNodeIds": connected }))
        }
        ("POST", "/host/rider-approval-decision") => {
            let body: crate::app::RiderDecisionRequest = match serde_json::from_slice(&req.body) {
                Ok(b) => b,
                Err(_) => return err(400, "The request could not be read"),
            };
            if body.node_id.trim().is_empty() {
                err(400, "Missing nodeId")
            } else {
                let found = app.rider_approval_decision(&body.node_id, body.allow);
                (200, json!({ "ok": true, "found": found, "nodeId": body.node_id.trim(), "allow": body.allow }))
            }
        }
        ("POST", "/host/stop") => {
            let stopped = app.host_stop().await;
            (200, json!({ "ok": true, "stopped": stopped }))
        }
        ("POST", "/host/block") => {
            let body: Value = serde_json::from_slice(&req.body).unwrap_or(json!({}));
            let node_id = body.get("nodeId").and_then(|t| t.as_str()).unwrap_or("");
            if node_id.trim().is_empty() {
                err(400, "Missing nodeId")
            } else if let Some(meta) = body.get("metadata") {
                let clean = crate::metadata::BlockedMetadata::from_json_for(meta, node_id.trim());
                let blocked = app.block_node_with_metadata(node_id, clean);
                (200, json!({ "ok": true, "blocked": blocked }))
            } else {
                let blocked = app.block_node(node_id);
                (200, json!({ "ok": true, "blocked": blocked }))
            }
        }
        ("GET", "/host/blocked") => {
            (200, json!({ "ok": true, "blockedPlayers": app.blocked_players() }))
        }
        ("POST", "/host/unblock") => {
            if !app.is_hosting().await {
                return err(409, "Only the host can unblock a player");
            }
            let body: Value = serde_json::from_slice(&req.body).unwrap_or(json!({}));
            let node_id = body.get("nodeId").and_then(|t| t.as_str()).unwrap_or("");
            if !is_valid_node_id(node_id) {
                crate::diag::rejection("host-unblock-nodeid", "rejected malformed or oversized nodeId");
                err(400, "Invalid nodeId")
            } else {
                let unblocked = app.unblock_node(node_id);
                (200, json!({ "ok": true, "unblocked": unblocked }))
            }
        }
        ("POST", "/join") => {
            let body: JoinRequest = match serde_json::from_slice(&req.body) {
                Ok(b) => b,
                Err(_) => return err(400, "The request could not be read"),
            };
            match app.join(body).await {
                Ok(r) => {
                    let mut v = serde_json::to_value(r).unwrap_or(json!({}));
                    v["ok"] = json!(true);
                    (200, v)
                }
                Err(m) => {
                    // 0.9.0: a mod mismatch also returns the side-by-side details.
                    let st = app.status().await;
                    if st.state == crate::app::State::ModMismatch {
                        let mut v = serde_json::to_value(&st).unwrap_or(json!({}));
                        v["ok"] = json!(false);
                        v["error"] = json!(m);
                        (409, v)
                    } else {
                        err(409, &m)
                    }
                }
            }
        }
        ("POST", "/clipboard") => {
            let body: Value = serde_json::from_slice(&req.body).unwrap_or(json!({}));
            let text = body.get("text").and_then(|t| t.as_str()).unwrap_or("");
            if text.is_empty() {
                err(400, "Nothing to copy")
            } else {
                match crate::extras::copy_to_clipboard(text) {
                    Ok(()) => (200, json!({ "ok": true })),
                    Err(_) => err(409, "Could not copy to the clipboard"),
                }
            }
        }
        ("POST", "/guest-fleet/save") => {
            let body: Value = serde_json::from_slice(&req.body).unwrap_or(json!({}));
            let key = body.get("key").and_then(|t| t.as_str()).unwrap_or("");
            let fleet = body.get("fleet").and_then(|t| t.as_str()).unwrap_or("");
            let scoped = crate::extras::scoped_guest_key(&app.node_id(), key);
            let dir = crate::extras::fleet_store_dir(app.config.identity_file.as_deref(), &app.config.saves_dir);
            match crate::extras::store_guest_fleet(&dir, &scoped, fleet) {
                Ok(()) => (200, json!({ "ok": true })),
                Err(_) => err(400, "Could not keep the Guest fleet"),
            }
        }
        ("POST", "/guest-fleet/load") => {
            let body: Value = serde_json::from_slice(&req.body).unwrap_or(json!({}));
            let key = body.get("key").and_then(|t| t.as_str()).unwrap_or("");
            let scoped = crate::extras::scoped_guest_key(&app.node_id(), key);
            let dir = crate::extras::fleet_store_dir(app.config.identity_file.as_deref(), &app.config.saves_dir);
            let loaded = crate::extras::load_guest_fleet(&dir, &scoped).or_else(|| {
                crate::extras::legacy_fleet_store_dir(app.config.identity_file.as_deref())
                    .and_then(|legacy| crate::extras::load_guest_fleet(&legacy, &scoped))
            });
            (200, crate::extras::fleet_json(loaded))
        }
        ("POST", "/save-fleet") => {
            let body: Value = serde_json::from_slice(&req.body).unwrap_or(json!({}));
            let name = body.get("saveName").and_then(|t| t.as_str()).unwrap_or("");
            let path = crate::extras::import_save_path(&app.config.saves_dir, name);
            let path = path.display().to_string();
            match crate::extras::read_fleet_from_save(&app.config.saves_dir, name) {
                Ok(f) => (200, json!({ "ok": true, "found": true, "fleet": f, "path": path })),
                Err(e) => {
                    let reason = format!("{e:#}").replace(['\r', '\n'], " ");
                    tracing::warn!("saved-fleet import failed | save={:?} path={:?} reason={:?}", name, path, reason);
                    (409, json!({
                        "ok": false,
                        "error": "Could not read the fleet from that save",
                        "reason": reason,
                        "saveName": name,
                        "path": path
                    }))
                }
            }
        }
        ("POST", "/debug/bundle") => {
            let body: serde_json::Value = if req.body.is_empty() {
                serde_json::Value::Null
            } else {
                match serde_json::from_slice(&req.body) {
                    Ok(b) => b,
                    Err(_) => return err(400, "The request could not be read"),
                }
            };
            let summary = body.get("sessionSummary").and_then(|t| t.as_str()).unwrap_or("");
            if summary.len() > 64 * 1024 {
                return err(400, "The session summary is too large");
            }
            let forensics = match body.get("forensicsTimeline") {
                None | Some(serde_json::Value::Null) => None,
                Some(serde_json::Value::String(s)) => {
                    if s.len() > crate::bundle::MAX_FORENSICS_BYTES {
                        return err(400, "The forensics timeline is too large");
                    }
                    Some(s.clone())
                }
                Some(_) => return err(400, "The forensics timeline must be text"),
            };
            let output_name = match body.get("outputName") {
                None | Some(serde_json::Value::Null) => None,
                Some(serde_json::Value::String(s)) => Some(s.clone()),
                Some(_) => return err(400, "That file name cannot be used for a debug bundle"),
            };
            if let Some(n) = output_name.as_deref()
                && !crate::bundle::valid_output_name(n)
            {
                crate::diag::rejection("debug-bundle-name", "rejected a malformed debug bundle file name");
                return err(400, "That file name cannot be used for a debug bundle");
            }
            let sources = crate::bundle::BundleSources {
                saves_dir: app.config.saves_dir.clone(),
                helper_log_dir: crate::diag::default_log_dir(),
            };
            let mut summary = summary.to_string();
            if !summary.contains("Connection:") {
                let st = app.status().await;
                if !summary.is_empty() && !summary.ends_with('\n') {
                    summary.push('\n');
                }
                let path_label = match st.connection_type.as_str() {
                    "direct" => "Direct",
                    "relayed" => "Relayed",
                    _ => "Not connected",
                };
                let ping_label = st.ping_ms.map(|p| format!("{p} ms")).unwrap_or_else(|| "--".into());
                let loss_label = st.packet_loss_pct.map(|l| format!("{l:.1}%")).unwrap_or_else(|| "--".into());
                summary.push_str(&format!("Connection: {path_label} | Ping: {ping_label} | Packet loss: {loss_label}\n"));
            }
            match tokio::task::spawn_blocking(move || crate::bundle::create_bundle_with_forensics(&sources, &summary, forensics.as_deref(), output_name.as_deref())).await {
                Ok(Ok(path)) => {
                    tracing::info!("debug bundle saved: {}", path.display());
                    (200, json!({ "ok": true, "path": path.to_string_lossy() }))
                }
                Ok(Err(m)) => {
                    tracing::warn!("debug bundle not saved: {m}");
                    err(400, &m)
                }
                Err(e) => {
                    tracing::warn!("debug bundle task failed: {e}");
                    err(500, "Could not save the debug bundle")
                }
            }
        }
        ("POST", "/leave") => {
            let left = app.leave().await;
            (200, json!({ "ok": true, "left": left }))
        }
        ("GET", _) | ("POST", _) => {
            let known = ["/", "/health", "/claim", "/saves", "/lobbies", "/status", "/host/start", "/host", "/host/stop", "/host/publish", "/host/refresh-save", "/host/pending-rider-approvals", "/host/rider-approval-decision", "/host/blocked", "/host/unblock", "/join", "/leave", "/clipboard", "/debug/bundle", "/guest-fleet/save", "/guest-fleet/load", "/save-fleet"];
            if known.contains(&path) {
                err(405, "That action is not available this way")
            } else {
                err(404, "Not found")
            }
        }
        _ => err(405, "That action is not available this way"),
    }
}

#[cfg(test)]
mod concurrency_tests {
    use super::*;

    #[test]
    fn bridge_concurrency_cap_enforces_limit() {
        let sem = std::sync::Arc::new(tokio::sync::Semaphore::new(MAX_CONCURRENT_REQUESTS));
        let mut permits = Vec::new();
        for _ in 0..MAX_CONCURRENT_REQUESTS {
            permits.push(sem.clone().try_acquire_owned().expect("permit within cap"));
        }
        assert!(sem.clone().try_acquire_owned().is_err(), "exceeding MAX_CONCURRENT_REQUESTS must fail");
        drop(permits.pop());
        assert!(sem.clone().try_acquire_owned().is_ok(), "dropping a permit restores capacity");
    }
}
