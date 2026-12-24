//! iroh ALPN protocol `starsector-multiplayer/1`.
//!
//! Each bidirectional stream starts with one type byte:
//! * [`STREAM_SAVE_SYNC`] - handshake (password hash + mod list check), then the
//!   zipped host save is streamed to the guest, then the guest acknowledges.
//! * [`STREAM_GAME_TUNNEL`] - raw bidirectional bytes bridged between the guest's
//!   local TCP port and the host's `127.0.0.1:<game port>`.

use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use anyhow::{Result, anyhow, bail};
use iroh::endpoint::{Connection, RecvStream, SendStream};
use iroh::protocol::{AcceptError, ProtocolHandler};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::{Mutex, watch};

use crate::lobby::{hash_password, verify_password_hash};
use crate::saves::MAX_ZIP_BYTES;

pub const ALPN: &[u8] = b"starsector-multiplayer/1";
pub const STREAM_SAVE_SYNC: u8 = 1;
pub const STREAM_GAME_TUNNEL: u8 = 2;
const MAX_HEADER: usize = 64 * 1024;

// Player-facing reasons a host can refuse a guest (sent as codes, worded by the guest).
pub const REFUSE_PASSWORD: &str = "password";
pub const REFUSE_MODS: &str = "mods";
pub const REFUSE_NO_SAVE: &str = "nosave";
pub const REFUSE_NOT_HOSTING: &str = "nothosting";
/// 0.9.0: the guest's enabled mods or versions differ from the host's.
pub const REFUSE_MOD_MISMATCH: &str = "mod_mismatch";
/// 0.9.0: the guest was removed by the host and blocked from rejoining this session.
pub const REFUSE_BLOCKED: &str = "blocked";

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct GuestHello {
    /// SHA-256 hex of the password, or null when none was entered.
    password_hash: Option<String>,
    mod_list_hash: String,
    /// 0.9.0: the guest's mods and versions (absent for older helpers).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    profile: Option<crate::parity::ModProfile>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct HostReply {
    ok: bool,
    #[serde(default)]
    reason: Option<String>,
    #[serde(default)]
    save_name: String,
    #[serde(default)]
    total_bytes: u64,
    #[serde(default)]
    sha256: String,
    /// 0.9.0: the host's mods and versions, sent before any save bytes.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    profile: Option<crate::parity::ModProfile>,
}

/// What the host currently offers to guests.
#[derive(Debug, Clone)]
pub struct HostOffer {
    pub save_name: String,
    pub save_zip: Arc<Vec<u8>>,
    pub password_hash: Option<String>,
    pub mod_list_hash: String,
    /// 0.9.0: host mods and versions shared with guests during the handshake.
    pub profile: crate::parity::ModProfile,
}

#[derive(Debug, Default)]
pub struct HostStats {
    pub guests_served: AtomicU64,
    pub active_tunnels: AtomicU64,
    /// All open guest connections, used to report Direct/Relayed, ping, and live peer count.
    pub active_conns: std::sync::Mutex<Vec<Connection>>,
    /// 0.9.0: iroh node IDs blocked from rejoining the current hosted session.
    pub blocked_nodes: std::sync::Mutex<std::collections::HashSet<String>>,
}

impl HostStats {
    pub fn block_node(&self, node_id: &str) -> bool {
        let id = node_id.trim();
        if id.is_empty() {
            return false;
        }
        if let Ok(mut set) = self.blocked_nodes.lock() {
            set.insert(id.to_string());
        }
        if let Ok(mut list) = self.active_conns.lock() {
            for c in list.iter() {
                if c.remote_id().to_string() == id {
                    c.close(4u32.into(), b"removed by host");
                }
            }
            list.retain(|c| c.close_reason().is_none() && c.remote_id().to_string() != id);
        }
        true
    }

