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

/// Maximum simultaneous `STREAM_GAME_TUNNEL` streams across all guests.
pub const MAX_TOTAL_TUNNELS: usize = 32;
/// Maximum simultaneous `STREAM_GAME_TUNNEL` streams from one remote node.
pub const MAX_TUNNELS_PER_PEER: usize = 3;
/// Copy buffer used in each direction of a tunnel (bounds per-tunnel buffer memory).
pub const TUNNEL_COPY_BUFFER: usize = 16 * 1024;
/// Maximum simultaneous SAVE_SYNC streams (save handshakes / rider approval waits).
pub const MAX_SAVE_SYNC_STREAMS: usize = 16;
/// How long the host waits for the Host player to allow or deny a rider before declining.
pub const RIDER_APPROVAL_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(60);

/// How long an approved pre-download rider may stay unjoined before the Host clears the waiting entry.
pub const PRE_APPROVAL_JOIN_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(120);
/// Maximum time the guest waits for the host's initial reply (including approval) before timing out.
pub const SAVE_REPLY_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(60);

/// 1.1.0: the host declined (or did not answer) a rider's pre-download approval request.
pub const REFUSE_RIDER_DENIED: &str = "rider_denied";
/// 1.1.0: the host is preparing a room (New Game) that is not published yet.
pub const REFUSE_NOT_PUBLISHED: &str = "notpublished";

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
    /// 1.1.0: the guest asks to ride in the host's fleet and wants host approval
    /// before the save is streamed.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    rider_requested: bool,
    /// 1.1.0: the guest's display name, shown in the host's approval dialog.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    player_name: Option<String>,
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

#[derive(Debug)]
pub struct HostStats {
    pub guests_served: AtomicU64,
    pub active_tunnels: AtomicU64,
    /// All open guest connections, used to report Direct/Relayed, ping, and live peer count.
    pub active_conns: std::sync::Mutex<Vec<Connection>>,
    /// 0.9.0: iroh node IDs blocked from rejoining the current hosted session.
    pub blocked_nodes: std::sync::Mutex<std::collections::HashSet<String>>,
    /// Display details captured when the Host blocked each player; cleared with the session.
    pub blocked_details: std::sync::Mutex<std::collections::BTreeMap<String, crate::metadata::BlockedMetadata>>,
    /// 1.1.0: active game tunnels per remote node and in total.
    pub tunnel_counts: std::sync::Mutex<TunnelCounts>,
    /// 1.1.0: active SAVE_SYNC streams.
    pub active_save_syncs: std::sync::atomic::AtomicUsize,
    /// 1.1.0: false while a held (New Game) room is not published yet.
    pub published: std::sync::atomic::AtomicBool,
    /// 1.1.0: pre-download rider approval state.
    pub rider_approvals: RiderApprovals,
    /// 1.1.0: monotonic host session epoch to prevent cross-session tunnel admission replay.
    pub host_epoch: AtomicU64,
    /// 1.1.0: remote node IDs authenticated via SAVE_SYNC for the current host_epoch.
    pub admitted_peers: std::sync::Mutex<std::collections::HashMap<String, u64>>,
}

/// Active tunnel counters.
#[derive(Debug, Default)]
pub struct TunnelCounts {
    pub total: usize,
    pub per_peer: std::collections::HashMap<String, usize>,
    total_warned: bool,
}

/// Why a tunnel was refused.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TunnelRefusal {
    TotalCap,
    PerPeerCap,
}

impl TunnelCounts {
    /// Reserves one tunnel slot for `peer` if both caps allow it.
    pub fn try_acquire(
        &mut self,
        peer: &str,
        max_total: usize,
        max_per_peer: usize,
    ) -> std::result::Result<(), TunnelRefusal> {
        let mine = *self.per_peer.get(peer).unwrap_or(&0);
        if mine >= max_per_peer {
            return Err(TunnelRefusal::PerPeerCap);
        }
        if self.total >= max_total {
            return Err(TunnelRefusal::TotalCap);
        }
        self.total += 1;
        self.per_peer.insert(peer.to_string(), mine + 1);
        Ok(())
    }

    pub fn release(&mut self, peer: &str) {
        self.total = self.total.saturating_sub(1);
        if let Some(c) = self.per_peer.get_mut(peer) {
            *c = c.saturating_sub(1);
            if *c == 0 {
                self.per_peer.remove(peer);
            }
        }
        if !crate::diag::above_high_watermark(self.total as u64, MAX_TOTAL_TUNNELS as u64) {
            self.total_warned = false;
        }
    }

    /// True once when total tunnels first reach 75% of the cap (until they drop below it).
    pub fn take_total_high_watermark(&mut self, max_total: usize) -> bool {
        if crate::diag::above_high_watermark(self.total as u64, max_total as u64) {
            if self.total_warned {
                false
            } else {
                self.total_warned = true;
                true
            }
        } else {
            false
        }
    }
}

/// RAII guard that releases a tunnel slot when the stream ends.
struct TunnelSlot {
    stats: Arc<HostStats>,
    peer: String,
}

