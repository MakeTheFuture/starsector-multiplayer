//! Public lobby advertisements over iroh-gossip, serverless discovery of gossip
//! members through the Mainline DHT, the lobby table with TTL expiry, room
//! passwords and compact private room codes.

use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::str::FromStr;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use anyhow::{Result, anyhow, bail};
use iroh::{EndpointAddr, EndpointId, RelayUrl, SecretKey, Signature, TransportAddr};
use iroh_gossip::TopicId;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

/// Gossip topic shared by all Multiplayer helpers for this game version.
pub const TOPIC_NAME: &str = "starsector-multiplayer-0.98.5a-RC10-v1";
/// How often a public host repeats its advertisement.
pub const HEARTBEAT: Duration = Duration::from_secs(5);
/// A lobby not heard from for this long disappears from the list.
pub const LOBBY_TTL: Duration = Duration::from_secs(20);

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

pub fn topic_id() -> TopicId {
    let h = Sha256::digest(TOPIC_NAME.as_bytes());
    let mut b = [0u8; 32];
    b.copy_from_slice(&h);
    TopicId::from_bytes(b)
}

// ---------------------------------------------------------------------------
// Lobby advertisement
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct LobbyAd {
    pub room_id: String,
    pub room_name: String,
    pub host_name: String,
    pub starsector_version: String,
    pub mod_list_hash: String,
    #[serde(default)]
    pub campaign_id: String,
    pub has_password: bool,
    pub player_count: u32,
    pub max_players: u32,
    pub node_addr: EndpointAddr,
    /// Milliseconds since the Unix epoch, set by the host.
    pub timestamp: u64,
    /// True when the host closed the room (removes it from lists right away).
    #[serde(default)]
    pub closed: bool,
    /// Short 5-character room code (empty for older helpers).
    #[serde(default)]
    pub short_code: String,
    /// True when PvP challenges are allowed in this lobby; false for PvE-only lobbies.
    #[serde(default = "default_true")]
    pub pvp_enabled: bool,
    /// True when players share radar contacts and discoveries in this lobby.
    #[serde(default = "default_true")]
    pub shared_radar: bool,
    /// True when planet surveys and charted systems are shared in this lobby.
    #[serde(default = "default_true")]
    pub shared_surveys: bool,
    /// True when co-op battle bounties and salvage are split evenly in this lobby.
    #[serde(default = "default_true")]
    pub loot_split: bool,
    /// Host's verified portrait. Retained unchanged only until signature verification.
    #[serde(default, skip_serializing_if = "crate::metadata::AdValue::is_missing")]
    pub host_portrait: crate::metadata::AdValue,
    /// Bounded public mod list used to compare mods before joining.
    #[serde(default, skip_serializing_if = "crate::metadata::AdValue::is_missing")]
    pub mod_profile: crate::metadata::AdValue,
}

fn default_true() -> bool {
    true
}

/// A lobby advertisement signed by the host's iroh key, so nobody can post a
/// lobby in another host's name.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SignedAd {
    pub ad: LobbyAd,
    pub signature: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum GossipMsg {
    Ad(SignedAd),
}

impl SignedAd {
    pub fn sign(ad: LobbyAd, key: &SecretKey) -> Self {
        let bytes = serde_json::to_vec(&ad).unwrap_or_default();
        let sig = key.sign(&bytes);
        Self {
            ad,
            signature: hex::encode(sig.to_bytes()),
        }
    }

    /// Checks that the signature matches the node id inside the advertisement.
    pub fn verify(&self) -> bool {
        let Ok(sig_bytes) = hex::decode(&self.signature) else {
            return false;
        };
        let Ok(sig_arr) = <[u8; 64]>::try_from(sig_bytes.as_slice()) else {
            return false;
        };
        let sig = Signature::from_bytes(&sig_arr);
        let bytes = serde_json::to_vec(&self.ad).unwrap_or_default();
        self.ad.node_addr.id.verify(&bytes, &sig).is_ok()
    }
}

// ---------------------------------------------------------------------------
// Lobby table
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
struct Entry {
    ad: LobbyAd,
    seen_ms: u64,
}

