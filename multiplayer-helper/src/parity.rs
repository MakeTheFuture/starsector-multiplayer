//! 0.9.0: mod list / version parity between host and guest, checked before the save is copied.
//!
//! Each side describes itself with a ModProfile: the enabled mods (entries are
//! "id" or "id@version"), the Starsector version and the Multiplayer mod version.
//! The profile comes from the Java mod's /host/start or /join request when it sends
//! one, otherwise the helper reads mods/enabled_mods.json and
//! mods/Multiplayer/mod_info.json from the Starsector folder itself.

use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

/// Maximum number of host-configured cosmetic mod exemptions accepted or advertised.
pub const MAX_COSMETIC_MODS: usize = 64;
/// Maximum character length of a single cosmetic mod ID.
pub const MAX_COSMETIC_MOD_ID_LEN: usize = 128;

/// Returns true when `s` is a valid, non-core mod ID allowed in `cosmeticMods`.
/// `multiplayer` can never be exempted.
pub fn is_valid_cosmetic_mod_id(s: &str) -> bool {
    let t = s.trim();
    if t.is_empty() || t.len() > MAX_COSMETIC_MOD_ID_LEN {
        return false;
    }
    if t.eq_ignore_ascii_case("multiplayer") {
        return false;
    }
    !t.chars().any(|c| c.is_control() || matches!(c, '@' | ';' | ',' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}'))
}

/// Normalizes, deduplicates, sorts, and bounds a list of cosmetic mod IDs.
/// Always strips `multiplayer` and invalid entries.
pub fn normalize_cosmetic_mods(list: &[String]) -> Vec<String> {
    let mut set = std::collections::BTreeSet::new();
    for raw in list {
        if is_valid_cosmetic_mod_id(raw) {
            set.insert(raw.trim().to_ascii_lowercase());
            if set.len() >= MAX_COSMETIC_MODS {
                break;
            }
        }
    }
    set.into_iter().collect()
}

/// One side's enabled mods and versions. None means "not known".
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct ModProfile {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub enabled_mods: Option<Vec<String>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub game_version: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub mod_version: Option<String>,
    /// Host-configured look-only mod IDs that may differ between Host and Guests.
    /// Only the Host's list is ever applied; a Guest's list is ignored.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub cosmetic_mods: Vec<String>,
}

fn clean(v: Option<String>) -> Option<String> {
    v.map(|s| s.trim().to_string()).filter(|s| !s.is_empty())
}

impl ModProfile {
    pub fn from_request(
        enabled_mods: Option<Vec<String>>,
        game_version: Option<String>,
        mod_version: Option<String>,
    ) -> Self {
        Self {
            enabled_mods: enabled_mods.map(|l| {
                l.into_iter()
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
                    .collect()
            }),
            game_version: clean(game_version),
            mod_version: clean(mod_version),
            cosmetic_mods: Vec::new(),
        }
    }

    pub fn with_cosmetic_mods(mut self, cosmetic_mods: Option<Vec<String>>) -> Self {
        self.cosmetic_mods = cosmetic_mods
            .map(|l| normalize_cosmetic_mods(&l))
            .unwrap_or_default();
        self
    }

    /// Fills unknown fields from the Starsector install next to saves_dir.
    pub fn fill_from_install(mut self, saves_dir: &Path) -> Self {
        if self.enabled_mods.is_none() {
            self.enabled_mods = read_enabled_mods(saves_dir);
        }
        if (self.mod_version.is_none() || self.game_version.is_none())
            && let Some((mv, gv)) = read_mod_info(saves_dir)
        {
            if self.mod_version.is_none() {
                self.mod_version = mv;
            }
            if self.game_version.is_none() {
                self.game_version = gv;
            }
        }
        if self.mod_version.is_none() {
            self.mod_version = Some(crate::VERSION.to_string());
        }
        self
    }
}

/// Candidate Starsector folders: the parent of the saves folder, then the folders
/// above this program. The helper can live in mods/Multiplayer/helper/ or in
/// mods/Multiplayer/helper/windows/ or mods/Multiplayer/helper/linux/, so the
/// ancestors of the executable are walked until one contains a mods/ folder.
fn install_roots(saves_dir: &Path) -> Vec<PathBuf> {
    let mut roots = Vec::new();
    let abs = std::path::absolute(saves_dir).unwrap_or_else(|_| saves_dir.to_path_buf());
    if let Some(p) = abs.parent() {
        roots.push(p.to_path_buf());
    }
    if let Ok(exe) = std::env::current_exe() {
        roots.extend(install_roots_from_exe(&exe));
    }
    roots
}

/// The nearest folder above the executable that contains a mods/ folder.
fn install_roots_from_exe(exe: &Path) -> Vec<PathBuf> {
    exe.ancestors()
        .skip(1)
        .find(|d| d.join("mods").is_dir())
        .map(|d| vec![d.to_path_buf()])
        .unwrap_or_default()
}

/// Every ancestor of the executable that could be the Multiplayer mod folder
/// (the executable's own folder and up to four levels above it), so
/// helper/, helper/windows/ and helper/linux/ all reach mods/Multiplayer/mod_info.json.
fn mod_info_candidates_from_exe(exe: &Path) -> Vec<PathBuf> {
    exe.ancestors()
        .skip(1)
        .take(5)
        .map(|d| d.join("mod_info.json"))
        .collect()
}

fn parse_json(text: &str) -> Option<serde_json::Value> {
    serde_json::from_str::<serde_json::Value>(text.trim_start_matches('\u{feff}')).ok()
}

/// Reads mods/enabled_mods.json ({"enabledMods": ["id", ...]}).
pub fn read_enabled_mods(saves_dir: &Path) -> Option<Vec<String>> {
    for root in install_roots(saves_dir) {
        let p = root.join("mods").join("enabled_mods.json");
        if let Ok(text) = std::fs::read_to_string(&p)
            && let Some(v) = parse_json(&text)
            && let Some(list) = v.get("enabledMods").and_then(|l| l.as_array())
        {
            return Some(
                list.iter()
                    .filter_map(|x| x.as_str())
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
                    .collect(),
            );
        }
    }
    None
}

/// Reads (mod version, game version) from mods/Multiplayer/mod_info.json.
pub fn read_mod_info(saves_dir: &Path) -> Option<(Option<String>, Option<String>)> {
    let mut candidates: Vec<PathBuf> = install_roots(saves_dir)
        .into_iter()
        .map(|r| r.join("mods").join("Multiplayer").join("mod_info.json"))
        .collect();
    if let Ok(exe) = std::env::current_exe() {
        candidates.extend(mod_info_candidates_from_exe(&exe));
    }
    for p in candidates {
        if let Ok(text) = std::fs::read_to_string(&p)
            && let Some(v) = parse_json(&text)
        {
            let get = |k: &str| clean(v.get(k).and_then(|x| x.as_str()).map(|s| s.to_string()));
            return Some((get("version"), get("gameVersion")));
        }
    }
    None
}

fn split_entry(e: &str) -> (String, String) {
    let e = e.trim();
    match e.rfind('@') {
        Some(i) => (e[..i].trim().to_ascii_lowercase(), e[i + 1..].trim().to_string()),
        None => (e.to_ascii_lowercase(), String::new()),
    }
}

fn mod_map(list: &[String]) -> std::collections::BTreeMap<String, String> {
    list.iter()
        .filter(|e| !e.trim().is_empty())
        .map(|e| split_entry(e))
        .filter(|(id, _)| !id.is_empty())
        .collect()
}

/// Strict comparison. Returns true when the two sides differ.
///
/// * Enabled mods: every mod id must be enabled on both sides. When both sides know a
///   mod's version ("id@version"), the versions must match too. A side that only knows
///   ids (read from enabled_mods.json) is compared by id.
/// * Game version and Multiplayer version: must match when both sides know them.
/// * If neither side knows anything, there is no mismatch.
pub fn profiles_differ(host: &ModProfile, client: &ModProfile) -> bool {
    // Only the host's cosmetic_mods list counts; client.cosmetic_mods is intentionally ignored.
    let exempt: std::collections::BTreeSet<String> =
        normalize_cosmetic_mods(&host.cosmetic_mods).into_iter().collect();
    if let (Some(h), Some(c)) = (&host.enabled_mods, &client.enabled_mods) {
        let mut hm = mod_map(h);
        let mut cm = mod_map(c);
        for id in &exempt {
            hm.remove(id);
            cm.remove(id);
        }
        if hm.len() != cm.len() {
            return true;
        }
        for (id, hv) in &hm {
            match cm.get(id) {
                None => return true,
                Some(cv) if !hv.is_empty() && !cv.is_empty() && hv != cv => return true,
                _ => {}
            }
        }
    }
    let differs = |a: &Option<String>, b: &Option<String>| matches!((a, b), (Some(x), Some(y)) if x != y);
    differs(&host.game_version, &client.game_version) || differs(&host.mod_version, &client.mod_version)
}

/// Returns compact descriptions of mod differences that were allowed by the host's `cosmetic_mods`.
pub fn exempted_differences(host: &ModProfile, client: &ModProfile) -> Vec<String> {
    let exempt = normalize_cosmetic_mods(&host.cosmetic_mods);
    if exempt.is_empty() {
        return Vec::new();
    }
    let (Some(h), Some(c)) = (&host.enabled_mods, &client.enabled_mods) else {
        return Vec::new();
    };
    let hm = mod_map(h);
    let cm = mod_map(c);
    let mut out = Vec::new();
    for id in &exempt {
        match (hm.get(id), cm.get(id)) {
            (None, Some(_)) => out.push(format!("{id} (guest extra)")),
            (Some(_), None) => out.push(format!("{id} (guest missing)")),
            (Some(hv), Some(cv)) if !hv.is_empty() && !cv.is_empty() && hv != cv => {
                out.push(format!("{id} (host={hv} guest={cv})"))
            }
            _ => {}
        }
    }
    out
}

/// Details of a refused join, kept for /status.
#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MismatchInfo {
    pub host_mods: Option<Vec<String>>,
    pub client_mods: Option<Vec<String>>,
    pub host_game_version: Option<String>,
    pub client_game_version: Option<String>,
    pub host_mod_version: Option<String>,
    pub client_mod_version: Option<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub host_cosmetic_mods: Vec<String>,
}

