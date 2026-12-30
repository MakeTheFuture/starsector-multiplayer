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
/// Largest number of entries accepted. A real save holds only `campaign.xml`,
/// `descriptor.xml` and their `.bak` copies (plus at most one folder entry).
pub const MAX_ENTRIES: usize = 8;
/// Largest decompressed `campaign.xml` / `descriptor.xml` accepted (gzip-bomb guard).
pub const MAX_SAVE_XML_BYTES: u64 = 256 * 1024 * 1024;
/// The only file names a shared save archive may contain.
pub const SAVE_FILE_ALLOWLIST: [&str; 4] =
    ["campaign.xml", "descriptor.xml", "campaign.xml.bak", "descriptor.xml.bak"];
/// Streaming copy chunk size.
const COPY_CHUNK: usize = 64 * 1024;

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
    /// Only returned to join verification; normal save lists hide downloaded Host saves.
    #[serde(skip_serializing_if = "std::ops::Not::not", default)]
    pub temporary_host_save: bool,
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

/// Reads at most `cap` decompressed bytes, failing when there is more.
fn read_capped<R: Read>(reader: R, cap: u64, what: &str) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    reader.take(cap.saturating_add(1)).read_to_end(&mut out)?;
    if out.len() as u64 > cap {
        crate::diag::rejection("save-xml-size", &format!("{what} decompresses past the cap of {cap} bytes"));
        bail!("{what} is too large when decompressed");
    }
    crate::diag::high_watermark(what, out.len() as u64, cap);
    Ok(out)
}

/// Decodes save XML bytes (plain UTF-8 or gzip) with a hard decompressed-size cap.
pub fn decode_save_xml_bytes(bytes: &[u8], cap: u64, what: &str) -> Result<String> {
    let raw = if bytes.len() >= 2 && bytes[0] == 0x1f && bytes[1] == 0x8b {
        read_capped(flate2::read::GzDecoder::new(bytes), cap, what)?
    } else {
        if bytes.len() as u64 > cap {
            crate::diag::rejection("save-xml-size", &format!("{what} is {} bytes, cap {cap}", bytes.len()));
            bail!("{what} is too large");
        }
        bytes.to_vec()
    };
    String::from_utf8(raw).map_err(|_| anyhow!("{what} is not valid UTF-8 text"))
}