/// Lobby as shown to the game through the local bridge.
#[derive(Debug, Clone, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct LobbyView {
    pub room_id: String,
    /// Code to pass to `POST /join`.
    pub room_code: String,
    pub room_name: String,
    pub host_name: String,
    pub starsector_version: String,
    pub mod_list_hash: String,
    pub campaign_id: String,
    pub has_password: bool,
    pub pvp_enabled: bool,
    pub shared_radar: bool,
    pub shared_surveys: bool,
    pub loot_split: bool,
    pub player_count: u32,
    pub max_players: u32,
    pub node_id: String,
    pub last_seen_ms: u64,
    pub ping_ms: Option<u32>,
    pub host_portrait: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub mod_profile: Option<crate::parity::ModProfile>,
}

#[derive(Debug, Default)]
pub struct LobbyTable {
    entries: HashMap<String, Entry>,
}

impl LobbyTable {
    pub fn new() -> Self {
        Self::default()
    }

    /// Inserts or updates a lobby. Older advertisements never replace newer ones.
    /// Returns true if the table changed.
    pub fn upsert(&mut self, mut ad: LobbyAd, now: u64) -> bool {
        let portrait = crate::metadata::portrait(ad.host_portrait.0.as_ref());
        ad.host_portrait = if portrait.is_empty() {
            Default::default()
        } else {
            crate::metadata::AdValue::new(serde_json::Value::String(portrait))
        };
        ad.mod_profile = match crate::metadata::mod_profile(ad.mod_profile.0.as_ref()) {
            Some(p) => crate::metadata::AdValue::new(serde_json::to_value(p).unwrap_or_default()),
            None => Default::default(),
        };
        let key = ad.node_addr.id.to_string();
        if ad.closed {
            return self.entries.remove(&key).is_some();
        }
        if let Some(existing) = self.entries.get(&key)
            && existing.ad.timestamp > ad.timestamp
        {
            return false;
        }
        self.entries.insert(key, Entry { ad, seen_ms: now });
        true
    }

    pub fn remove_node(&mut self, node_id: &str) -> bool {
        self.entries.remove(node_id).is_some()
    }

    /// Drops lobbies that have not been heard from within the TTL.
    pub fn prune(&mut self, now: u64, ttl: Duration) -> usize {
        let before = self.entries.len();
        let ttl_ms = ttl.as_millis() as u64;
        self.entries
            .retain(|_, e| now.saturating_sub(e.seen_ms) <= ttl_ms);
        before - self.entries.len()
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    /// Network address advertised by a heard lobby's host.
    pub fn addr_of_node(&self, node_id: &str) -> Option<EndpointAddr> {
        self.entries.get(node_id).map(|e| e.ad.node_addr.clone())
    }

    /// Finds a heard public lobby by its short room code (or its room id).
    pub fn get_by_short_code(&self, code: &str) -> Option<&LobbyAd> {
        self.entries
            .values()
            .map(|e| &e.ad)
            .find(|a| (!a.short_code.is_empty() && a.short_code == code) || a.room_id == code)
    }

    pub fn get_by_room_id(&self, room_id: &str) -> Option<&LobbyAd> {
        self.entries
            .values()
            .map(|e| &e.ad)
            .find(|a| a.room_id == room_id)
    }

    /// Returns true if the lobby's advertised node shares any IP with `local_ips` or uses loopback.
    pub fn is_same_pc_lobby(&self, node_id: &str, local_ips: &[std::net::IpAddr]) -> bool {
        if let Some(e) = self.entries.get(node_id) {
            for addr in e.ad.node_addr.ip_addrs() {
                let ip = addr.ip();
                if ip.is_loopback() || local_ips.contains(&ip) {
                    return true;
                }
            }
        }
        false
    }

    pub fn list(&self) -> Vec<LobbyView> {
        let mut v: Vec<LobbyView> = self
            .entries
            .values()
            .map(|e| LobbyView {
                room_id: e.ad.room_id.clone(),
                room_code: if e.ad.short_code.is_empty() {
                    encode_room_code(&e.ad.node_addr)
                } else {
                    e.ad.short_code.clone()
                },
                room_name: e.ad.room_name.clone(),
                host_name: e.ad.host_name.clone(),
                starsector_version: e.ad.starsector_version.clone(),
                mod_list_hash: e.ad.mod_list_hash.clone(),
                campaign_id: e.ad.campaign_id.clone(),
                has_password: e.ad.has_password,
                pvp_enabled: e.ad.pvp_enabled,
                shared_radar: e.ad.shared_radar,
                shared_surveys: e.ad.shared_surveys,
                loot_split: e.ad.loot_split,
                player_count: e.ad.player_count,
                max_players: e.ad.max_players,
                node_id: e.ad.node_addr.id.to_string(),
                last_seen_ms: e.seen_ms,
                ping_ms: None,
                host_portrait: crate::metadata::portrait(e.ad.host_portrait.0.as_ref()),
                mod_profile: crate::metadata::mod_profile(e.ad.mod_profile.0.as_ref()),
            })
            .collect();
        v.sort_by(|a, b| a.room_name.cmp(&b.room_name).then(a.room_id.cmp(&b.room_id)));
        v
    }
}

// ---------------------------------------------------------------------------
// Passwords
// ---------------------------------------------------------------------------

/// SHA-256 of the room password (hex). Empty password -> None.
pub fn hash_password(password: &str) -> Option<String> {
    if password.is_empty() {
        None
    } else {
        Some(hex::encode(Sha256::digest(password.as_bytes())))
    }
}

fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (x, y) in a.iter().zip(b) {
        diff |= x ^ y;
    }
    diff == 0
}