    pub fn is_blocked(&self, node_id: &str) -> bool {
        if node_id.is_empty() {
            return false;
        }
        self.blocked_nodes.lock().map(|s| s.contains(node_id)).unwrap_or(false)
    }

    pub fn clear_blocked(&self) {
        if let Ok(mut set) = self.blocked_nodes.lock() {
            set.clear();
        }
    }

    pub fn record_conn(&self, conn: Connection) {
        if let Ok(mut list) = self.active_conns.lock() {
            list.retain(|c| c.close_reason().is_none());
            list.push(conn);
        }
    }

    pub fn live_conn_count(&self) -> u32 {
        if let Ok(mut list) = self.active_conns.lock() {
            list.retain(|c| c.close_reason().is_none());
            list.len() as u32
        } else {
            0
        }
    }

    pub fn best_link_quality(&self) -> LinkQuality {
        let conns: Vec<Connection> = if let Ok(mut list) = self.active_conns.lock() {
            list.retain(|c| c.close_reason().is_none());
            list.clone()
        } else {
            Vec::new()
        };
        let mut best: Option<LinkQuality> = None;
        for c in &conns {
            let q = link_quality(c);
            if q.kind == "none" {
                continue;
            }
            let better = match &best {
                None => true,
                Some(b) => {
                    (q.kind == "direct" && b.kind != "direct")
                        || (q.kind == b.kind && q.ping_ms.unwrap_or(u32::MAX) < b.ping_ms.unwrap_or(u32::MAX))
                }
            };
            if better {
                best = Some(q);
            }
        }
        best.unwrap_or_else(|| LinkQuality { kind: "none".into(), ping_ms: None })
    }
}

/// Host side protocol handler.
#[derive(Debug, Clone)]
pub struct HostProtocol {
    pub offer: Arc<Mutex<Option<HostOffer>>>,
    pub game_port: u16,
    pub stats: Arc<HostStats>,
}

async fn write_frame<W: AsyncWrite + Unpin>(w: &mut W, data: &[u8]) -> Result<()> {
    w.write_u32(data.len() as u32).await?;
    w.write_all(data).await?;
    w.flush().await?;
    Ok(())
}

async fn read_frame<R: AsyncRead + Unpin>(r: &mut R) -> Result<Vec<u8>> {
    let len = r.read_u32().await? as usize;
    if len > MAX_HEADER {
        bail!("message too large");
    }
    let mut buf = vec![0u8; len];
    r.read_exact(&mut buf).await?;
    Ok(buf)
}

impl ProtocolHandler for HostProtocol {
    async fn accept(&self, conn: Connection) -> Result<(), AcceptError> {
        let remote_id = conn.remote_id().to_string();
        if !self.stats.is_blocked(&remote_id) {
            self.stats.record_conn(conn.clone());
        }
        monitor_connection(conn.clone(), "guest");
        loop {
            let (send, recv) = match conn.accept_bi().await {
                Ok(s) => s,
                Err(_) => break, // connection closed
            };
            let me = self.clone();
            let rid = remote_id.clone();
            tokio::spawn(async move {
                if let Err(e) = me.handle_stream(send, recv, &rid).await {
                    tracing::debug!("guest stream ended: {e:#}");
                }
            });
        }
        Ok(())
    }
}

impl HostProtocol {
    async fn handle_stream(&self, mut send: SendStream, mut recv: RecvStream, remote_id: &str) -> Result<()> {
        let kind = recv.read_u8().await?;
        match kind {
            STREAM_SAVE_SYNC => self.serve_save(send, recv, remote_id).await,
            STREAM_GAME_TUNNEL => {
                if self.stats.is_blocked(remote_id) {
                    tracing::info!("rejected game tunnel from session-blocked node");
                    let _ = send.finish();
                    return Ok(());
                }
                let target = format!("127.0.0.1:{}", self.game_port);
                let tcp = TcpStream::connect(&target).await?;
                self.stats.active_tunnels.fetch_add(1, Ordering::SeqCst);
                let res = bridge_tcp_quic(tcp, send, recv).await;
                self.stats.active_tunnels.fetch_sub(1, Ordering::SeqCst);
                res
            }
            _ => {
                let _ = send.finish();
                bail!("unknown stream type {kind}");
            }
        }
    }