impl Drop for TunnelSlot {
    fn drop(&mut self) {
        if let Ok(mut c) = self.stats.tunnel_counts.lock() {
            c.release(&self.peer);
        }
    }
}

// ---------------------------------------------------------------------------
// Pre-download rider approval (1.1.0)
// ---------------------------------------------------------------------------

/// One rider waiting for the Host player to allow or deny joining.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PendingRiderApproval {
    pub request_id: u64,
    pub node_id: String,
    pub player_name: String,
    pub requested_at_ms: u64,
}

#[derive(Debug, Default)]
struct RiderApprovalState {
    pending: Vec<PendingRiderApproval>,
    /// Session-level approved node IDs (cleared on host stop, so returning approved riders are not asked twice).
    approved: std::collections::HashSet<String>,
    /// Pre-approved riders currently downloading/loading the save before opening a game tunnel.
    /// Cleared immediately on tunnel disconnect, on join, or after PRE_APPROVAL_JOIN_TIMEOUT.
    waiting_to_join: std::collections::HashMap<String, std::time::Instant>,
    denied: std::collections::HashSet<String>,
    next_id: u64,
}

/// Host-side rider approval bookkeeping. Approved node IDs are remembered for the
/// hosted session so the in-game approval is not asked twice.
#[derive(Debug, Default)]
pub struct RiderApprovals {
    state: std::sync::Mutex<RiderApprovalState>,
    changed: tokio::sync::Notify,
}

/// Outcome of a rider's pre-download approval check.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RiderDecision {
    Allowed,
    Denied,
    TimedOut,
}

fn clean_player_name(name: &str) -> String {
    let s: String = name.chars().filter(|c| !c.is_control()).take(64).collect();
    let s = s.trim().to_string();
    if s.is_empty() { "Player".into() } else { s }
}

impl RiderApprovals {
    fn prune_locked(s: &mut RiderApprovalState, now: std::time::Instant, timeout: std::time::Duration) {
        s.waiting_to_join.retain(|_, approved_at| now.saturating_duration_since(*approved_at) < timeout);
    }

    pub fn prune_expired(&self) {
        self.prune_expired_at(std::time::Instant::now(), PRE_APPROVAL_JOIN_TIMEOUT);
    }

    pub fn prune_expired_at(&self, now: std::time::Instant, timeout: std::time::Duration) {
        if let Ok(mut s) = self.state.lock() {
            Self::prune_locked(&mut s, now, timeout);
        }
    }

    pub fn is_approved(&self, node_id: &str) -> bool {
        self.state.lock().map(|s| s.approved.contains(node_id)).unwrap_or(false)
    }

    pub fn is_waiting_to_join(&self, node_id: &str) -> bool {
        if let Ok(mut s) = self.state.lock() {
            Self::prune_locked(&mut s, std::time::Instant::now(), PRE_APPROVAL_JOIN_TIMEOUT);
            s.waiting_to_join.contains_key(node_id)
        } else {
            false
        }
    }

    /// Marks a pre-approved rider as having opened a game tunnel and joined the session.
    pub fn mark_joined(&self, node_id: &str) {
        if let Ok(mut s) = self.state.lock() {
            s.waiting_to_join.remove(node_id);
        }
    }

    /// Immediately clears any pending request or waiting-to-join entry when a guest tunnel disconnects.
    pub fn on_peer_disconnect(&self, node_id: &str) {
        let changed = {
            let Ok(mut s) = self.state.lock() else { return };
            let before_p = s.pending.len();
            s.pending.retain(|p| p.node_id != node_id);
            let removed_pending = s.pending.len() != before_p;
            let removed_waiting = s.waiting_to_join.remove(node_id).is_some();
            removed_pending || removed_waiting
        };
        if changed {
            self.changed.notify_waiters();
        }
    }

    /// Registers a pending request unless the node is already approved.
    /// Returns None when already approved, otherwise the request id.
    pub fn begin(&self, node_id: &str, player_name: &str) -> Option<u64> {
        let mut s = self.state.lock().ok()?;
        Self::prune_locked(&mut s, std::time::Instant::now(), PRE_APPROVAL_JOIN_TIMEOUT);
        if s.approved.contains(node_id) {
            return None;
        }
        s.next_id += 1;
        let id = s.next_id;
        s.denied.remove(node_id);
        s.pending.retain(|p| p.node_id != node_id);
        s.pending.push(PendingRiderApproval {
            request_id: id,
            node_id: node_id.to_string(),
            player_name: clean_player_name(player_name),
            requested_at_ms: crate::lobby::now_ms(),
        });
        Some(id)
    }

    pub fn pending(&self) -> Vec<PendingRiderApproval> {
        if let Ok(mut s) = self.state.lock() {
            Self::prune_locked(&mut s, std::time::Instant::now(), PRE_APPROVAL_JOIN_TIMEOUT);
            s.pending.clone()
        } else {
            Vec::new()
        }
    }

