//! 0.5.0 local services for the game: copy the room code to the clipboard,
//! read a fleet from one of this computer's saves, and keep each Guest's fleet
//! for a room so rejoining or recovering from a crash brings it back.

use std::path::{Path, PathBuf};

use anyhow::{Result, bail};
use serde_json::{Value, json};

const MAX_CLIPBOARD_CHARS: usize = 4096;
const MAX_FLEET_CHARS: usize = 512 * 1024;

/// Copies text to the operating system clipboard.
pub fn copy_to_clipboard(text: &str) -> Result<()> {
    if text.chars().count() > MAX_CLIPBOARD_CHARS {
        bail!("text too long");
    }
    #[cfg(windows)]
    {
        use std::io::Write;
        use std::os::windows::process::CommandExt;
        // clip.exe reads UTF-16LE when the input starts with a BOM.
        let mut data: Vec<u8> = vec![0xFF, 0xFE];
        for u in text.encode_utf16() {
            data.extend_from_slice(&u.to_le_bytes());
        }
        let mut child = std::process::Command::new("clip")
            .creation_flags(0x0800_0000) // CREATE_NO_WINDOW
            .stdin(std::process::Stdio::piped())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .spawn()?;
        if let Some(mut stdin) = child.stdin.take() {
            stdin.write_all(&data)?;
        }
        let status = child.wait()?;
        if !status.success() {
            bail!("clip failed");
        }
        Ok(())
    }
    #[cfg(not(windows))]
    {
        use std::io::Write;
        let candidates: [(&str, &[&str]); 3] = [
            ("wl-copy", &[]),
            ("xclip", &["-selection", "clipboard"]),
            ("xsel", &["--clipboard", "--input"]),
        ];
        for (cmd, args) in candidates {
            let child = std::process::Command::new(cmd)
                .args(args)
                .stdin(std::process::Stdio::piped())
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null())
                .spawn();
            if let Ok(mut child) = child {
                if let Some(mut stdin) = child.stdin.take() {
                    stdin.write_all(text.as_bytes())?;
                }
                if child.wait().map(|s| s.success()).unwrap_or(false) {
                    return Ok(());
                }
            }
        }
        bail!("no clipboard tool available");
    }
}

fn safe_key(key: &str) -> Result<String> {
    let k: String = key
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
        .take(80)
        .collect();
    if k.is_empty() {
        bail!("missing key");
    }
    Ok(k)
}

/// Folder that keeps Guest fleets inside Starsector's vanilla saves/common/Multiplayer/ tree.
pub fn fleet_store_dir(_identity_file: Option<&Path>, saves_dir: &Path) -> PathBuf {
    saves_dir.join("common").join("Multiplayer").join("guest-fleets")
}

/// Legacy pre-1.1.0 guest-fleets folder next to the helper identity file (fallback read only).
pub fn legacy_fleet_store_dir(identity_file: Option<&Path>) -> Option<PathBuf> {
    let id = identity_file?;
    let parent = id.parent()?;
    if parent.as_os_str().is_empty() {
        return None;
    }
    Some(parent.join("guest-fleets"))
}

/// Scopes a guest-fleet key with a short prefix of the helper's node id so multiple
/// windows on the same PC (each with its own identity key) never overwrite each other.
pub fn scoped_guest_key(node_id: &str, key: &str) -> String {
    let k = key.trim();
    if k.is_empty() {
        return String::new();
    }
    let prefix: String = node_id
        .chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .take(12)
        .collect();
    if prefix.is_empty() {
        k.to_string()
    } else {
        format!("{prefix}-{k}")
    }
}

pub fn store_guest_fleet(dir: &Path, key: &str, data: &str) -> Result<()> {
    if data.len() > MAX_FLEET_CHARS {
        bail!("fleet too large");
    }
    let key = safe_key(key)?;
    std::fs::create_dir_all(dir)?;
    let tmp = dir.join(format!("{key}.tmp"));
    std::fs::write(&tmp, data)?;
    std::fs::rename(&tmp, dir.join(format!("{key}.fleet")))?;
    Ok(())
}

pub fn load_guest_fleet(dir: &Path, key: &str) -> Option<String> {
    let key = safe_key(key).ok()?;
    std::fs::read_to_string(dir.join(format!("{key}.fleet"))).ok()
}