/// Checks a password hash offered by a guest against the stored hash.
/// `expected` is None for rooms without a password.
pub fn verify_password_hash(expected: Option<&str>, offered: Option<&str>) -> bool {
    match expected {
        None => true,
        Some(exp) => match offered {
            Some(off) => ct_eq(exp.to_ascii_lowercase().as_bytes(), off.to_ascii_lowercase().as_bytes()),
            None => false,
        },
    }
}

// ---------------------------------------------------------------------------
// Room codes (Crockford base32, grouped, with a short checksum)
// ---------------------------------------------------------------------------

const ALPHABET: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";
const CODE_VERSION: u8 = 1;

fn base32_encode(data: &[u8]) -> String {
    let mut out = String::new();
    let mut buf: u32 = 0;
    let mut bits = 0;
    for &b in data {
        buf = (buf << 8) | b as u32;
        bits += 8;
        while bits >= 5 {
            bits -= 5;
            out.push(ALPHABET[((buf >> bits) & 31) as usize] as char);
        }
    }
    if bits > 0 {
        out.push(ALPHABET[((buf << (5 - bits)) & 31) as usize] as char);
    }
    out
}

fn base32_decode(s: &str) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    let mut buf: u32 = 0;
    let mut bits = 0;
    for c in s.chars() {
        let c = match c.to_ascii_uppercase() {
            'O' => '0',
            'I' | 'L' => '1',
            other => other,
        };
        let Some(v) = ALPHABET.iter().position(|&a| a as char == c) else {
            bail!("room code contains a character that is not allowed");
        };
        buf = (buf << 5) | v as u32;
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            out.push(((buf >> bits) & 0xff) as u8);
        }
    }
    Ok(out)
}

fn checksum(data: &[u8]) -> [u8; 3] {
    let h = Sha256::digest([b"starsector-multiplayer-room-code".as_slice(), data].concat());
    [h[0], h[1], h[2]]
}

/// Encodes a host address as a compact, human-copyable room code such as
/// `CF-XXXX-XXXX-...`.
pub fn encode_room_code(addr: &EndpointAddr) -> String {
    let mut b = Vec::with_capacity(64);
    b.push(CODE_VERSION);
    b.extend_from_slice(addr.id.as_bytes());
    let relays: Vec<String> = addr.relay_urls().map(|r| r.to_string()).collect();
    let ips: Vec<SocketAddr> = addr.ip_addrs().copied().collect();
    b.push(relays.len().min(255) as u8);
    for r in relays.iter().take(255) {
        let rb = r.as_bytes();
        b.push(rb.len().min(255) as u8);
        b.extend_from_slice(&rb[..rb.len().min(255)]);
    }
    b.push(ips.len().min(255) as u8);
    for ip in ips.iter().take(255) {
        match ip.ip() {
            IpAddr::V4(v4) => {
                b.push(4);
                b.extend_from_slice(&v4.octets());
            }
            IpAddr::V6(v6) => {
                b.push(6);
                b.extend_from_slice(&v6.octets());
            }
        }
        b.extend_from_slice(&ip.port().to_be_bytes());
    }
    let cs = checksum(&b);
    b.extend_from_slice(&cs);
    let s = base32_encode(&b);
    let groups: Vec<&str> = s
        .as_bytes()
        .chunks(4)
        .map(|c| std::str::from_utf8(c).unwrap_or(""))
        .collect();
    format!("CF-{}", groups.join("-"))
}