    /// Records the Host player's decision. Returns true when a pending request existed.
    pub fn decide(&self, node_id: &str, allow: bool) -> bool {
        let node_id = node_id.trim();
        let found = {
            let Ok(mut s) = self.state.lock() else { return false };
            Self::prune_locked(&mut s, std::time::Instant::now(), PRE_APPROVAL_JOIN_TIMEOUT);
            let before = s.pending.len();
            s.pending.retain(|p| p.node_id != node_id);
            let found = s.pending.len() != before;
            if allow {
                s.approved.insert(node_id.to_string());
                s.waiting_to_join.insert(node_id.to_string(), std::time::Instant::now());
                s.denied.remove(node_id);
            } else if found {
                s.denied.insert(node_id.to_string());
            }
            found
        };
        self.changed.notify_waiters();
        found
    }

    fn current(&self, node_id: &str, request_id: u64) -> Option<RiderDecision> {
        let mut s = self.state.lock().ok()?;
        Self::prune_locked(&mut s, std::time::Instant::now(), PRE_APPROVAL_JOIN_TIMEOUT);
        if s.approved.contains(node_id) {
            return Some(RiderDecision::Allowed);
        }
        if s.denied.contains(node_id) {
            return Some(RiderDecision::Denied);
        }
        if !s.pending.iter().any(|p| p.request_id == request_id) {
            // Withdrawn (for example hosting stopped).
            return Some(RiderDecision::Denied);
        }
        None
    }

    fn withdraw(&self, request_id: u64) {
        if let Ok(mut s) = self.state.lock() {
            s.pending.retain(|p| p.request_id != request_id);
        }
    }

    /// Waits for the Host player's decision on a pending request.
    pub async fn wait(&self, node_id: &str, request_id: u64, timeout: std::time::Duration) -> RiderDecision {
        let deadline = tokio::time::Instant::now() + timeout;
        loop {
            let notified = self.changed.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if let Some(d) = self.current(node_id, request_id) {
                return d;
            }
            if tokio::time::timeout_at(deadline, notified).await.is_err() {
                self.withdraw(request_id);
                return RiderDecision::TimedOut;
            }
        }
    }

    /// Clears everything (hosting stopped).
    pub fn clear(&self) {
        if let Ok(mut s) = self.state.lock() {
            s.pending.clear();
            s.approved.clear();
            s.waiting_to_join.clear();
            s.denied.clear();
        }
        self.changed.notify_waiters();
    }
}

impl Default for HostStats {
    fn default() -> Self {
        Self {
            guests_served: AtomicU64::new(0),
            active_tunnels: AtomicU64::new(0),
            active_conns: Default::default(),
            blocked_nodes: Default::default(),
            blocked_details: Default::default(),
            tunnel_counts: Default::default(),
            active_save_syncs: Default::default(),
            published: std::sync::atomic::AtomicBool::new(true),
            rider_approvals: Default::default(),
            host_epoch: AtomicU64::new(1),
            admitted_peers: Default::default(),
        }
    }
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
        if let Ok(mut map) = self.admitted_peers.lock() {
            map.remove(id);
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

    /// M4.3: lifts a session rejoin block for one iroh node ID. Returns true if it was blocked.
    pub fn unblock_node(&self, node_id: &str) -> bool {
        let id = node_id.trim();
        if id.is_empty() {
            return false;
        }
        match self.blocked_nodes.lock() {
            Ok(mut set) => {
                if let Ok(mut details) = self.blocked_details.lock() { details.remove(id); }
                set.remove(id)
            }
            Err(_) => {
                tracing::warn!("blocked node set lock poisoned; could not unblock node");
                false
            }
        }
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
            if let Ok(mut details) = self.blocked_details.lock() { details.clear(); }
        }
    }

    /// Stores display details only for a player who is currently blocked.
    pub fn set_blocked_metadata(&self, node_id: &str, metadata: crate::metadata::BlockedMetadata) -> bool {
        let id = node_id.trim();
        let Ok(set) = self.blocked_nodes.lock() else { return false };
        if !set.contains(id) { return false; }
        let value = serde_json::to_value(&metadata).unwrap_or_default();
        let clean = crate::metadata::BlockedMetadata::from_json_for(&value, id);
        match self.blocked_details.lock() {
            Ok(mut details) => { details.insert(id.to_string(), clean); true }
            Err(_) => false,
        }
    }

    pub fn blocked_metadata(&self, node_id: &str) -> Option<crate::metadata::BlockedMetadata> {
        self.blocked_details.lock().ok()?.get(node_id.trim()).cloned()
    }

    pub fn blocked_metadata_list(&self) -> Vec<crate::metadata::BlockedMetadata> {
        let Ok(set) = self.blocked_nodes.lock() else { return Vec::new() };
        let Ok(details) = self.blocked_details.lock() else { return Vec::new() };
        let mut out: Vec<_> = set.iter().map(|id| details.get(id).cloned().unwrap_or_else(||
            crate::metadata::BlockedMetadata::from_json(&serde_json::Value::Null))).collect();
        out.sort_by(|a, b| a.blocked_at.cmp(&b.blocked_at).then(a.name.cmp(&b.name)));
        out
    }