fn attr(tag: &str, name: &str) -> Option<String> {
    let pat = format!(" {name}=\"");
    let i = tag.find(&pat)? + pat.len();
    let j = tag[i..].find('"')? + i;
    Some(unescape(&tag[i..j]))
}

fn unescape(s: &str) -> String {
    s.replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
}

fn clean(s: &str) -> String {
    s.replace(['|', ';', ',', '\n', '\r'], " ").trim().to_string()
}

/// Reads the player fleet (ships with fitted weapons, cargo and credits) from a save's campaign file.
/// Output is a plain line format understood by the game mod:
///   credits=<n>
///   ship|<hullId>|<variantId>|<stock 0/1>|<name>|slot=weapon;slot=weapon|hullmod,hullmod|wing,wing
///   item|<type>|<id or special id:data>|<count>
pub fn import_save_path(saves_dir: &Path, save_name: &str) -> PathBuf {
    crate::saves::local_import_save_dir(saves_dir, save_name)
        .unwrap_or_else(|_| saves_dir.join(save_name))
        .join("campaign.xml")
}

pub fn read_fleet_from_save(saves_dir: &Path, save_name: &str) -> Result<String> {
    crate::saves::check_save_name(save_name)
        .map_err(|e| anyhow::anyhow!("invalid save name {save_name:?}: {e:#}"))?;
    let dir = crate::saves::local_import_save_dir(saves_dir, save_name)
        .map_err(|e| anyhow::anyhow!("save {save_name} ({}): {e:#}", saves_dir.join(save_name).display()))?;
    let path = dir.join("campaign.xml");
    let result = (|| -> Result<String> {
        let bytes = std::fs::read(&path)?;
        let xml = if bytes.starts_with(&[0x1f, 0x8b]) {
            crate::saves::decode_save_xml_bytes(&bytes, crate::saves::MAX_SAVE_XML_BYTES, "campaign.xml")?
        } else {
            String::from_utf8(bytes).map_err(|e| anyhow::anyhow!("campaign.xml is not valid UTF-8 text: {}", e.utf8_error()))?
        };
        parse_player_fleet(&xml)
    })();
    result.map_err(|e| anyhow::anyhow!("save {save_name} ({}): {e:#}", path.display()))
}

