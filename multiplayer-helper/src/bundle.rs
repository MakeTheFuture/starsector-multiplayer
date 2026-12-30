//! M4.4: one-click Save Debug Bundle.
//!
//! Collects a snapshot of starsector.log, the rolling multiplayer-helper.log* files and
//! mods/enabled_mods.json, adds a short session-summary.txt, scrubs room passwords, private
//! keys, auth tokens and Starsector serial keys, and writes one timestamped .zip into a
//! saves/common/Multiplayer/debug-bundles folder.

use std::fs;
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use zip::write::SimpleFileOptions;
use zip::{CompressionMethod, ZipWriter};

/// Largest amount of any single log copied into the bundle (the newest part is kept).
pub const MAX_FILE_BYTES: u64 = 8 * 1024 * 1024;
/// Largest Crash Forensics JSONL payload accepted into a debug bundle.
pub const MAX_FORENSICS_BYTES: usize = 512 * 1024;
/// File name inside the debug bundle zip for the 1.1.0 Crash Forensics timeline.
pub const FORENSICS_ENTRY_NAME: &str = "forensics-timeline.jsonl";
/// Folder (inside saves/common/Multiplayer/) where debug bundles are saved.
pub const BUNDLE_DIR_NAME: &str = "debug-bundles";
const REDACTED: &str = "[removed]";
const RECENT_EVENTS: usize = 40;

/// Where the helper finds the files that go into a bundle.
#[derive(Debug, Clone)]
pub struct BundleSources {
    /// Starsector saves folder; its parent is the Starsector folder.
    pub saves_dir: PathBuf,
    /// Folder holding multiplayer-helper.log and its rotated copies.
    pub helper_log_dir: PathBuf,
}

impl BundleSources {
    pub fn game_root(&self) -> PathBuf {
        let abs = if self.saves_dir.is_absolute() {
            self.saves_dir.clone()
        } else {
            std::env::current_dir().map(|c| c.join(&self.saves_dir)).unwrap_or_else(|_| self.saves_dir.clone())
        };
        match abs.parent() {
            Some(p) if !p.as_os_str().is_empty() => p.to_path_buf(),
            _ => abs.clone(),
        }
    }
}

const KEYS: &[&str] = &[
    "password", "passwd", "passphrase", "private key", "private_key", "privatekey", "secret key", "secret_key",
    "secretkey", "token", "authorization", "serial",
];

fn chars_start_with(chars: &[char], prefix: &str) -> bool {
    let mut chars = chars.iter();
    prefix.chars().all(|c| chars.next() == Some(&c))
}

/// If a secret key name starts at i, returns the index just after it.
fn secret_key_at(lower: &[char], i: usize) -> Option<usize> {
    // Compound and JSON-style key names (roomPassword, auth_token, serialKey) match too.
    for &k in KEYS {
        // Every key in KEYS is ASCII, so its byte length equals its character length.
        if i + k.len() <= lower.len() && chars_start_with(&lower[i..], k) {
            let end = i + k.len();
            if end < lower.len() && lower[end].is_ascii_alphabetic() {
                continue;
            }
            return Some(end);
        }
    }
    None
}

