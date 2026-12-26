//! Diagnostic logging helpers: a small rolling `multiplayer-helper.log` file,
//! 75% high-watermark warnings for security caps, and rate-limited rejection logs.

use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

/// Rotate the log once it reaches this size.
pub const LOG_MAX_BYTES: u64 = 1024 * 1024;
/// Number of rotated files kept beside the current log (`multiplayer-helper.log.1` .. `.3`).
pub const LOG_KEEP: usize = 3;
pub const LOG_FILE_NAME: &str = "multiplayer-helper.log";

/// Size-bounded rolling log file.
pub struct RollingLog {
    path: PathBuf,
    max_bytes: u64,
    keep: usize,
    file: Option<File>,
    size: u64,
}

impl RollingLog {
    /// Opens (appending to) `dir/multiplayer-helper.log`.
    pub fn open(dir: &Path, max_bytes: u64, keep: usize) -> io::Result<Self> {
        fs::create_dir_all(dir)?;
        let path = dir.join(LOG_FILE_NAME);
        let file = OpenOptions::new().create(true).append(true).open(&path)?;
        let size = file.metadata().map(|m| m.len()).unwrap_or(0);
        Ok(Self { path, max_bytes: max_bytes.max(1), keep, file: Some(file), size })
    }

    fn rotated(&self, n: usize) -> PathBuf {
        let mut s = self.path.as_os_str().to_os_string();
        s.push(format!(".{n}"));
        PathBuf::from(s)
    }

    fn rotate(&mut self) {
        self.file = None; // close before renaming (required on Windows)
        if self.keep == 0 {
            let _ = fs::remove_file(&self.path);
        } else {
            let _ = fs::remove_file(self.rotated(self.keep));
            for n in (1..self.keep).rev() {
                let from = self.rotated(n);
                if from.exists() {
                    let _ = fs::rename(&from, self.rotated(n + 1));
                }
            }
            let _ = fs::rename(&self.path, self.rotated(1));
        }
        self.file = OpenOptions::new().create(true).append(true).open(&self.path).ok();
        self.size = 0;
    }
}

impl Write for RollingLog {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        if self.size > 0 && self.size.saturating_add(buf.len() as u64) > self.max_bytes {
            self.rotate();
        }
        if let Some(f) = self.file.as_mut() {
            f.write_all(buf)?;
        }
        self.size = self.size.saturating_add(buf.len() as u64);
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        match self.file.as_mut() {
            Some(f) => f.flush(),
            None => Ok(()),
        }
    }
}

/// Writes every log line to stderr and to the rolling log file.
#[derive(Clone)]
pub struct TeeMakeWriter {
    file: Arc<Mutex<RollingLog>>,
}

impl<'a> tracing_subscriber::fmt::MakeWriter<'a> for TeeMakeWriter {
    type Writer = TeeWriter;
    fn make_writer(&'a self) -> TeeWriter {
        TeeWriter { file: self.file.clone() }
    }
}

pub struct TeeWriter {
    file: Arc<Mutex<RollingLog>>,
}

impl Write for TeeWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let _ = io::stderr().write_all(buf);
        if let Ok(mut f) = self.file.lock() {
            let _ = f.write_all(buf);
        }
        Ok(buf.len())
    }
    fn flush(&mut self) -> io::Result<()> {
        let _ = io::stderr().flush();
        if let Ok(mut f) = self.file.lock() {
            let _ = f.flush();
        }
        Ok(())
    }
}

/// Picks the log folder: `MULTIPLAYER_HELPER_LOG_DIR` if set, otherwise the folder that
/// holds the helper executable, otherwise the current folder.
pub fn default_log_dir() -> PathBuf {
    if let Some(d) = std::env::var_os("MULTIPLAYER_HELPER_LOG_DIR")
        && !d.is_empty()
    {
        return PathBuf::from(d);
    }
    if let Ok(exe) = std::env::current_exe()
        && let Some(parent) = exe.parent()
        && !parent.as_os_str().is_empty()
    {
        return parent.to_path_buf();
    }
    PathBuf::from(".")
}

/// Opens the rolling log for the process (stderr only if no file can be opened).
pub fn open_process_log() -> Option<(TeeMakeWriter, PathBuf)> {
    let dir = default_log_dir();
    if let Ok(log) = RollingLog::open(&dir, LOG_MAX_BYTES, LOG_KEEP) {
        return Some((TeeMakeWriter { file: Arc::new(Mutex::new(log)) }, dir.join(LOG_FILE_NAME)));
    }
    let fallback = std::env::temp_dir();
    RollingLog::open(&fallback, LOG_MAX_BYTES, LOG_KEEP)
        .ok()
        .map(|log| (TeeMakeWriter { file: Arc::new(Mutex::new(log)) }, fallback.join(LOG_FILE_NAME)))
}

// ---------------------------------------------------------------------------
// Security cap diagnostics
// ---------------------------------------------------------------------------

