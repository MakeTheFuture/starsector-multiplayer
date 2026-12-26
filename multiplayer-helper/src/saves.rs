//! Starsector save folder discovery, safe zip packaging and extraction,
//! and the "continue" save preference.

use std::fs;
use std::io::{Cursor, Read, Write};
use std::path::{Component, Path, PathBuf};
use std::time::UNIX_EPOCH;

use anyhow::{Context, Result, anyhow, bail};
use serde::Serialize;
use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipArchive, ZipWriter};

/// Largest save archive accepted from a host (compressed bytes).
pub const MAX_ZIP_BYTES: u64 = 512 * 1024 * 1024;
/// Largest total unpacked size accepted (zip-bomb guard).
pub const MAX_UNPACKED_BYTES: u64 = 2 * 1024 * 1024 * 1024;
/// Largest number of entries accepted.
pub const MAX_ENTRIES: usize = 20_000;

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SaveInfo {
    pub name: String,
    /// Last modified time in milliseconds since the Unix epoch.
    pub last_modified: u64,
    /// Total size of all files in the folder, in bytes.
    pub size_bytes: u64,
    /// True when the folder holds campaign.xml or descriptor.xml.
    pub valid: bool,
    /// Captain name from descriptor.xml (or parsed from the folder name).
    pub character_name: String,
    /// In-game campaign clock timestamp (ms) from descriptor.xml, if present.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub game_date_timestamp: Option<i64>,
    /// UTC save date string from descriptor.xml, if present.
    pub save_date_utc: String,
    /// Difficulty from descriptor.xml, if present.
    pub difficulty: String,
    /// Game version from descriptor.xml, if present.
    pub game_version: String,
    /// Captain portrait path from descriptor.xml (e.g. graphics/portraits/portrait48.png).
    pub portrait: String,
    /// Number of ships in the player's fleet (parsed from campaign.xml, 0 if unknown).
    pub ship_count: u32,
    #[serde(default)]
    pub campaign_id: String,
}

#[derive(Debug, Default, PartialEq, Eq)]
struct DescriptorMeta {
    character_name: String,
    game_date_timestamp: Option<i64>,
    save_date_utc: String,
    difficulty: String,
    game_version: String,
    portrait: String,
    ship_count: u32,
    campaign_id: String,
}

fn extract_xml_tag(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}");
    let close = format!("</{tag}>");
    let start = xml.find(&open)?;
    let after = &xml[start + open.len()..];
    // Next char must be '>' or whitespace (avoid matching prefix tags).
    let first = after.chars().next()?;
    if first != '>' && !first.is_whitespace() {
        return None;
    }
    let gt = after.find('>')?;
    let body = &after[gt + 1..];
    let end = body.find(&close)?;
    Some(xml_unescape(body[..end].trim()))
}

fn fallback_character_name(folder: &str) -> String {
    let s = folder
        .strip_prefix("save_")
        .or_else(|| folder.strip_prefix("SAVE_"))
        .unwrap_or(folder);
    // Strip trailing .backup-<digits> if present
    let s = match s.find(".backup-") {
        Some(idx) => &s[..idx],
        None => s,
    };
    // Strip trailing _<long digits> (Starsector's random save id suffix)
    if let Some(pos) = s.rfind('_') {
        let suffix = &s[pos + 1..];
        if !suffix.is_empty() && suffix.chars().all(|c| c.is_ascii_digit()) {
            let head = &s[..pos];
            if !head.is_empty() {
                return head.to_string();
            }
        }
    }
    s.to_string()
}

