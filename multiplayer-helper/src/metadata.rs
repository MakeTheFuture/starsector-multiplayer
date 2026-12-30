//! Bounded display metadata for public lobby advertisements and the Host's session blocklist.
use serde::{Deserialize, Deserializer, Serialize, Serializer};
use serde_json::{json, Value};

pub const MAX_PORTRAIT_CHARS: usize = 128;
pub const MAX_REASON_CHARS: usize = 60;
pub const MAX_AD_MODS: usize = 128;
pub const MAX_TIMESTAMP: u64 = 253_402_300_799_000;

const PORTRAITS: &[&str] = &[
    "graphics/portraits/portrait12.png",
    "graphics/portraits/characters/old_spacer01.png",
    "graphics/portraits/characters/old_spacer02.png",
    "graphics/portraits/portrait13.png",
    "graphics/portraits/portrait14.png",
    "graphics/portraits/portrait15.png",
    "graphics/portraits/portrait16.png",
    "graphics/portraits/portrait17.png",
    "graphics/portraits/portrait18.png",
    "graphics/portraits/portrait20.png",
    "graphics/portraits/portrait21.png",
    "graphics/portraits/portrait22.png",
    "graphics/portraits/portrait23.png",
    "graphics/portraits/portrait24.png",
    "graphics/portraits/portrait25.png",
    "graphics/portraits/portrait26.png",
    "graphics/portraits/portrait27.png",
    "graphics/portraits/portrait28.png",
    "graphics/portraits/portrait29.png",
    "graphics/portraits/portrait30.png",
    "graphics/portraits/portrait31.png",
    "graphics/portraits/portrait32.png",
    "graphics/portraits/portrait33.png",
    "graphics/portraits/portrait34.png",
    "graphics/portraits/portrait35.png",
    "graphics/portraits/portrait36.png",
    "graphics/portraits/portrait37.png",
    "graphics/portraits/portrait38.png",
    "graphics/portraits/portrait39.png",
    "graphics/portraits/portrait40.png",
    "graphics/portraits/portrait41.png",
    "graphics/portraits/portrait42.png",
    "graphics/portraits/portrait43.png",
    "graphics/portraits/portrait44.png",
    "graphics/portraits/portrait45.png",
    "graphics/portraits/portrait46.png",
    "graphics/portraits/portrait47.png",
    "graphics/portraits/portrait48.png",
    "graphics/portraits/portrait49.png",
    "graphics/portraits/portrait_corporate01.png",
    "graphics/portraits/portrait_corporate02.png",
    "graphics/portraits/portrait_corporate03.png",
    "graphics/portraits/portrait_corporate04.png",
    "graphics/portraits/portrait_corporate05.png",
    "graphics/portraits/portrait_corporate06.png",
    "graphics/portraits/portrait_corporate07.png",
    "graphics/portraits/portrait_corporate08.png",
    "graphics/portraits/portrait_corporate09.png",
    "graphics/portraits/portrait_corporate10.png",
    "graphics/portraits/portrait_corporate11.png",
    "graphics/portraits/portrait_corporate12.png",
    "graphics/portraits/portrait_corporate13.png",
    "graphics/portraits/portrait_corporate14.png",
    "graphics/portraits/portrait_defactioned00.png",
    "graphics/portraits/portrait_defactioned01.png",
    "graphics/portraits/portrait_defactioned02.png",
    "graphics/portraits/portrait_defactioned03.png",
    "graphics/portraits/portrait_defactioned04.png",
    "graphics/portraits/portrait_defactioned05.png",
    "graphics/portraits/portrait_defactioned06.png",
    "graphics/portraits/portrait_defactioned07.png",
    "graphics/portraits/portrait_diktat01.png",
    "graphics/portraits/portrait_diktat02.png",
    "graphics/portraits/portrait_diktat03.png",
    "graphics/portraits/portrait_diktat04.png",
    "graphics/portraits/portrait_diktat05.png",
    "graphics/portraits/portrait_diktat06.png",
    "graphics/portraits/portrait_diktat07.png",
    "graphics/portraits/portrait_diktat08.png",
    "graphics/portraits/portrait_diktat09.png",
    "graphics/portraits/portrait_diktat10.png",
    "graphics/portraits/portrait_diktat11.png",
    "graphics/portraits/portrait_diktat12.png",
    "graphics/portraits/portrait_diktat13.png",
    "graphics/portraits/portrait_diktat14.png",
    "graphics/portraits/portrait_diktat15.png",
    "graphics/portraits/portrait_diktat16.png",
    "graphics/portraits/portrait_hegemony01.png",
    "graphics/portraits/portrait_hegemony02.png",
    "graphics/portraits/portrait_hegemony03.png",
    "graphics/portraits/portrait_hegemony04.png",
    "graphics/portraits/portrait_hegemony05.png",
    "graphics/portraits/portrait_hegemony06.png",
    "graphics/portraits/portrait_hegemony07.png",
    "graphics/portraits/portrait_hegemony08.png",
    "graphics/portraits/portrait_hegemony09.png",
    "graphics/portraits/portrait_hegemony10.png",
    "graphics/portraits/portrait_hegemony11.png",
    "graphics/portraits/portrait_hegemony12.png",
    "graphics/portraits/portrait_hegemony13.png",
    "graphics/portraits/portrait_hegemony14.png",
    "graphics/portraits/portrait_hegemony15.png",
    "graphics/portraits/portrait_hegemony16.png",
    "graphics/portraits/portrait_hegemony17.png",
    "graphics/portraits/portrait_league00.png",
    "graphics/portraits/portrait_league01.png",
    "graphics/portraits/portrait_league02.png",
    "graphics/portraits/portrait_league03.png",
    "graphics/portraits/portrait_league04.png",
    "graphics/portraits/portrait_league05.png",
    "graphics/portraits/portrait_league06.png",
    "graphics/portraits/portrait_league07.png",
    "graphics/portraits/portrait_league08.png",
    "graphics/portraits/portrait_league09.png",
    "graphics/portraits/portrait_league10.png",
    "graphics/portraits/portrait_league11.png",
    "graphics/portraits/portrait_league12.png",
    "graphics/portraits/portrait_league13.png",
    "graphics/portraits/portrait_league14.png",
    "graphics/portraits/portrait_luddic00.png",
    "graphics/portraits/portrait_luddic01.png",
    "graphics/portraits/portrait_luddic02.png",
    "graphics/portraits/portrait_luddic03.png",
    "graphics/portraits/portrait_luddic04.png",
    "graphics/portraits/portrait_luddic05.png",
    "graphics/portraits/portrait_luddic06.png",
    "graphics/portraits/portrait_luddic07.png",
    "graphics/portraits/portrait_luddic08.png",
    "graphics/portraits/portrait_luddic09.png",
    "graphics/portraits/portrait_luddic10.png",
    "graphics/portraits/portrait_luddic11.png",
    "graphics/portraits/portrait_luddic12.png",
    "graphics/portraits/portrait_luddic13.png",
    "graphics/portraits/portrait_luddic14.png",
    "graphics/portraits/portrait_luddic15.png",
    "graphics/portraits/portrait_luddic16.png",
    "graphics/portraits/portrait_mercenary01.png",
    "graphics/portraits/portrait_mercenary02.png",
    "graphics/portraits/portrait_mercenary03.png",
    "graphics/portraits/portrait_mercenary04.png",
    "graphics/portraits/portrait_mercenary05.png",
    "graphics/portraits/portrait_mercenary06.png",
    "graphics/portraits/portrait_mercenary07.png",
    "graphics/portraits/portrait_mercenary08.png",
    "graphics/portraits/portrait_pirate01.png",
    "graphics/portraits/portrait_pirate02.png",
    "graphics/portraits/portrait_pirate03.png",
    "graphics/portraits/portrait_pirate04.png",
    "graphics/portraits/portrait_pirate05.png",
    "graphics/portraits/portrait_pirate06.png",
    "graphics/portraits/portrait_pirate07.png",
    "graphics/portraits/portrait_pirate08.png",
    "graphics/portraits/portrait_pirate09.png",
    "graphics/portraits/portrait_pirate10.png",
    "graphics/portraits/portrait_pirate11.png",
    "graphics/portraits/portrait_pirate12.png",
    "graphics/portraits/portrait_pirate13.png",
    "graphics/portraits/portrait_pirate14.png",
    "graphics/portraits/portrait_pirate15.png",
    "graphics/portraits/portrait_pirate16.png",
    "graphics/portraits/portrait_pirate17.png",
    "graphics/portraits/portrait_pirate18.png",
    "graphics/portraits/portrait_pirate19.png",
    "graphics/portraits/portrait_pirate20.png",
    "graphics/portraits/portrait_pirate21.png",
    "graphics/portraits/portrait_pirate22.png",
];