pub fn parse_player_fleet(xml: &str) -> Result<String> {
    if xml.trim().is_empty() {
        bail!("save file is empty");
    }
    let marker = "<playerFleet ref=\"";

    let i = xml.find(marker).ok_or_else(|| anyhow::anyhow!("no player fleet"))? + marker.len();
    let j = xml[i..].find('"').ok_or_else(|| anyhow::anyhow!("bad player fleet"))? + i;
    let reference = &xml[i..j];
    // Saves write the player fleet either as <Flt z="id" ...> or, when XStream records the
    // class on a generic element, as <fleet cl="Flt" z="id" ...>. Accept both.
    let candidates = [
        (format!("<Flt z=\"{reference}\""), "</Flt>"),
        (format!("<fleet cl=\"Flt\" z=\"{reference}\""), "</fleet>"),
    ];
    let (start, close_tag) = candidates
        .iter()
        .filter_map(|(pat, close)| xml.find(pat.as_str()).map(|i| (i, *close)))
        .min_by_key(|(i, _)| *i)
        .ok_or_else(|| anyhow::anyhow!("player fleet not found"))?;
    // Close at the end of the <Flt> element. Stopping at the first "</fD>" is wrong:
    // real saves contain "<fD ref=\"...\"></fD>" back-references inside the fleet members,
    // long before <cargo> (credits, fuel, supplies, crew, heavy machinery) is written.
    let end = xml[start..].find(close_tag).map(|e| start + e).unwrap_or(xml.len());
    let fleet = &xml[start..end];

    let mut out = String::new();
    // Ships
    let members_start = fleet.find("<m z=").or_else(|| fleet.find("<m>")).unwrap_or(0);
    let cargo_start = fleet.find("<cargo ").or_else(|| fleet.find("<cargo>")).unwrap_or(fleet.len());
    let members = &fleet[members_start.min(cargo_start)..cargo_start];
    let mut pos = 0;
    while let Some(rel) = members[pos..].find("<FMmbr ") {
        let s = pos + rel;
        let tag_end = members[s..].find('>').map(|e| s + e).unwrap_or(members.len());
        let tag = &members[s..tag_end];
        let body_end = members[tag_end..].find("</FMmbr>").map(|e| tag_end + e).unwrap_or(members.len());
        let body = &members[tag_end..body_end];
        pos = body_end.max(tag_end + 1);
        if attr(tag, "t").as_deref() == Some("FIGHTER") {
            continue;
        }
        let name = attr(tag, "sN").unwrap_or_default();
        let mut hull = String::new();
        let mut variant = String::new();
        let mut source = String::new();
        let mut vents: i32 = 0;
        let mut caps: i32 = 0;
        let mut weapons: Vec<String> = Vec::new();
        let mut hullmods: Vec<String> = Vec::new();
        let mut wings: Vec<String> = Vec::new();
        if let Some(vs) = body.find("<savedVariant ") {
            let ve = body[vs..].find('>').map(|e| vs + e).unwrap_or(body.len());
            let vtag = &body[vs..ve];
            hull = attr(vtag, "hId").unwrap_or_default();
            variant = attr(vtag, "hVId").unwrap_or_default();
            source = attr(vtag, "s").unwrap_or_default();
            vents = attr(vtag, "v").and_then(|x| x.parse::<i32>().ok()).unwrap_or(0).max(0);
            caps = attr(vtag, "c").and_then(|x| x.parse::<i32>().ok()).unwrap_or(0).max(0);
            let vend = body[ve..].find("</savedVariant>").map(|e| ve + e).unwrap_or(body.len());
            let vbody = &body[ve..vend];
            weapons = slot_pairs(vbody, "<wpn ");
            // Real Starsector saves use <hM>, <pM>, <sMods>, <sModdedBuiltIns>, <wng>.
            // Keep legacy <m> / <wings> / <permaMods> fallbacks for older fixtures.
            let mut smods: Vec<String> = tag_string_list(vbody, "sMods");
            for b in tag_string_list(vbody, "sModdedBuiltIns") {
                if !smods.contains(&b) {
                    smods.push(b);
                }
            }
            let mut pmods: Vec<String> = tag_string_list(vbody, "pM");
            if pmods.is_empty() {
                pmods = tag_string_list(vbody, "permaMods");
            }
            let mut all_mods: Vec<String> = tag_string_list(vbody, "hM");
            if all_mods.is_empty() {
                all_mods = tag_string_list(vbody, "m");
            }
            for s in &smods {
                hullmods.push(format!("s:{s}"));
            }
            for p in &pmods {
                if !smods.contains(p) {
                    hullmods.push(format!("p:{p}"));
                }
            }
            for m in &all_mods {
                if !smods.contains(m) && !pmods.contains(m) {
                    hullmods.push(m.clone());
                }
            }
            wings = tag_string_list(vbody, "wng");
            if wings.is_empty() {
                wings = tag_string_list(vbody, "wings");
            }
        }
        // Vanilla saves store stock ships only by variant ID (sid); savedVariant is written for refitted ships.
        let mut stock_by_id = false;
        if !body.contains("<savedVariant") {
            let sid = attr(tag, "sid").unwrap_or_default();
            if !sid.trim().is_empty() {
                variant = sid.trim().to_string();
                // The game resolves the actual hull from this stock variant.
                hull = variant.clone();
                stock_by_id = true;
            }
        }
        if hull.is_empty() {
            continue;
        }
        let stock = if stock_by_id {
            1
        } else if source == "REFIT" || vents > 0 || caps > 0 || !hullmods.is_empty() {
            0
        } else if source == "STOCK"
            || (!variant.is_empty() && !variant.chars().all(|c| c.is_ascii_digit() || c.is_ascii_lowercase()))
        {
            1
        } else {
            0
        };
        out.push_str(&format!(
            "ship|{}|{}|{}|{}|{}|{}|{}|{}|{}\n",
            clean(&hull),
            clean(&variant),
            stock,
            clean(&name),
            weapons.join(";"),
            hullmods.join(","),
            wings.join(","),
            vents,
            caps
        ));
    }

    // Cargo
    let mut credits = 0f64;
    if cargo_start < fleet.len() {
        let cend = fleet[cargo_start..].find("</cargo>").map(|e| cargo_start + e).unwrap_or(fleet.len());
        let cargo = &fleet[cargo_start..cend];
        let mut p = 0;
        while let Some(rel) = cargo[p..].find("<CIStack ") {
            let s = p + rel;
            let te = cargo[s..].find('>').map(|e| s + e).unwrap_or(cargo.len());
            let tag = &cargo[s..te];
            p = te + 1;
            if tag.ends_with('/') {
                continue;
            }
            let be = cargo[te..].find("</CIStack>").map(|e| te + e).unwrap_or(cargo.len());
            let body = &cargo[te..be];
            let kind = attr(tag, "t").unwrap_or_default();
            let size: f64 = attr(tag, "s").and_then(|v| v.parse().ok()).unwrap_or(0.0);
            if size <= 0.0 || kind == "NULL" {
                continue;
            }
            let id = if let Some(d) = body.find("<d ") {
                let ds = body[d..].find('>').map(|e| d + e + 1).unwrap_or(body.len());
                let de = body[ds..].find("</d>").map(|e| ds + e).unwrap_or(body.len());
                body[ds..de].trim().to_string()
            } else if let Some(d) = body.find("<d>") {
                let ds = d + 3;
                let de = body[ds..].find("</d>").map(|e| ds + e).unwrap_or(body.len());
                body[ds..de].trim().to_string()
            } else {
                String::new()
            };
            if kind == "SPECIAL" {
                // Special items: <d ...><id>..</id><data>..</data></d>
                let sid = between(body, "<id>", "</id>").unwrap_or_default();
                let data = between(body, "<data>", "</data>").unwrap_or_default();
                if sid.is_empty() {
                    continue;
                }
                out.push_str(&format!("item|SPECIAL|{}:{}|{}\n", clean(&sid), clean(&data), size));
                continue;
            }
            if id.is_empty() {
                continue;
            }
            out.push_str(&format!("item|{}|{}|{}\n", clean(&kind), clean(&id), size));
        }
        if let Some(c) = cargo.find("<c ").or_else(|| cargo.find("<c>")) {
            credits = between(&cargo[c..], "<value>", "</value>")
                .and_then(|v| v.trim().parse().ok())
                .unwrap_or(0.0);
        }
    }
    if !out.lines().any(|l| l.starts_with("ship|")) {
        let members = members.matches("<FMmbr ").count();
        bail!("player fleet has no importable ships ({members} fleet member entries checked)");
    }
    Ok(format!("credits={credits}\n{out}"))
}