    async fn serve_save(&self, mut send: SendStream, mut recv: RecvStream, remote_id: &str) -> Result<()> {
        let hello: GuestHello = serde_json::from_slice(&read_frame(&mut recv).await?)?;
        if self.stats.is_blocked(remote_id) {
            tracing::info!("refused save sync from session-blocked node");
            let reply = HostReply {
                ok: false,
                reason: Some(REFUSE_BLOCKED.to_string()),
                save_name: String::new(),
                total_bytes: 0,
                sha256: String::new(),
                profile: None,
            };
            write_frame(&mut send, &serde_json::to_vec(&reply)?).await?;
            let _ = send.finish();
            return Ok(());
        }
        let offer = self.offer.lock().await.clone();
        let host_profile = offer.as_ref().map(|o| o.profile.clone());
        let refuse = |reason: &str| HostReply {
            ok: false,
            reason: Some(reason.to_string()),
            save_name: String::new(),
            total_bytes: 0,
            sha256: String::new(),
            profile: host_profile.clone(),
        };
        let Some(offer) = offer else {
            write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_NOT_HOSTING))?).await?;
            let _ = send.finish();
            return Ok(());
        };
        if !verify_password_hash(offer.password_hash.as_deref(), hello.password_hash.as_deref()) {
            tracing::info!("a guest entered the wrong room password");
            write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_PASSWORD))?).await?;
            let _ = send.finish();
            return Ok(());
        }
        if !offer.mod_list_hash.is_empty() && offer.mod_list_hash != hello.mod_list_hash {
            write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_MODS))?).await?;
            let _ = send.finish();
            return Ok(());
        }
        // 0.9.0: compare enabled mods and versions before streaming the save.
        if let Some(guest) = &hello.profile
            && crate::parity::profiles_differ(&offer.profile, guest)
        {
            tracing::info!("a guest's mods or versions do not match the host's; the save was not sent");
            write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_MOD_MISMATCH))?).await?;
            let _ = send.finish();
            return Ok(());
        }
        if offer.save_zip.is_empty() {
            write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_NO_SAVE))?).await?;
            let _ = send.finish();
            return Ok(());
        }
        let reply = HostReply {
            ok: true,
            reason: None,
            save_name: offer.save_name.clone(),
            total_bytes: offer.save_zip.len() as u64,
            sha256: hex::encode(Sha256::digest(offer.save_zip.as_slice())),
            profile: Some(offer.profile.clone()),
        };
        write_frame(&mut send, &serde_json::to_vec(&reply)?).await?;
        send.write_all(&offer.save_zip).await?;
        send.finish()?;
        // Wait for the guest's acknowledgement (best effort).
        let _ = tokio::time::timeout(std::time::Duration::from_secs(60), recv.read_u8()).await;
        self.stats.guests_served.fetch_add(1, Ordering::SeqCst);
        Ok(())
    }
}

/// Copies bytes both ways between a TCP socket and a QUIC bidirectional stream.
pub async fn bridge_tcp_quic(tcp: TcpStream, mut send: SendStream, mut recv: RecvStream) -> Result<()> {
    let _ = tcp.set_nodelay(true);
    let (mut tr, mut tw) = tcp.into_split();
    let up = async {
        let r = tokio::io::copy(&mut tr, &mut send).await;
        let _ = send.finish();
        r
    };
    let down = async {
        let r = tokio::io::copy(&mut recv, &mut tw).await;
        let _ = tw.shutdown().await;
        r
    };
    let _ = tokio::join!(up, down);
    Ok(())
}