fn read_descriptor_meta(save_dir: &Path, folder_name: &str) -> DescriptorMeta {
    let mut meta = DescriptorMeta::default();
    let desc_path = save_dir.join("descriptor.xml");
    if let Ok(xml) = fs::read_to_string(&desc_path) {
        if let Some(v) = extract_xml_tag(&xml, "characterName") {
            meta.character_name = v;
        }
        if let Some(gd) = extract_xml_tag(&xml, "gameDate") {
            if let Some(ts) = extract_xml_tag(&gd, "timestamp") {
                meta.game_date_timestamp = ts.parse::<i64>().ok();
            }
        } else if let Some(ts) = extract_xml_tag(&xml, "timestamp") {
            meta.game_date_timestamp = ts.parse::<i64>().ok();
        }
        if let Some(v) = extract_xml_tag(&xml, "saveDate") {
            meta.save_date_utc = v;
        }
        if let Some(v) = extract_xml_tag(&xml, "difficulty") {
            meta.difficulty = v;
        }
        if let Some(v) = extract_xml_tag(&xml, "gameVersion") {
            meta.game_version = v;
        }
        if let Some(v) = extract_xml_tag(&xml, "portraitName") {
            meta.portrait = v;
        }
    }
    if meta.character_name.is_empty() {
        meta.character_name = fallback_character_name(folder_name);
    }
    let (sc, cid) = inspect_campaign_xml(save_dir);
    meta.ship_count = sc;
    meta.campaign_id = cid;
    meta
}

/// Reads campaign.xml whether it is plain UTF-8 XML or gzip-compressed (Starsector default).
fn read_campaign_xml(save_dir: &Path) -> Option<String> {
    let bytes = fs::read(save_dir.join("campaign.xml")).ok()?;
    if bytes.len() >= 2 && bytes[0] == 0x1f && bytes[1] == 0x8b {
        use std::io::Read;
        let mut decoder = flate2::read::GzDecoder::new(&bytes[..]);
        let mut out = String::new();
        decoder.read_to_string(&mut out).ok()?;
        Some(out)
    } else {
        String::from_utf8(bytes).ok()
    }
}


/// Reads campaign.xml once (gzip or plain XML) and returns (player_ship_count, campaign_id).
fn inspect_campaign_xml(save_dir: &Path) -> (u32, String) {
    let Some(xml) = read_campaign_xml(save_dir) else {
        return (0, String::new());
    };
    let count = count_player_fleet_ships_from_xml(&xml);
    let cid = extract_campaign_id_from_xml(&xml);
    (count, cid)
}

fn extract_campaign_id_from_xml(xml: &str) -> String {
    if let Some(seed) = extract_xml_tag(xml, "seedString") {
        if !seed.is_empty() { return format!("cmp_{seed}"); }
    }
    if let Some(seed) = extract_xml_tag(xml, "seed") {
        if !seed.is_empty() { return format!("cmp_{seed}"); }
    }
    String::new()
}

/// Deletes a temporary joined-save folder if campaign.xml was never modified after download
/// (i.e. the guest never pressed Save or Save & Exit). Returns true if deleted.
pub fn delete_temp_save_if_unmodified(save_dir: &Path, downloaded_mtime: std::time::SystemTime) -> bool {
    let camp = save_dir.join("campaign.xml");
    let Ok(meta) = fs::metadata(&camp) else { return false; };
    let Ok(cur_mtime) = meta.modified() else { return false; };
    let modified_after_download = match cur_mtime.duration_since(downloaded_mtime) {
        Ok(d) => d.as_secs() > 2,
        Err(_) => false,
    };
    if modified_after_download {
        return false;
    }
    fs::remove_dir_all(save_dir).is_ok()
}

#[cfg(test)]
fn count_player_fleet_ships(save_dir: &Path) -> u32 {
    inspect_campaign_xml(save_dir).0
}

fn count_player_fleet_ships_from_xml(xml: &str) -> u32 {
    let marker = "<playerFleet ref=\"";
    let Some(i) = xml.find(marker) else { return 0 };
    let rest = &xml[i + marker.len()..];
    let Some(j) = rest.find('"') else { return 0 };
    let reference = &rest[..j];
    let start_pat = format!("<Flt z=\"{reference}\"");
    let Some(start) = xml.find(&start_pat) else { return 0 };
    let end = xml[start..].find("</Flt>").map(|e| start + e).unwrap_or(xml.len());
    let fleet = &xml[start..end];
    let cargo_start = fleet.find("<cargo ").or_else(|| fleet.find("<cargo>")).unwrap_or(fleet.len());
    let members = &fleet[..cargo_start];
    let mut count = 0u32;
    let mut pos = 0;
    while let Some(rel) = members[pos..].find("<FMmbr ") {
        let s = pos + rel;
        let tag_end = members[s..].find('>').map(|e| s + e).unwrap_or(members.len());
        let tag = &members[s..tag_end];
        if !tag.contains(" t=\"FIGHTER\"") && tag.contains(" sN=\"") {
            count += 1;
        }
        pos = tag_end + 1;
    }
    count
}