/// Decodes a room code back into a host address. Spaces, dashes and letter case
/// are ignored; typing mistakes are caught by the checksum.
pub fn decode_room_code(code: &str) -> Result<EndpointAddr> {
    let cleaned: String = code
        .chars()
        .filter(|c| !c.is_whitespace() && *c != '-')
        .collect::<String>()
        .to_ascii_uppercase();
    let body = cleaned.strip_prefix("CF").unwrap_or(&cleaned);
    let bytes = base32_decode(body)?;
    if bytes.len() < 1 + 32 + 1 + 1 + 3 {
        bail!("room code is too short");
    }
    let (data, cs) = bytes.split_at(bytes.len() - 3);
    if checksum(data) != cs {
        bail!("room code checksum does not match");
    }
    let mut p = 0usize;
    let take = |p: &mut usize, n: usize| -> Result<&[u8]> {
        if *p + n > data.len() {
            bail!("room code is incomplete");
        }
        let s = &data[*p..*p + n];
        *p += n;
        Ok(s)
    };
    if take(&mut p, 1)?[0] != CODE_VERSION {
        bail!("room code version is not supported");
    }
    let id_bytes: [u8; 32] = take(&mut p, 32)?.try_into().unwrap();
    let id = EndpointId::from_bytes(&id_bytes).map_err(|_| anyhow!("room code has an invalid host id"))?;
    let mut addr = EndpointAddr::new(id);
    let n_relays = take(&mut p, 1)?[0];
    for _ in 0..n_relays {
        let len = take(&mut p, 1)?[0] as usize;
        let s = std::str::from_utf8(take(&mut p, len)?)?;
        let url = RelayUrl::from_str(s).map_err(|_| anyhow!("room code has an invalid relay"))?;
        addr = addr.with_relay_url(url);
    }
    let n_ips = take(&mut p, 1)?[0];
    for _ in 0..n_ips {
        let fam = take(&mut p, 1)?[0];
        let ip = match fam {
            4 => {
                let o: [u8; 4] = take(&mut p, 4)?.try_into().unwrap();
                IpAddr::V4(Ipv4Addr::from(o))
            }
            6 => {
                let o: [u8; 16] = take(&mut p, 16)?.try_into().unwrap();
                IpAddr::V6(Ipv6Addr::from(o))
            }
            _ => bail!("room code has an invalid address"),
        };
        let port = u16::from_be_bytes(take(&mut p, 2)?.try_into().unwrap());
        addr = addr.with_ip_addr(SocketAddr::new(ip, port));
    }
    Ok(addr)
}

/// True if the text looks like a room code rather than a short room id.
pub fn looks_like_room_code(s: &str) -> bool {
    s.trim().to_ascii_uppercase().starts_with("CF-") || s.replace('-', "").len() > 40
}

// ---------------------------------------------------------------------------
// Short room codes (5 unambiguous characters, e.g. K7M2P)
// ---------------------------------------------------------------------------

/// Crockford Base32 without the ambiguous 0, O, 1, I and L (31 symbols).
pub const SHORT_CODE_ALPHABET: &[u8] = b"23456789ABCDEFGHJKMNPQRSTUVWXYZ";
pub const SHORT_CODE_LEN: usize = 5;

/// Creates a random 5-character room code.
pub fn new_short_code() -> String {
    let n = SHORT_CODE_ALPHABET.len();
    let limit = 256 - (256 % n); // rejection sampling avoids modulo bias
    let mut out = String::with_capacity(SHORT_CODE_LEN);
    while out.len() < SHORT_CODE_LEN {
        let b: u8 = rand::random();
        if (b as usize) < limit {
            out.push(SHORT_CODE_ALPHABET[b as usize % n] as char);
        }
    }
    out
}