/// Why a join was refused, worded for players.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum JoinRefusal {
    WrongPassword,
    ModsDiffer,
    NoSave,
    NotHosting,
    /// 0.9.0: mods or versions differ; carries what the host reported about itself.
    ModMismatch(Option<crate::parity::ModProfile>),
    /// 0.9.0: host removed this player and blocked them from rejoining this session.
    Blocked,
    Other(String),
}

impl JoinRefusal {
    pub fn message(&self) -> String {
        match self {
            JoinRefusal::WrongPassword => "Wrong room password".into(),
            JoinRefusal::ModsDiffer => "Your mods do not match the host's mods".into(),
            JoinRefusal::NoSave => "The host has no save to share yet".into(),
            JoinRefusal::NotHosting => "The host is not hosting right now".into(),
            JoinRefusal::ModMismatch(_) => "Your mods do not match the host's mods".into(),
            JoinRefusal::Blocked => "You were removed from this session by the host".into(),
            JoinRefusal::Other(_) => "Could not copy the host's save".into(),
        }
    }
}

#[derive(Debug, Clone)]
pub struct ReceivedSave {
    pub save_name: String,
    pub zip: Vec<u8>,
}

/// Guest side: runs SAVE_SYNC on an open connection.
pub async fn request_save(
    conn: &Connection,
    password: &str,
    mod_list_hash: &str,
    progress: watch::Sender<(u64, u64)>,
) -> Result<std::result::Result<ReceivedSave, JoinRefusal>> {
    request_save_with_profile(conn, password, mod_list_hash, None, progress).await
}

/// Guest side: SAVE_SYNC, sending this guest's mods and versions (0.9.0) so the host
/// can refuse before sending the save, and checking the host's reply as well.
pub async fn request_save_with_profile(
    conn: &Connection,
    password: &str,
    mod_list_hash: &str,
    profile: Option<crate::parity::ModProfile>,
    progress: watch::Sender<(u64, u64)>,
) -> Result<std::result::Result<ReceivedSave, JoinRefusal>> {
    let (mut send, mut recv) = conn.open_bi().await?;
    send.write_u8(STREAM_SAVE_SYNC).await?;
    let hello = GuestHello {
        password_hash: hash_password(password),
        mod_list_hash: mod_list_hash.to_string(),
        profile: profile.clone(),
    };
    write_frame(&mut send, &serde_json::to_vec(&hello)?).await?;
    let reply: HostReply = serde_json::from_slice(&read_frame(&mut recv).await?)?;
    if !reply.ok {
        let refusal = match reply.reason.as_deref() {
            Some(REFUSE_PASSWORD) => JoinRefusal::WrongPassword,
            Some(REFUSE_MODS) => JoinRefusal::ModsDiffer,
            Some(REFUSE_MOD_MISMATCH) => JoinRefusal::ModMismatch(reply.profile.clone()),
            Some(REFUSE_NO_SAVE) => JoinRefusal::NoSave,
            Some(REFUSE_NOT_HOSTING) => JoinRefusal::NotHosting,
            Some(REFUSE_BLOCKED) => JoinRefusal::Blocked,
            other => JoinRefusal::Other(other.unwrap_or("").to_string()),
        };
        return Ok(Err(refusal));
    }
    // 0.9.0: also check on the guest side, in case the host is an older helper that
    // did not compare. Nothing has been read from the save yet at this point.
    if let (Some(mine), Some(theirs)) = (&profile, &reply.profile)
        && crate::parity::profiles_differ(theirs, mine)
    {
        let _ = send.finish();
        return Ok(Err(JoinRefusal::ModMismatch(reply.profile.clone())));
    }
    if reply.total_bytes > MAX_ZIP_BYTES {
        bail!("save archive is too large");
    }
    let total = reply.total_bytes;
    let _ = progress.send((0, total));
    let mut zip = Vec::with_capacity(total as usize);
    let mut buf = vec![0u8; 64 * 1024];
    while (zip.len() as u64) < total {
        let want = ((total - zip.len() as u64) as usize).min(buf.len());
        let n = recv
            .read(&mut buf[..want])
            .await?
            .ok_or_else(|| anyhow!("connection closed while copying the save"))?;
        zip.extend_from_slice(&buf[..n]);
        let _ = progress.send((zip.len() as u64, total));
    }
    if hex::encode(Sha256::digest(&zip)) != reply.sha256 {
        bail!("the copied save did not arrive intact");
    }
    send.write_u8(1).await?;
    let _ = send.finish();
    Ok(Ok(ReceivedSave {
        save_name: reply.save_name,
        zip,
    }))
}