fn mtime_ms(path: &Path) -> u64 {
    fs::metadata(path)
        .and_then(|m| m.modified())
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn dir_size(path: &Path) -> u64 {
    let mut total = 0;
    if let Ok(rd) = fs::read_dir(path) {
        for e in rd.flatten() {
            let p = e.path();
            match fs::symlink_metadata(&p) {
                Ok(m) if m.is_dir() => total += dir_size(&p),
                Ok(m) if m.is_file() => total += m.len(),
                _ => {}
            }
        }
    }
    total
}

pub fn is_valid_save_dir(path: &Path) -> bool {
    path.join("campaign.xml").is_file() || path.join("descriptor.xml").is_file()
}

/// Lists save folders inside the saves directory, newest first.
pub fn list_saves(saves_dir: &Path) -> Vec<SaveInfo> {
    let mut out = Vec::new();
    let Ok(rd) = fs::read_dir(saves_dir) else {
        return out;
    };
    for e in rd.flatten() {
        let p = e.path();
        if !p.is_dir() {
            continue;
        }
        let name = e.file_name().to_string_lossy().to_string();
        if name.starts_with('.') {
            continue; // hidden folders and our own temporary folders
        }
        if name.contains(".backup-") {
            continue; // safety copies left by older Multiplayer Helper versions
        }
        let valid = is_valid_save_dir(&p);
        let meta = if valid {
            read_descriptor_meta(&p, &name)
        } else {
            DescriptorMeta::default()
        };
        out.push(SaveInfo {
            name,
            last_modified: mtime_ms(&p),
            size_bytes: dir_size(&p),
            valid,
            character_name: meta.character_name,
            game_date_timestamp: meta.game_date_timestamp,
            save_date_utc: meta.save_date_utc,
            difficulty: meta.difficulty,
            game_version: meta.game_version,
            portrait: meta.portrait,
            ship_count: meta.ship_count,
            campaign_id: meta.campaign_id,
        });
    }
    out.sort_by(|a, b| b.last_modified.cmp(&a.last_modified).then(a.name.cmp(&b.name)));
    out
}

/// A save folder name must be a single, plain path component.
pub fn check_save_name(name: &str) -> Result<()> {
    if name.is_empty() || name.len() > 200 {
        bail!("save name is empty or too long");
    }
    if name.contains(['/', '\\', ':', '\0']) || name.starts_with('.') {
        bail!("save name contains characters that are not allowed");
    }
    let mut comps = Path::new(name).components();
    match (comps.next(), comps.next()) {
        (Some(Component::Normal(_)), None) => Ok(()),
        _ => bail!("save name is not a plain folder name"),
    }
}

fn collect_files(root: &Path, dir: &Path, out: &mut Vec<PathBuf>) -> Result<()> {
    let mut entries: Vec<_> = fs::read_dir(dir)?.flatten().map(|e| e.path()).collect();
    entries.sort();
    for p in entries {
        let meta = fs::symlink_metadata(&p)?;
        if meta.file_type().is_symlink() {
            continue; // never follow links out of the save folder
        }
        if meta.is_dir() {
            collect_files(root, &p, out)?;
        } else if meta.is_file() {
            out.push(p.strip_prefix(root)?.to_path_buf());
        }
    }
    Ok(())
}

/// Packs a save folder into zip bytes. Entries are stored as `<saveName>/<file>`.
pub fn zip_save(saves_dir: &Path, save_name: &str) -> Result<Vec<u8>> {
    check_save_name(save_name)?;
    let dir = saves_dir.join(save_name);
    if !dir.is_dir() {
        bail!("save folder not found");
    }
    if !is_valid_save_dir(&dir) {
        bail!("folder is not a Starsector save");
    }
    let mut files = Vec::new();
    collect_files(&dir, &dir, &mut files)?;
    let mut w = ZipWriter::new(Cursor::new(Vec::new()));
    let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
    for rel in files {
        let name = format!("{}/{}", save_name, rel.to_string_lossy().replace('\\', "/"));
        w.start_file(name, opts)?;
        let data = fs::read(dir.join(&rel))?;
        w.write_all(&data)?;
    }
    Ok(w.finish()?.into_inner())
}

/// Checks one zip entry name and returns its safe relative path.
/// Rejects absolute paths, drive letters, backslashes and `..`.
pub fn safe_entry_path(name: &str) -> Result<PathBuf> {
    if name.is_empty() {
        bail!("empty entry name");
    }
    if name.contains('\0') || name.contains('\\') {
        bail!("unsafe entry name");
    }
    if name.starts_with('/') || name.chars().nth(1) == Some(':') {
        bail!("absolute entry path");
    }
    let mut out = PathBuf::new();
    for part in name.split('/') {
        if part.is_empty() || part == "." {
            continue;
        }
        if part == ".." {
            bail!("entry path escapes the save folder");
        }
        out.push(part);
    }
    if out.as_os_str().is_empty() {
        bail!("empty entry name");
    }
    Ok(out)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExtractOutcome {
    /// Folder name the save was placed in (inside the saves directory).
    pub folder: String,
    /// If an older folder with the same name existed, it was moved here (kept as a backup).
    pub backup: Option<String>,
}

/// Name of the folder next to the saves folder that keeps safety copies of saves replaced by a join.
pub const BACKUP_DIR_NAME: &str = "multiplayer-save-backups";
/// How many safety copies to keep in total (oldest removed first).
pub const MAX_SAVE_BACKUPS: usize = 3;

/// Folder that keeps safety copies: a sibling of the saves folder, so the saves folder itself
/// never collects backup folders that would clutter the game's save lists.
pub fn backup_dir_for(saves_dir: &Path) -> PathBuf {
    let abs = if saves_dir.is_absolute() {
        saves_dir.to_path_buf()
    } else {
        std::env::current_dir().map(|c| c.join(saves_dir)).unwrap_or_else(|_| saves_dir.to_path_buf())
    };
    let trimmed: PathBuf = abs.components().collect();
    match trimmed.parent() {
        Some(p) if !p.as_os_str().is_empty() => p.join(BACKUP_DIR_NAME),
        _ => std::env::temp_dir().join(BACKUP_DIR_NAME),
    }
}

fn unique_backup_name(backup_dir: &Path, base: &str) -> String {
    let stamp = std::time::SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let mut candidate = format!("{base}.backup-{stamp}");
    let mut n = 1;
    while backup_dir.join(&candidate).exists() {
        candidate = format!("{base}.backup-{stamp}-{n}");
        n += 1;
    }
    candidate
}

/// Keeps only the newest MAX_SAVE_BACKUPS safety copies.
fn prune_backups(backup_dir: &Path) {
    let Ok(rd) = fs::read_dir(backup_dir) else { return };
    let mut dirs: Vec<(u64, PathBuf)> = rd
        .flatten()
        .map(|e| e.path())
        .filter(|p| p.is_dir() && p.file_name().map(|n| n.to_string_lossy().contains(".backup-")).unwrap_or(false))
        .map(|p| (mtime_ms(&p), p))
        .collect();
    if dirs.len() <= MAX_SAVE_BACKUPS {
        return;
    }
    dirs.sort_by(|a, b| b.0.cmp(&a.0).then(b.1.cmp(&a.1)));
    for (_, p) in dirs.into_iter().skip(MAX_SAVE_BACKUPS) {
        let _ = fs::remove_dir_all(&p);
    }
}

/// Moves a folder, copying and removing when a plain rename is not possible (for example across drives).
fn move_dir(from: &Path, to: &Path) -> std::io::Result<()> {
    if fs::rename(from, to).is_ok() {
        return Ok(());
    }
    copy_dir(from, to)?;
    fs::remove_dir_all(from)
}

fn copy_dir(from: &Path, to: &Path) -> std::io::Result<()> {
    fs::create_dir_all(to)?;
    for e in fs::read_dir(from)? {
        let e = e?;
        let t = to.join(e.file_name());
        let m = fs::symlink_metadata(e.path())?;
        if m.is_dir() {
            copy_dir(&e.path(), &t)?;
        } else if m.is_file() {
            fs::copy(e.path(), &t)?;
        }
    }
    Ok(())
}

/// Safely extracts a zipped save into `saves_dir`.
///
/// The archive is unpacked into a hidden temporary folder first and only moved into
/// place when everything succeeded. If a folder with the same name already exists it is
/// moved into the `multiplayer-save-backups` folder next to the saves folder instead of
/// being overwritten, so no backup folder is ever left inside the saves folder.
pub fn extract_save_zip(
    zip_bytes: &[u8],
    saves_dir: &Path,
    fallback_name: &str,
) -> Result<ExtractOutcome> {
    if zip_bytes.len() as u64 > MAX_ZIP_BYTES {
        bail!("save archive is too large");
    }
    let mut archive = ZipArchive::new(Cursor::new(zip_bytes)).context("not a valid save archive")?;
    if archive.len() > MAX_ENTRIES {
        bail!("save archive has too many files");
    }
    fs::create_dir_all(saves_dir)?;

    // Validate every entry first and find the top-level folder.
    let mut paths = Vec::with_capacity(archive.len());
    let mut top: Option<String> = None;
    let mut unpacked: u64 = 0;
    for i in 0..archive.len() {
        let f = archive.by_index(i)?;
        if let Some(mode) = f.unix_mode()
            && mode & 0o170000 == 0o120000
        {
            bail!("save archive contains a link");
        }
        let rel = safe_entry_path(f.name())?;
        unpacked = unpacked.saturating_add(f.size());
        if unpacked > MAX_UNPACKED_BYTES {
            bail!("save archive is too large when unpacked");
        }
        let first = rel
            .components()
            .next()
            .and_then(|c| match c {
                Component::Normal(s) => Some(s.to_string_lossy().to_string()),
                _ => None,
            })
            .ok_or_else(|| anyhow!("unsafe entry path"))?;
        match &top {
            None => top = Some(first),
            Some(t) if *t == first => {}
            Some(_) => top = Some(String::new()), // several top-level items: flat archive
        }
        paths.push((rel, f.is_dir()));
    }
    if paths.is_empty() {
        bail!("save archive is empty");
    }

    let tmp = saves_dir.join(format!(
        ".coop-incoming-{}",
        hex::encode(rand::random::<[u8; 8]>())
    ));
    fs::create_dir_all(&tmp)?;
    let result = (|| -> Result<ExtractOutcome> {
        for (i, (rel, is_dir)) in paths.iter().enumerate() {
            let dest = tmp.join(rel);
            if *is_dir {
                fs::create_dir_all(&dest)?;
                continue;
            }
            if let Some(parent) = dest.parent() {
                fs::create_dir_all(parent)?;
            }
            let mut f = archive.by_index(i)?;
            let mut data = Vec::new();
            (&mut f).take(MAX_UNPACKED_BYTES).read_to_end(&mut data)?;
            fs::write(&dest, data)?;
        }

        let (content_root, folder) = match top {
            Some(t) if !t.is_empty() && tmp.join(&t).is_dir() => (tmp.join(&t), t),
            _ => {
                check_save_name(fallback_name)?;
                (tmp.clone(), fallback_name.to_string())
            }
        };
        check_save_name(&folder)?;
        if !is_valid_save_dir(&content_root) {
            bail!("the copied files are not a Starsector save");
        }

        let target = saves_dir.join(&folder);
        let mut backup = None;
        if target.exists() {
            let bdir = backup_dir_for(saves_dir);
            fs::create_dir_all(&bdir).context("could not set aside the older save")?;
            let b = unique_backup_name(&bdir, &folder);
            move_dir(&target, &bdir.join(&b)).context("could not set aside the older save")?;
            prune_backups(&bdir);
            backup = Some(b);
        }
        fs::rename(&content_root, &target)?;
        Ok(ExtractOutcome { folder, backup })
    })();
    if tmp.exists() {
        let _ = fs::remove_dir_all(&tmp);
    }
    result
}

// ---------------------------------------------------------------------------
// "continue" preference
// ---------------------------------------------------------------------------

fn xml_escape(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
}

fn xml_unescape(s: &str) -> String {
    s.replace("&quot;", "\"")
        .replace("&gt;", ">")
        .replace("&lt;", "<")
        .replace("&amp;", "&")
}

/// Reads the `continue` entry from a Java preferences XML file.
pub fn read_continue_pref(prefs_xml: &Path) -> Option<String> {
    let text = fs::read_to_string(prefs_xml).ok()?;
    let key = "key=\"continue\"";
    let idx = text.find(key)?;
    let rest = &text[idx + key.len()..];
    let v = rest.find("value=\"")? + "value=\"".len();
    let end = rest[v..].find('"')?;
    Some(xml_unescape(&rest[v..v + end]))
}

/// Sets the `continue` entry in a Java preferences XML file (adding it if missing),
/// keeping a copy of the previous file as `prefs.xml.coop-backup`.
pub fn write_continue_pref(prefs_xml: &Path, value: &str) -> Result<()> {
    let text = fs::read_to_string(prefs_xml).context("preferences file not found")?;
    let escaped = xml_escape(value);
    let key = "key=\"continue\"";
    let new_text = if let Some(idx) = text.find(key) {
        let after = idx + key.len();
        let rest = &text[after..];
        let v = rest
            .find("value=\"")
            .ok_or_else(|| anyhow!("unexpected preferences format"))?
            + "value=\"".len();
        let end = rest[v..]
            .find('"')
            .ok_or_else(|| anyhow!("unexpected preferences format"))?;
        format!("{}{}{}", &text[..after + v], escaped, &rest[v + end..])
    } else if let Some(close) = text.rfind("</map>") {
        format!(
            "{}  <entry key=\"continue\" value=\"{}\"/>\n{}",
            &text[..close],
            escaped,
            &text[close..]
        )
    } else {
        bail!("unexpected preferences format");
    };
    let backup = prefs_xml.with_extension("xml.coop-backup");
    fs::copy(prefs_xml, backup)?;
    let tmp = prefs_xml.with_extension("xml.coop-tmp");
    fs::write(&tmp, new_text)?;
    fs::rename(&tmp, prefs_xml)?;
    Ok(())
}

/// Default Linux location of Starsector's preferences file.
pub fn default_linux_prefs_path() -> Option<PathBuf> {
    std::env::var_os("HOME")
        .map(|h| PathBuf::from(h).join(".java/.userPrefs/com/fs/starfarer/prefs.xml"))
}

/// Points Starsector's "Continue" at the given save folder.
/// Returns Ok(true) when updated, Ok(false) when no preferences store was found.
pub fn set_continue_save(folder: &str, prefs_override: Option<&Path>) -> Result<bool> {
    check_save_name(folder)?;
    let value = format!("./saves/{folder}");
    #[cfg(windows)]
    {
        if prefs_override.is_none() {
            return windows_prefs::set_continue(&value);
        }
    }
    let path = match prefs_override {
        Some(p) => p.to_path_buf(),
        None => match default_linux_prefs_path() {
            Some(p) => p,
            None => return Ok(false),
        },
    };
    if !path.is_file() {
        return Ok(false);
    }
    write_continue_pref(&path, &value)?;
    Ok(true)
}

/// Reads Starsector's current "Continue" choice (Linux/macOS preferences file, or the
/// Windows registry when no override file is given).
pub fn read_continue_save(prefs_override: Option<&Path>) -> Option<String> {
    #[cfg(windows)]
    {
        if prefs_override.is_none() {
            return windows_prefs::read_continue();
        }
    }
    let path = match prefs_override {
        Some(p) => p.to_path_buf(),
        None => default_linux_prefs_path()?,
    };
    read_continue_pref(&path)
}

/// True when a Continue value such as "./saves/save_X" or an absolute ".../saves/save_X"
/// names the given save folder.
pub fn continue_points_at(value: &str, folder: &str) -> bool {
    if folder.is_empty() {
        return false;
    }
    let v = value.trim().trim_end_matches(['/', '\\']).replace('\\', "/");
    v.rsplit('/').next() == Some(folder)
}

fn write_continue_value(value: &str, prefs_override: Option<&Path>) -> Result<bool> {
    #[cfg(windows)]
    {
        if prefs_override.is_none() {
            return windows_prefs::set_continue(value);
        }
    }
    let path = match prefs_override {
        Some(p) => p.to_path_buf(),
        None => match default_linux_prefs_path() {
            Some(p) => p,
            None => return Ok(false),
        },
    };
    if !path.is_file() {
        return Ok(false);
    }
    write_continue_pref(&path, value)?;
    Ok(true)
}

/// After a temporary joined save was deleted, moves Starsector's Continue choice off that
/// folder if it still points there: to the newest remaining valid save, or to an empty
/// value when no save is left. Returns the new Continue folder ("" when cleared), or
/// None when Continue did not point at the deleted save or could not be updated.
pub fn retarget_continue_after_delete(
    saves_dir: &Path,
    deleted_folder: &str,
    prefs_override: Option<&Path>,
) -> Option<String> {
    let current = read_continue_save(prefs_override)?;
    if !continue_points_at(&current, deleted_folder) {
        return None;
    }
    let next = list_saves(saves_dir)
        .into_iter()
        .find(|s| s.valid && s.name != deleted_folder && check_save_name(&s.name).is_ok() && s.name != "common")
        .map(|s| s.name)
        .unwrap_or_default();
    let value = if next.is_empty() { String::new() } else { format!("./saves/{next}") };
    match write_continue_value(&value, prefs_override) {
        Ok(true) => Some(next),
        _ => None,
    }
}

/// Windows stores Java preferences in the registry under
/// `HKCU\Software\JavaSoft\Prefs\com\fs\starfarer`. Ready for `cfg(windows)`.
#[cfg(windows)]
pub mod windows_prefs {
    use super::*;
    use std::process::Command;

    pub const REG_KEY: &str = r"HKCU\Software\JavaSoft\Prefs\com\fs\starfarer";

    pub fn read_continue() -> Option<String> {
        let out = Command::new("reg").args(["query", REG_KEY, "/v", "continue"]).output().ok()?;
        if !out.status.success() {
            return None;
        }
        let text = String::from_utf8_lossy(&out.stdout);
        for line in text.lines() {
            let t = line.trim();
            if t.starts_with("continue") {
                if let Some(i) = t.find("REG_SZ") {
                    return Some(t[i + "REG_SZ".len()..].trim().to_string());
                }
            }
        }
        None
    }

    pub fn set_continue(value: &str) -> Result<bool> {
        let status = Command::new("reg")
            .args(["add", REG_KEY, "/v", "continue", "/t", "REG_SZ", "/d", value, "/f"])
            .status();
        match status {
            Ok(s) if s.success() => Ok(true),
            Ok(_) => Ok(false),
            Err(e) => Err(e.into()),
        }
    }
}


// ---------------------------------------------------------------------------
// 0.9.0: make a save the newest one, so Starsector's Continue button loads it
// ---------------------------------------------------------------------------

/// Opens a file or folder so its modification time can be changed.
fn open_for_time_change(path: &Path) -> std::io::Result<fs::File> {
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        const FILE_FLAG_BACKUP_SEMANTICS: u32 = 0x0200_0000;
        const FILE_WRITE_ATTRIBUTES: u32 = 0x0100;
        // Windows SetFileTime requires FILE_WRITE_ATTRIBUTES (0x0100), plus FILE_FLAG_BACKUP_SEMANTICS for folders.
        fs::OpenOptions::new()
            .access_mode(FILE_WRITE_ATTRIBUTES)
            .custom_flags(FILE_FLAG_BACKUP_SEMANTICS)
            .open(path)
    }
    #[cfg(not(windows))]
    {
        fs::File::open(path)
    }
}

fn set_mtime(path: &Path, when: std::time::SystemTime) -> std::io::Result<()> {
    // On Windows, if a directory handle still denies attribute writes (e.g. antivirus/indexer lock),
    // touching the files inside already suffices for Starsector save loading, so ignore dir-only errors.
    match open_for_time_change(path).and_then(|f| f.set_modified(when)) {
        Ok(()) => Ok(()),
        Err(e) if cfg!(windows) && path.is_dir() => {
            tracing::debug!("skipping Windows folder mtime bump for {}: {e}", path.display());
            Ok(())
        }
        Err(e) => Err(e),
    }
}

/// Marks saves/<save_name>/ as the most recently changed save.
///
/// Starsector's Continue button loads the save that was changed most recently.
/// This sets the modification time of descriptor.xml, campaign.xml and the save
/// folder itself to the current time, so Continue opens exactly this save.
/// Missing descriptor/campaign files are skipped; the folder must exist.
pub fn bump_save_mtime(saves_dir: &Path, save_name: &str) -> Result<()> {
    check_save_name(save_name)?;
    let dir = saves_dir.join(save_name);
    if !dir.is_dir() {
        bail!("save folder not found");
    }
    let now = std::time::SystemTime::now();
    for file in ["descriptor.xml", "campaign.xml"] {
        let p = dir.join(file);
        if p.is_file() {
            set_mtime(&p, now).with_context(|| format!("could not update {file}"))?;
        }
    }
    // Set the folder time last, so the folder itself is at least as new as its files.
    set_mtime(&dir, std::time::SystemTime::now()).context("could not update the save folder")?;
    Ok(())
}


#[cfg(test)]
mod metadata_tests {
    use super::*;

    #[test]
    fn parses_descriptor_xml_metadata() {
        let dir = std::env::temp_dir().join(format!("coop_save_meta_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        fs::write(
            dir.join("descriptor.xml"),
            r#"<?xml version="1.0" ?>
<SaveGameData z="1">
<portraitName>graphics/portraits/portrait48.png</portraitName>
<characterName>Pheonix &amp; Crew</characterName>
<gameVersion>0.98.5a-RC10</gameVersion>
<difficulty>easy</difficulty>
<gameDate z="2">
<secondsPerDay>10.0</secondsPerDay>
<timestamp>-55661230942000</timestamp>
</gameDate>
<saveDate z="3">2026-12-21 14:39:46.996 UTC</saveDate>
</SaveGameData>"#,
        )
        .unwrap();

        let meta = read_descriptor_meta(&dir, "save_PheonixTest_4379156858274197139");
        assert_eq!(meta.character_name, "Pheonix & Crew");
        assert_eq!(meta.game_date_timestamp, Some(-55661230942000));
        assert_eq!(meta.save_date_utc, "2026-12-21 14:39:46.996 UTC");
        assert_eq!(meta.difficulty, "easy");
        assert_eq!(meta.game_version, "0.98.5a-RC10");
        assert_eq!(meta.portrait, "graphics/portraits/portrait48.png");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn fallback_character_name_strips_prefix_and_digits() {
        assert_eq!(
            fallback_character_name("save_PheonixTest_4379156858274197139"),
            "PheonixTest"
        );
        assert_eq!(
            fallback_character_name("save_PheonixTest_4379156858274197139.backup-1797954262"),
            "PheonixTest"
        );
        assert_eq!(fallback_character_name("save_Test_123"), "Test");
    }

    #[test]
    fn counts_player_fleet_ships_excluding_fighters() {
        let dir = std::env::temp_dir().join(format!("coop_ship_cnt_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        fs::write(
            dir.join("campaign.xml"),
            r#"<c><playerFleet ref="99"></playerFleet>
<Flt z="99"><fD z="100"><m z="101">
<FMmbr z="1" sN="ISS Alpha" t="SHIP"></FMmbr>
<FMmbr z="2" sN="ISS Beta" t="SHIP"></FMmbr>
<FMmbr z="3" sN="Wing" t="FIGHTER"></FMmbr>
</m><cargo z="102"></cargo></fD></Flt></c>"#,
        )
        .unwrap();
        assert_eq!(count_player_fleet_ships(&dir), 2);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn gzip_campaign_xml_counts_ships_and_extracts_campaign_id() {
        use flate2::write::GzEncoder;
        use flate2::Compression;
        use std::io::Write;
        let dir = std::env::temp_dir().join(format!("mp_gz_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let xml = r#"<Campaign><seedString>MN-123456</seedString><playerFleet ref="9"/><Flt z="9"><FMmbr id="a" sN="ISS Alpha"/><FMmbr id="b" sN="ISS Beta"/><FMmbr id="c" t="FIGHTER"/><cargo/></Flt></Campaign>"#;
        let mut enc = GzEncoder::new(Vec::new(), Compression::default());
        enc.write_all(xml.as_bytes()).unwrap();
        fs::write(dir.join("campaign.xml"), enc.finish().unwrap()).unwrap();
        let (ships, cid) = inspect_campaign_xml(&dir);
        assert_eq!(ships, 2);
        assert_eq!(cid, "cmp_MN-123456");
        let mtime = fs::metadata(dir.join("campaign.xml")).unwrap().modified().unwrap();
        assert!(delete_temp_save_if_unmodified(&dir, mtime));
        assert!(!dir.exists());
    }
}
