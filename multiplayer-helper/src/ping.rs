//! Lightweight lobby latency probes.
//!
//! Every running Multiplayer Helper answers a tiny ping/pong on its own ALPN
//! (`starsector-multiplayer-ping/1`). This never touches the save transfer or
//! game tunnel protocol, so probing a lobby cannot disturb joins or play.
//!
//! When the game asks for the lobby list, lobbies without a fresh cached result
//! are probed in the background (at most [`MAX_CONCURRENT_PROBES`] at once, each
//! limited to [`PROBE_TIMEOUT`]). Results are cached for [`CACHE_TTL`]; hosts that
//! did not answer are retried only after [`FAILURE_BACKOFF`].

use std::collections::{HashMap, HashSet};
use std::future::Future;
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::{Duration, Instant};

use anyhow::{Result, anyhow, bail};
use iroh::endpoint::Connection;
use iroh::protocol::{AcceptError, ProtocolHandler};
use iroh::{Endpoint, EndpointAddr};
use tokio::sync::{Mutex, Semaphore};

/// Separate ALPN so probes never reach the save/game protocol handler.
pub const PING_ALPN: &[u8] = b"starsector-multiplayer-ping/1";
const PING: &[u8] = b"PING";
const PONG: &[u8] = b"PONG";

/// How long a measured (or failed) result stays fresh.
pub const CACHE_TTL: Duration = Duration::from_secs(30);
/// How long an unreachable host is left alone before trying again.
pub const FAILURE_BACKOFF: Duration = Duration::from_secs(30);
/// Longest a single probe may take, connection setup included.
pub const PROBE_TIMEOUT: Duration = Duration::from_millis(3500);
/// Most probes running at the same time.
pub const MAX_CONCURRENT_PROBES: usize = 4;

// ---------------------------------------------------------------------------
// Answering side
// ---------------------------------------------------------------------------

/// Answers incoming lobby ping probes with a pong. Stateless: no save access,
/// no session state, no effect on joins or game traffic.
#[derive(Debug, Clone, Default)]
pub struct PingResponder;

