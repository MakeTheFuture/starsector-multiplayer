//! Multiplayer Helper: standalone helper process for the Multiplayer Starsector mod.
//!
//! * [`bridge`] - local HTTP/JSON bridge on 127.0.0.1 for the Java mod.
//! * [`lobby`] - public lobby advertisements over iroh-gossip, Mainline DHT discovery, room codes.
//! * [`saves`] - save discovery, safe zip packaging/extraction, "continue" preference.
//! * [`tunnel`] - iroh ALPN `starsector-multiplayer/1` with SAVE_SYNC and GAME_TUNNEL streams.
//! * [`ping`] - tiny ping/pong probes that fill the lobby browser Ping column.
//! * [`app`] - shared state and the host/join workflows.

pub mod app;
pub mod bridge;
pub mod bundle;
pub mod diag;
pub mod lobby;
pub mod metadata;
pub mod parity;
pub mod ping;
pub mod extras;
pub mod saves;
pub mod tunnel;

pub const VERSION: &str = env!("CARGO_PKG_VERSION");