    /// 1.1.0: advances the host epoch and clears all peer tunnel admissions so tokens/admissions
    /// from an earlier hosted session can never be replayed in a new session.
    pub fn reset_session_admissions(&self) {
        self.host_epoch.fetch_add(1, Ordering::SeqCst);
        if let Ok(mut map) = self.admitted_peers.lock() {
            map.clear();
        }
    }

    /// 1.1.0: marks a remote iroh node ID as authenticated for STREAM_GAME_TUNNEL in this host epoch.
    pub fn admit_peer(&self, node_id: &str) {
        let id = node_id.trim();
        if id.is_empty() || self.is_blocked(id) {
            return;
        }
        let epoch = self.host_epoch.load(Ordering::SeqCst);
        if let Ok(mut map) = self.admitted_peers.lock() {
            map.insert(id.to_string(), epoch);
        }
    }

    /// 1.1.0: true only when node_id passed SAVE_SYNC authentication in the current host epoch
    /// and is not session-blocked.
    pub fn is_admitted(&self, node_id: &str) -> bool {
        let id = node_id.trim();
        if id.is_empty() || self.is_blocked(id) {
            return false;
        }
        let epoch = self.host_epoch.load(Ordering::SeqCst);
        self.admitted_peers
            .lock()
            .map(|m| m.get(id).copied() == Some(epoch))
            .unwrap_or(false)
    }

    pub fn record_conn(&self, conn: Connection) {
        if let Ok(mut list) = self.active_conns.lock() {
            list.retain(|c| c.close_reason().is_none());
            list.push(conn);
        }
    }

    /// Returns the set of remote iroh node IDs with at least one open guest connection.
    pub fn connected_node_ids(&self) -> Vec<String> {
        let mut ids = std::collections::BTreeSet::new();
        if let Ok(mut list) = self.active_conns.lock() {
            list.retain(|c| c.close_reason().is_none());
            for c in list.iter() {
                ids.insert(c.remote_id().to_string());
            }
        }
        ids.into_iter().collect()
    }

