//! Shared helper state and the host / join workflows.

use std::collections::HashSet;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use std::sync::atomic::Ordering;
use std::time::Duration;

use anyhow::{Result, anyhow};
use iroh::endpoint::presets;
use iroh::protocol::Router;
use iroh::address_lookup::memory::MemoryLookup;
use iroh::{Endpoint, EndpointAddr, RelayMode, SecretKey};
use iroh_gossip::{Event, GossipSender};
use iroh_gossip::Gossip;
use tokio_stream::StreamExt;
use serde::{Deserialize, Serialize};
use tokio::net::TcpListener;
use tokio::sync::{Mutex, watch};
use tokio::task::JoinHandle;

use crate::lobby::dht::DhtDiscovery;
use crate::lobby::{self, GossipMsg, LobbyAd, LobbyTable, SignedAd, now_ms};
use crate::parity::{MismatchInfo, ModProfile};
use crate::saves;
use crate::ping::{self, PingProber, PingResponder};
use crate::tunnel::{self, HostOffer, HostProtocol, HostStats};

/// How long a Starsector window's /claim lease stays valid without a heartbeat.
pub const CLAIM_TTL: Duration = Duration::from_secs(30);
/// How often the heartbeat watchdog checks whether a claimed Starsector window closed.
pub const CLAIM_WATCHDOG_INTERVAL: Duration = Duration::from_secs(5);
/// Maximum total time allowed for downloading a host save once the host has replied.
pub const SAVE_TRANSFER_TIMEOUT: Duration = Duration::from_secs(600);

#[derive(Debug, Clone)]
pub struct Config {
    pub saves_dir: PathBuf,
    pub bridge_port: u16,
    /// Port the host's game listens on for co-op connections.
    pub game_port: u16,
    /// Port the guest's helper opens locally for the guest's game.
    pub local_game_port: u16,
    pub display_name: String,
    /// Use the public internet (n0 relays, DNS lookup, Mainline DHT).
    /// When false, only direct local addresses are used (for tests).
    pub online: bool,
    /// Use the Mainline DHT to find other lobby members.
    pub use_dht: bool,
    /// Custom DHT bootstrap nodes (None = public Mainline DHT).
    pub dht_bootstrap: Option<Vec<String>>,
    /// Fixed UDP port (None = any free port).
    pub udp_port: Option<u16>,
    /// Update Starsector's "Continue" choice after copying a save.
    pub update_continue: bool,
    /// Preferences file override (tests / custom installs).
    pub prefs_path: Option<PathBuf>,
    /// Stored identity key file (None = new key each start).
    pub identity_file: Option<PathBuf>,
    /// Claim lease expiry duration (default 30s; overridable in tests).
    pub claim_ttl: Duration,
    /// Heartbeat watchdog poll interval (default 5s; overridable in tests).
    pub watchdog_interval: Duration,
}