fn scrub_line(line: &str) -> String {
    let chars: Vec<char> = line.chars().collect();
    let lower: Vec<char> = line.to_lowercase().chars().collect();
    if lower.len() != chars.len() {
        let l: String = lower.iter().collect();
        if ["password", "token", "private", "serial", "authorization"].iter().any(|k| l.contains(k)) {
            return REDACTED.to_string();
        }
        return line.to_string();
    }
    let mut out = String::new();
    let mut i = 0;
    while i < chars.len() {
        let Some(j) = secret_key_at(&lower, i) else {
            out.push(chars[i]);
            i += 1;
            continue;
        };
        let key: String = lower[i..j].iter().collect();
        out.extend(&chars[i..j]);
        let mut k = j;
        while k < chars.len() && (chars[k] == '"' || chars[k] == '\'' || chars[k] == ' ') {
            k += 1;
        }
        for w in ["key", "number", "no.", "code"] {
            if chars_start_with(&lower[k.min(lower.len())..], w) {
                let after = k + w.chars().count();
                if after >= chars.len() || !chars[after].is_ascii_alphabetic() {
                    k = after;
                    while k < chars.len() && (chars[k] == '"' || chars[k] == ' ') {
                        k += 1;
                    }
                    break;
                }
            }
        }
        if k >= chars.len() || (chars[k] != ':' && chars[k] != '=') {
            i = j;
            continue;
        }
        out.extend(&chars[j..=k]);
        let mut p = k + 1;
        while p < chars.len() && chars[p] == ' ' {
            out.push(' ');
            p += 1;
        }
        let quote = if p < chars.len() && (chars[p] == '"' || chars[p] == '\'') { Some(chars[p]) } else { None };
        if let Some(q) = quote {
            out.push(q);
            p += 1;
        }
        let start = p;
        let to_eol = key_is_auth_header(&key);
        while p < chars.len() {
            let c = chars[p];
            if let Some(q) = quote {
                if c == q {
                    break;
                }
            } else if to_eol {
                if c == ',' || c == '}' {
                    break;
                }
            } else if c == ',' || c == '}' || c == '&' || c == ';' || c == ' ' || c == '"' {
                break;
            }
            p += 1;
        }
        if p > start {
            out.push_str(REDACTED);
        }
        if let Some(q) = quote
            && p < chars.len()
            && chars[p] == q
        {
            out.push(q);
            p += 1;
        }
        i = p;
    }
    out
}

fn key_is_auth_header(key: &str) -> bool {
    key == "authorization"
}

/// Removes room passwords, private keys, auth tokens and Starsector serial keys from text.
pub fn scrub_secrets(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut in_pem = false;
    for line in text.split_inclusive('\n') {
        let upper = line.to_ascii_uppercase();
        if in_pem {
            if upper.contains("-----END") {
                in_pem = false;
            }
            continue;
        }
        if upper.contains("-----BEGIN") && upper.contains("PRIVATE KEY") {
            out.push_str(REDACTED);
            if line.ends_with('\n') {
                out.push('\n');
            }
            if !upper.contains("-----END") {
                in_pem = true;
            }
            continue;
        }
        out.push_str(&scrub_line(line));
    }
    out
}

/// Reads a regular file without following symlinks, keeping at most the newest MAX_FILE_BYTES.
fn read_bounded(path: &Path) -> Option<String> {
    let meta = fs::symlink_metadata(path).ok()?;
    if !meta.file_type().is_file() {
        return None;
    }
    let mut f = fs::File::open(path).ok()?;
    let len = f.metadata().ok()?.len();
    let mut truncated = false;
    if len > MAX_FILE_BYTES {
        f.seek(SeekFrom::Start(len - MAX_FILE_BYTES)).ok()?;
        truncated = true;
    }
    let mut buf = Vec::new();
    f.take(MAX_FILE_BYTES).read_to_end(&mut buf).ok()?;
    let mut text = String::from_utf8_lossy(&buf).into_owned();
    if truncated {
        if let Some(p) = text.find('\n') {
            text = text[p + 1..].to_string();
        }
        text.insert_str(0, "[earlier part of this log left out to keep the bundle small]\n");
    }
    Some(text)
}

/// Accepts only a plain .zip file name: letters, digits, '.', '_' and '-', no folders, no "..".
pub fn valid_output_name(name: &str) -> bool {
    if name.len() <= 4 || name.len() > 120 || !name.to_ascii_lowercase().ends_with(".zip") {
        return false;
    }
    if name.contains("..") || name.starts_with('.') {
        return false;
    }
    name.chars().all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '_' || c == '-')
}

fn timestamp() -> String {
    let secs = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0) as i64;
    let days = secs.div_euclid(86_400);
    let rem = secs.rem_euclid(86_400);
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    format!("{y:04}{m:02}{d:02}-{:02}{:02}{:02}", rem / 3600, (rem % 3600) / 60, rem % 60)
}