fn between(s: &str, a: &str, b: &str) -> Option<String> {
    let i = s.find(a)? + a.len();
    let j = s[i..].find(b)? + i;
    Some(unescape(s[i..j].trim()))
}

fn slot_pairs(body: &str, start: &str) -> Vec<String> {
    let mut out = Vec::new();
    let Some(s) = body.find(start) else { return out };
    let Some(e) = body[s..].find("</wpn>").map(|e| s + e) else { return out };
    let sec = &body[s..e];
    let mut p = 0;
    while let Some(rel) = sec[p..].find("<e>") {
        let a = p + rel + 3;
        let b = sec[a..].find("</e>").map(|e| a + e).unwrap_or(sec.len());
        let pair = &sec[a..b];
        let strings = all_strings(pair);
        if strings.len() >= 2 {
            out.push(format!("{}={}", clean(&strings[0]), clean(&strings[1])));
        }
        p = b + 4;
    }
    out
}

fn tag_string_list(body: &str, tag: &str) -> Vec<String> {
    let open_plain = format!("<{tag}>");
    let open_attr = format!("<{tag} ");
    let close = format!("</{tag}>");
    let s = body.find(&open_plain).or_else(|| body.find(&open_attr));
    let Some(s) = s else { return Vec::new() };
    let Some(gt) = body[s..].find('>').map(|e| s + e) else { return Vec::new() };
    if body[s..gt].ends_with('/') {
        return Vec::new();
    }
    let Some(e) = body[gt..].find(&close).map(|e| gt + e) else { return Vec::new() };
    all_strings(&body[gt + 1..e])
        .into_iter()
        .map(|x| clean(&x))
        .filter(|x| !x.is_empty())
        .collect()
}