    /// Called when a guest QUIC connection closes; cleans up pending/unjoined pre-approvals immediately
    /// if no other live connection remains for that guest.
    pub fn on_peer_disconnected(&self, remote_id: &str, closed: &Connection) {
        let still_connected = if let Ok(mut list) = self.active_conns.lock() {
            list.retain(|c| c.stable_id() != closed.stable_id() && c.close_reason().is_none());
            list.iter().any(|c| c.remote_id().to_string() == remote_id)
        } else {
            false
        };
        if !still_connected {
            let was_waiting = self.rider_approvals.is_waiting_to_join(remote_id);
            self.rider_approvals.on_peer_disconnect(remote_id);
            if was_waiting
                && let Ok(mut map) = self.admitted_peers.lock()
            {
                map.remove(remote_id);
            }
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
        best.unwrap_or_else(LinkQuality::none)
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
        self.stats.on_peer_disconnected(&remote_id, &conn);
        Ok(())
    }
}

impl HostProtocol {
    async fn handle_stream(&self, mut send: SendStream, mut recv: RecvStream, remote_id: &str) -> Result<()> {
        let kind = recv.read_u8().await?;
        match kind {
            STREAM_SAVE_SYNC => {
                use std::sync::atomic::AtomicUsize;
                let n = self.stats.active_save_syncs.fetch_add(1, Ordering::SeqCst) + 1;
                struct SyncSlot<'a>(&'a AtomicUsize);
                impl Drop for SyncSlot<'_> {
                    fn drop(&mut self) {
                        self.0.fetch_sub(1, Ordering::SeqCst);
                    }
                }
                let _slot = SyncSlot(&self.stats.active_save_syncs);
                if n > MAX_SAVE_SYNC_STREAMS {
                    crate::diag::rejection(
                        "save-sync-cap",
                        &format!("active save sync streams {n}, cap {MAX_SAVE_SYNC_STREAMS}"),
                    );
                    let _ = send.finish();
                    return Ok(());
                }
                crate::diag::high_watermark("active save sync streams", n as u64, MAX_SAVE_SYNC_STREAMS as u64);
                self.serve_save(send, recv, remote_id).await
            }
            STREAM_GAME_TUNNEL => {
                if !self.stats.published.load(Ordering::SeqCst) {
                    tracing::info!("rejected game tunnel: the host's room is not published yet");
                    let _ = send.finish();
                    return Ok(());
                }
                if self.stats.is_blocked(remote_id) {
                    tracing::info!("rejected game tunnel from session-blocked node");
                    let _ = send.finish();
                    return Ok(());
                }
                if !self.stats.is_admitted(remote_id) {
                    crate::diag::rejection(
                        "tunnel-unauthenticated",
                        "rejected game tunnel from peer without valid save-sync admission for current host session",
                    );
                    let _ = send.reset(2u32.into());
                    return Ok(());
                }
                let acquired = {
                    let mut c = self.stats.tunnel_counts.lock().map_err(|_| anyhow!("tunnel counter unavailable"))?;
                    let r = c.try_acquire(remote_id, MAX_TOTAL_TUNNELS, MAX_TUNNELS_PER_PEER);
                    if r.is_ok() {
                        let total = c.total;
                        let mine = *c.per_peer.get(remote_id).unwrap_or(&0);
                        if c.take_total_high_watermark(MAX_TOTAL_TUNNELS) {
                            tracing::warn!(
                                "security high-water mark: active game tunnels at {total} of cap {MAX_TOTAL_TUNNELS} (>= 75%)"
                            );
                        }
                        if mine < MAX_TUNNELS_PER_PEER {
                            crate::diag::high_watermark("game tunnels from one guest", mine as u64, MAX_TUNNELS_PER_PEER as u64);
                        }
                    }
                    r
                };
                if let Err(why) = acquired {
                    let (key, detail) = match why {
                        TunnelRefusal::TotalCap => (
                            "tunnel-total-cap",
                            format!("game tunnel refused: {MAX_TOTAL_TUNNELS} tunnels already active (cap {MAX_TOTAL_TUNNELS})"),
                        ),
                        TunnelRefusal::PerPeerCap => (
                            "tunnel-peer-cap",
                            format!("game tunnel refused: this guest already has {MAX_TUNNELS_PER_PEER} tunnels (cap {MAX_TUNNELS_PER_PEER})"),
                        ),
                    };
                    crate::diag::rejection(key, &detail);
                    let _ = send.reset(1u32.into());
                    return Ok(());
                }
                let _slot = TunnelSlot { stats: self.stats.clone(), peer: remote_id.to_string() };
                self.stats.rider_approvals.mark_joined(remote_id);
                let target = format!("127.0.0.1:{}", self.game_port);
                let tcp = match TcpStream::connect(&target).await {
                    Ok(t) => t,
                    Err(e) => {
                        tracing::warn!("game tunnel: could not connect to the local game port {target}: {e}");
                        return Err(e.into());
                    }
                };
                self.stats.active_tunnels.fetch_add(1, Ordering::SeqCst);
                let res = bridge_tcp_quic(tcp, send, recv).await;
                self.stats.active_tunnels.fetch_sub(1, Ordering::SeqCst);
                match &res {
                    Ok((up, down)) => tracing::info!(
                        "game tunnel closed: guest-to-game ended: {up}; game-to-guest ended: {down}"
                    ),
                    Err(e) => tracing::info!("game tunnel closed with error: {e:#}"),
                }
                res.map(|_| ())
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
        let host_has_exemptions = !crate::parity::normalize_cosmetic_mods(&offer.profile.cosmetic_mods).is_empty();
        let both_have_mod_lists = offer.profile.enabled_mods.is_some()
            && hello.profile.as_ref().and_then(|g| g.enabled_mods.as_ref()).is_some();
        if !offer.mod_list_hash.is_empty()
            && offer.mod_list_hash != hello.mod_list_hash
            && !(host_has_exemptions && both_have_mod_lists)
        {
            let detail = hello
                .profile
                .as_ref()
                .map(|g| crate::parity::describe_mismatch(&offer.profile, g))
                .unwrap_or_else(|| "guest did not send its mod list".into());
            tracing::info!("join refused: mod list mismatch: {detail}");
            write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_MODS))?).await?;
            let _ = send.finish();
            return Ok(());
        }
        // 0.9.0: compare enabled mods and versions before streaming the save.
        if let Some(guest) = &hello.profile {
            if crate::parity::profiles_differ(&offer.profile, guest) {
                tracing::info!(
                    "join refused: mod/version mismatch: {}; the save was not sent",
                    crate::parity::describe_mismatch(&offer.profile, guest)
                );
                write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_MOD_MISMATCH))?).await?;
                let _ = send.finish();
                return Ok(());
            }
            let exempted = crate::parity::exempted_differences(&offer.profile, guest);
            if !exempted.is_empty() {
                tracing::info!(
                    "join accepted with host cosmeticMods exemptions: [{}]",
                    exempted.join(", ")
                );
            }
        }
        if !self.stats.published.load(Ordering::SeqCst) {
            tracing::info!("join refused: the host's room is not published yet");
            write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_NOT_PUBLISHED))?).await?;
            let _ = send.finish();
            return Ok(());
        }
        // 1.1.0: riders asking for pre-download approval wait for the Host player.
        if hello.rider_requested {
            let name = hello.player_name.clone().unwrap_or_default();
            if let Some(request_id) = self.stats.rider_approvals.begin(remote_id, &name) {
                tracing::info!("rider approval requested before save download (request {request_id}); waiting for the host");
                let decision = self
                    .stats
                    .rider_approvals
                    .wait(remote_id, request_id, RIDER_APPROVAL_TIMEOUT)
                    .await;
                if decision != RiderDecision::Allowed {
                    tracing::info!("rider approval {decision:?} before save download; the save was not sent");
                    write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_RIDER_DENIED))?).await?;
                    let _ = send.finish();
                    return Ok(());
                }
                tracing::info!("rider approved before save download (request {request_id})");
            } else {
                tracing::info!("rider already approved earlier in this session; approval not asked again");
            }
            // The offer may have been refreshed while waiting.
        }
        let offer = if hello.rider_requested {
            match self.offer.lock().await.clone() {
                Some(o) => o,
                None => {
                    write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_NOT_HOSTING))?).await?;
                    let _ = send.finish();
                    return Ok(());
                }
            }
        } else {
            offer
        };
        if offer.save_zip.is_empty() {
            write_frame(&mut send, &serde_json::to_vec(&refuse(REFUSE_NO_SAVE))?).await?;
            let _ = send.finish();
            return Ok(());
        }
        // 1.1.0: peer passed password, mod-parity, blocklist, and rider-approval checks for this epoch.
        self.stats.admit_peer(remote_id);
        let reply = HostReply {
            ok: true,
            reason: None,
            save_name: offer.save_name.clone(),
            total_bytes: offer.save_zip.len() as u64,
            sha256: hex::encode(Sha256::digest(offer.save_zip.as_slice())),
            profile: Some(offer.profile.clone()),
        };
        write_frame(&mut send, &serde_json::to_vec(&reply)?).await?;
        let started = std::time::Instant::now();
        send.write_all(&offer.save_zip).await?;
        send.finish()?;
        crate::diag::save_sync_summary(
            "sent",
            &offer.save_name,
            offer.save_zip.len() as u64,
            None,
            started.elapsed(),
        );
        // Wait for the guest's acknowledgement (best effort).
        let _ = tokio::time::timeout(std::time::Duration::from_secs(60), recv.read_u8()).await;
        self.stats.guests_served.fetch_add(1, Ordering::SeqCst);
        Ok(())
    }
}