/// Normalizes a typed short room code: letter case, spaces and dashes are ignored.
/// Returns None if the text is not a 5-character short code.
pub fn normalize_short_code(input: &str) -> Option<String> {
    let cleaned: String = input
        .chars()
        .filter(|c| !c.is_whitespace() && *c != '-')
        .map(|c| c.to_ascii_uppercase())
        .collect();
    if cleaned.len() == SHORT_CODE_LEN && cleaned.bytes().all(|b| SHORT_CODE_ALPHABET.contains(&b)) {
        Some(cleaned)
    } else {
        None
    }
}

/// Short public room id (8 characters) derived from the host node id and a random salt.
pub fn new_room_id(node: &EndpointId) -> String {
    let salt: [u8; 8] = rand::random();
    let h = Sha256::digest([node.as_bytes().as_slice(), &salt].concat());
    base32_encode(&h[..5])
}

#[allow(dead_code)]
fn _unused(_: TransportAddr) {}

// ---------------------------------------------------------------------------
// Mainline DHT discovery
// ---------------------------------------------------------------------------

/// Serverless discovery of gossip members through the Mainline DHT (BEP44).
///
/// Every helper publishes its own signed record under its own node key listing
/// the gossip members it knows. The record location is derived from the node's
/// public key, which other helpers learn from the shared directory record (a
/// small list of recently seen member ids). Records are signed by each node's
/// own key and expire by timestamp.
pub mod dht {
    use super::*;
    use mainline::{Dht, MutableItem, SigningKey};

    const SALT_SELF: &[u8] = b"starsector-multiplayer-gossip-v1";
    const DIRECTORY_SEED: &[u8] = b"starsector-multiplayer-directory-v1";
    pub const RECORD_MAX_AGE_MS: u64 = 30 * 60 * 1000;
    const MAX_MEMBERS: usize = 24;
    const ROOM_SALT: &[u8] = b"starsector-multiplayer-room";
    /// A room record not refreshed for this long is ignored.
    pub const ROOM_MAX_AGE_MS: u64 = 15 * 60 * 1000;

    #[derive(Debug, Clone, Serialize, Deserialize)]
    struct RoomRecord {
        t: u64,
        code: String,
        addr: EndpointAddr,
        #[serde(default)]
        closed: bool,
    }

    #[derive(Debug, Clone, Serialize, Deserialize)]
    struct SelfRecord {
        t: u64,
        addr: EndpointAddr,
        members: Vec<EndpointAddr>,
    }

    #[derive(Clone)]
    pub struct DhtDiscovery {
        dht: mainline::async_dht::AsyncDht,
        key: SigningKey,
        public: [u8; 32],
    }

    const DIRECTORY_MAX_BYTES: usize = 900;

    /// The directory is a bootstrap list stored in one BEP44 record. Keep this
    /// helper and as many of the most recent other members as fit. Dropping the
    /// oldest entries lets new helpers register after restarts or when more than
    /// ten helpers are online; gossip still carries every public lobby to all members.
    pub(super) fn encode_directory(mut others: Vec<(String, u64)>, me: &str, now: u64) -> Result<Vec<u8>> {
        others.retain(|(id, _)| id != me);
        others.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        let mut dir = vec![(me.to_string(), now)];
        dir.extend(others.into_iter().take(19));
        loop {
            let v = serde_json::to_vec(&dir)?;
            if v.len() < DIRECTORY_MAX_BYTES || dir.len() <= 1 {
                return Ok(v);
            }
            dir.pop();
        }
    }

    impl DhtDiscovery {
        /// Starts DHT discovery. `bootstrap` None uses the public Mainline DHT.
        pub fn start(secret: &SecretKey, bootstrap: Option<Vec<String>>) -> Result<Self> {
            let mut b = Dht::builder();
            if let Some(nodes) = &bootstrap {
                b.bootstrap(nodes);
            }
            let dht = b.build().map_err(|e| anyhow!("could not start DHT: {e}"))?.as_async();
            let key = SigningKey::from_bytes(&secret.to_bytes());
            let public = key.verifying_key().to_bytes();
            Ok(Self { dht, key, public })
        }