/// Guest side: opens a GAME_TUNNEL stream for one local TCP connection and bridges it.
pub async fn open_game_tunnel(conn: &Connection, tcp: TcpStream) -> Result<()> {
    let (mut send, recv) = conn.open_bi().await?;
    send.write_u8(STREAM_GAME_TUNNEL).await?;
    bridge_tcp_quic(tcp, send, recv).await
}

/// Shared view of the active peer connection path.
#[derive(Debug, Clone, Default)]
pub struct LinkQuality {
    /// "direct", "relayed" or "none"
    pub kind: String,
    pub ping_ms: Option<u32>,
}

pub fn link_quality(conn: &Connection) -> LinkQuality {
    let paths = conn.paths();
    let mut chosen = None;
    for p in paths.iter() {
        if p.is_selected() {
            chosen = Some(p);
            break;
        }
    }
    match chosen {
        Some(p) => LinkQuality {
            kind: if p.is_relay() { "relayed".into() } else { "direct".into() },
            ping_ms: Some(p.rtt().as_millis().min(u32::MAX as u128) as u32),
        },
        None => LinkQuality { kind: "none".into(), ping_ms: None },
    }
}

fn kind_words(kind: &str) -> &'static str {
    match kind {
        "relayed" => "Relayed",
        "direct" => "Direct",
        _ => "Not connected",
    }
}

/// Logs whenever a peer connects or the path changes between Direct and Relayed.
pub fn monitor_connection(conn: Connection, who: &'static str) {
    tokio::spawn(async move {
        use tokio_stream::StreamExt;
        let mut stream = conn.paths_stream();
        let mut last = String::new();
        loop {
            let q = link_quality(&conn);
            if q.kind != "none" && q.kind != last {
                let ms = q.ping_ms.unwrap_or(0);
                if last.is_empty() {
                    tracing::info!("Multiplayer Helper: {who} connected - {} ({ms} ms)", kind_words(&q.kind));
                } else {
                    tracing::info!(
                        "Multiplayer Helper: connection to {who} changed from {} to {} ({ms} ms)",
                        kind_words(&last),
                        kind_words(&q.kind)
                    );
                }
                last = q.kind.clone();
            }
            let next = tokio::select! {
                n = stream.next() => n.is_some(),
                _ = conn.closed() => false,
            };
            if !next {
                if !last.is_empty() {
                    tracing::info!("Multiplayer Helper: {who} disconnected");
                }
                break;
            }
        }
    });

}

#[cfg(test)]
mod block_node_tests {
    use super::*;

    #[test]
    fn block_node_blocks_and_clears() {
        let stats = HostStats::default();
        assert!(!stats.is_blocked("node-a"));
        assert!(!stats.block_node(""));
        assert!(!stats.block_node("   "));
        assert!(stats.block_node("  node-a  "));
        assert!(stats.is_blocked("node-a"));
        assert!(!stats.is_blocked("node-b"));
        assert!(!stats.is_blocked(""));
        assert!(stats.block_node("node-b"));
        assert!(stats.is_blocked("node-b"));
        stats.clear_blocked();
        assert!(!stats.is_blocked("node-a"));
        assert!(!stats.is_blocked("node-b"));
    }
}