fn recent_events(log: &str) -> Vec<String> {
    let mut v: Vec<String> = log
        .lines()
        .filter(|l| {
            l.contains("[MP-COMBAT-EVENT]")
                || (l.contains("Multiplayer") && {
                    let lo = l.to_lowercase();
                    lo.contains("combat") || lo.contains("sync")
                })
        })
        .map(|l| l.trim().to_string())
        .collect();
    if v.len() > RECENT_EVENTS {
        v.drain(..v.len() - RECENT_EVENTS);
    }
    v
}

/// Builds the bundle (without a forensics timeline) and returns the saved .zip path.
pub fn create_bundle(src: &BundleSources, session_summary: &str, output_name: Option<&str>) -> Result<PathBuf, String> {
    create_bundle_with_forensics(src, session_summary, None, output_name)
}

/// Builds the bundle (optionally including forensics-timeline.jsonl) and returns the saved .zip path.
pub fn create_bundle_with_forensics(
    src: &BundleSources,
    session_summary: &str,
    forensics_timeline: Option<&str>,
    output_name: Option<&str>,
) -> Result<PathBuf, String> {
    if let Some(ft) = forensics_timeline
        && ft.len() > MAX_FORENSICS_BYTES
    {
        return Err("The forensics timeline is too large".to_string());
    }
    if let Some(n) = output_name
        && !valid_output_name(n)
    {
        return Err("That file name cannot be used for a debug bundle".to_string());
    }
    // Path-component check: the output name is a single normal component (no folders, no "..").
    if let Some(n) = output_name {
        let mut comps = Path::new(n).components();
        let single = matches!(comps.next(), Some(std::path::Component::Normal(_))) && comps.next().is_none();
        if !single || n.contains("..") {
            return Err("That file name cannot be used for a debug bundle".to_string());
        }
    }
    let root = src.game_root();
    let dir = src.saves_dir.join("common").join("Multiplayer").join(BUNDLE_DIR_NAME);
    if let Ok(m) = fs::symlink_metadata(&dir)
        && !m.file_type().is_dir()
    {
        return Err("The debug bundle folder is not a normal folder".to_string());
    }
    fs::create_dir_all(&dir).map_err(|e| format!("Could not create the debug bundle folder: {e}"))?;
    let name = match output_name {
        Some(n) => n.to_string(),
        None => format!("multiplayer-debug-{}.zip", timestamp()),
    };
    let target = dir.join(&name);
    if let Ok(m) = fs::symlink_metadata(&target)
        && !m.file_type().is_file()
    {
        return Err("The debug bundle target is not a normal file".to_string());
    }

    let mut game_log_candidates: Vec<PathBuf> = vec![
        root.join("starsector.log"),
        root.join("starsector-core").join("starsector.log"),
    ];
    let multi_logs_dir = src.saves_dir.join("common").join("Multiplayer").join("logs");
    for w in 1..=4 {
        game_log_candidates.push(multi_logs_dir.join(format!("window-{w}")).join("starsector.log"));
    }
    let newest_log_path = game_log_candidates
        .iter()
        .filter(|p| p.is_file())
        .max_by_key(|p| fs::metadata(p).and_then(|m| m.modified()).ok());
    let game_log = newest_log_path.and_then(|p| read_bounded(p));
    let mut entries: Vec<(String, String)> = Vec::new();
    entries.push((
        "starsector.log".to_string(),
        game_log.clone().unwrap_or_else(|| "[starsector.log was not found]\n".to_string()),
    ));
    for w in 1..=4 {
        let wp = multi_logs_dir.join(format!("window-{w}")).join("starsector.log");
        if let Some(t) = read_bounded(&wp) {
            entries.push((format!("logs/window-{w}/starsector.log"), t));
        }
    }
    for n in 0..=crate::diag::LOG_KEEP {
        let file = if n == 0 { crate::diag::LOG_FILE_NAME.to_string() } else { format!("{}.{n}", crate::diag::LOG_FILE_NAME) };
        match read_bounded(&src.helper_log_dir.join(&file)) {
            Some(t) => entries.push((file, t)),
            None => entries.push((file, "[not present]\n".to_string())),
        }
    }
    entries.push((
        "mods/enabled_mods.json".to_string(),
        read_bounded(&root.join("mods").join("enabled_mods.json")).unwrap_or_else(|| "[mods/enabled_mods.json was not found]\n".to_string()),
    ));

    let mut summary = scrub_secrets(session_summary);
    if !summary.is_empty() && !summary.ends_with('\n') {
        summary.push('\n');
    }
    if !summary.contains("Multiplayer Helper version:") {
        summary.push_str(&format!("Multiplayer Helper version: {}\n", crate::VERSION));
    }
    summary.push_str("\nRecent combat and sync events:\n");
    let events = recent_events(game_log.as_deref().unwrap_or(""));
    if events.is_empty() {
        summary.push_str("(none found in starsector.log)\n");
    } else {
        for e in events {
            summary.push_str(&e);
            summary.push('\n');
        }
    }
    summary.push_str("\nRoom passwords, private keys, login tokens and the Starsector serial key are removed from this bundle automatically.\n");
    entries.push(("session-summary.txt".to_string(), summary));
    if let Some(ft) = forensics_timeline {
        let trimmed = ft.trim();
        if !trimmed.is_empty() {
            let mut body = trimmed.to_string();
            body.push('\n');
            entries.push((FORENSICS_ENTRY_NAME.to_string(), body));
        }
    }

    let tmp = dir.join(format!(".{name}.part"));
    let file = fs::File::create(&tmp).map_err(|e| format!("Could not write the debug bundle: {e}"))?;
    let mut zip = ZipWriter::new(file);
    let opts = SimpleFileOptions::default().compression_method(CompressionMethod::Deflated);
    for (n, text) in &entries {
        zip.start_file(n.as_str(), opts).map_err(|e| format!("Could not write the debug bundle: {e}"))?;
        zip.write_all(scrub_secrets(text).as_bytes()).map_err(|e| format!("Could not write the debug bundle: {e}"))?;
    }
    let mut file = zip.finish().map_err(|e| format!("Could not finish the debug bundle: {e}"))?;
    file.flush().map_err(|e| format!("Could not finish the debug bundle: {e}"))?;
    drop(file);
    fs::rename(&tmp, &target).map_err(|e| format!("Could not save the debug bundle: {e}"))?;
    Ok(target)
}