/// Copies bytes both ways between a TCP socket and a QUIC bidirectional stream.
/// Returns a short reason for how each direction ended.
pub async fn bridge_tcp_quic(
    tcp: TcpStream,
    mut send: SendStream,
    mut recv: RecvStream,
) -> Result<(String, String)> {
    let _ = tcp.set_nodelay(true);
    let (mut tr, mut tw) = tcp.into_split();
    let up = async {
        let r = tokio::io::copy_buf(&mut tokio::io::BufReader::with_capacity(TUNNEL_COPY_BUFFER, &mut tr), &mut send).await;
        let _ = send.finish();
        match r {
            Ok(n) => format!("local game socket closed after {n} bytes"),
            Err(e) => format!("local game socket error: {e}"),
        }
    };
    let down = async {
        let r = tokio::io::copy_buf(&mut tokio::io::BufReader::with_capacity(TUNNEL_COPY_BUFFER, &mut recv), &mut tw).await;
        let _ = tw.shutdown().await;
        match r {
            Ok(n) => format!("guest stream closed after {n} bytes"),
            Err(e) => format!("guest stream error: {e}"),
        }
    };
    Ok(tokio::join!(up, down))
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
    /// 1.1.0: the host declined the rider's request to join (before any save download).
    RiderDenied,
    /// 1.1.0: the host's room is not published yet.
    NotPublished,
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
            JoinRefusal::RiderDenied => "The host declined your request to join".into(),
            JoinRefusal::NotPublished => "The host is not hosting right now".into(),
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
    request_save_full(conn, password, mod_list_hash, profile, false, None, progress).await
}