        fn directory_key() -> SigningKey {
            let seed = Sha256::digest([DIRECTORY_SEED, TOPIC_NAME.as_bytes()].concat());
            let mut b = [0u8; 32];
            b.copy_from_slice(&seed);
            SigningKey::from_bytes(&b)
        }

        fn room_key(code: &str) -> SigningKey {
        let seed = Sha256::digest(format!("starsector-multiplayer-room-v1:{code}").as_bytes());
        let mut b = [0u8; 32];
        b.copy_from_slice(&seed);
        SigningKey::from_bytes(&b)
    }

    /// Publishes the host address under a short room code (BEP44 mutable item,
    /// signed with the key derived from the code). Returns false if no DHT node stored it.
    pub async fn publish_room(&self, code: &str, addr: &EndpointAddr, closed: bool) -> bool {
        let key = Self::room_key(code);
        let rec = RoomRecord {
            t: now_ms(),
            code: code.to_string(),
            addr: addr.clone(),
            closed,
        };
        let Ok(value) = serde_json::to_vec(&rec) else {
            return false;
        };
        if value.len() >= 950 {
            tracing::debug!("room record too large to publish");
            return false;
        }
        let item = MutableItem::new(key, &value, (rec.t) as i64, Some(ROOM_SALT));
        match self.dht.put_mutable(item, None).await {
            Ok(_) => true,
            Err(e) => {
                tracing::debug!("room code publish skipped: {e:?}");
                false
            }
        }
    }

    /// Resolves a short room code from the BitTorrent mainline DHT.
    pub async fn resolve_room(&self, code: &str) -> Option<EndpointAddr> {
        let key = Self::room_key(code);
        let pub_bytes = key.verifying_key().to_bytes();
        let item = self.dht.get_mutable_most_recent(&pub_bytes, Some(ROOM_SALT)).await?;
        let rec: RoomRecord = serde_json::from_slice(item.value()).ok()?;
        if rec.closed {
            return None;
        }
        if now_ms().saturating_sub(rec.t) > ROOM_MAX_AGE_MS {
            return None;
        }
        if rec.code != code {
            return None;
        }
        Some(rec.addr)
    }