impl MismatchInfo {
    pub fn new(host: &ModProfile, client: &ModProfile) -> Self {
        Self {
            host_mods: host.enabled_mods.clone(),
            client_mods: client.enabled_mods.clone(),
            host_game_version: host.game_version.clone(),
            client_game_version: client.game_version.clone(),
            host_mod_version: host.mod_version.clone(),
            client_mod_version: client.mod_version.clone(),
            host_cosmetic_mods: normalize_cosmetic_mods(&host.cosmetic_mods),
        }
    }
}


/// One-line description of how a guest's mods and versions differ from the host's.
pub fn describe_mismatch(host: &ModProfile, client: &ModProfile) -> String {
    fn split(m: &str) -> (String, Option<String>) {
        match m.split_once('@') {
            Some((id, v)) => (id.trim().to_ascii_lowercase(), Some(v.trim().to_string())),
            None => (m.trim().to_ascii_lowercase(), None),
        }
    }
    let exempt: std::collections::BTreeSet<String> =
        normalize_cosmetic_mods(&host.cosmetic_mods).into_iter().collect();
    let mut parts = Vec::new();
    if let (Some(h), Some(c)) = (&host.enabled_mods, &client.enabled_mods) {
        let hm: Vec<_> = h.iter().map(|m| split(m)).filter(|(id, _)| !exempt.contains(id)).collect();
        let cm: Vec<_> = c.iter().map(|m| split(m)).filter(|(id, _)| !exempt.contains(id)).collect();
        let missing: Vec<String> = hm.iter().filter(|(id, _)| !cm.iter().any(|(c, _)| c == id)).map(|(id, _)| id.clone()).collect();
        let extra: Vec<String> = cm.iter().filter(|(id, _)| !hm.iter().any(|(h, _)| h == id)).map(|(id, _)| id.clone()).collect();
        let mut versions = Vec::new();
        for (id, hv) in &hm {
            if let Some((_, cv)) = cm.iter().find(|(c, _)| c == id)
                && let (Some(hv), Some(cv)) = (hv, cv)
                && hv != cv
            {
                versions.push(format!("{id} host={hv} guest={cv}"));
            }
        }
        if !missing.is_empty() {
            parts.push(format!("guest missing [{}]", missing.join(", ")));
        }
        if !extra.is_empty() {
            parts.push(format!("guest extra [{}]", extra.join(", ")));
        }
        if !versions.is_empty() {
            parts.push(format!("version differs [{}]", versions.join(", ")));
        }
    }
    if let (Some(h), Some(c)) = (&host.game_version, &client.game_version)
        && h != c
    {
        parts.push(format!("Starsector host={h} guest={c}"));
    }
    if let (Some(h), Some(c)) = (&host.mod_version, &client.mod_version)
        && h != c
    {
        parts.push(format!("Multiplayer mod host={h} guest={c}"));
    }
    if parts.is_empty() {
        parts.push("mod list hash differs".into());
    }
    parts.join("; ")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(mods: &[&str], game: &str, mv: &str) -> ModProfile {
        ModProfile::from_request(
            Some(mods.iter().map(|s| s.to_string()).collect()),
            Some(game.into()),
            Some(mv.into()),
        )
    }

    #[test]
    fn identical_profiles_match_regardless_of_order_and_case() {
        let a = p(&["multiplayer@0.9.0", "LunaLib@2.0"], "0.98.5a-RC10", "0.9.0");
        let b = p(&["lunalib@2.0", "multiplayer@0.9.0"], "0.98.5a-RC10", "0.9.0");
        assert!(!profiles_differ(&a, &b));
    }

    #[test]
    fn missing_extra_or_different_version_mods_differ() {
        let a = p(&["multiplayer@0.9.0", "lunalib@2.0"], "g", "m");
        assert!(profiles_differ(&a, &p(&["multiplayer@0.9.0"], "g", "m")));
        assert!(profiles_differ(&a, &p(&["multiplayer@0.9.0", "lunalib@2.0", "custom_autofit@1"], "g", "m")));
        assert!(profiles_differ(&a, &p(&["multiplayer@0.9.0", "lunalib@2.1"], "g", "m")));
    }

    #[test]
    fn ids_only_lists_compare_by_id() {
        let ids = p(&["multiplayer", "lunalib"], "g", "m");
        let versions = p(&["lunalib@2.0", "multiplayer@0.9.0"], "g", "m");
        assert!(!profiles_differ(&ids, &versions));
        assert!(profiles_differ(&ids, &p(&["multiplayer", "lunalib", "custom_autofit"], "g", "m")));
    }

    #[test]
    fn version_fields_differ_only_when_both_known() {
        let a = p(&["multiplayer"], "0.98.5a-RC10", "0.9.0");
        assert!(profiles_differ(&a, &p(&["multiplayer"], "0.98.5a-RC8", "0.9.0")));
        assert!(profiles_differ(&a, &p(&["multiplayer"], "0.98.5a-RC10", "0.8.0")));
        let unknown = ModProfile::default();
        assert!(!profiles_differ(&a, &unknown));
        assert!(!profiles_differ(&unknown, &unknown));
    }

    #[test]
    fn reads_enabled_mods_and_mod_info_from_install() {
        let root = std::env::temp_dir().join(format!("mp-parity-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("saves")).unwrap();
        std::fs::create_dir_all(root.join("mods/Multiplayer")).unwrap();
        std::fs::write(root.join("mods/enabled_mods.json"), r#"{"enabledMods":["multiplayer","lunalib"]}"#).unwrap();
        std::fs::write(root.join("mods/Multiplayer/mod_info.json"), r#"{"id":"multiplayer","version":"0.9.0","gameVersion":"0.98.5a-RC10"}"#).unwrap();
        let saves = root.join("saves");
        assert_eq!(read_enabled_mods(&saves), Some(vec!["multiplayer".to_string(), "lunalib".to_string()]));
        let filled = ModProfile::default().fill_from_install(&saves);
        assert_eq!(filled.enabled_mods, Some(vec!["multiplayer".to_string(), "lunalib".to_string()]));
        assert_eq!(filled.mod_version.as_deref(), Some("0.9.0"));
        assert_eq!(filled.game_version.as_deref(), Some("0.98.5a-RC10"));
        // Values sent by the game win over the files.
        let sent = ModProfile::from_request(Some(vec!["x".into()]), None, Some("1.2.3".into())).fill_from_install(&saves);
        assert_eq!(sent.enabled_mods, Some(vec!["x".to_string()]));
        assert_eq!(sent.mod_version.as_deref(), Some("1.2.3"));
        let _ = std::fs::remove_dir_all(&root);
    }
    #[test]
    fn finds_install_and_mod_info_from_helper_subfolders() {
        let root = std::env::temp_dir().join(format!("mp-parity-ancestors-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let mp = root.join("mods/Multiplayer");
        for sub in ["helper", "helper/linux", "helper/windows"] {
            std::fs::create_dir_all(mp.join(sub)).unwrap();
        }
        std::fs::create_dir_all(root.join("saves")).unwrap();
        std::fs::write(root.join("mods/enabled_mods.json"), r#"{"enabledMods":["multiplayer"]}"#).unwrap();
        std::fs::write(mp.join("mod_info.json"), r#"{"id":"multiplayer","version":"1.0.0","gameVersion":"0.98.5a-RC10"}"#).unwrap();
        for sub in ["helper", "helper/linux", "helper/windows"] {
            let exe = mp.join(sub).join("multiplayer-helper");
            assert_eq!(install_roots_from_exe(&exe), vec![root.clone()], "{sub}");
            let found = mod_info_candidates_from_exe(&exe)
                .into_iter()
                .find(|p| p.is_file());
            assert_eq!(found, Some(mp.join("mod_info.json")), "{sub}");
        }
        // An executable outside any Starsector folder finds no install root.
        assert!(install_roots_from_exe(Path::new("/nonexistent/elsewhere/multiplayer-helper")).is_empty());
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn host_cosmetic_mods_allow_missing_extra_and_different_version() {
        let host = p(&["multiplayer@1.1.0"], "0.98.5a-RC10", "1.1.0")
            .with_cosmetic_mods(Some(vec!["larger_zoom_out".into()]));
        let guest_extra = p(&["multiplayer@1.1.0", "larger_zoom_out@1.0.0"], "0.98.5a-RC10", "1.1.0");
        assert!(!profiles_differ(&host, &guest_extra));
        assert_eq!(exempted_differences(&host, &guest_extra), vec!["larger_zoom_out (guest extra)"]);

        let host_with_zoom = p(&["multiplayer@1.1.0", "larger_zoom_out@1.0.0"], "0.98.5a-RC10", "1.1.0")
            .with_cosmetic_mods(Some(vec!["larger_zoom_out".into()]));
        let guest_missing = p(&["multiplayer@1.1.0"], "0.98.5a-RC10", "1.1.0");
        assert!(!profiles_differ(&host_with_zoom, &guest_missing));
        assert_eq!(exempted_differences(&host_with_zoom, &guest_missing), vec!["larger_zoom_out (guest missing)"]);

        let guest_diff_ver = p(&["multiplayer@1.1.0", "larger_zoom_out@2.0.0"], "0.98.5a-RC10", "1.1.0");
        assert!(!profiles_differ(&host_with_zoom, &guest_diff_ver));
        assert_eq!(exempted_differences(&host_with_zoom, &guest_diff_ver), vec!["larger_zoom_out (host=1.0.0 guest=2.0.0)"]);

        // Non-exempt mod still rejected and reported accurately.
        let guest_extra_non_exempt = p(&["multiplayer@1.1.0", "larger_zoom_out@1.0.0", "nexerelin@0.11"], "0.98.5a-RC10", "1.1.0");
        assert!(profiles_differ(&host, &guest_extra_non_exempt));
        let desc = describe_mismatch(&host, &guest_extra_non_exempt);
        assert!(desc.contains("nexerelin") && !desc.contains("larger_zoom_out"), "desc={desc}");
    }

    #[test]
    fn guest_cannot_exempt_its_own_mods() {
        let host = p(&["multiplayer@1.1.0"], "0.98.5a-RC10", "1.1.0");
        let rogue_guest = p(&["multiplayer@1.1.0", "larger_zoom_out@1.0.0"], "0.98.5a-RC10", "1.1.0")
            .with_cosmetic_mods(Some(vec!["larger_zoom_out".into()]));
        assert!(profiles_differ(&host, &rogue_guest));
        assert!(exempted_differences(&host, &rogue_guest).is_empty());
    }

    #[test]
    fn multiplayer_and_versions_cannot_be_exempted() {
        let host = p(&["multiplayer@1.1.0"], "0.98.5a-RC10", "1.1.0")
            .with_cosmetic_mods(Some(vec!["multiplayer".into(), "MULTIPLAYER".into(), "larger_zoom_out".into()]));
        assert_eq!(host.cosmetic_mods, vec!["larger_zoom_out"]);
        assert!(profiles_differ(&host, &p(&["multiplayer@1.0.0"], "0.98.5a-RC10", "1.1.0")));
        assert!(profiles_differ(&host, &p(&["multiplayer@1.1.0"], "0.98.5a-RC8", "1.1.0")));
        assert!(profiles_differ(&host, &p(&["multiplayer@1.1.0"], "0.98.5a-RC10", "1.0.0")));
    }

    #[test]
    fn cosmetic_mods_are_validated_and_bounded() {
        let mut raw: Vec<String> = (0..100).map(|i| format!("mod_{i:03}")).collect();
        raw.push("bad@ver".into());
        raw.push("bad;semi".into());
        raw.push("bad,comma".into());
        raw.push("bad\nctrl".into());
        raw.push(" ".into());
        raw.push("x".repeat(200));
        raw.push("multiplayer".into());
        let norm = normalize_cosmetic_mods(&raw);
        assert_eq!(norm.len(), MAX_COSMETIC_MODS);
        assert!(!norm.iter().any(|m| m.contains('@') || m.contains(';') || m == "multiplayer"));
    }
}