fn all_strings(s: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut p = 0;
    while let Some(rel) = s[p..].find("<st>") {
        let a = p + rel + 4;
        let b = s[a..].find("</st>").map(|e| a + e).unwrap_or(s.len());
        out.push(unescape(s[a..b].trim()));
        p = b + 5;
    }
    out
}

pub fn fleet_json(data: Option<String>) -> Value {
    match data {
        Some(d) => json!({ "ok": true, "found": true, "fleet": d }),
        None => json!({ "ok": true, "found": false, "fleet": "" }),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_player_fleet_ships_cargo_and_credits() {
        let xml = r#"<x><playerFleet ref="10"></playerFleet>
<Flt z="10" n="Player Fleet">
<fD z="11">
<m z="12">
<FMmbr z="13" sN="ISS A" t="SHIP">
<savedVariant z="14" hId="hammerhead" hVId="hammerhead_Support">
<wpn z="15">
<e>
<st>WS 001</st>
<st>lightmg</st>
</e>
</wpn>
<m>
<st>heavyarmor</st>
</m>
<wings></wings>
</savedVariant>
</FMmbr>
</m>
<cargo z="20">
<s>
<CIStack z="21" s="179.0" t="RESOURCES">
<d cl="st">supplies</d>
</CIStack>
<CIStack z="22" s="2.0" t="WEAPONS">
<d cl="st">railgun</d>
</CIStack>
</s>
<c z="23">
<value>48494.0</value>
</c>
</cargo>
</fD>
</Flt></x>"#;
        let out = parse_player_fleet(xml).unwrap();
        assert!(out.starts_with("credits=48494\n"), "{out}");
        assert!(out.contains("ship|hammerhead|hammerhead_Support|0|ISS A|WS 001=lightmg|heavyarmor||0|0"), "{out}");
        assert!(out.contains("item|RESOURCES|supplies|179"), "{out}");
        assert!(out.contains("item|WEAPONS|railgun|2"), "{out}");
    }

    #[test]
    fn runtime_dirs_live_under_saves_common_multiplayer() {
        let root = std::env::temp_dir().join(format!("mp-gb298-dirs-{}", std::process::id()));
        let saves = root.join("saves");
        let id_file = root.join("helper").join("identity.key");
        let fleets = fleet_store_dir(Some(&id_file), &saves);
        assert_eq!(fleets, saves.join("common").join("Multiplayer").join("guest-fleets"));
        assert_eq!(legacy_fleet_store_dir(Some(&id_file)), Some(root.join("helper").join("guest-fleets")));
        assert_eq!(
            crate::saves::backup_dir_for(&saves),
            saves.join("common").join("Multiplayer").join("save-backups")
        );
    }

    #[test]
    fn guest_fleet_store_round_trip_and_safe_keys() {
        let dir = std::env::temp_dir().join(format!("mp-guest-{}", std::process::id()));
        store_guest_fleet(&dir, "ROOM-1234/../x", "credits=5\n").unwrap();
        assert_eq!(load_guest_fleet(&dir, "ROOM-1234/../x").as_deref(), Some("credits=5\n"));
        assert!(load_guest_fleet(&dir, "other").is_none());
        assert!(store_guest_fleet(&dir, "///", "x").is_err());
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn keeps_cargo_and_credits_after_fleet_data_back_reference() {
        // Shaped like a real save: a "<fD ref=...></fD>" back-reference appears inside the
        // fleet members, and <cargo> comes after that "</fD>" but before "</Flt>".
        let xml = r#"<x><playerFleet ref="63431"></playerFleet>
<Flt z="63431" n="Player Fleet">
<fD z="63451" nP="ISS" nSf="player">
<m z="63452">
<FMmbr z="63488" sN="ISS Urania" t="SHIP">
<savedVariant z="63489" hId="drover" hVId="drover_Strike">
<wpn z="15">
<e>
<st>WS 001</st>
<st>lightmg</st>
</e>
</wpn>
</savedVariant>
<rT z="1"><m ref="63453"></m></rT>
<fD ref="63451"></fD>
</FMmbr>
</m>
</fD>
<cargo z="63569" uS="true">
<s z="63570">
<CIStack z="63571" s="3500.0" t="RESOURCES">
<d cl="st">crew</d>
</CIStack>
<CIStack z="63572" s="1000.0" t="RESOURCES">
<d cl="st">supplies</d>
</CIStack>
<CIStack z="63573" s="100.0" t="RESOURCES">
<d cl="st">heavy_machinery</d>
</CIStack>
<CIStack z="63574" s="1500.0" t="RESOURCES">
<d cl="st">fuel</d>
</CIStack>
</s>
<c z="63579">
<value>1048494.0</value>
</c>
</cargo>
<mD z="63584">-3495.2124|2974.4739</mD>
</Flt>
<Other z="1"><cargo><c><value>1.0</value></c></cargo></Other></x>"#;
        let out = parse_player_fleet(xml).unwrap();
        assert!(out.starts_with("credits=1048494\n"), "{out}");
        assert!(out.contains("ship|drover|drover_Strike|"), "{out}");
        assert!(out.contains("item|RESOURCES|crew|3500"), "{out}");
        assert!(out.contains("item|RESOURCES|supplies|1000"), "{out}");
        assert!(out.contains("item|RESOURCES|heavy_machinery|100"), "{out}");
        assert!(out.contains("item|RESOURCES|fuel|1500"), "{out}");
    }

    #[test]
    fn parses_real_starsector_vents_caps_smods_dmods_hullmods_and_wings() {
        let xml = r#"<x><playerFleet ref="63329"></playerFleet>
<Flt z="63329" n="Player Fleet">
<fD z="63349">
<m z="63350">
<FMmbr z="63351" sN="ISS Scrimshaw" t="SHIP">
<savedVariant z="63352" hId="hammerhead" v="20" c="4" hVId="946d" vDN="Support" s="REFIT">
<wpn z="63353">
<e><st>WS 001</st><st>heavymortar</st></e>
</wpn>
<wng z="63355"><st>broadsword_wing</st></wng>
<hM z="63369">
<st>comp_hull</st>
<st>reinforcedhull</st>
<st>hardened_subsystems</st>
</hM>
<pM z="63370">
<st>comp_hull</st>
<st>hardened_subsystems</st>
</pM>
<sMods z="63371">
<st>hardened_subsystems</st>
</sMods>
<sModdedBuiltIns z="63372"></sModdedBuiltIns>
</savedVariant>
</FMmbr>
</m>
<cargo z="63400"><c z="63401"><value>12000.0</value></c></cargo>
</fD>
</Flt></x>"#;
        let out = parse_player_fleet(xml).unwrap();
        assert!(out.contains("credits=12000
"), "{out}");
        assert!(
            out.contains("ship|hammerhead|946d|0|ISS Scrimshaw|WS 001=heavymortar|s:hardened_subsystems,p:comp_hull,reinforcedhull|broadsword_wing|20|4"),
            "{out}"
        );
    }

    #[test]
    fn reads_player_fleet_written_as_generic_fleet_element() {
        // Some saves record the player fleet as <fleet cl="Flt" z="..."> instead of <Flt z="...">,
        // and contain a nested <fleet ref="..."></fleet> back-reference before the closing tag.
        let xml = r#"<x><playerFleet ref="12145"></playerFleet>
<fleet cl="Flt" z="12145" sS="930.0" n="Player Fleet">
<fD z="11">
<m z="12">
<FMmbr z="13" sN="ISS A" t="SHIP">
<savedVariant z="14" hId="hammerhead" hVId="hammerhead_Support">
</savedVariant>
</FMmbr>
</m>
<cargo z="20">
<s>
<CIStack z="21" s="42.0" t="RESOURCES">
<d cl="st">supplies</d>
</CIStack>
</s>
<c z="23">
<value>1000.0</value>
</c>
</cargo>
</fD>
<fV z="24">
<fleet ref="12145"></fleet>
</fV>
</fleet></x>"#;
        let out = parse_player_fleet(xml).unwrap();
        assert!(out.starts_with("credits=1000\n"), "{out}");
        assert!(out.contains("ship|hammerhead|hammerhead_Support|"), "{out}");
        assert!(out.contains("item|RESOURCES|supplies|42"), "{out}");
    }
}