    /// Publishes our member list and returns the members found through the DHT.
    pub async fn announce_and_find(
        &self,
        my_addr: &EndpointAddr,
        known: &[EndpointId],
    ) -> Vec<EndpointAddr> {
        let now = now_ms();
        let me = hex::encode(self.public);
        let mut found: Vec<EndpointAddr> = Vec::new();

        let dir_key = Self::directory_key();
        let dir_pub = dir_key.verifying_key().to_bytes();
        // Concurrent writers can leave different copies on different DHT nodes.
        // Merge recent copies so a lost update does not hide those members.
        let mut copies: Vec<(i64, Vec<(String, u64)>)> = Vec::new();
        {
            use tokio_stream::StreamExt;
            let mut stream = self.dht.get_mutable(&dir_pub, Some(TOPIC_NAME.as_bytes()), None);
            while let Some(item) = stream.next().await {
                if let Ok(list) = serde_json::from_slice::<Vec<(String, u64)>>(item.value()) {
                    copies.push((item.seq(), list));
                }
            }
        }
        let latest_seq = copies.iter().map(|(seq, _)| *seq).max();
        let mut merged: HashMap<String, u64> = HashMap::new();
        for (seq, list) in &copies {
            if latest_seq.is_some_and(|latest| latest.saturating_sub(*seq) > 180) {
                continue;
            }
            for (id, t) in list {
                if now.saturating_sub(*t) < RECORD_MAX_AGE_MS {
                    let e = merged.entry(id.clone()).or_insert(*t);
                    *e = (*e).max(*t);
                }
            }
        }
        let mut dir: Vec<(String, u64)> = merged
            .into_iter()
            .filter(|(id, _)| *id != me)
            .collect();
        dir.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
        let member_ids: Vec<[u8; 32]> = dir
            .iter()
            .filter_map(|(id, _)| hex::decode(id).ok())
            .filter_map(|b| <[u8; 32]>::try_from(b.as_slice()).ok())
            .collect();

        // Avoid rewriting the shared record on every cycle when this helper is
        // already listed. Fewer writes reduce conflicts between simultaneous helpers.
        let recently_listed = copies
            .iter()
            .filter(|(seq, _)| Some(*seq) == latest_seq)
            .any(|(_, list)| list.iter().any(|(id, t)| *id == me && now.saturating_sub(*t) < 120_000));
        if !recently_listed {
            match encode_directory(dir, &me, now) {
                Ok(v) => {
                    let seq = ((now / 1000) as i64).max(latest_seq.map(|s| s.saturating_add(1)).unwrap_or(0));
                    let item = MutableItem::new(dir_key, &v, seq, Some(TOPIC_NAME.as_bytes()));
                    if let Err(e) = self.dht.put_mutable(item, None).await {
                        tracing::warn!("lobby directory update failed: {e:?}");
                    }
                }
                Err(e) => tracing::warn!("lobby directory encode failed: {e:?}"),
            }
        }

        for pk in member_ids.iter().take(MAX_MEMBERS) {
            if let Some(item) = self.dht.get_mutable_most_recent(pk, Some(SALT_SELF)).await
                && let Ok(rec) = serde_json::from_slice::<SelfRecord>(item.value())
                && now.saturating_sub(rec.t) < RECORD_MAX_AGE_MS
                && rec.addr.id.as_bytes() == pk
            {
                found.push(rec.addr);
                for m in rec.members {
                    if m.id.as_bytes() != pk {
                        found.push(m);
                    }
                }
            }
        }

        let known_addrs: Vec<EndpointAddr> = found
            .iter()
            .filter(|a| known.contains(&a.id))
            .take(MAX_MEMBERS)
            .cloned()
            .collect();
        let mut rec = SelfRecord {
            t: now,
            addr: my_addr.clone(),
            members: known_addrs,
        };
        loop {
            match serde_json::to_vec(&rec) {
                Ok(value) if value.len() < 950 => {
                    let item = MutableItem::new(self.key.clone(), &value, (now / 1000) as i64, Some(SALT_SELF));
                    if let Err(e) = self.dht.put_mutable(item, None).await {
                        tracing::warn!("lobby record publish failed: {e:?}");
                    }
                    break;
                }
                Ok(_) if rec.members.pop().is_some() => continue,
                Ok(value) => {
                    tracing::warn!("lobby record too large to publish ({} bytes)", value.len());
                    break;
                }
                Err(e) => {
                    tracing::warn!("could not encode lobby record: {e}");
                    break;
                }
            }
        }

        found.retain(|a| a.id.as_bytes() != &self.public);
        found.sort_by_key(|a| a.id);
        found.dedup_by_key(|a| a.id);
        found
    }
    }

#[cfg(test)]
mod directory_tests {
    use super::dht::encode_directory;

    #[test]
    fn full_directory_accepts_new_helper_and_evicts_oldest() {
        let now = 1_798_454_054_000;
        let old: Vec<(String, u64)> = (0..24)
            .map(|i| (format!("{i:064x}"), now - 600_000 + i as u64))
            .collect();
        let me = format!("{:064x}", 100);
        let bytes = encode_directory(old, &me, now).unwrap();
        assert!(bytes.len() < 900);
        let dir: Vec<(String, u64)> = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(dir.len(), 10);
        assert_eq!(dir[0], (me.clone(), now));
        assert!(dir.iter().any(|(id, _)| *id == format!("{:064x}", 23)));
        assert!(!dir.iter().any(|(id, _)| *id == format!("{:064x}", 0)));

        // Every subsequent helper can still register itself.
        for i in 101..120 {
            let next = format!("{i:064x}");
            let bytes = encode_directory(
                serde_json::from_slice(&encode_directory(dir.clone(), &next, now + 1).unwrap()).unwrap(),
                &next,
                now + 1,
            ).unwrap();
            assert!(bytes.len() < 900);
            let updated: Vec<(String, u64)> = serde_json::from_slice(&bytes).unwrap();
            assert_eq!(updated.iter().filter(|(id, _)| *id == next).count(), 1);
        }
    }

    #[test]
    fn small_directory_keeps_all_members_without_duplicates() {
        let me = "a".repeat(64);
        let other = "b".repeat(64);
        let bytes = encode_directory(vec![(me.clone(), 1), (other.clone(), 2)], &me, 3).unwrap();
        let dir: Vec<(String, u64)> = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(dir, vec![(me, 3), (other, 2)]);
    }
}
}