/// Reads campaign.xml whether it is plain UTF-8 XML or gzip-compressed (Starsector default).
/// Gzip decompression is capped at [`MAX_SAVE_XML_BYTES`].
fn read_campaign_xml(save_dir: &Path) -> Option<String> {
    let path = save_dir.join("campaign.xml");
    let meta = fs::metadata(&path).ok()?;
    if meta.len() > MAX_SAVE_XML_BYTES {
        return None;
    }
    let bytes = fs::read(&path).ok()?;
    decode_save_xml_bytes(&bytes, MAX_SAVE_XML_BYTES, "campaign.xml").ok()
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

pub fn joined_save_was_modified(save_dir: &Path, downloaded_mtime: std::time::SystemTime) -> bool {
    let Ok(cur_mtime) = fs::metadata(save_dir.join("campaign.xml")).and_then(|m| m.modified()) else { return false; };
    match cur_mtime.duration_since(downloaded_mtime) {
        Ok(d) => d.as_secs() > 2,
        Err(_) => false,
    }
}

/// Deletes a temporary joined-save folder if campaign.xml was never modified after download
/// (i.e. the guest never pressed Save or Save & Exit). Returns true if deleted.
pub fn delete_temp_save_if_unmodified(save_dir: &Path, downloaded_mtime: std::time::SystemTime) -> bool {
    let camp = save_dir.join("campaign.xml");
    if fs::metadata(&camp).is_err() { return false; }
    if joined_save_was_modified(save_dir, downloaded_mtime) {
        return false;
    }
    fs::remove_dir_all(save_dir).is_ok()
}

/// Restores a previously backed-up save from `saves/common/Multiplayer/save-backups/<backup_name>`
/// back into `saves_dir/<folder>` if the destination does not already exist.
/// Returns `Ok(true)` if restored, `Ok(false)` if skipped (target exists or backup missing).
pub fn restore_backup_save(saves_dir: &Path, folder: &str, backup_name: &str) -> Result<bool> {
    check_save_name(folder)?;
    if backup_name.is_empty()
        || backup_name.contains('/')
        || backup_name.contains('\\')
        || backup_name.contains("..")
    {
        bail!("invalid backup folder name");
    }
    let target = saves_dir.join(folder);
    if target.exists() {
        return Ok(false);
    }
    let backup_path = backup_dir_for(saves_dir).join(backup_name);
    if !backup_path.is_dir() {
        return Ok(false);
    }
    fs::create_dir_all(saves_dir)?;
    move_dir(&backup_path, &target).context("could not restore backed-up save")?;
    Ok(true)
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

/// Written locally by the helper into a downloaded Host save. Host archives cannot contain this file.
pub const TEMP_HOST_SAVE_MARKER: &str = ".multiplayer-temporary-host-save";

pub fn is_temporary_host_save(save_dir: &Path) -> bool {
    let legacy = save_dir.file_name().map(|n| n.to_string_lossy().starts_with("mp_join_")).unwrap_or(false);
    // SECURITY-SIGNED-OFF: 2026-12-30 joins only the fixed marker file name onto an existing save directory
    legacy || fs::symlink_metadata(save_dir.join(TEMP_HOST_SAVE_MARKER)).is_ok()
}

/// The guest's own save that a downloaded Host save set aside, if there was one.
fn read_marker_bounded(marker: &Path) -> Option<String> {
    let meta = fs::symlink_metadata(marker).ok()?;
    if !meta.is_file() || meta.len() > 1024 {
        return None;
    }
    let mut out = String::new();
    use std::io::Read;
    fs::File::open(marker).ok()?.take(1024).read_to_string(&mut out).ok()?;
    Some(out)
}

fn original_local_backup(saves_dir: &Path, save_dir: &Path) -> Option<String> {
    let marker = save_dir.join(TEMP_HOST_SAVE_MARKER);
    let name = read_marker_bounded(&marker)?;
    if name.is_empty() || name == "." || name == ".." || name.contains(['/', '\\', ':', '\0']) {
        return None;
    }
    let backup = backup_dir_for(saves_dir).join(&name);
    let meta = fs::symlink_metadata(&backup).ok()?;
    if !meta.is_dir() || is_temporary_host_save(&backup) {
        return None;
    }
    Some(name)
}

/// Resolves a save folder to the player's own save, never to a downloaded Host session copy.
pub fn local_import_save_dir(saves_dir: &Path, save_name: &str) -> Result<PathBuf> {
    check_save_name(save_name)?;
    // SECURITY-SIGNED-OFF: 2026-12-30 save_name is checked by check_save_name on the previous line
    let dir = saves_dir.join(save_name);
    if !is_temporary_host_save(&dir) {
        return Ok(dir);
    }
    if let Some(b) = original_local_backup(saves_dir, &dir) {
        return Ok(backup_dir_for(saves_dir).join(b));
    }
    bail!("this is a temporary copy of the Host's save for the current multiplayer session")
}

/// Keeps a downloaded save as a normal local save after the player saved it themselves.
pub fn keep_modified_joined_save(save_dir: &Path) -> Result<()> {
    // SECURITY-SIGNED-OFF: 2026-12-30 joins only the fixed marker file name onto the session save directory
    let marker = save_dir.join(TEMP_HOST_SAVE_MARKER);
    match fs::remove_file(&marker) {
        Ok(()) => Ok(()),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e).with_context(|| format!("could not remove {}", marker.display())),
    }
}

/// Lists save folders inside the saves directory, newest first.
pub fn list_saves(saves_dir: &Path) -> Vec<SaveInfo> {
    list_saves_inner(saves_dir, false)
}

/// Lists the actual save folders on disk for join verification, including downloaded Host saves.
pub fn list_saves_for_join(saves_dir: &Path) -> Vec<SaveInfo> {
    list_saves_inner(saves_dir, true)
}

fn list_saves_inner(saves_dir: &Path, include_temp: bool) -> Vec<SaveInfo> {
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
        if name.eq_ignore_ascii_case("common") {
            continue; // Starsector's built-in shared mod-data folder, never a campaign save
        }
        if name.contains(".backup-") {
            continue; // safety copies left by older Multiplayer Helper versions
        }
        let temporary_host_save = include_temp && is_temporary_host_save(&p);
        let p = if !include_temp && is_temporary_host_save(&p) {
            match original_local_backup(saves_dir, &p) {
                Some(b) => backup_dir_for(saves_dir).join(b),
                None => continue,
            }
        } else {
            p
        };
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
            temporary_host_save,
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
    let started = std::time::Instant::now();
    let mut w = ZipWriter::new(Cursor::new(Vec::new()));
    let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
    let mut unpacked = 0u64;
    // Only the real save files are shared; anything else in the folder stays local.
    for file in SAVE_FILE_ALLOWLIST {
        let p = dir.join(file);
        let Ok(meta) = fs::symlink_metadata(&p) else { continue };
        if !meta.is_file() {
            continue;
        }
        w.start_file(format!("{save_name}/{file}"), opts)?;
        let mut input = fs::File::open(&p)?;
        unpacked = unpacked.saturating_add(std::io::copy(&mut input, &mut w)?);
    }
    let zip = w.finish()?.into_inner();
    crate::diag::save_sync_summary("packed", save_name, zip.len() as u64, Some(unpacked), started.elapsed());
    Ok(zip)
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

/// Relative folder inside saves/common/Multiplayer/ that keeps safety copies of saves replaced by a join.
pub const BACKUP_DIR_NAME: &str = "save-backups";
/// How many safety copies to keep in total (oldest removed first).
pub const MAX_SAVE_BACKUPS: usize = 3;

/// Folder that keeps safety copies inside Starsector's vanilla saves/common/Multiplayer/ tree,
/// keeping both the Starsector install root and the game's save list clean.
pub fn backup_dir_for(saves_dir: &Path) -> PathBuf {
    let abs = if saves_dir.is_absolute() {
        saves_dir.to_path_buf()
    } else {
        std::env::current_dir().map(|c| c.join(saves_dir)).unwrap_or_else(|_| saves_dir.to_path_buf())
    };
    let trimmed: PathBuf = abs.components().collect();
    trimmed.join("common").join("Multiplayer").join(BACKUP_DIR_NAME)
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
    // Never prune a player's original save while a downloaded Host save stands in its place.
    let mut protected: Vec<String> = Vec::new();
    if let Some(saves_dir) = backup_dir.parent().and_then(Path::parent).and_then(Path::parent) {
        if let Ok(entries) = fs::read_dir(saves_dir) {
            for e in entries.flatten() {
                if let Some(name) = read_marker_bounded(&e.path().join(TEMP_HOST_SAVE_MARKER)) {
                    if !name.is_empty() {
                        protected.push(name);
                    }
                }
            }
        }
    }
    let is_protected = |p: &PathBuf| p.file_name()
        .map(|n| protected.iter().any(|b| b.as_str() == n.to_string_lossy())).unwrap_or(false);
    let protected_count = dirs.iter().filter(|(_, p)| is_protected(p)).count();
    let mut remaining = MAX_SAVE_BACKUPS.saturating_sub(protected_count);
    for (_, p) in dirs {
        if is_protected(&p) {
            continue;
        }
        if remaining > 0 {
            remaining -= 1;
        } else {
            let _ = fs::remove_dir_all(&p);
        }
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

/// Checks that one archive entry is an allowed save file: either `<file>` or
/// `<saveFolder>/<file>` where `<file>` is on [`SAVE_FILE_ALLOWLIST`]. The single
/// top-level folder entry `<saveFolder>/` is allowed too. Returns the file name
/// (None for the folder entry).
fn check_allowed_entry(rel: &Path, is_dir: bool) -> Result<Option<String>> {
    let parts: Vec<String> = rel
        .components()
        .map(|c| match c {
            Component::Normal(s) => Ok(s.to_string_lossy().to_string()),
            _ => Err(anyhow!("unsafe entry path")),
        })
        .collect::<Result<_>>()?;
    if is_dir {
        if parts.len() == 1 {
            return Ok(None);
        }
        bail!("save archive contains a subdirectory");
    }
    let file = match parts.len() {
        1 => parts[0].clone(),
        2 => parts[1].clone(),
        _ => bail!("save archive contains a subdirectory"),
    };
    if !SAVE_FILE_ALLOWLIST.contains(&file.as_str()) {
        bail!("save archive contains an unexpected file");
    }
    Ok(Some(file))
}

/// Copies `reader` to `out` in fixed 64 KB chunks, counting actual bytes against a
/// cumulative budget shared by all entries. Returns the bytes copied.
/// Test hook for the streaming cumulative cap.
#[doc(hidden)]
pub fn copy_capped_for_test<R: Read, W: Write>(reader: &mut R, out: &mut W, total: &mut u64, cap: u64) -> Result<u64> {
    copy_capped(reader, out, total, cap)
}

fn copy_capped<R: Read, W: Write>(reader: &mut R, out: &mut W, total: &mut u64, cap: u64) -> Result<u64> {
    let mut buf = vec![0u8; COPY_CHUNK];
    let mut copied = 0u64;
    loop {
        let n = reader.read(&mut buf)?;
        if n == 0 {
            break;
        }
        *total = total.saturating_add(n as u64);
        if *total > cap {
            crate::diag::rejection(
                "save-unpacked-size",
                &format!("actual unpacked bytes exceeded the cap of {cap}"),
            );
            bail!("save archive is too large when unpacked");
        }
        out.write_all(&buf[..n])?;
        copied += n as u64;
    }
    Ok(copied)
}

// ---------------------------------------------------------------------------
// Streaming XML well-formedness and XStream gadget scan
// ---------------------------------------------------------------------------

/// Raw text markers that must never appear in a shared save (compared case-insensitively).
/// `sun.` is matched with its dot so ordinary words and attributes such as `cl="st"`
/// are not rejected.
/// Markers checked against every XML tag name and attribute value (decoded for numeric char refs).
/// `sun.` is checked separately via `is_sun_class_name` so portrait/sprite paths like `ceo_sun.png`
/// do not false-positive while `<sun.misc.Unsafe>` and `class="[Lsun.misc.Unsafe;"` are still blocked.
const GADGET_NAME_MARKERS: [&str; 13] = [
    "<!doctype",
    "<!entity",
    "javax.script",
    "java.lang.processbuilder",
    "java.lang.runtime",
    "java.lang.reflect",
    "java.beans.eventhandler",
    "com.sun.",
    "org.codehaus.",
    "groovy.",
    "org.springframework.",
    "dynamic-proxy",
    "javax.naming.",
];

fn is_sun_class_name(lower: &str) -> bool {
    let s = lower.trim().trim_start_matches('[');
    let s = s.strip_prefix('l').unwrap_or(s);
    s.starts_with("sun.")
}

/// Markers checked across raw XML text (including text nodes such as `<java-class>`).
/// Uses explicit `sun.<pkg>.` prefixes so English prose like "orbiting the sun." never false-positives.
const GADGET_TEXT_MARKERS: [&str; 20] = [
    "<!doctype",
    "<!entity",
    "javax.script",
    "java.lang.processbuilder",
    "java.lang.runtime",
    "java.lang.reflect",
    "java.beans.eventhandler",
    "com.sun.",
    "sun.reflect.",
    "sun.misc.",
    "sun.rmi.",
    "sun.print.",
    "sun.security.",
    "sun.nio.",
    "sun.awt.",
    "sun.net.",
    "org.codehaus.",
    "groovy.",
    "org.springframework.",
    "javax.naming.",
];

fn is_name_start(c: char) -> bool {
    c.is_alphabetic() || c == '_' || c == ':'
}
fn is_name_char(c: char) -> bool {
    c.is_alphanumeric() || matches!(c, '_' | ':' | '-' | '.')
}

fn check_entity_ref(body: &str) -> Result<()> {
    if matches!(body, "amp" | "lt" | "gt" | "quot" | "apos") {
        return Ok(());
    }
    if let Some(hex) = body.strip_prefix("#x") {
        if !hex.is_empty() && hex.chars().all(|c| c.is_ascii_hexdigit()) {
            return Ok(());
        }
    } else if let Some(dec) = body.strip_prefix('#')
        && !dec.is_empty()
        && dec.chars().all(|c| c.is_ascii_digit())
    {
        return Ok(());
    }
    bail!("XML uses an undeclared or custom entity")
}

fn check_text_entities(text: &str) -> Result<()> {
    let mut rest = text;
    while let Some(i) = rest.find('&') {
        let after = &rest[i + 1..];
        let Some(j) = after.find(';') else {
            bail!("XML has an unterminated entity");
        };
        check_entity_ref(&after[..j])?;
        rest = &after[j + 1..];
    }
    Ok(())
}

/// Checks that `xml` is well-formed XML with the expected root element.
fn parse_xml_strict(xml: &str, expected_root: &str, what: &str) -> Result<Vec<String>> {
    let xml = xml.strip_prefix('\u{feff}').unwrap_or(xml);
    let chars: Vec<char> = xml.chars().collect();
    let n = chars.len();
    let mut i = 0usize;
    let mut stack: Vec<String> = Vec::new();
    let mut names: Vec<String> = Vec::new();
    let mut root: Option<String> = None;
    let mut root_closed = false;
    let starts = |i: usize, pat: &str| -> bool {
        let p: Vec<char> = pat.chars().collect();
        i + p.len() <= n && chars[i..i + p.len()] == p[..]
    };
    let find_from = |from: usize, pat: &str| -> Option<usize> {
        let p: Vec<char> = pat.chars().collect();
        if p.len() > n {
            return None;
        }
        (from..=n - p.len()).find(|&k| chars[k..k + p.len()] == p[..])
    };
    if starts(0, "<?xml") && chars.get(5).map(|c| c.is_whitespace()).unwrap_or(false) {
        let Some(e) = find_from(5, "?>") else { bail!("{what} has an unterminated XML declaration") };
        i = e + 2;
    }
    while i < n {
        if chars[i] == '<' {
            if starts(i, "<!--") {
                let Some(e) = find_from(i + 4, "-->") else { bail!("{what} has an unterminated comment") };
                i = e + 3;
            } else if starts(i, "<![CDATA[") {
                if stack.is_empty() {
                    bail!("{what} has text outside the root element");
                }
                let Some(e) = find_from(i + 9, "]]>") else { bail!("{what} has an unterminated CDATA section") };
                i = e + 3;
            } else if starts(i, "<?") {
                let Some(e) = find_from(i + 2, "?>") else { bail!("{what} has an unterminated processing instruction") };
                i = e + 2;
            } else if starts(i, "<!") {
                bail!("{what} contains a DOCTYPE or declaration that is not allowed");
            } else if starts(i, "</") {
                let mut j = i + 2;
                let s = j;
                while j < n && is_name_char(chars[j]) {
                    j += 1;
                }
                let name: String = chars[s..j].iter().collect();
                while j < n && chars[j].is_whitespace() {
                    j += 1;
                }
                if name.is_empty() || j >= n || chars[j] != '>' {
                    bail!("{what} has a malformed closing tag");
                }
                match stack.pop() {
                    Some(open) if open == name => {}
                    _ => bail!("{what} has mismatched XML tags"),
                }
                if stack.is_empty() {
                    root_closed = true;
                }
                i = j + 1;
            } else {
                let mut j = i + 1;
                let s = j;
                if j >= n || !is_name_start(chars[j]) {
                    bail!("{what} has a malformed tag");
                }
                while j < n && is_name_char(chars[j]) {
                    j += 1;
                }
                let name: String = chars[s..j].iter().collect();
                if root_closed && stack.is_empty() {
                    bail!("{what} has more than one root element");
                }
                if stack.is_empty() && root.is_none() {
                    root = Some(name.clone());
                }
                names.push(name.clone());
                let mut self_closing = false;
                loop {
                    let before_ws = j;
                    while j < n && chars[j].is_whitespace() {
                        j += 1;
                    }
                    if j >= n {
                        bail!("{what} has an unterminated tag");
                    }
                    if chars[j] == '>' {
                        j += 1;
                        break;
                    }
                    if chars[j] == '/' && j + 1 < n && chars[j + 1] == '>' {
                        self_closing = true;
                        j += 2;
                        break;
                    }
                    if before_ws == j {
                        bail!("{what} has a malformed attribute");
                    }
                    let a = j;
                    if !is_name_start(chars[j]) {
                        bail!("{what} has a malformed attribute name");
                    }
                    while j < n && is_name_char(chars[j]) {
                        j += 1;
                    }
                    names.push(chars[a..j].iter().collect());
                    while j < n && chars[j].is_whitespace() {
                        j += 1;
                    }
                    if j >= n || chars[j] != '=' {
                        bail!("{what} has an attribute without a value");
                    }
                    j += 1;
                    while j < n && chars[j].is_whitespace() {
                        j += 1;
                    }
                    if j >= n || (chars[j] != '"' && chars[j] != '\'') {
                        bail!("{what} has an unquoted attribute value");
                    }
                    let q = chars[j];
                    j += 1;
                    let v = j;
                    while j < n && chars[j] != q {
                        if chars[j] == '<' {
                            bail!("{what} has '<' inside an attribute value");
                        }
                        j += 1;
                    }
                    if j >= n {
                        bail!("{what} has an unterminated attribute value");
                    }
                    let value: String = chars[v..j].iter().collect();
                    check_text_entities(&value).map_err(|e| anyhow!("{what}: {e}"))?;
                    names.push(value);
                    j += 1;
                }
                if self_closing {
                    if stack.is_empty() {
                        root_closed = true;
                    }
                } else {
                    stack.push(name);
                }
                i = j;
            }
        } else {
            let s = i;
            while i < n && chars[i] != '<' {
                i += 1;
            }
            let text: String = chars[s..i].iter().collect();
            if stack.is_empty() {
                if !text.chars().all(|c| c.is_whitespace()) {
                    bail!("{what} has text outside the root element");
                }
            } else {
                check_text_entities(&text).map_err(|e| anyhow!("{what}: {e}"))?;
            }
        }
    }
    if !stack.is_empty() {
        bail!("{what} has unclosed XML tags");
    }
    match root {
        Some(r) if r == expected_root => {}
        Some(r) => bail!("{what} has unexpected root element {}", r),
        None => bail!("{what} has no root element"),
    }
    Ok(names)
}

fn decode_char_refs(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut rest = s;
    while let Some(i) = rest.find("&#") {
        out.push_str(&rest[..i]);
        let after = &rest[i + 2..];
        let Some(j) = after.find(';') else {
            out.push_str(&rest[i..]);
            return out;
        };
        let body = &after[..j];
        let code = if let Some(h) = body.strip_prefix('x') {
            u32::from_str_radix(h, 16).ok()
        } else {
            body.parse::<u32>().ok()
        };
        match code.and_then(char::from_u32) {
            Some(c) => out.push(c),
            None => out.push_str(&rest[i..i + 3 + j]),
        }
        rest = &after[j + 1..];
    }
    out.push_str(rest);
    out
}

/// Validates one save XML file: size-capped decode (gzip or plain), gadget/DOCTYPE scan,
/// and strict well-formedness with the expected root tag.
pub fn validate_save_xml(bytes: &[u8], expected_root: &str, what: &str) -> Result<()> {
    let xml = decode_save_xml_bytes(bytes, MAX_SAVE_XML_BYTES, what)?;
    let raw_lower = xml.to_lowercase();
    for m in GADGET_TEXT_MARKERS {
        if raw_lower.contains(m) {
            crate::diag::rejection("save-xml-gadget", &format!("{what} contains blocked marker {m:?}"));
            bail!("{what} contains content that is not allowed in a shared save");
        }
    }
    let names = parse_xml_strict(&xml, expected_root, what).inspect_err(|e| {
        crate::diag::rejection("save-xml-invalid", &format!("{e}"));
    })?;
    // Tag names and attribute values may spell class names with numeric character references.
    for v in &names {
        let lower = decode_char_refs(v).to_lowercase();
        if is_sun_class_name(&lower) {
            crate::diag::rejection("save-xml-gadget", &format!("{what} contains blocked marker \"sun.\""));
            bail!("{what} contains content that is not allowed in a shared save");
        }
        for m in GADGET_NAME_MARKERS {
            if lower.contains(m) {
                crate::diag::rejection("save-xml-gadget", &format!("{what} contains blocked marker {m:?}"));
                bail!("{what} contains content that is not allowed in a shared save");
            }
        }
    }
    Ok(())
}

/// Validates every save XML file in an extracted save folder.
fn validate_extracted_save(root: &Path) -> Result<()> {
    let mut seen_main = false;
    for name in SAVE_FILE_ALLOWLIST {
        let p = root.join(name);
        let meta = match fs::symlink_metadata(&p) {
            Ok(m) => m,
            Err(_) => continue,
        };
        if !meta.is_file() {
            bail!("save entry {name} is not a regular file");
        }
        if meta.len() > MAX_SAVE_XML_BYTES {
            crate::diag::rejection("save-xml-size", &format!("{name} is {} bytes, cap {MAX_SAVE_XML_BYTES}", meta.len()));
            bail!("{name} is too large");
        }
        let bytes = fs::read(&p)?;
        let root_tag = if name.starts_with("campaign.xml") { "CampaignEngine" } else { "SaveGameData" };
        validate_save_xml(&bytes, root_tag, name)?;
        if name == "campaign.xml" || name == "descriptor.xml" {
            seen_main = true;
        }
    }
    if !seen_main {
        bail!("the copied files are not a Starsector save");
    }
    Ok(())
}

/// Unpacked byte count recorded by the most recent successful extraction (diagnostics).
pub static LAST_UNPACKED_BYTES: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

/// 1.1.0: Sweeps orphaned `.coop-incoming-*` temporary extraction directories older than `max_age`.
/// Skips symlinks and never touches normal save folders. Returns the number of directories removed.
pub fn sweep_orphaned_incoming_dirs(saves_dir: &Path, max_age: std::time::Duration) -> usize {
    let Ok(entries) = fs::read_dir(saves_dir) else {
        return 0;
    };
    let now = std::time::SystemTime::now();
    let mut removed = 0usize;
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name_str) = name.to_str() else { continue };
        if !name_str.starts_with(".coop-incoming-") {
            continue;
        }
        let path = entry.path();
        let Ok(meta) = fs::symlink_metadata(&path) else { continue };
        if meta.file_type().is_symlink() || !meta.is_dir() {
            continue;
        }
        let old_enough = meta
            .modified()
            .ok()
            .and_then(|m| now.duration_since(m).ok())
            .map(|age| age >= max_age)
            .unwrap_or(false);
        if old_enough && fs::remove_dir_all(&path).is_ok() {
            removed += 1;
        }
    }
    removed
}

/// Safely extracts a zipped save into `saves_dir`.
///
/// The archive is unpacked into a hidden temporary folder first and only moved into
/// place when everything succeeded. If a folder with the same name already exists it is
/// moved into `saves/common/Multiplayer/save-backups` instead of
/// being overwritten, so no backup folder is ever left inside the saves folder.
///
/// Only the four real save files are accepted, data is streamed to disk in 64 KB chunks
/// while counting the actual decompressed bytes across all entries, and both XML files
/// are validated before the save is moved into place.
pub fn extract_save_zip(
    zip_bytes: &[u8],
    saves_dir: &Path,
    fallback_name: &str,
) -> Result<ExtractOutcome> {
    let started = std::time::Instant::now();
    if zip_bytes.len() as u64 > MAX_ZIP_BYTES {
        crate::diag::rejection("save-zip-size", &format!("compressed size {} bytes, cap {MAX_ZIP_BYTES}", zip_bytes.len()));
        bail!("save archive is too large");
    }
    crate::diag::high_watermark("compressed save archive", zip_bytes.len() as u64, MAX_ZIP_BYTES);
    let mut archive = ZipArchive::new(Cursor::new(zip_bytes)).context("not a valid save archive")?;
    if archive.len() > MAX_ENTRIES {
        crate::diag::rejection("save-entry-count", &format!("{} entries, cap {MAX_ENTRIES}", archive.len()));
        bail!("save archive has too many files");
    }
    crate::diag::high_watermark("save archive entry count", archive.len() as u64, MAX_ENTRIES as u64);
    fs::create_dir_all(saves_dir)?;

    // Validate every entry first and find the top-level folder.
    let mut paths = Vec::with_capacity(archive.len());
    let mut top: Option<String> = None;
    let mut declared: u64 = 0;
    let mut seen_files: Vec<String> = Vec::new();
    for i in 0..archive.len() {
        let f = archive.by_index(i)?;
        if f.is_symlink() || f.unix_mode().map(|m| m & 0o170000 == 0o120000).unwrap_or(false) {
            crate::diag::rejection("save-entry-link", "archive contains a link");
            bail!("save archive contains a link");
        }
        let rel = safe_entry_path(f.name()).inspect_err(|_| {
            crate::diag::rejection("save-entry-path", "unsafe or traversing entry path");
        })?;
        let allowed = check_allowed_entry(&rel, f.is_dir()).inspect_err(|e| {
            crate::diag::rejection("save-entry-allowlist", &format!("{e}"));
        })?;
        if let Some(file) = allowed {
            if seen_files.contains(&file) {
                crate::diag::rejection("save-entry-duplicate", &format!("duplicate entry {file}"));
                bail!("save archive contains a duplicate file");
            }
            seen_files.push(file);
        }
        declared = declared.saturating_add(f.size());
        if declared > MAX_UNPACKED_BYTES {
            crate::diag::rejection("save-unpacked-size", &format!("declared unpacked size {declared} bytes, cap {MAX_UNPACKED_BYTES}"));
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
    let mut actual_total = 0u64;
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
            let mut out = fs::File::create(&dest)?;
            copy_capped(&mut f, &mut out, &mut actual_total, MAX_UNPACKED_BYTES)?;
            out.flush()?;
        }
        crate::diag::high_watermark("actual unpacked save size", actual_total, MAX_UNPACKED_BYTES);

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
        for e in fs::read_dir(&content_root)? {
            let e = e?;
            let n = e.file_name().to_string_lossy().to_string();
            let m = fs::symlink_metadata(e.path())?;
            if !m.is_file() || !SAVE_FILE_ALLOWLIST.contains(&n.as_str()) {
                crate::diag::rejection("save-entry-allowlist", "unexpected file or folder inside the save");
                bail!("save archive contains an unexpected file");
            }
        }
        validate_extracted_save(&content_root)?;

        let target = saves_dir.join(&folder);
        let mut backup = None;
        let mut original_backup: Option<String> = None;
        let mut bdir_used: Option<PathBuf> = None;
        if target.exists() {
            let was_temp = is_temporary_host_save(&target);
            let prev_original = if was_temp {
                original_local_backup(saves_dir, &target)
            } else {
                None
            };
            let bdir = backup_dir_for(saves_dir);
            fs::create_dir_all(&bdir).context("could not set aside the older save")?;
            let b = unique_backup_name(&bdir, &folder);
            move_dir(&target, &bdir.join(&b)).context("could not set aside the older save")?;
            original_backup = if was_temp { prev_original } else { Some(b.clone()) };
            backup = Some(b);
            bdir_used = Some(bdir);
        }
        fs::rename(&content_root, &target)?;
        let _ = fs::write(
            target.join(TEMP_HOST_SAVE_MARKER),
            original_backup.as_deref().unwrap_or(""),
        );
        if let Some(bdir) = bdir_used {
            prune_backups(&bdir);
        }
        LAST_UNPACKED_BYTES.store(actual_total, std::sync::atomic::Ordering::SeqCst);
        crate::diag::save_sync_summary(
            "received",
            &folder,
            zip_bytes.len() as u64,
            Some(actual_total),
            started.elapsed(),
        );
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

    #[test]
    fn portrait_path_with_sun_dot_png_is_allowed_while_sun_class_is_blocked() {
        let ok = br#"<CampaignEngine><person spr="graphics/portraits/characters/ceo_sun.png" rnk="factionLeader"/></CampaignEngine>"#;
        validate_save_xml(ok, "CampaignEngine", "campaign.xml").expect("ceo_sun.png must be allowed");

        let bad_tag = br#"<CampaignEngine><sun.misc.Unsafe/></CampaignEngine>"#;
        assert!(validate_save_xml(bad_tag, "CampaignEngine", "campaign.xml").is_err());

        let bad_arr = br#"<CampaignEngine><x class="[Lsun.misc.Unsafe;"/></CampaignEngine>"#;
        assert!(validate_save_xml(bad_arr, "CampaignEngine", "campaign.xml").is_err());
    }

    #[test]
    fn sweep_orphaned_incoming_dirs_removes_only_aged_temp_dirs() {
        let dir = std::env::temp_dir().join(format!("mp_sweep_test_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let old_tmp = dir.join(".coop-incoming-deadbeef");
        let normal_save = dir.join("save_real_campaign");
        fs::create_dir_all(&old_tmp).unwrap();
        fs::create_dir_all(&normal_save).unwrap();
        // With max_age = 1 hour, fresh .coop-incoming-* is NOT removed.
        assert_eq!(sweep_orphaned_incoming_dirs(&dir, std::time::Duration::from_secs(3600)), 0);
        assert!(old_tmp.exists());
        assert!(normal_save.exists());
        // With max_age = 0, .coop-incoming-* IS removed while normal save stays untouched.
        assert_eq!(sweep_orphaned_incoming_dirs(&dir, std::time::Duration::from_secs(0)), 1);
        assert!(!old_tmp.exists());
        assert!(normal_save.exists());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn same_machine_backup_restored_after_unmodified_guest_leave() {
        let root = std::env::temp_dir().join(format!("mp_save_restore_test_{}", rand::random::<u64>()));
        let saves_dir = root.join("saves");
        let folder = "save_PheonixTest_4379156858274197139";
        let orig_dir = saves_dir.join(folder);
        fs::create_dir_all(&orig_dir).unwrap();
        let orig_camp = "<CampaignEngine><seed>ORIGINAL_HOST_SAVE</seed></CampaignEngine>";
        let orig_desc = "<SaveGameData><characterName>Phoenix</characterName></SaveGameData>";
        fs::write(orig_dir.join("campaign.xml"), orig_camp).unwrap();
        fs::write(orig_dir.join("descriptor.xml"), orig_desc).unwrap();

        // Build a valid zip containing the guest copy of the same save folder.
        let guest_src = root.join("guest_src").join(folder);
        fs::create_dir_all(&guest_src).unwrap();
        fs::write(guest_src.join("campaign.xml"), "<CampaignEngine><seed>GUEST_COPY</seed></CampaignEngine>").unwrap();
        fs::write(guest_src.join("descriptor.xml"), orig_desc).unwrap();
        let zip_bytes = zip_save(&root.join("guest_src"), folder).unwrap();

        // Same-machine extract moves original to saves/common/Multiplayer/save-backups and extracts guest copy.
        let outcome = extract_save_zip(&zip_bytes, &saves_dir, folder).unwrap();
        assert_eq!(outcome.folder, folder);
        let backup_name = outcome.backup.expect("expected existing save to be backed up");
        assert!(backup_dir_for(&saves_dir).join(&backup_name).is_dir());
        assert!(fs::read_to_string(orig_dir.join("campaign.xml")).unwrap().contains("GUEST_COPY"));

        // Guest leaves without saving -> temp save deleted, original backup restored!
        let mtime = fs::metadata(orig_dir.join("campaign.xml")).unwrap().modified().unwrap();
        assert!(delete_temp_save_if_unmodified(&orig_dir, mtime));
        assert!(!orig_dir.exists());
        assert!(restore_backup_save(&saves_dir, folder, &backup_name).unwrap());
        assert!(orig_dir.is_dir());
        assert!(fs::read_to_string(orig_dir.join("campaign.xml")).unwrap().contains("ORIGINAL_HOST_SAVE"));
        assert!(!backup_dir_for(&saves_dir).join(&backup_name).exists());

        // Never clobbers an existing save if called when destination already exists.
        assert!(!restore_backup_save(&saves_dir, folder, &backup_name).unwrap());

        let _ = fs::remove_dir_all(&root);
    }
}