/// Guest side: SAVE_SYNC with the 1.1.0 rider pre-download approval request.
pub async fn request_save_full(
    conn: &Connection,
    password: &str,
    mod_list_hash: &str,
    profile: Option<crate::parity::ModProfile>,
    rider_requested: bool,
    player_name: Option<String>,
    progress: watch::Sender<(u64, u64)>,
) -> Result<std::result::Result<ReceivedSave, JoinRefusal>> {
    let (mut send, mut recv) = conn.open_bi().await?;
    send.write_u8(STREAM_SAVE_SYNC).await?;
    let hello = GuestHello {
        password_hash: hash_password(password),
        mod_list_hash: mod_list_hash.to_string(),
        profile: profile.clone(),
        rider_requested,
        player_name,
    };
    write_frame(&mut send, &serde_json::to_vec(&hello)?).await?;
    let reply_bytes = tokio::time::timeout(SAVE_REPLY_TIMEOUT, read_frame(&mut recv))
        .await
        .map_err(|_| anyhow!("The host did not respond in time"))??;
    let reply: HostReply = serde_json::from_slice(&reply_bytes)?;
    if !reply.ok {
        let refusal = match reply.reason.as_deref() {
            Some(REFUSE_PASSWORD) => JoinRefusal::WrongPassword,
            Some(REFUSE_MODS) => JoinRefusal::ModsDiffer,
            Some(REFUSE_MOD_MISMATCH) => JoinRefusal::ModMismatch(reply.profile.clone()),
            Some(REFUSE_NO_SAVE) => JoinRefusal::NoSave,
            Some(REFUSE_NOT_HOSTING) => JoinRefusal::NotHosting,
            Some(REFUSE_BLOCKED) => JoinRefusal::Blocked,
            Some(REFUSE_RIDER_DENIED) => JoinRefusal::RiderDenied,
            Some(REFUSE_NOT_PUBLISHED) => JoinRefusal::NotPublished,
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
    match bridge_tcp_quic(tcp, send, recv).await {
        Ok((up, down)) => {
            tracing::info!("game tunnel to host closed: local game ended: {up}; host stream ended: {down}");
            Ok(())
        }
        Err(e) => {
            tracing::info!("game tunnel to host closed with error: {e:#}");
            Err(e)
        }
    }
}

/// Computes QUIC packet-loss percentage in [0.0, 100.0] from sent and lost packet counters.
pub fn compute_packet_loss_pct(sent_packets: u64, lost_packets: u64) -> f32 {
    if sent_packets == 0 {
        return 0.0;
    }
    let pct = (lost_packets as f64 / sent_packets as f64) * 100.0;
    pct.clamp(0.0, 100.0) as f32
}

/// Rolling QUIC packet-loss % tracker using counter deltas between samples.
#[derive(Debug, Clone, Default)]
pub struct PacketLossTracker {
    prev_sent: u64,
    prev_lost: u64,
    last_pct: f32,
    initialized: bool,
}

impl PacketLossTracker {
    pub fn record(&mut self, sent_packets: u64, lost_packets: u64) -> f32 {
        if !self.initialized || sent_packets < self.prev_sent || lost_packets < self.prev_lost {
            self.prev_sent = sent_packets;
            self.prev_lost = lost_packets;
            self.last_pct = compute_packet_loss_pct(sent_packets, lost_packets);
            self.initialized = true;
            return self.last_pct;
        }
        let d_sent = sent_packets - self.prev_sent;
        let d_lost = lost_packets - self.prev_lost;
        if d_sent > 0 {
            self.last_pct = compute_packet_loss_pct(d_sent, d_lost);
            self.prev_sent = sent_packets;
            self.prev_lost = lost_packets;
        }
        self.last_pct
    }
}

static LOSS_TRACKERS: std::sync::OnceLock<std::sync::Mutex<std::collections::HashMap<String, PacketLossTracker>>> =
    std::sync::OnceLock::new();

fn rolling_packet_loss(peer_key: &str, sent_packets: u64, lost_packets: u64) -> f32 {
    let map = LOSS_TRACKERS.get_or_init(|| std::sync::Mutex::new(std::collections::HashMap::new()));
    if let Ok(mut g) = map.lock() {
        if g.len() > 128 && !g.contains_key(peer_key) {
            g.clear();
        }
        g.entry(peer_key.to_string()).or_default().record(sent_packets, lost_packets)
    } else {
        compute_packet_loss_pct(sent_packets, lost_packets)
    }
}

/// Shared view of the active peer connection path.
#[derive(Debug, Clone, Default)]
pub struct LinkQuality {
    /// "direct", "relayed" or "none"
    pub kind: String,
    pub ping_ms: Option<u32>,
    /// Rolling QUIC packet-loss percentage (0.0..=100.0), or None when disconnected.
    pub packet_loss_pct: Option<f32>,
}

impl LinkQuality {
    pub fn none() -> Self {
        Self { kind: "none".into(), ping_ms: None, packet_loss_pct: None }
    }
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
        Some(p) => {
            let st = p.stats();
            let peer_key = format!("{}-{}", conn.remote_id(), if p.is_relay() { "r" } else { "d" });
            let loss = rolling_packet_loss(&peer_key, st.sent_packets, st.lost_packets);
            LinkQuality {
                kind: if p.is_relay() { "relayed".into() } else { "direct".into() },
                ping_ms: Some(p.rtt().as_millis().min(u32::MAX as u128) as u32),
                packet_loss_pct: Some((loss * 10.0).round() / 10.0),
            }
        }
        None => LinkQuality::none(),
    }
}

fn kind_words(kind: &str) -> &'static str {
    match kind {
        "relayed" => "Relayed",
        "direct" => "Direct",
        _ => "Not connected",
    }
}