impl Default for Config {
    fn default() -> Self {
        Self {
            saves_dir: PathBuf::from("saves"),
            bridge_port: 19421,
            game_port: 19420,
            local_game_port: 19420,
            display_name: "Player".into(),
            online: true,
            use_dht: true,
            dht_bootstrap: None,
            udp_port: None,
            update_continue: true,
            prefs_path: None,
            identity_file: None,
            claim_ttl: CLAIM_TTL,
            watchdog_interval: CLAIM_WATCHDOG_INTERVAL,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum State {
    Idle,
    Hosting,
    Joining,
    AwaitingRiderApproval,
    DownloadingSave,
    Connected,
    Error,
    /// 0.9.0: the guest's mods or versions differ from the host's; no save was copied.
    ModMismatch,
}

pub const RIDER_APPROVAL_WAIT: &str = "Waiting for the Host to approve your Ride-Along request...";

/// Updates the join status as the save arrives. A rider stays in the approval
/// wait until the host has approved and the first save bytes arrive.
fn apply_save_progress(s: &mut Status, done: u64, total: u64) {
    if s.state == State::AwaitingRiderApproval {
        if done == 0 {
            return;
        }
        s.state = State::DownloadingSave;
        s.message = "Copying save...".into();
        tracing::info!("host approved the Ride-Along request; copying the save");
    }
    if s.state == State::DownloadingSave {
        s.bytes_transferred = done;
        s.total_bytes = total;
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StatusView {
    pub state: State,
    pub message: String,
    pub room_code: Option<String>,
    pub room_id: Option<String>,
    pub is_public: Option<bool>,
    pub peer_count: u32,
    pub bytes_transferred: u64,
    pub total_bytes: u64,
    pub save_name: Option<String>,
    pub local_game_port: Option<u16>,
    pub node_id: String,
    /// 0.6.0: "direct", "relayed" or "none" for the online link through the helper.
    pub connection_type: String,
    pub ping_ms: Option<u32>,
    /// 1.1.0: rolling QUIC packet-loss percentage (0.0..=100.0), or null when disconnected.
    pub packet_loss_pct: Option<f32>,
    /// 0.9.0: helper version.
    pub helper_version: String,
    /// 0.9.0: set only while state is "mod_mismatch".
    #[serde(flatten)]
    pub mismatch: MismatchInfo,
}

#[derive(Debug)]
struct Status {
    state: State,
    message: String,
    bytes_transferred: u64,
    total_bytes: u64,
    save_name: Option<String>,
    mismatch: Option<MismatchInfo>,
}

struct Hosting {
    room_id: String,
    room_code: String,
    is_public: bool,
    stop: watch::Sender<bool>,
    tasks: Vec<JoinHandle<()>>,
    /// 1.1.0: the request that started this room (used to publish a held room later).
    request: HostStartRequest,
    has_password: bool,
    /// 1.1.0: true while the room is held unpublished.
    held: bool,
}

struct Joined {
    room_code: String,
    conn: iroh::endpoint::Connection,
    stop: watch::Sender<bool>,
    tasks: Vec<JoinHandle<()>>,
    local_game_port: u16,
    save_name: Option<String>,
    save_dir: Option<PathBuf>,
    downloaded_mtime: Option<std::time::SystemTime>,
    backup_of_older_save: Option<String>,
}

struct PendingJoin {
    generation: u64,
    cancel: watch::Sender<bool>,
}

#[derive(Default)]
struct Session {
    hosting: Option<Hosting>,
    joined: Option<Joined>,
}

pub struct App {
    pub config: Config,
    pub endpoint: Endpoint,
    router: Router,
    gossip_sender: Mutex<Option<GossipSender>>,
    gossip_neighbors: Arc<Mutex<HashSet<iroh::EndpointId>>>,
    lobbies: Arc<Mutex<LobbyTable>>,
    dht: Option<DhtDiscovery>,
    memory: MemoryLookup,
    host_offer: Arc<Mutex<Option<HostOffer>>>,
    host_stats: Arc<HostStats>,
    status: Mutex<Status>,
    session: Mutex<Session>,
    /// Serializes host start/stop so they never interleave, without making
    /// `status()` wait on the slow parts of starting a host session.
    host_ops: Mutex<()>,
    /// Last Starsector window id that claimed this helper port, and timestamp (ms).
    claimed_by: Mutex<Option<(String, u64)>>,
    /// Monotonic counter identifying each join attempt so leave/restart only cancels the active join.
    join_gen: std::sync::atomic::AtomicU64,
    /// Active in-progress join cancellation handle.
    pending_join: Mutex<Option<PendingJoin>>,
    /// Signaled when the helper should shut down cleanly (e.g. claimed Starsector window closed).
    shutdown_tx: watch::Sender<bool>,
    /// Cached lobby browser ping results and the background probe scheduler.
    pub ping_prober: Arc<PingProber>,
    /// Tests only: probe lobbies on this PC as if they were remote.
    #[doc(hidden)]
    pub treat_local_as_remote: std::sync::atomic::AtomicBool,
}

pub type SharedApp = Arc<App>;

fn load_or_create_identity(path: Option<&PathBuf>) -> SecretKey {
    if let Some(p) = path {
        if let Ok(bytes) = std::fs::read(p)
            && let Ok(arr) = <[u8; 32]>::try_from(bytes.as_slice())
        {
            return SecretKey::from_bytes(&arr);
        }
        let key = SecretKey::generate();
        if let Some(parent) = p.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        if std::fs::write(p, key.to_bytes()).is_ok() {
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                let _ = std::fs::set_permissions(p, std::fs::Permissions::from_mode(0o600));
            }
        }
        return key;
    }
    SecretKey::generate()
}

impl App {
    pub async fn start(config: Config) -> Result<SharedApp> {
        let secret = load_or_create_identity(config.identity_file.as_ref());
        let mut builder = if config.online {
            // n0 defaults: direct UDP hole punching first, free n0 relays only as fallback.
            Endpoint::builder(presets::N0)
        } else {
            Endpoint::builder(presets::Minimal).relay_mode(RelayMode::Disabled)
        };
        builder = builder.secret_key(secret.clone());
        // Addresses learned from room codes, lobby ads or the DHT are remembered here,
        // so gossip can reach members by node id alone.
        let memory = MemoryLookup::new();
        builder = builder.address_lookup(memory.clone());
        if let Some(port) = config.udp_port {
            builder = builder
                .bind_addr(SocketAddr::from(([0, 0, 0, 0], port)))
                .map_err(|e| anyhow!("could not use network port: {e}"))?;
        }
        let endpoint = builder
            .bind()
            .await
            .map_err(|e| anyhow!("could not start networking: {e}"))?;

        // 1.1.0: sweep any orphaned .coop-incoming-* extraction dirs older than 5 minutes on startup.
        let swept = saves::sweep_orphaned_incoming_dirs(&config.saves_dir, Duration::from_secs(300));
        if swept > 0 {
            tracing::info!("swept {swept} orphaned .coop-incoming-* temporary dir(s) on startup");
        }
        let gossip = Gossip::builder().spawn(endpoint.clone());
        let host_offer = Arc::new(Mutex::new(None));
        let host_stats = Arc::new(HostStats::default());
        let protocol = HostProtocol {
            offer: host_offer.clone(),
            game_port: config.game_port,
            stats: host_stats.clone(),
        };
        let router = Router::builder(endpoint.clone())
            .accept(iroh_gossip::ALPN, gossip.clone())
            .accept(tunnel::ALPN, protocol)
            .accept(ping::PING_ALPN, PingResponder)
            .spawn();

        let topic = gossip
            .subscribe(lobby::topic_id(), Vec::new())
            .await
            .map_err(|e| anyhow!("could not join the lobby channel: {e}"))?;
        let (sender, mut receiver) = topic.split();

        let lobbies = Arc::new(Mutex::new(LobbyTable::new()));
        let neighbors = Arc::new(Mutex::new(HashSet::new()));

        // Receive lobby advertisements.
        {
            let lobbies = lobbies.clone();
            let neighbors = neighbors.clone();
            let memory_rx = memory.clone();
            tokio::spawn(async move {
                while let Some(ev) = receiver.next().await {
                    match ev {
                        Ok(Event::Received(msg)) => {
                            if let Ok(GossipMsg::Ad(signed)) =
                                serde_json::from_slice::<GossipMsg>(&msg.content)
                                && signed.verify()
                            {
                                // Ignore advertisements with clocks far in the future.
                                let now = now_ms();
                                if signed.ad.timestamp <= now + 5 * 60 * 1000 {
                                    memory_rx.add_endpoint_info(signed.ad.node_addr.clone());
                                    lobbies.lock().await.upsert(signed.ad, now);
                                }
                            }
                        }
                        Ok(Event::NeighborUp(id)) => {
                            neighbors.lock().await.insert(id);
                        }
                        Ok(Event::NeighborDown(id)) => {
                            neighbors.lock().await.remove(&id);
                        }
                        _ => {}
                    }
                }
            });
        }

        // Prune stale lobbies.
        {
            let lobbies = lobbies.clone();
            tokio::spawn(async move {
                loop {
                    tokio::time::sleep(Duration::from_secs(2)).await;
                    lobbies.lock().await.prune(now_ms(), lobby::LOBBY_TTL);
                }
            });
        }

        let dht = if config.use_dht {
            match DhtDiscovery::start(&secret, config.dht_bootstrap.clone()) {
                Ok(d) => Some(d),
                Err(e) => {
                    tracing::warn!("lobby discovery service unavailable: {e:#}");
                    None
                }
            }
        } else {
            None
        };

        let app = Arc::new(App {
            config,
            endpoint,
            router,
            gossip_sender: Mutex::new(Some(sender)),
            gossip_neighbors: neighbors,
            lobbies,
            dht,
            memory,
            host_offer,
            host_stats,
            status: Mutex::new(Status {
                state: State::Idle,
                message: "Online".into(),
                bytes_transferred: 0,
                total_bytes: 0,
                save_name: None,
                mismatch: None,
            }),
            session: Mutex::new(Session::default()),
            host_ops: Mutex::new(()),
            claimed_by: Mutex::new(None),
            join_gen: std::sync::atomic::AtomicU64::new(0),
            pending_join: Mutex::new(None),
            shutdown_tx: watch::channel(false).0,
            ping_prober: Arc::new(PingProber::new()),
            treat_local_as_remote: std::sync::atomic::AtomicBool::new(false),
        });

        // Heartbeat watchdog: once claimed by Starsector, if heartbeats stop for >= claim_ttl,
        // stop hosting/joining and signal a clean helper shutdown. A helper that has never been
        // claimed keeps waiting indefinitely.
        {
            let weak = Arc::downgrade(&app);
            let mut stop_rx = app.subscribe_shutdown();
            let interval = app.config.watchdog_interval.max(Duration::from_millis(10));
            tokio::spawn(async move {
                loop {
                    tokio::select! {
                        _ = tokio::time::sleep(interval) => {}
                        _ = stop_rx.changed() => {
                            if *stop_rx.borrow() {
                                break;
                            }
                            continue;
                        }
                    }
                    let Some(app) = weak.upgrade() else { break };
                    let expired_owner = {
                        let mut g = app.claimed_by.lock().await;
                        let ttl_ms = app.config.claim_ttl.as_millis() as u64;
                        match g.as_ref() {
                            Some((owner, ts)) if now_ms().saturating_sub(*ts) >= ttl_ms => {
                                let name = owner.clone();
                                *g = None;
                                Some(name)
                            }
                            _ => None,
                        }
                    };
                    if let Some(owner) = expired_owner {
                        tracing::info!(
                            "Starsector window {owner} stopped heartbeating; tearing down active session and shutting down helper"
                        );
                        app.stop_all().await;
                        app.request_shutdown();
                        break;
                    }
                    drop(app);
                }
            });
        }

        // DHT discovery loop: find other lobby members and introduce them to gossip.
        if let Some(dht) = app.dht.clone() {
            let weak = Arc::downgrade(&app);
            tokio::spawn(async move {
                let mut previous: Option<(usize, usize)> = None;
                loop {
                    let Some(app) = weak.upgrade() else { break };
                    let known: Vec<_> = app.gossip_neighbors.lock().await.iter().copied().collect();
                    let my_addr = app.endpoint.addr();
                    let found = dht.announce_and_find(&my_addr, &known).await;
                    for a in &found {
                        app.memory.add_endpoint_info(a.clone());
                    }
                    let mut new: Vec<_> = found
                        .iter()
                        .map(|a| a.id)
                        .filter(|id| !known.contains(id))
                        .collect();
                    // Gossip forwards advertisements. Limit new connections to reduce
                    // relay traffic when several helpers start behind the same public IP.
                    let limit = if known.is_empty() {
                        6
                    } else if known.len() < 3 {
                        3
                    } else {
                        2
                    };
                    for i in (1..new.len()).rev() {
                        let j = (rand::random::<u64>() % (i as u64 + 1)) as usize;
                        new.swap(i, j);
                    }
                    new.truncate(limit);

                    // Existing game tunnels provide another path into the lobby channel.
                    let mut tunnel_peers = Vec::new();
                    {
                        let session = app.session.lock().await;
                        if let Some(j) = session.joined.as_ref()
                            && j.conn.close_reason().is_none()
                        {
                            tunnel_peers.push(j.conn.remote_id());
                        }
                    }
                    for id in tunnel_peers {
                        if !known.contains(&id) && !new.contains(&id) {
                            new.push(id);
                        }
                    }
                    let summary = (found.len(), known.len());
                    if previous != Some(summary) {
                        tracing::info!(
                            "lobby discovery: found {} members, {} gossip neighbors, joining {}",
                            found.len(), known.len(), new.len()
                        );
                        previous = Some(summary);
                    }
                    if !new.is_empty()
                        && let Some(sender) = app.gossip_sender.lock().await.as_ref()
                    {
                        let _ = sender.join_peers(new).await;
                    }
                    drop(app);
                    // Jitter keeps helpers started on the same computer from writing together.
                    let jitter = rand::random::<u64>() % 10_000;
                    tokio::time::sleep(Duration::from_millis(30_000 + jitter)).await;
                }
            });
        }
        Ok(app)
    }

    /// Adds a known lobby member so this helper joins the lobby channel through it.
    /// Online, members are found automatically through the Mainline DHT.
    pub async fn introduce_lobby_peer(&self, addr: EndpointAddr) -> Result<()> {
        let id = addr.id;
        self.memory.add_endpoint_info(addr);
        if let Some(sender) = self.gossip_sender.lock().await.as_ref() {
            sender
                .join_peers(vec![id])
                .await
                .map_err(|e| anyhow!("could not join the lobby channel: {e}"))?;
        }
        Ok(())
    }

    pub fn node_id(&self) -> String {
        self.endpoint.id().to_string()
    }

    /// Our current address. In online mode this waits briefly (at most 2 seconds)
    /// for a relay to be picked.
    pub async fn my_addr(&self) -> EndpointAddr {
        if self.config.online {
            let _ = tokio::time::timeout(Duration::from_secs(2), self.endpoint.online()).await;
        }
        self.endpoint.addr()
    }

    async fn clear_pending_join(&self, generation: u64) {
        let mut pj = self.pending_join.lock().await;
        if pj.as_ref().map(|p| p.generation == generation).unwrap_or(false) {
            *pj = None;
        }
    }

    async fn set_status(&self, state: State, message: &str) {
        let mut s = self.status.lock().await;
        s.state = state;
        s.message = message.to_string();
    }


    /// Subscribes to the helper's clean shutdown signal (triggered when the claiming Starsector window closes).
    pub fn subscribe_shutdown(&self) -> watch::Receiver<bool> {
        self.shutdown_tx.subscribe()
    }

    /// True if a clean helper shutdown has been signaled.
    pub fn shutdown_requested(&self) -> bool {
        *self.shutdown_tx.borrow()
    }

    /// Triggers the helper's clean shutdown signal.
    pub fn request_shutdown(&self) {
        let _ = self.shutdown_tx.send(true);
    }

    /// Cancels any in-flight join, stops stale sessions, and resets non-idle guest state to Idle.
    async fn reset_for_new_claim(&self) {
        self.stop_all().await;
        let mut s = self.status.lock().await;
        if s.state != State::Idle {
            s.state = State::Idle;
            s.message = "Online".into();
            s.bytes_transferred = 0;
            s.total_bytes = 0;
            s.save_name = None;
            s.mismatch = None;
        }
    }

    /// Claims this helper port for a Starsector window (TTL defaults to 30s).
    /// Returns true if claimed by `window_id`. If a new Starsector window takes over after
    /// the previous window's lease expired, any stale join or session state is reset to idle.
    pub async fn try_claim(&self, window_id: &str) -> bool {
        let id = window_id.trim();
        if id.is_empty() {
            return false;
        }
        let now = now_ms();
        let ttl_ms = self.config.claim_ttl.as_millis() as u64;
        let previous_owner_changed = {
            let mut g = self.claimed_by.lock().await;
            let mut changed = false;
            if let Some((owner, ts)) = g.as_ref() {
                if owner != id {
                    if now.saturating_sub(*ts) < ttl_ms {
                        return false;
                    }
                    changed = true;
                }
            }
            *g = Some((id.to_string(), now));
            changed
        };
        if previous_owner_changed {
            tracing::info!("new Starsector window {id} claimed helper; resetting stale session state");
            self.reset_for_new_claim().await;
        }
        true
    }

    pub async fn status(&self) -> StatusView {
        // 1.1.0: Never hold session and status locks simultaneously (prevents ABBA deadlock).
        let (room_code, room_id, is_public, local_port, quality, peer_count) = {
            let session = self.session.lock().await;
            let (room_code, room_id, is_public, local_port) = if let Some(h) = &session.hosting {
                (
                    Some(h.room_code.clone()),
                    Some(h.room_id.clone()),
                    Some(h.is_public),
                    Some(self.config.game_port),
                )
            } else if let Some(j) = &session.joined {
                (Some(j.room_code.clone()), None, None, Some(j.local_game_port))
            } else {
                (None, None, None, None)
            };
            let quality = if let Some(j) = &session.joined {
                if j.conn.close_reason().is_none() {
                    tunnel::link_quality(&j.conn)
                } else {
                    tunnel::LinkQuality::none()
                }
            } else if session.hosting.is_some() {
                self.host_stats.best_link_quality()
            } else {
                tunnel::LinkQuality::none()
            };
            let peer_count = if session.hosting.is_some() {
                let tunnels = self.host_stats.active_tunnels.load(Ordering::SeqCst) as u32;
                let conns = self.host_stats.live_conn_count();
                tunnels.max(conns)
            } else if session.joined.is_some() {
                1
            } else {
                0
            };
            (room_code, room_id, is_public, local_port, quality, peer_count)
        };
        let s = self.status.lock().await;
        StatusView {
            state: s.state,
            message: s.message.clone(),
            room_code,
            room_id,
            is_public,
            peer_count,
            bytes_transferred: s.bytes_transferred,
            total_bytes: s.total_bytes,
            save_name: s.save_name.clone(),
            local_game_port: local_port,
            node_id: self.node_id(),
            connection_type: quality.kind,
            ping_ms: quality.ping_ms,
            packet_loss_pct: quality.packet_loss_pct,
            helper_version: crate::VERSION.to_string(),
            mismatch: if s.state == State::ModMismatch {
                s.mismatch.clone().unwrap_or_default()
            } else {
                MismatchInfo::default()
            },
        }
    }

    fn local_as_remote(&self) -> bool {
        self.treat_local_as_remote.load(std::sync::atomic::Ordering::SeqCst)
    }

    #[doc(hidden)]
    pub fn set_treat_local_as_remote_for_test(&self, v: bool) {
        self.treat_local_as_remote.store(v, std::sync::atomic::Ordering::SeqCst);
    }

    pub async fn lobbies(&self) -> Vec<lobby::LobbyView> {
        let my_id = self.node_id();
        let local_ips: Vec<std::net::IpAddr> = self
            .endpoint
            .addr()
            .ip_addrs()
            .map(|a| a.ip())
            .filter(|ip| !ip.is_unspecified())
            .collect();
        let joined_ping = {
            let session = self.session.lock().await;
            session.joined.as_ref().and_then(|j| {
                if j.conn.close_reason().is_none() {
                    Some((j.conn.remote_id().to_string(), tunnel::link_quality(&j.conn).ping_ms))
                } else {
                    None
                }
            })
        };
        let (list, mut to_probe) = {
            let mut t = self.lobbies.lock().await;
            t.prune(now_ms(), lobby::LOBBY_TTL);
            let mut list = t.list();
            let mut to_probe: Vec<(String, EndpointAddr)> = Vec::new();
            for item in &mut list {
                if item.node_id == my_id {
                    item.ping_ms = Some(0);
                } else if let Some((ref jid, jping)) = joined_ping && jid == &item.node_id {
                    item.ping_ms = jping.or(Some(1));
                } else if t.is_same_pc_lobby(&item.node_id, &local_ips) && !self.local_as_remote() {
                    item.ping_ms = Some(1);
                } else if let Some(cached) = self.ping_prober.cached(&item.node_id, std::time::Instant::now()).await {
                    item.ping_ms = cached;
                } else if let Some(addr) = t.addr_of_node(&item.node_id) {
                    to_probe.push((item.node_id.clone(), addr));
                }
            }
            (list, to_probe)
        };
        // Measure remote lobbies in the background; this reply returns right away and
        // the next refresh of the lobby list shows the measured ping.
        if !to_probe.is_empty() {
            to_probe.dedup_by(|a, b| a.0 == b.0);
            let endpoint = self.endpoint.clone();
            self.ping_prober
                .schedule(to_probe, move |addr| {
                    let endpoint = endpoint.clone();
                    async move { ping::measure_ping(&endpoint, addr, ping::PROBE_TIMEOUT).await.ok() }
                })
                .await;
        }
        list
    }

    async fn broadcast_ad(&self, ad: LobbyAd) {
        let signed = SignedAd::sign(ad, self.endpoint.secret_key());
        if let Ok(bytes) = serde_json::to_vec(&GossipMsg::Ad(signed))
            && let Some(sender) = self.gossip_sender.lock().await.as_ref()
        {
            let _ = sender.broadcast(bytes.into()).await;
        }
    }

    // -------------------------------------------------------------------
    // Hosting
    // -------------------------------------------------------------------

    pub async fn host_start(
        self: &SharedApp,
        req: HostStartRequest,
    ) -> Result<HostStartResponse, String> {
        // Only host start/stop take this lock; status() never does, so polling
        // /status stays fast while a host session is being prepared.
        let _ops = self.host_ops.lock().await;
        // Starting a host session always supersedes any leftover join or prior host session
        // (for example, after restarting Starsector without clicking Leave on the Join tab).
        self.leave().await;
        self.stop_hosting().await;

        // Packing the save reads and compresses files; do it off the async runtime
        // and without holding the session lock.
        let mut save_zip = Vec::new();
        let save_name = req.save_name.clone().unwrap_or_default();
        if !save_name.is_empty() {
            let saves_dir = self.config.saves_dir.clone();
            let name = save_name.clone();
            let packed = tokio::task::spawn_blocking(move || saves::zip_save(&saves_dir, &name)).await;
            match packed {
                Ok(Ok(z)) => save_zip = z,
                Ok(Err(e)) => {
                    tracing::warn!("could not pack save: {e:#}");
                    return Err("Could not read that save".into());
                }
                Err(e) => {
                    tracing::warn!("could not pack save: {e}");
                    return Err("Could not read that save".into());
                }
            }
        }
        // 0.9.0: make the hosted save the newest one so Continue loads it.
        if !save_name.is_empty() {
            let saves_dir = self.config.saves_dir.clone();
            let name = save_name.clone();
            match tokio::task::spawn_blocking(move || saves::bump_save_mtime(&saves_dir, &name)).await {
                Ok(Ok(())) => tracing::info!("hosted save marked as the latest save for Continue"),
                Ok(Err(e)) => tracing::warn!("could not mark the hosted save for Continue: {e:#}"),
                Err(e) => tracing::warn!("could not mark the hosted save for Continue: {e}"),
            }
        }
        let profile = ModProfile::from_request(
            req.enabled_mods.clone(),
            req.game_version.clone().or_else(|| req.starsector_version.clone()),
            req.mod_version.clone(),
        )
        .with_cosmetic_mods(req.cosmetic_mods.clone())
        .fill_from_install(&self.config.saves_dir);
        let password = req.password.clone().unwrap_or_default();
        let password_hash = lobby::hash_password(&password);
        *self.host_offer.lock().await = Some(HostOffer {
            save_name: save_name.clone(),
            save_zip: Arc::new(save_zip),
            password_hash: password_hash.clone(),
            mod_list_hash: req.mod_list_hash.clone().unwrap_or_default(),
            profile,
        });

        let addr = self.my_addr().await;
        self.memory.add_endpoint_info(addr.clone());
        // Short 5-character room code. There are 31^5 (about 28.6 million) codes,
        // so a random one is used straight away instead of waiting on online checks.
        let room_code = lobby::new_short_code();
        let room_id = room_code.clone();
        let is_public = req.is_public.unwrap_or(false);
        let (stop_tx, _stop_rx) = watch::channel(false);
        let mut tasks = Vec::new();

        let hold = req.hold_publish;
        self.host_stats
            .published
            .store(!hold, std::sync::atomic::Ordering::SeqCst);
        let publish_tasks = if hold {
            tracing::info!("host room {room_code} prepared but held unpublished (New Game flow)");
            Vec::new()
        } else {
            self.spawn_publish_tasks(&req, &room_code, &room_id, is_public, password_hash.is_some(), &stop_tx)
                .await
        };
        tasks.extend(publish_tasks);

        {
            let mut session = self.session.lock().await;
            if session.joined.is_some() {
                drop(session);
                let _ = stop_tx.send(true);
                for t in tasks {
                    t.abort();
                }
                *self.host_offer.lock().await = None;
                self.host_stats.clear_blocked();
                self.host_stats.reset_session_admissions();
                return Err("You are already joining another game".into());
            }
            self.host_stats.clear_blocked();
            self.host_stats.reset_session_admissions();
            session.hosting = Some(Hosting {
                room_id: room_id.clone(),
                room_code: room_code.clone(),
                is_public,
                stop: stop_tx,
                tasks,
                request: req.clone(),
                has_password: password_hash.is_some(),
                held: hold,
            });
        }
        {
            let mut s = self.status.lock().await;
            s.state = State::Hosting;
            s.message = if hold {
                "Room prepared, not published yet".into()
            } else {
                "Waiting for a guest to join".into()
            };
            s.save_name = if save_name.is_empty() {
                None
            } else {
                Some(save_name)
            };
            s.bytes_transferred = 0;
            s.total_bytes = 0;
            s.mismatch = None;
        }
        Ok(HostStartResponse {
            room_code,
            room_id,
            node_id: self.node_id(),
            is_public,
            save_name: req.save_name.unwrap_or_default(),
            local_game_port: self.config.game_port,
            published: !hold,
        })
    }

    /// Starts lobby advertisement (public rooms) and online room-code publishing.
    async fn spawn_publish_tasks(
        self: &SharedApp,
        req: &HostStartRequest,
        room_code: &str,
        room_id: &str,
        is_public: bool,
        has_password: bool,
        stop_tx: &watch::Sender<bool>,
    ) -> Vec<JoinHandle<()>> {
        let room_code = room_code.to_string();
        let room_id = room_id.to_string();
        let mut stop_rx = stop_tx.subscribe();
        let _ = &mut stop_rx;
        let mut tasks: Vec<JoinHandle<()>> = Vec::new();
        let addr = self.my_addr().await;
    if is_public {
        let app = self.clone();
        let advertised = ModProfile::from_request(
            req.enabled_mods.clone(),
            req.game_version.clone().or_else(|| req.starsector_version.clone()),
            req.mod_version.clone(),
        )
        .with_cosmetic_mods(req.cosmetic_mods.clone())
        .fill_from_install(&self.config.saves_dir);
        let portrait = crate::metadata::portrait(req.host_portrait.as_ref());
        let ad_base = LobbyAd {
            host_portrait: if portrait.is_empty() { Default::default() } else {
                crate::metadata::AdValue::new(serde_json::Value::String(portrait))
            },
            mod_profile: crate::metadata::advertised_profile(&advertised),
            campaign_id: String::new(),
            room_id: room_id.clone(),
            room_name: req
                .room_name
                .clone()
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "Multiplayer game".into()),
            host_name: req
                .host_name
                .clone()
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| self.config.display_name.clone()),
            starsector_version: advertised.game_version.clone().unwrap_or_default(),
            mod_list_hash: req.mod_list_hash.clone().unwrap_or_default(),
            has_password,
            player_count: 1,
            max_players: req.max_players.unwrap_or(4).clamp(2, 8),
            node_addr: addr.clone(),
            timestamp: now_ms(),
            closed: false,
            short_code: room_code.clone(),
            pvp_enabled: req.pvp_enabled.unwrap_or(true),
            shared_radar: req.shared_radar.unwrap_or(true),
            shared_surveys: req.shared_surveys.unwrap_or(true),
            loot_split: req.loot_split.unwrap_or(true),
        };
        tasks.push(tokio::spawn(async move {
            loop {
                let mut ad = ad_base.clone();
                ad.node_addr = app.endpoint.addr();
                ad.timestamp = now_ms();
                ad.player_count =
                    1 + app.host_stats.active_tunnels.load(Ordering::SeqCst) as u32;
                app.broadcast_ad(ad).await;
                tokio::select! {
                    _ = tokio::time::sleep(lobby::HEARTBEAT) => {}
                    _ = stop_rx.changed() => break,
                }
                if *stop_rx.borrow() {
                    break;
                }
            }
            let mut bye = ad_base.clone();
            bye.timestamp = now_ms();
            bye.closed = true;
            app.broadcast_ad(bye).await;
        }));
    }

    // Publish the host address under the short code so guests can find it,
    // and keep refreshing it (and follow address changes) while hosting.
    // The first publish happens right away in the background, so starting a
    // host session never waits on the DHT.
    if let Some(dht) = self.dht.clone() {
        let code = room_code.clone();
        let app = self.clone();
        let mut stop_rx = stop_tx.subscribe();
        tasks.push(tokio::spawn(async move {
            let mut warned = false;
            loop {
                if *stop_rx.borrow() {
                    break;
                }
                let current = app.endpoint.addr();
                let published = tokio::select! {
                    r = tokio::time::timeout(
                        Duration::from_secs(20),
                        dht.publish_room(&code, &current, false),
                    ) => r.unwrap_or(false),
                    _ = stop_rx.changed() => break,
                };
                if !published && !warned {
                    warned = true;
                    tracing::warn!("could not share the room code online yet; retrying");
                }
                tokio::select! {
                    _ = tokio::time::sleep(Duration::from_secs(120)) => {}
                    _ = stop_rx.changed() => break,
                }
            }
            // Mark the room closed so the code stops resolving.
            let current = app.endpoint.addr();
            let _ = tokio::time::timeout(
                Duration::from_secs(5),
                dht.publish_room(&code, &current, true),
            )
            .await;
        }));
    }

        tasks
    }

    /// 1.1.0: publishes a held room (Host New Game flow), optionally refreshing the shared save first.
    pub async fn host_publish(self: &SharedApp, req: HostSaveRequest) -> Result<HostSaveResponse, String> {
        let _ops = self.host_ops.lock().await;
        let (room_code, room_id, is_public, held, request, has_password, stop_tx) = {
            let session = self.session.lock().await;
            let Some(h) = session.hosting.as_ref() else {
                return Err("You are not hosting right now".into());
            };
            (
                h.room_code.clone(),
                h.room_id.clone(),
                h.is_public,
                h.held,
                h.request.clone(),
                h.has_password,
                h.stop.clone(),
            )
        };
        let refreshed = self.refresh_offer_save(req.save_name.clone()).await?;
        if held {
            let tasks = self
                .spawn_publish_tasks(&request, &room_code, &room_id, is_public, has_password, &stop_tx)
                .await;
            {
                let mut session = self.session.lock().await;
                if let Some(h) = session.hosting.as_mut()
                    && h.room_code == room_code
                {
                    h.tasks.extend(tasks);
                    h.held = false;
                }
            }
            self.host_stats.published.store(true, std::sync::atomic::Ordering::SeqCst);
            self.status.lock().await.message = "Waiting for a guest to join".into();
            tracing::info!("host room {room_code} published");
        }
        Ok(HostSaveResponse {
            room_code: Some(room_code),
            room_id: Some(room_id),
            published: true,
            ..refreshed
        })
    }

    /// 1.1.0: refreshes `offer.save_zip` from the latest saved folder.
    pub async fn host_refresh_save(&self, req: HostSaveRequest) -> Result<HostSaveResponse, String> {
        let _ops = self.host_ops.lock().await;
        let (room_code, held) = {
            let session = self.session.lock().await;
            let Some(h) = session.hosting.as_ref() else {
                return Err("You are not hosting right now".into());
            };
            (h.room_code.clone(), h.held)
        };
        let mut r = self.refresh_offer_save(req.save_name).await?;
        r.room_code = Some(room_code);
        r.published = !held;
        Ok(r)
    }

    async fn refresh_offer_save(&self, requested: Option<String>) -> Result<HostSaveResponse, String> {
        let started = std::time::Instant::now();
        let current = self
            .host_offer
            .lock()
            .await
            .as_ref()
            .map(|o| o.save_name.clone())
            .unwrap_or_default();
        let mut name = requested.map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).unwrap_or(current);
        if name.is_empty() || !self.config.saves_dir.join(&name).is_dir() {
            // Newest valid save (list_saves is newest first).
            let saves_dir = self.config.saves_dir.clone();
            let newest = tokio::task::spawn_blocking(move || {
                saves::list_saves(&saves_dir).into_iter().find(|s| s.valid).map(|s| s.name)
            })
            .await
            .ok()
            .flatten();
            match newest {
                Some(n) => name = n,
                None => {
                    return Ok(HostSaveResponse {
                        save_name: String::new(),
                        has_save: false,
                        compressed_bytes: 0,
                        unpacked_bytes: 0,
                        elapsed_ms: started.elapsed().as_millis() as u64,
                        room_code: None,
                        room_id: None,
                        published: false,
                    });
                }
            }
        }
        let saves_dir = self.config.saves_dir.clone();
        let n = name.clone();
        let packed = tokio::task::spawn_blocking(move || {
            let unpacked: u64 = saves::SAVE_FILE_ALLOWLIST
                .iter()
                .filter_map(|f| std::fs::metadata(saves_dir.join(&n).join(f)).ok())
                .map(|m| m.len())
                .sum();
            saves::zip_save(&saves_dir, &n).map(|z| (z, unpacked))
        })
        .await;
        let (zip, unpacked) = match packed {
            Ok(Ok(v)) => v,
            Ok(Err(e)) => {
                tracing::warn!("could not refresh the shared save: {e:#}");
                return Err("Could not read that save".into());
            }
            Err(e) => {
                tracing::warn!("could not refresh the shared save: {e}");
                return Err("Could not read that save".into());
            }
        };
        let compressed = zip.len() as u64;
        {
            let mut offer = self.host_offer.lock().await;
            let Some(o) = offer.as_mut() else {
                return Err("You are not hosting right now".into());
            };
            o.save_name = name.clone();
            o.save_zip = std::sync::Arc::new(zip);
        }
        self.status.lock().await.save_name = Some(name.clone());
        let elapsed = started.elapsed();
        crate::diag::save_sync_summary("refreshed", &name, compressed, Some(unpacked), elapsed);
        Ok(HostSaveResponse {
            save_name: name,
            has_save: compressed > 0,
            compressed_bytes: compressed,
            unpacked_bytes: unpacked,
            elapsed_ms: elapsed.as_millis() as u64,
            room_code: None,
            room_id: None,
            published: false,
        })
    }

    /// 1.1.0: riders waiting for the Host player's approval before downloading the save.
    pub fn pending_rider_approvals(&self) -> Vec<tunnel::PendingRiderApproval> {
        self.host_stats.rider_approvals.pending()
    }

    /// 1.1.0: remote iroh node IDs currently connected to this host's tunnel endpoint.
    pub fn connected_guest_node_ids(&self) -> Vec<String> {
        self.host_stats.connected_node_ids()
    }

    /// 1.1.0: records the Host player's allow/deny decision for a pending rider.
    pub fn rider_approval_decision(&self, node_id: &str, allow: bool) -> bool {
        let found = self.host_stats.rider_approvals.decide(node_id, allow);
        tracing::info!(
            "host rider approval decision: {} (pending request found: {found})",
            if allow { "allow" } else { "deny" }
        );
        found
    }

    #[doc(hidden)]
    pub fn host_published_for_test(&self) -> bool {
        self.host_stats.published.load(std::sync::atomic::Ordering::SeqCst)
    }

    #[doc(hidden)]
    pub fn rider_approved_for_test(&self, node_id: &str) -> bool {
        self.host_stats.rider_approvals.is_approved(node_id)
    }

    #[doc(hidden)]
    pub async fn node_addr_code_for_test(&self) -> String {
        lobby::encode_room_code(&self.my_addr().await)
    }

    pub async fn host_stop(&self) -> bool {
        let _ops = self.host_ops.lock().await;
        self.stop_hosting().await
    }

    /// 0.9.0: Host-only session rejoin block by iroh node ID (cleared when hosting ends).
    pub fn block_node(&self, node_id: &str) -> bool {
        self.host_stats.block_node(node_id)
    }

    pub fn block_node_with_metadata(&self, node_id: &str, metadata: crate::metadata::BlockedMetadata) -> bool {
        let blocked = self.host_stats.block_node(node_id);
        if blocked {
            self.host_stats.set_blocked_metadata(node_id, metadata);
        }
        blocked
    }

    pub fn blocked_players(&self) -> Vec<crate::metadata::BlockedMetadata> {
        self.host_stats.blocked_metadata_list()
    }

    /// True while this helper is actively hosting a room.
    pub async fn is_hosting(&self) -> bool {
        self.session.lock().await.hosting.is_some()
    }

    /// M4.3: Host-only mid-session unblock of one iroh node ID.
    pub fn unblock_node(&self, node_id: &str) -> bool {
        self.host_stats.unblock_node(node_id)
    }

    async fn stop_hosting(&self) -> bool {
        let hosting = { self.session.lock().await.hosting.take() };
        let Some(h) = hosting else { return false };
        let _ = h.stop.send(true);
        for t in h.tasks {
            let _ = tokio::time::timeout(Duration::from_secs(3), t).await;
        }
        *self.host_offer.lock().await = None;
        self.host_stats.rider_approvals.clear();
        self.host_stats.clear_blocked();
        self.host_stats.reset_session_admissions();
        self.host_stats.published.store(true, std::sync::atomic::Ordering::SeqCst);
        let mut s = self.status.lock().await;
        s.state = State::Idle;
        s.message = "Online".into();
        s.save_name = None;
        true
    }

    // -------------------------------------------------------------------
    // Joining
    // -------------------------------------------------------------------

    pub async fn join(self: &SharedApp, req: JoinRequest) -> Result<JoinResponse, String> {
        {
            let session = self.session.lock().await;
            if session.hosting.is_some() {
                return Err("Stop hosting before joining another game".into());
            }
        }
        self.leave().await;
        self.status.lock().await.mismatch = None;

        let my_gen = self.join_gen.fetch_add(1, Ordering::SeqCst) + 1;
        let (cancel_tx, mut cancel_rx) = watch::channel(false);
        {
            let mut pj = self.pending_join.lock().await;
            if let Some(prev) = pj.take() {
                let _ = prev.cancel.send(true);
            }
            *pj = Some(PendingJoin {
                generation: my_gen,
                cancel: cancel_tx,
            });
        }


        let code = req.room_code.trim().to_string();
        if code.is_empty() {
            self.clear_pending_join(my_gen).await;
            return Err("Enter a room code or pick a game from the list".into());
        }
        // Accept a short 5-character room code, the short id of a public lobby we
        // have heard, or a full legacy CF-... room code.
        let short = lobby::normalize_short_code(&code);
        let (addr, room_code) = if lobby::looks_like_room_code(&code) {
            match lobby::decode_room_code(&code) {
                Ok(a) => (a, code.to_ascii_uppercase()),
                Err(_) => {
                    self.clear_pending_join(my_gen).await;
                    return Err("That room code is not valid. Check it and try again".into());
                }
            }
        } else if let Some(short) = short {
            // 1. A public game we already heard about.
            let heard = {
                let t = self.lobbies.lock().await;
                t.get_by_short_code(&short).map(|ad| ad.node_addr.clone())
            };
            // 2. Otherwise look the code up online.
            let found = match heard {
                Some(a) => Some(a),
                None => match &self.dht {
                    // The host shares its code online in the background, so a guest
                    // who types the code right away may need a few tries.
                    Some(dht) => {
                        let deadline = tokio::time::Instant::now() + Duration::from_secs(12);
                        let mut found;
                        loop {
                            let res = tokio::select! {
                                _ = wait_cancelled(&mut cancel_rx) => {
                                    self.clear_pending_join(my_gen).await;
                                    return Err("Join cancelled".into());
                                }
                                r = tokio::time::timeout(
                                    Duration::from_secs(20),
                                    dht.resolve_room(&short),
                                ) => r,
                            };
                            found = res.ok().flatten();
                            if found.is_some() || tokio::time::Instant::now() >= deadline {
                                break;
                            }
                            tokio::select! {
                                _ = wait_cancelled(&mut cancel_rx) => {
                                    self.clear_pending_join(my_gen).await;
                                    return Err("Join cancelled".into());
                                }
                                _ = tokio::time::sleep(Duration::from_millis(500)) => {}
                            }
                        }
                        found
                    }
                    None => None,
                },
            };
            match found {
                Some(a) => (a, short),
                None => {
                    self.clear_pending_join(my_gen).await;
                    return Err(
                        "Could not find a game with that room code. Check the code and make sure the host is still waiting"
                            .into(),
                    );
                }
            }
        } else {
            let found = {
                let t = self.lobbies.lock().await;
                t.get_by_room_id(&code).map(|ad| ad.node_addr.clone())
            };
            match found {
                Some(a) => (a, code.clone()),
                None => match lobby::decode_room_code(&code) {
                    Ok(a) => (a, code.clone()),
                    Err(_) => {
                        self.clear_pending_join(my_gen).await;
                        return Err(
                            "That room code is not valid. Check it and try again".into(),
                        );
                    }
                },
            }
        };

        if *cancel_rx.borrow() {
            self.clear_pending_join(my_gen).await;
            return Err("Join cancelled".into());
        }

        {
            let mut s = self.status.lock().await;
            s.state = State::Joining;
            s.message = "Connecting to host...".into();
            s.bytes_transferred = 0;
            s.total_bytes = 0;
            s.save_name = None;
        }

        let conn = tokio::select! {
            _ = wait_cancelled(&mut cancel_rx) => {
                self.clear_pending_join(my_gen).await;
                return Err("Join cancelled".into());
            }
            res = tokio::time::timeout(
                Duration::from_secs(30),
                self.endpoint.connect(addr.clone(), tunnel::ALPN),
            ) => match res {
                Ok(Ok(c)) => c,
                _ => {
                    self.clear_pending_join(my_gen).await;
                    if !*cancel_rx.borrow() {
                        self.set_status(State::Error, "Could not reach the host").await;
                    }
                    return Err("Could not reach the host".into());
                }
            }
        };
        tunnel::monitor_connection(conn.clone(), "host");

        // 0.9.0: give hole punching a moment to find a direct path before copying the
        // save, so the copy does not go through a relay (which can be rate limited).
        tokio::select! {
            _ = wait_cancelled(&mut cancel_rx) => {
                conn.close(0u32.into(), b"cancelled");
                self.clear_pending_join(my_gen).await;
                return Err("Join cancelled".into());
            }
            _ = wait_for_direct_path(&conn, DIRECT_PATH_WAIT) => {}
        }

        if *cancel_rx.borrow() {
            conn.close(0u32.into(), b"cancelled");
            self.clear_pending_join(my_gen).await;
            return Err("Join cancelled".into());
        }
        if req.rider_requested {
            self.set_status(State::AwaitingRiderApproval, RIDER_APPROVAL_WAIT).await;
            tracing::info!("waiting for the host to approve the Ride-Along request before copying the save");
        } else {
            self.set_status(State::DownloadingSave, "Copying save...").await;
        }
        let (ptx, mut prx) = watch::channel((0u64, 0u64));
        let progress_task = {
            let app = self.clone();
            tokio::spawn(async move {
                while prx.changed().await.is_ok() {
                    let (done, total) = *prx.borrow();
                    let mut s = app.status.lock().await;
                    apply_save_progress(&mut s, done, total);
                }
            })
        };
        let password = req.password.clone().unwrap_or_default();
        let mods = req.mod_list_hash.clone().unwrap_or_default();
        let my_profile = ModProfile::from_request(
            req.enabled_mods.clone(),
            req.game_version.clone(),
            req.mod_version.clone(),
        )
        .fill_from_install(&self.config.saves_dir);
        let received = tokio::select! {
            _ = wait_cancelled(&mut cancel_rx) => {
                progress_task.abort();
                conn.close(0u32.into(), b"cancelled");
                self.clear_pending_join(my_gen).await;
                return Err("Join cancelled".into());
            }
            res = tokio::time::timeout(
                SAVE_TRANSFER_TIMEOUT,
                tunnel::request_save_full(
                    &conn,
                    &password,
                    &mods,
                    Some(my_profile.clone()),
                    req.rider_requested,
                    req.player_name.clone(),
                    ptx,
                ),
            ) => res,
        };
        progress_task.abort();
        let received_len = match &received {
            Ok(Ok(Ok(r))) => Some(r.zip.len() as u64),
            _ => None,
        };
        if let Some(n) = received_len {
            // Record the finished copy exactly (the progress reporter may lag behind).
            let mut s = self.status.lock().await;
            if s.state == State::AwaitingRiderApproval {
                s.state = State::DownloadingSave;
                s.message = "Copying save...".into();
            }
            s.bytes_transferred = n;
            s.total_bytes = n;
        }
        let received = match received {
            Ok(Ok(Ok(r))) => r,
            Ok(Ok(Err(tunnel::JoinRefusal::ModMismatch(host_profile)))) => {
                self.clear_pending_join(my_gen).await;
                if !*cancel_rx.borrow() {
                    let host_profile = host_profile.unwrap_or_default();
                    let info = MismatchInfo::new(&host_profile, &my_profile);
                    let mut s = self.status.lock().await;
                    s.state = State::ModMismatch;
                    s.message = "Your mods do not match the host's mods".into();
                    s.mismatch = Some(info);
                    s.bytes_transferred = 0;
                    s.total_bytes = 0;
                }
                conn.close(0u32.into(), b"mod mismatch");
                return Err("Your mods do not match the host's mods".into());
            }
            Ok(Ok(Err(refusal))) => {
                self.clear_pending_join(my_gen).await;
                let msg = refusal.message();
                if !*cancel_rx.borrow() {
                    self.set_status(State::Error, &msg).await;
                }
                conn.close(0u32.into(), b"refused");
                return Err(msg);
            }
            Ok(Err(e)) if e.to_string().contains("did not respond in time") => {
                self.clear_pending_join(my_gen).await;
                let msg = "The host did not respond in time".to_string();
                if !*cancel_rx.borrow() {
                    self.set_status(State::Error, &msg).await;
                }
                conn.close(0u32.into(), b"timeout");
                return Err(msg);
            }
            _ => {
                self.clear_pending_join(my_gen).await;
                if !*cancel_rx.borrow() {
                    self.set_status(State::Error, "Could not copy the host's save")
                        .await;
                }
                conn.close(0u32.into(), b"failed");
                return Err("Could not copy the host's save".into());
            }
        };

        let saves_dir = self.config.saves_dir.clone();
        let fallback = received.save_name.clone();
        let zip = received.zip;
        let outcome = tokio::task::spawn_blocking(move || {
            saves::extract_save_zip(&zip, &saves_dir, &fallback)
        })
        .await
        .map_err(|_| "Could not copy the host's save".to_string())?;
        let outcome = match outcome {
            Ok(o) => o,
            Err(e) => {
                tracing::warn!("save unpack failed: {e:#}");
                self.clear_pending_join(my_gen).await;
                if !*cancel_rx.borrow() {
                    self.set_status(State::Error, "Could not copy the host's save")
                        .await;
                }
                conn.close(0u32.into(), b"failed");
                return Err("Could not copy the host's save".into());
            }
        };
        if *cancel_rx.borrow() {
            let joined_dir = self.config.saves_dir.join(&outcome.folder);
            let _ = std::fs::remove_dir_all(&joined_dir);
            if let Some(ref backup_name) = outcome.backup {
                match saves::restore_backup_save(&self.config.saves_dir, &outcome.folder, backup_name) {
                    Ok(true) => tracing::info!("restored backed-up save {} after cancelled join", outcome.folder),
                    Ok(false) => {}
                    Err(e) => tracing::warn!("could not restore backed-up save {} after cancelled join: {e:#}", outcome.folder),
                }
            }
            conn.close(0u32.into(), b"cancelled");
            self.clear_pending_join(my_gen).await;
            return Err("Join cancelled".into());
        }
        // 0.9.0: make the copied save the newest one so Continue loads it.
        {
            let saves_dir = self.config.saves_dir.clone();
            let folder = outcome.folder.clone();
            match tokio::task::spawn_blocking(move || saves::bump_save_mtime(&saves_dir, &folder)).await {
                Ok(Ok(())) => {}
                Ok(Err(e)) => tracing::warn!("could not mark the copied save for Continue: {e:#}"),
                Err(e) => tracing::warn!("could not mark the copied save for Continue: {e}"),
            }
        }
        let mut continue_updated = false;
        if self.config.update_continue {
            match saves::set_continue_save(&outcome.folder, self.config.prefs_path.as_deref()) {
                Ok(v) => continue_updated = v,
                Err(e) => tracing::warn!("could not update Continue choice: {e:#}"),
            }
        }

        // Local TCP proxy for the guest game.
        let want = self.config.local_game_port;
        let listener = match TcpListener::bind(("127.0.0.1", want)).await {
            Ok(l) => l,
            Err(_) => TcpListener::bind(("127.0.0.1", 0))
                .await
                .map_err(|_| "Could not open the local co-op connection".to_string())?,
        };
        let local_game_port = listener.local_addr().map(|a| a.port()).unwrap_or(want);
        let (stop_tx, mut stop_rx) = watch::channel(false);
        let conn_for_proxy = conn.clone();
        let proxy = tokio::spawn(async move {
            loop {
                tokio::select! {
                    accepted = listener.accept() => {
                        if let Ok((tcp, _)) = accepted {
                            let c = conn_for_proxy.clone();
                            tokio::spawn(async move {
                                let _ = tunnel::open_game_tunnel(&c, tcp).await;
                            });
                        }
                    }
                    _ = stop_rx.changed() => break,
                }
            }
        });
        // Watch for the host leaving.
        let watcher = {
            let app = self.clone();
            let c = conn.clone();
            tokio::spawn(async move {
                c.closed().await;
                let still_current = {
                    let session = app.session.lock().await;
                    session.joined.as_ref().map(|j| j.conn.stable_id()) == Some(c.stable_id())
                };
                if still_current {
                    let mut s = app.status.lock().await;
                    if s.state == State::Connected {
                        s.state = State::Error;
                        s.message = "Lost connection to the host".into();
                    }
                }
            })
        };

        {
            let mut pj = self.pending_join.lock().await;
            let still_active = pj
                .as_ref()
                .map(|p| p.generation == my_gen && !*p.cancel.borrow())
                .unwrap_or(false);
            if !still_active {
                drop(pj);
                let _ = stop_tx.send(true);
                proxy.abort();
                watcher.abort();
                conn.close(0u32.into(), b"cancelled");
                return Err("Join cancelled".into());
            }
            *pj = None;
            drop(pj);
            {
                let mut session = self.session.lock().await;
                let plain_folder = {
                    let mut components = std::path::Path::new(&outcome.folder).components();
                    matches!((components.next(), components.next()), (Some(std::path::Component::Normal(_)), None))
                };
                let checked_folder = saves::check_save_name(&outcome.folder).and_then(|()| {
                    if plain_folder { Ok(()) } else { Err(anyhow!("save name is not a plain folder name")) }
                });
                if let Err(e) = checked_folder {
                    drop(session);
                    self.clear_pending_join(my_gen).await;
                    let _ = stop_tx.send(true);
                    proxy.abort();
                    watcher.abort();
                    conn.close(0u32.into(), b"cancelled");
                    self.set_status(State::Error, "Could not copy the host's save").await;
                    return Err(format!("Could not copy the host's save: {e:#}"));
                }
                let joined_dir = self.config.saves_dir.join(&outcome.folder);
                let dl_mtime = std::fs::metadata(joined_dir.join("campaign.xml"))
                    .and_then(|m| m.modified())
                    .ok();
                session.joined = Some(Joined {
                    room_code: room_code.clone(),
                    conn,
                    stop: stop_tx,
                    tasks: vec![proxy, watcher],
                    local_game_port,
                    save_name: Some(outcome.folder.clone()),
                    save_dir: Some(joined_dir),
                    downloaded_mtime: dl_mtime,
                    backup_of_older_save: outcome.backup.clone(),
                });
            }
            let mut s = self.status.lock().await;
            s.state = State::Connected;
            s.message = "Connected to host".into();
            s.save_name = Some(outcome.folder.clone());
        }
        // Use the connected host as an immediate bootstrap for lobby discovery.
        // Only public hosts broadcast advertisements on this channel.
        if self.config.online && self.config.use_dht {
            let _ = self.introduce_lobby_peer(addr.clone()).await;
        }
        Ok(JoinResponse {
            room_code,
            node_id: addr.id.to_string(),
            save_name: outcome.folder,
            backup_of_older_save: outcome.backup,
            continue_updated,
            local_game_port,
        })
    }

    /// Leaves a joined game or cancels an in-progress join.
    pub async fn leave(&self) -> bool {
        let cancelled_pending = {
            let mut pj = self.pending_join.lock().await;
            if let Some(p) = pj.take() {
                let _ = p.cancel.send(true);
                true
            } else {
                false
            }
        };
        let joined = { self.session.lock().await.joined.take() };
        if let Some(j) = joined {
            let _ = j.stop.send(true);
            for t in j.tasks {
                t.abort();
            }
            j.conn.close(0u32.into(), b"left");
            if let (Some(dir), Some(mtime)) = (&j.save_dir, j.downloaded_mtime) {
                if saves::delete_temp_save_if_unmodified(dir, mtime) {
                    tracing::info!("removed unmodified temporary joined save {}", dir.display());
                    if let Some(folder) = dir.file_name().map(|n| n.to_string_lossy().to_string()) {
                        let restored = if let Some(ref backup_name) = j.backup_of_older_save {
                            match saves::restore_backup_save(&self.config.saves_dir, &folder, backup_name) {
                                Ok(true) => {
                                    tracing::info!(
                                        "restored backed-up save {} from {}",
                                        folder,
                                        backup_name
                                    );
                                    true
                                }
                                Ok(false) => false,
                                Err(e) => {
                                    tracing::warn!(
                                        "could not restore backed-up save {} from {}: {e:#}",
                                        folder,
                                        backup_name
                                    );
                                    false
                                }
                            }
                        } else {
                            false
                        };
                        if !restored {
                            // Never leave Starsector's Continue choice pointing at the deleted folder.
                            if let Some(next) = saves::retarget_continue_after_delete(
                                &self.config.saves_dir,
                                &folder,
                                self.config.prefs_path.as_deref(),
                            ) {
                                if next.is_empty() {
                                    tracing::info!("cleared Continue choice that pointed at the removed joined save");
                                } else {
                                    tracing::info!("moved Continue choice off the removed joined save to {next}");
                                }
                            }
                        }
                    }
                } else if saves::joined_save_was_modified(dir, mtime) {
                    // The player saved this game, so it is now one of their own local saves.
                    if let Err(e) = saves::keep_modified_joined_save(dir) {
                        tracing::warn!("could not keep modified joined save {}: {e:#}", dir.display());
                    }
                }
            }
            let _ = (&j.room_code, &j.save_name);
            let mut s = self.status.lock().await;
            s.state = State::Idle;
            s.message = "Online".into();
            s.bytes_transferred = 0;
            s.total_bytes = 0;
            s.save_name = None;
            s.mismatch = None;
            return true;
        }
        if cancelled_pending {
            let mut s = self.status.lock().await;
            s.state = State::Idle;
            s.message = "Online".into();
            s.bytes_transferred = 0;
            s.total_bytes = 0;
            s.save_name = None;
            s.mismatch = None;
            return true;
        }
        let mut s = self.status.lock().await;
        if s.state == State::Joining || s.state == State::AwaitingRiderApproval || s.state == State::DownloadingSave {
            s.state = State::Idle;
            s.message = "Online".into();
            s.bytes_transferred = 0;
            s.total_bytes = 0;
            s.save_name = None;
            s.mismatch = None;
            return true;
        }
        false
    }

    /// Stops hosting or leaves, whichever applies.
    pub async fn stop_all(&self) {
        self.host_stop().await;
        self.leave().await;
    }

    pub async fn shutdown(&self) {
        self.request_shutdown();
        self.stop_all().await;
        self.gossip_sender.lock().await.take();
        let _ = self.router.shutdown().await;
        self.endpoint.close().await;
    }
}

// ---------------------------------------------------------------------------
// Bridge request/response bodies
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct HostStartRequest {
    pub room_name: Option<String>,
    pub host_name: Option<String>,
    pub save_name: Option<String>,
    pub is_public: Option<bool>,
    pub password: Option<String>,
    pub mod_list_hash: Option<String>,
    pub starsector_version: Option<String>,
    pub pvp_enabled: Option<bool>,
    pub shared_radar: Option<bool>,
    pub shared_surveys: Option<bool>,
    pub loot_split: Option<bool>,
    pub max_players: Option<u32>,
    /// 0.9.0: enabled mods ("id" or "id@version"). Read from mods/enabled_mods.json when omitted.
    pub enabled_mods: Option<Vec<String>>,
    /// 0.9.0: Starsector version. Falls back to starsectorVersion, then mod_info.json.
    pub game_version: Option<String>,
    /// 0.9.0: Multiplayer mod version. Read from mod_info.json when omitted.
    pub mod_version: Option<String>,
    /// Host-configured look-only mod IDs that may differ between Host and Guests.
    pub cosmetic_mods: Option<Vec<String>>,
    /// 1.1.0: prepare the room locally without publishing it to the lobby or sharing
    /// the room code online (Host New Game flow). Publish later with /host/publish.
    pub hold_publish: bool,
    /// Host profile portrait; validated again before it is advertised.
    #[serde(deserialize_with = "deserialize_optional_value")]
    pub host_portrait: Option<serde_json::Value>,
}

fn deserialize_optional_value<'de, D: serde::Deserializer<'de>>(d: D) -> Result<Option<serde_json::Value>, D::Error> {
    <serde_json::Value as Deserialize>::deserialize(d).map(Some)
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HostStartResponse {
    pub room_code: String,
    pub room_id: String,
    pub node_id: String,
    pub is_public: bool,
    pub local_game_port: u16,
    pub save_name: String,
    /// 1.1.0: false while the room is held unpublished.
    pub published: bool,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct JoinRequest {
    pub room_code: String,
    pub password: Option<String>,
    pub mod_list_hash: Option<String>,
    /// 0.9.0: enabled mods ("id" or "id@version"). Read from mods/enabled_mods.json when omitted.
    pub enabled_mods: Option<Vec<String>>,
    /// 0.9.0: Starsector version. Read from mod_info.json when omitted.
    pub game_version: Option<String>,
    /// 0.9.0: Multiplayer mod version. Read from mod_info.json when omitted.
    pub mod_version: Option<String>,
    /// 1.1.0: ask the host for rider approval before the save is downloaded.
    pub rider_requested: bool,
    /// 1.1.0: name shown in the host's approval dialog.
    pub player_name: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct HostSaveRequest {
    /// Save folder to share; when omitted the current hosted save (or the newest save) is used.
    pub save_name: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct RiderDecisionRequest {
    pub node_id: String,
    pub allow: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HostSaveResponse {
    pub save_name: String,
    pub has_save: bool,
    pub compressed_bytes: u64,
    pub unpacked_bytes: u64,
    pub elapsed_ms: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub room_code: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub room_id: Option<String>,
    pub published: bool,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct JoinResponse {
    pub room_code: String,
    pub node_id: String,
    pub save_name: String,
    pub backup_of_older_save: Option<String>,
    pub continue_updated: bool,
    pub local_game_port: u16,
}

/// How long a joining helper waits for a direct path before copying the save.
pub const DIRECT_PATH_WAIT: Duration = Duration::from_millis(600);

/// Waits until the connection uses a direct path, or until `max` has passed.
/// Returns true when the path is direct.
pub async fn wait_for_direct_path(conn: &iroh::endpoint::Connection, max: Duration) -> bool {
    let deadline = tokio::time::Instant::now() + max;
    loop {
        if tunnel::link_quality(conn).kind == "direct" {
            return true;
        }
        if tokio::time::Instant::now() >= deadline || conn.close_reason().is_some() {
            return false;
        }
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
}

async fn wait_cancelled(rx: &mut watch::Receiver<bool>) {
    if *rx.borrow() {
        return;
    }
    while rx.changed().await.is_ok() {
        if *rx.borrow() {
            return;
        }
    }
    // Sender dropped without signaling cancellation; do not spuriously cancel.
    std::future::pending::<()>().await;
}

#[cfg(test)]
mod lock_order_tests {
    use super::*;

    #[tokio::test]
    async fn status_and_session_locks_never_deadlock() {
        let dir = std::env::temp_dir().join(format!("mp_lock_test_{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let cfg = Config {
            saves_dir: dir.clone(),
            bridge_port: 0,
            game_port: 0,
            local_game_port: 0,
            display_name: "LockTest".into(),
            identity_file: Some(dir.join("id.key")),
            prefs_path: None,
            update_continue: false,
            use_dht: false,
            dht_bootstrap: None,
            ..Config::default()
        };
        let app = App::start(cfg).await.expect("start app");
        let work = async {
            let mut handles = Vec::new();
            for _ in 0..8 {
                let a = app.clone();
                handles.push(tokio::spawn(async move {
                    for _ in 0..100 {
                        let _ = a.status().await;
                    }
                }));
            }
            for i in 0..8 {
                let a = app.clone();
                handles.push(tokio::spawn(async move {
                    for j in 0..100 {
                        {
                            let _session = a.session.lock().await;
                        }
                        {
                            let mut s = a.status.lock().await;
                            s.message = format!("iter-{i}-{j}");
                        }
                    }
                }));
            }
            for h in handles {
                h.await.expect("task join");
            }
        };
        tokio::time::timeout(Duration::from_secs(5), work)
            .await
            .expect("concurrent status() + session/status updates must never deadlock");
        app.shutdown().await;
        let _ = std::fs::remove_dir_all(&dir);
    }
}

#[cfg(test)]
mod rider_approval_progress_tests {
    use super::*;

    fn status(state: State, message: &str) -> Status {
        Status {
            state,
            message: message.into(),
            bytes_transferred: 0,
            total_bytes: 0,
            save_name: None,
            mismatch: None,
        }
    }

    #[test]
    fn rider_waits_for_approval_until_save_bytes_arrive() {
        let mut s = status(State::AwaitingRiderApproval, RIDER_APPROVAL_WAIT);
        apply_save_progress(&mut s, 0, 4096);
        assert_eq!(s.state, State::AwaitingRiderApproval);
        assert_eq!(s.message, "Waiting for the Host to approve your Ride-Along request...");
        assert_eq!((s.bytes_transferred, s.total_bytes), (0, 0));
        assert_eq!(serde_json::to_value(s.state).unwrap(), "awaiting_rider_approval");

        apply_save_progress(&mut s, 1024, 4096);
        assert_eq!(s.state, State::DownloadingSave);
        assert_eq!(s.message, "Copying save...");
        assert_eq!((s.bytes_transferred, s.total_bytes), (1024, 4096));

        apply_save_progress(&mut s, 4096, 4096);
        assert_eq!((s.bytes_transferred, s.total_bytes), (4096, 4096));

        let mut idle = status(State::Idle, "Online");
        apply_save_progress(&mut idle, 1024, 4096);
        assert_eq!(idle.state, State::Idle);
        assert_eq!((idle.bytes_transferred, idle.total_bytes), (0, 0));
    }
}

#[cfg(test)]
mod downloaded_host_save_join_tests {
    use super::*;
    use serde_json::Value;

    struct Temp(PathBuf);
    impl Drop for Temp {
        fn drop(&mut self) { let _ = std::fs::remove_dir_all(&self.0); }
    }

    fn write_save(root: &std::path::Path, name: &str, captain: &str) {
        let d = root.join(name);
        std::fs::create_dir_all(&d).unwrap();
        std::fs::write(d.join("campaign.xml"),
            r#"<CampaignEngine><playerFleet ref="10"></playerFleet><Flt z="10"><fD><m><FMmbr z="11" sid="wolf_Assault" sN="Wolf" t="SHIP"></FMmbr></m><cargo z="20"></cargo></fD></Flt></CampaignEngine>"#).unwrap();
        std::fs::write(d.join("descriptor.xml"),
            format!("<SaveGameData><characterName>{captain}</characterName></SaveGameData>")).unwrap();
    }

    async fn get(app: &SharedApp, path: &str) -> Vec<Value> {
        let req = crate::bridge::Request {
            method: "GET".into(), path: path.into(), body: Vec::new(), forbidden: false,
        };
        let (code, body) = crate::bridge::route(app, &req).await;
        assert_eq!(code, 200, "{path}: {body}");
        body["saves"].as_array().unwrap().clone()
    }

    fn find<'a>(list: &'a [Value], name: &str) -> Option<&'a Value> {
        list.iter().find(|s| s["name"] == name)
    }

    #[tokio::test]
    async fn downloaded_host_save_is_verifiable_but_hidden_from_local_pickers() {
        let t = Temp(std::env::temp_dir().join(format!("mp_join_verify_{:016x}", rand::random::<u64>())));
        let host = t.0.join("host");
        let guest = t.0.join("guest");
        write_save(&host, "save_Host_1", "Host");
        write_save(&host, "save_Shared_1", "Host");
        write_save(&guest, "save_Local_2", "Guest");
        write_save(&guest, "save_Shared_1", "Guest");
        write_save(&guest, "mp_join_legacy", "Legacy Host");
        let app = App::start(Config {
            saves_dir: guest.clone(),
            bridge_port: 0,
            game_port: 0,
            local_game_port: 0,
            display_name: "JoinVerifyTest".into(),
            identity_file: Some(t.0.join("id.key")),
            prefs_path: None,
            update_continue: false,
            use_dht: false,
            dht_bootstrap: None,
            ..Config::default()
        }).await.expect("start app");

        // Collect failures so the test always shuts the helper down.
        let work = async {
            let zip = crate::saves::zip_save(&host, "save_Host_1").unwrap();
            crate::saves::extract_save_zip(&zip, &guest, "save_Host_1").unwrap();
            let zip = crate::saves::zip_save(&host, "save_Shared_1").unwrap();
            crate::saves::extract_save_zip(&zip, &guest, "save_Shared_1").unwrap();

            let mut failures: Vec<String> = Vec::new();
            let all = get(&app, "/saves?include_temp=1").await;
            for name in ["save_Host_1", "save_Shared_1", "mp_join_legacy"] {
                match find(&all, name) {
                    Some(s) if s["valid"] == true && s["temporaryHostSave"] == true => {}
                    other => failures.push(format!("join verification cannot see downloaded {name}: {other:?}")),
                }
            }
            if let Some(s) = find(&all, "save_Shared_1") {
                if s["characterName"] != "Host" {
                    failures.push(format!("join verification returned backup metadata: {s}"));
                }
            }
            if find(&all, "save_Local_2").is_none() { failures.push("local save missing from join list".into()); }
            if find(&all, "save_Missing").is_some() { failures.push("missing save reported".into()); }

            for path in ["/saves", "/saves?include_temp=0", "/saves?include_temp=10"] {
                let normal = get(&app, path).await;
                let mut names: Vec<&str> = normal.iter().map(|s| s["name"].as_str().unwrap()).collect();
                names.sort();
                if names != ["save_Local_2", "save_Shared_1"] {
                    failures.push(format!("{path} exposed temporary saves or lost local saves: {names:?}"));
                }
                if find(&normal, "save_Shared_1").map(|s| s["characterName"] != "Guest").unwrap_or(true) {
                    failures.push(format!("{path} did not preserve the guest's original save"));
                }
                if normal.iter().any(|s| s.get("temporaryHostSave").is_some()) {
                    failures.push(format!("{path} changed the default response format"));
                }
            }
            for name in ["save_Host_1", "mp_join_legacy"] {
                if crate::extras::read_fleet_from_save(&guest, name).is_ok() {
                    failures.push(format!("temporary save {name} was importable"));
                }
            }

            // Removing the downloaded campaign must not let the original backup stand in for it.
            std::fs::remove_file(guest.join("save_Shared_1/campaign.xml")).unwrap();
            std::fs::remove_file(guest.join("save_Shared_1/descriptor.xml")).unwrap();
            std::fs::remove_dir_all(guest.join("save_Host_1")).unwrap();
            let after = get(&app, "/saves?include_temp=1").await;
            if find(&after, "save_Host_1").is_some() {
                failures.push("deleted downloaded save still reported".into());
            }
            if find(&after, "save_Shared_1").map(|s| s["valid"] == true).unwrap_or(false) {
                failures.push("empty downloaded save reported as valid".into());
            }
            failures
        };
        let failures = work.await;
        app.shutdown().await;
        assert!(failures.is_empty(), "{}", failures.join("\n"));
    }
}