#[cfg(test)]
mod scrubber_equivalence_tests {
    use super::*;

    fn reference_secret_key_at(lower: &[char], i: usize) -> Option<usize> {
        // Compound and JSON-style key names (roomPassword, auth_token, serialKey) match too.
        for k in KEYS {
            let kc: Vec<char> = k.chars().collect();
            if i + kc.len() <= lower.len() && lower[i..i + kc.len()] == kc[..] {
                let end = i + kc.len();
                if end < lower.len() && lower[end].is_ascii_alphabetic() {
                    continue;
                }
                return Some(end);
            }
        }
        None
    }

    fn reference_scrub_line(line: &str) -> String {
        let chars: Vec<char> = line.chars().collect();
        let lower: Vec<char> = line.to_lowercase().chars().collect();
        if lower.len() != chars.len() {
            let l: String = lower.iter().collect();
            if ["password", "token", "private", "serial", "authorization"].iter().any(|k| l.contains(k)) {
                return REDACTED.to_string();
            }
            return line.to_string();
        }
        let mut out = String::new();
        let mut i = 0;
        while i < chars.len() {
            let Some(j) = reference_secret_key_at(&lower, i) else {
                out.push(chars[i]);
                i += 1;
                continue;
            };
            let key: String = lower[i..j].iter().collect();
            out.extend(&chars[i..j]);
            let mut k = j;
            while k < chars.len() && (chars[k] == '"' || chars[k] == '\'' || chars[k] == ' ') {
                k += 1;
            }
            let rest: String = lower[k.min(lower.len())..].iter().collect();
            for w in ["key", "number", "no.", "code"] {
                if rest.starts_with(w) {
                    let after = k + w.chars().count();
                    if after >= chars.len() || !chars[after].is_ascii_alphabetic() {
                        k = after;
                        while k < chars.len() && (chars[k] == '"' || chars[k] == ' ') {
                            k += 1;
                        }
                        break;
                    }
                }
            }
            if k >= chars.len() || (chars[k] != ':' && chars[k] != '=') {
                i = j;
                continue;
            }
            out.extend(&chars[j..=k]);
            let mut p = k + 1;
            while p < chars.len() && chars[p] == ' ' {
                out.push(' ');
                p += 1;
            }
            let quote = if p < chars.len() && (chars[p] == '"' || chars[p] == '\'') { Some(chars[p]) } else { None };
            if let Some(q) = quote {
                out.push(q);
                p += 1;
            }
            let start = p;
            let to_eol = key_is_auth_header(&key);
            while p < chars.len() {
                let c = chars[p];
                if let Some(q) = quote {
                    if c == q {
                        break;
                    }
                } else if to_eol {
                    if c == ',' || c == '}' {
                        break;
                    }
                } else if c == ',' || c == '}' || c == '&' || c == ';' || c == ' ' || c == '"' {
                    break;
                }
                p += 1;
            }
            if p > start {
                out.push_str(REDACTED);
            }
            if let Some(q) = quote
                && p < chars.len()
                && chars[p] == q
            {
                out.push(q);
                p += 1;
            }
            i = p;
        }
        out
    }