/// Exact reason a peer connection ended.
fn describe_close_reason(conn: &Connection) -> String {
    match conn.close_reason() {
        Some(reason) => format!("{reason:?}").replace('\n', " "),
        None => "connection ended without a close reason".to_string(),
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
                    if last == "direct" && q.kind == "relayed" {
                        tracing::warn!(
                            "Multiplayer Helper: direct connection to {who} lost; fell back to relay ({ms} ms)"
                        );
                    } else if last == "relayed" && q.kind == "direct" {
                        tracing::info!("Multiplayer Helper: connection to {who} upgraded from relay to direct ({ms} ms)");
                    }
                }
                last = q.kind.clone();
            }
            let next = tokio::select! {
                n = stream.next() => n.is_some(),
                _ = conn.closed() => false,
            };
            if !next {
                tracing::info!(
                    "Multiplayer Helper: {who} disconnected: {}",
                    describe_close_reason(&conn)
                );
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

    #[test]
    fn unblock_node_lifts_one_block_only() {
        let stats = HostStats::default();
        assert!(!stats.unblock_node("node-a"));
        assert!(stats.block_node("node-a"));
        assert!(stats.block_node("node-b"));
        assert!(!stats.unblock_node(""));
        assert!(!stats.unblock_node("   "));
        assert!(!stats.unblock_node("node-c"));
        assert!(stats.unblock_node("  node-a  "));
        assert!(!stats.is_blocked("node-a"));
        assert!(stats.is_blocked("node-b"));
        assert!(!stats.unblock_node("node-a"));
        // Unblocked node can be admitted again in the same session.
        stats.admit_peer("node-a");
        assert!(stats.is_admitted("node-a"));
        stats.admit_peer("node-b");
        assert!(!stats.is_admitted("node-b"));
    }

    #[test]
    fn tunnel_admission_requires_auth_revokes_on_block_and_prevents_epoch_replay() {
        let stats = HostStats::default();
        // Negative: unauthenticated peer cannot open game tunnel.
        assert!(!stats.is_admitted("peer-1"));
        // Positive: after save-sync admission, peer is admitted.
        stats.admit_peer("peer-1");
        assert!(stats.is_admitted("peer-1"));
        assert!(!stats.is_admitted("peer-2"));
        // Negative: blocking immediately revokes admission and prevents re-admission while blocked.
        assert!(stats.block_node("peer-1"));
        assert!(!stats.is_admitted("peer-1"));
        stats.admit_peer("peer-1");
        assert!(!stats.is_admitted("peer-1"));
        // Negative: resetting host session epoch invalidates prior-session admissions (replay defense).
        stats.admit_peer("peer-2");
        assert!(stats.is_admitted("peer-2"));
        stats.reset_session_admissions();
        assert!(!stats.is_admitted("peer-2"));
    }
}

#[cfg(test)]
mod packet_loss_tests {
    use super::*;

    #[test]
    fn compute_packet_loss_pct_handles_normal_zero_and_overflow() {
        assert_eq!(compute_packet_loss_pct(0, 0), 0.0);
        assert_eq!(compute_packet_loss_pct(0, 5), 0.0);
        assert!((compute_packet_loss_pct(200, 5) - 2.5).abs() < 0.001);
        assert_eq!(compute_packet_loss_pct(10, 25), 100.0);
    }

    #[test]
    fn packet_loss_tracker_uses_rolling_delta_and_resets_cleanly() {
        let mut tr = PacketLossTracker::default();
        // Initial sample: 100 sent, 0 lost -> 0%
        assert_eq!(tr.record(100, 0), 0.0);
        // Next window: +100 sent, +5 lost -> 5.0% (not diluted 5/200 = 2.5%)
        assert!((tr.record(200, 5) - 5.0).abs() < 0.001);
        // Stagnant sample (no new packets sent): retains last computed %
        assert!((tr.record(200, 5) - 5.0).abs() < 0.001);
        // Clean window: +100 sent, +0 lost -> 0.0%
        assert_eq!(tr.record(300, 5), 0.0);
        // Counter reset (new connection): recomputes fresh
        assert!((tr.record(50, 2) - 4.0).abs() < 0.001);
    }

    #[test]
    fn rider_approvals_clears_pending_and_unjoined_approved_on_disconnect() {
        let ra = RiderApprovals::default();
        // Pending request is withdrawn immediately on disconnect
        let req = ra.begin("guest-pending", "Pending").expect("pending req");
        assert_eq!(ra.pending().len(), 1);
        ra.on_peer_disconnect("guest-pending");
        assert!(ra.pending().is_empty());
        assert_eq!(ra.current("guest-pending", req), Some(RiderDecision::Denied));

        // Approved but unjoined guest's waiting-to-join entry is cleared immediately on disconnect
        let _ = ra.begin("guest-unjoined", "Unjoined");
        assert!(ra.decide("guest-unjoined", true));
        assert!(ra.is_waiting_to_join("guest-unjoined"));
        ra.on_peer_disconnect("guest-unjoined");
        assert!(!ra.is_waiting_to_join("guest-unjoined"));

        // Approved and joined guest clears waiting-to-join on join and keeps session approval across reconnect
        let _ = ra.begin("guest-joined", "Joined");
        assert!(ra.decide("guest-joined", true));
        assert!(ra.is_waiting_to_join("guest-joined"));
        ra.mark_joined("guest-joined");
        assert!(!ra.is_waiting_to_join("guest-joined"));
        ra.on_peer_disconnect("guest-joined");
        assert!(ra.is_approved("guest-joined"));
    }

    #[test]
    fn rider_approvals_expires_unjoined_pre_approval_after_timeout() {
        let ra = RiderApprovals::default();
        let _ = ra.begin("guest-slow", "Slow");
        assert!(ra.decide("guest-slow", true));
        assert!(ra.is_waiting_to_join("guest-slow"));
        let future = std::time::Instant::now() + PRE_APPROVAL_JOIN_TIMEOUT + std::time::Duration::from_secs(1);
        ra.prune_expired_at(future, PRE_APPROVAL_JOIN_TIMEOUT);
        assert!(!ra.is_waiting_to_join("guest-slow"));
    }
}