pub fn portrait(v: Option<&Value>) -> String {
    match v.and_then(Value::as_str) {
        Some(p) if p.len() <= MAX_PORTRAIT_CHARS && PORTRAITS.contains(&p) => p.to_string(),
        _ => String::new(),
    }
}

fn unwanted(c: char) -> bool {
    c.is_control()
        || matches!(c as u32,
            0x00ad | 0x0600..=0x0605 | 0x061c | 0x06dd | 0x070f | 0x0890..=0x0891 | 0x08e2
            | 0x180e | 0x200b..=0x200f | 0x2028..=0x202f | 0x205f..=0x206f | 0xfeff
            | 0xfff9..=0xfffb | 0xe000..=0xf8ff | 0xe0000..=0xe0fff | 0xf0000..=0x10ffff)
}

fn looks_like_id(token: &str) -> bool {
    let t = token.trim_matches(|c: char| !c.is_alphanumeric());
    let n = t.chars().count();
    (n >= 16 && t.chars().all(|c| c.is_ascii_hexdigit()))
        || (n >= 32 && t.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_'))
}

/// Removes identifiers and control characters from player-visible text.
pub fn clean_text(v: Option<&Value>, max: usize, node_id: &str) -> String {
    let Some(s) = v.and_then(Value::as_str) else { return String::new() };
    let mut text = s.to_string();
    if !node_id.is_empty() && node_id.len() >= 4 {
        text = text.replace(node_id, "");
    }
    let text: String = text.chars().take(4096).collect();
    let mut filtered = String::new();
    for c in text.chars() {
        if c.is_whitespace() { filtered.push(' '); }
        else if unwanted(c) { continue; }
        else if c == '[' { filtered.push('('); }
        else if c == ']' { filtered.push(')'); }
        else { filtered.push(c); }
    }
    let words: Vec<&str> = filtered.split_whitespace().filter(|w| !looks_like_id(w)).collect();
    let mut out = String::new();
    let mut units = 0;
    for c in words.join(" ").chars() {
        if units + c.len_utf16() > max { break; }
        units += c.len_utf16();
        out.push(c);
    }
    out.trim().to_string()
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BlockedMetadata {
    pub name: String,
    pub portrait: String,
    pub blocked_at: u64,
    pub reason: String,
}

impl BlockedMetadata {
    pub fn from_json(v: &Value) -> Self { Self::from_json_for(v, "") }

    pub fn from_json_for(v: &Value, node_id: &str) -> Self {
        let mut name = clean_text(v.get("name"), 24, node_id);
        if name.is_empty() { name = "Blocked player".into(); }
        let blocked_at = v.get("blockedAt").and_then(Value::as_u64)
            .filter(|t| *t <= MAX_TIMESTAMP).unwrap_or(0);
        Self {
            name,
            portrait: portrait(v.get("portrait")),
            blocked_at,
            reason: clean_text(v.get("reason"), MAX_REASON_CHARS, node_id),
        }
    }
}

/// Keeps the received value only until the signed advertisement has been verified.
/// The lobby table stores a sanitized copy.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct AdValue(pub Option<Value>);

impl AdValue {
    pub fn is_missing(&self) -> bool { self.0.is_none() }
    pub fn new(v: Value) -> Self { Self(Some(v)) }
}
impl Serialize for AdValue {
    fn serialize<S: Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        match &self.0 { Some(v) => v.serialize(s), None => s.serialize_none() }
    }
}
impl<'de> Deserialize<'de> for AdValue {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        Value::deserialize(d).map(|v| Self(Some(v)))
    }
}