/// True when `value` is at or above 75% of `cap`.
pub fn above_high_watermark(value: u64, cap: u64) -> bool {
    cap > 0 && value.saturating_mul(4) >= cap.saturating_mul(3)
}

/// Logs a WARN when a measured value reaches 75% of its security cap (but is still within it).
pub fn high_watermark(what: &str, value: u64, cap: u64) {
    if value <= cap && above_high_watermark(value, cap) {
        tracing::warn!("security high-water mark: {what} at {value} of cap {cap} (>= 75%)");
    }
}

/// Minimum spacing between two rejection log lines for the same check.
pub const REJECTION_LOG_INTERVAL: Duration = Duration::from_secs(10);

#[derive(Default)]
pub struct RateState {
    last: Option<Instant>,
    suppressed: u64,
}

static REJECTIONS: OnceLock<Mutex<HashMap<&'static str, RateState>>> = OnceLock::new();

/// Decides whether a rejection for `key` should be logged now. Returns the number of
/// suppressed rejections since the previous logged one, or None when rate limited.
pub fn rejection_log_decision(
    states: &mut HashMap<&'static str, RateState>,
    key: &'static str,
    now: Instant,
    interval: Duration,
) -> Option<u64> {
    let st = states.entry(key).or_default();
    match st.last {
        Some(t) if now.duration_since(t) < interval => {
            st.suppressed += 1;
            None
        }
        _ => {
            let s = st.suppressed;
            st.suppressed = 0;
            st.last = Some(now);
            Some(s)
        }
    }
}

/// Logs a compact one-line WARN for a rejected file, archive, XML tag or stream,
/// including the measured value and the cap. Rate limited per check so a malicious
/// peer cannot flood the log.
pub fn rejection(key: &'static str, detail: &str) {
    let map = REJECTIONS.get_or_init(|| Mutex::new(HashMap::new()));
    let decision = match map.lock() {
        Ok(mut m) => rejection_log_decision(&mut m, key, Instant::now(), REJECTION_LOG_INTERVAL),
        Err(_) => Some(0),
    };
    if let Some(suppressed) = decision {
        if suppressed > 0 {
            tracing::warn!("security rejection [{key}]: {detail} ({suppressed} similar rejections not logged)");
        } else {
            tracing::warn!("security rejection [{key}]: {detail}");
        }
    }
}

/// One-line save-sync summary.
pub fn save_sync_summary(direction: &str, save_name: &str, compressed: u64, unpacked: Option<u64>, elapsed: Duration) {
    let unpacked = match unpacked {
        Some(u) => u.to_string(),
        None => "n/a".to_string(),
    };
    tracing::info!(
        "save-sync {direction}: save={save_name} compressed={compressed} bytes unpacked={unpacked} bytes elapsed={} ms",
        elapsed.as_millis()
    );
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn high_watermark_is_seventy_five_percent() {
        assert!(!above_high_watermark(74, 100));
        assert!(above_high_watermark(75, 100));
        assert!(above_high_watermark(100, 100));
        assert!(!above_high_watermark(0, 0));
        assert!(above_high_watermark(24, 32));
        assert!(!above_high_watermark(23, 32));
    }

    #[test]
    fn rejection_logs_are_rate_limited_per_key() {
        let mut m = HashMap::new();
        let t0 = Instant::now();
        let iv = Duration::from_secs(10);
        assert_eq!(rejection_log_decision(&mut m, "zip", t0, iv), Some(0));
        assert_eq!(rejection_log_decision(&mut m, "zip", t0 + Duration::from_secs(1), iv), None);
        assert_eq!(rejection_log_decision(&mut m, "zip", t0 + Duration::from_secs(2), iv), None);
        // A different check is not affected.
        assert_eq!(rejection_log_decision(&mut m, "xml", t0 + Duration::from_secs(2), iv), Some(0));
        assert_eq!(rejection_log_decision(&mut m, "zip", t0 + Duration::from_secs(11), iv), Some(2));
    }

    #[test]
    fn rolling_log_rotates_and_stays_bounded() {
        let dir = std::env::temp_dir().join(format!("mp-rolling-log-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let mut log = RollingLog::open(&dir, 1000, 3).unwrap();
        let line = [b'x'; 100];
        for _ in 0..200 {
            log.write_all(&line).unwrap();
        }
        log.flush().unwrap();
        let cur = fs::metadata(dir.join(LOG_FILE_NAME)).unwrap().len();
        assert!(cur <= 1000, "current log {cur}");
        for n in 1..=3 {
            let p = dir.join(format!("{LOG_FILE_NAME}.{n}"));
            assert!(p.exists(), "rotated {n} missing");
            assert!(fs::metadata(&p).unwrap().len() <= 1000);
        }
        assert!(!dir.join(format!("{LOG_FILE_NAME}.4")).exists(), "only 3 rotated files kept");
        let _ = fs::remove_dir_all(&dir);
    }
}