impl ProtocolHandler for PingResponder {
    async fn accept(&self, conn: Connection) -> Result<(), AcceptError> {
        let _ = tokio::time::timeout(Duration::from_secs(5), async {
            loop {
                let (mut send, mut recv) = match conn.accept_bi().await {
                    Ok(s) => s,
                    Err(_) => break,
                };
                let mut buf = [0u8; 4];
                if recv.read_exact(&mut buf).await.is_err() || buf != PING {
                    break;
                }
                if send.write_all(PONG).await.is_err() || send.finish().is_err() {
                    break;
                }
            }
        })
        .await;
        // Let the prober read the pong and close first, so it never sees a reset.
        let _ = tokio::time::timeout(Duration::from_secs(5), conn.closed()).await;
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// Probing side
// ---------------------------------------------------------------------------

/// Measures the round trip of one ping/pong with `addr`. The clock starts once
/// the connection is up, so the result is the network round trip rather than
/// the connection setup time.
pub async fn measure_ping(
    endpoint: &Endpoint,
    addr: EndpointAddr,
    timeout: Duration,
) -> Result<u32> {
    tokio::time::timeout(timeout, async {
        let conn = endpoint
            .connect(addr, PING_ALPN)
            .await
            .map_err(|e| anyhow!("ping connect failed: {e}"))?;
        let result = ping_once(&conn).await;
        conn.close(0u32.into(), b"ping done");
        result
    })
    .await
    .map_err(|_| anyhow!("ping timed out"))?
}

async fn ping_once(conn: &Connection) -> Result<u32> {
    let started = Instant::now();
    let (mut send, mut recv) = conn.open_bi().await?;
    send.write_all(PING).await?;
    send.finish()?;
    let mut buf = [0u8; 4];
    recv.read_exact(&mut buf).await?;
    let elapsed = started.elapsed();
    if buf != PONG {
        bail!("unexpected ping reply");
    }
    // Sub-millisecond local round trips still show as 1 ms, never 0 (0 means "you").
    Ok((elapsed.as_micros().div_ceil(1000)).clamp(1, u32::MAX as u128) as u32)
}

// ---------------------------------------------------------------------------
// Cache and scheduler
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
struct Cached {
    /// `None` when the host did not answer.
    ping_ms: Option<u32>,
    at: Instant,
}

impl Cached {
    fn fresh(&self, now: Instant) -> bool {
        let ttl = if self.ping_ms.is_some() { CACHE_TTL } else { FAILURE_BACKOFF };
        now.saturating_duration_since(self.at) < ttl
    }
}

#[derive(Default)]
struct Inner {
    cache: HashMap<String, Cached>,
    in_flight: HashSet<String>,
}

/// Cached lobby ping results plus the background probe scheduler.
pub struct PingProber {
    inner: Mutex<Inner>,
    slots: Arc<Semaphore>,
    peak_in_flight: AtomicUsize,
    probes_started: AtomicUsize,
    running: AtomicUsize,
}

impl Default for PingProber {
    fn default() -> Self {
        Self::new()
    }
}

impl std::fmt::Debug for PingProber {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("PingProber")
    }
}

impl PingProber {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(Inner::default()),
            slots: Arc::new(Semaphore::new(MAX_CONCURRENT_PROBES)),
            peak_in_flight: AtomicUsize::new(0),
            probes_started: AtomicUsize::new(0),
            running: AtomicUsize::new(0),
        }
    }

    /// Fresh cached result for a lobby host: `Some(Some(ms))`, `Some(None)` when
    /// it recently did not answer, or `None` when nothing fresh is cached.
    pub async fn cached(&self, node_id: &str, now: Instant) -> Option<Option<u32>> {
        let inner = self.inner.lock().await;
        inner
            .cache
            .get(node_id)
            .filter(|c| c.fresh(now))
            .map(|c| c.ping_ms)
    }

    /// Number of probes started so far (for tests).
    pub fn probes_started(&self) -> usize {
        self.probes_started.load(Ordering::SeqCst)
    }

    /// Highest number of probes that ran at the same time (for tests).
    pub fn peak_in_flight(&self) -> usize {
        self.peak_in_flight.load(Ordering::SeqCst)
    }

    pub async fn in_flight_count(&self) -> usize {
        self.inner.lock().await.in_flight.len()
    }

    /// Starts background probes for the given hosts that have no fresh result
    /// and are not already being probed. Never waits for a probe to finish.
    /// `probe` does the actual measurement for one address.
    pub async fn schedule<F, Fut>(self: &Arc<Self>, targets: Vec<(String, EndpointAddr)>, probe: F)
    where
        F: Fn(EndpointAddr) -> Fut + Clone + Send + 'static,
        Fut: Future<Output = Option<u32>> + Send + 'static,
    {
        let now = Instant::now();
        let mut start = Vec::new();
        {
            let mut inner = self.inner.lock().await;
            for (id, addr) in targets {
                if inner.in_flight.contains(&id) {
                    continue;
                }
                if inner.cache.get(&id).is_some_and(|c| c.fresh(now)) {
                    continue;
                }
                inner.in_flight.insert(id.clone());
                start.push((id, addr));
            }
            // Forget results for hosts nobody asks about any more.
            inner.cache.retain(|_, c| now.saturating_duration_since(c.at) < CACHE_TTL * 4);
        }
        for (id, addr) in start {
            let me = self.clone();
            let probe = probe.clone();
            tokio::spawn(async move {
                let permit = me.slots.clone().acquire_owned().await;
                let running = me.running.fetch_add(1, Ordering::SeqCst) + 1;
                me.peak_in_flight.fetch_max(running, Ordering::SeqCst);
                me.probes_started.fetch_add(1, Ordering::SeqCst);
                let ping_ms = probe(addr).await;
                me.running.fetch_sub(1, Ordering::SeqCst);
                drop(permit);
                let mut inner = me.inner.lock().await;
                inner.in_flight.remove(&id);
                inner.cache.insert(id, Cached { ping_ms, at: Instant::now() });
            });
        }
    }
}

#[doc(hidden)]
impl PingProber {
    /// Moves every cached result back in time, to test expiry without waiting.
    pub async fn age_all_for_test(&self, by: Duration) {
        let mut inner = self.inner.lock().await;
        for c in inner.cache.values_mut() {
            if let Some(t) = c.at.checked_sub(by) {
                c.at = t;
            }
        }
    }
}