    fn reference_scrub_secrets(text: &str) -> String {
        let mut out = String::with_capacity(text.len());
        let mut in_pem = false;
        for line in text.split_inclusive('\n') {
            let upper = line.to_ascii_uppercase();
            if in_pem {
                if upper.contains("-----END") {
                    in_pem = false;
                }
                continue;
            }
            if upper.contains("-----BEGIN") && upper.contains("PRIVATE KEY") {
                out.push_str(REDACTED);
                if line.ends_with('\n') {
                    out.push('\n');
                }
                if !upper.contains("-----END") {
                    in_pem = true;
                }
                continue;
            }
            out.push_str(&reference_scrub_line(line));
        }
        out
    }

    #[test]
    fn scrubber_matches_reference_output_byte_for_byte() {
        let mut samples: Vec<String> = ["", "plain text", "İstanbul password=abc", "İstanbul ordinary", "😀 日本語"]
            .iter().map(|s| s.to_string()).collect();
        samples.push(concat!("-----BEGIN ", "PRIVATE KEY-----", "\nabc\n-----END ", "PRIVATE KEY-----", "\nafter\r\n").to_string());
        let suffixes = ["", "x=keep", "=abc", ": abc", " key: abc", " number = 'abc def'", " no.=123",
            " code=\"quoted, value\"", "' : abc", "\"=abc", "=\"ünïcode\" rest", "KEYBOARD=keep",
            " =", ": Bearer abc, next", "_suffix", "😀=value", "=\"unterminated"];
        for k in KEYS {
            for suffix in suffixes {
                for prefix in ["", "room", "auth_", "日本語😀 "] {
                    samples.push(format!("{prefix}{k}{suffix}\r\n"));
                    samples.push(format!("{prefix}{}{suffix}", k.to_uppercase()));
                }
            }
        }
        let fragments = [" ", ",", "=", ":", "\"", "'", "token", "password", "serial", "key", "code",
            "authorization", "private key", "abc", "😀", "&", "}", "\n", "İ"];
        let mut seed = 0x1234_5678_u32;
        for _ in 0..300 {
            let mut line = String::new();
            for _ in 0..16 {
                seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                line.push_str(fragments[(seed >> 8) as usize % fragments.len()]);
            }
            samples.push(line);
        }
        for sample in samples {
            assert_eq!(scrub_secrets(&sample).as_bytes(), reference_scrub_secrets(&sample).as_bytes(), "{sample:?}");
        }
    }
}