fn valid_mod(s: &str) -> bool {
    !s.trim().is_empty() && s.len() <= 160 && !s.chars().any(unwanted)
}

/// Returns a bounded mod profile, or None when the advertisement did not provide a usable one.
pub fn mod_profile(v: Option<&Value>) -> Option<crate::parity::ModProfile> {
    let o = v?.as_object()?;
    let arr = o.get("enabledMods")?.as_array()?;
    if arr.len() > MAX_AD_MODS { return None; }
    let mut mods = Vec::with_capacity(arr.len());
    for m in arr {
        let s = m.as_str()?;
        if !valid_mod(s) { return None; }
        mods.push(s.to_string());
    }
    let version = |k: &str| -> Result<Option<String>, ()> {
        match o.get(k) {
            None | Some(Value::Null) => Ok(None),
            Some(Value::String(s)) if s.is_empty() => Ok(None),
            Some(Value::String(s)) if s.len() <= 64 && !s.chars().any(unwanted) => Ok(Some(s.clone())),
            _ => Err(()),
        }
    };
    let cosmetic_mods = match o.get("cosmeticMods") {
        None | Some(Value::Null) => Vec::new(),
        Some(Value::Array(carr)) => {
            if carr.len() > crate::parity::MAX_COSMETIC_MODS { return None; }
            let mut raw = Vec::with_capacity(carr.len());
            for c in carr {
                let s = c.as_str()?;
                if !crate::parity::is_valid_cosmetic_mod_id(s) { return None; }
                raw.push(s.to_string());
            }
            crate::parity::normalize_cosmetic_mods(&raw)
        }
        _ => return None,
    };
    Some(crate::parity::ModProfile {
        enabled_mods: Some(mods),
        game_version: version("gameVersion").ok()?,
        mod_version: version("modVersion").ok()?,
        cosmetic_mods,
    })
}

pub fn advertised_profile(p: &crate::parity::ModProfile) -> AdValue {
    let v = serde_json::to_value(p).unwrap_or(Value::Null);
    match mod_profile(Some(&v)) {
        Some(p) => AdValue::new(json!(p)),
        None => AdValue::default(),
    }
}
