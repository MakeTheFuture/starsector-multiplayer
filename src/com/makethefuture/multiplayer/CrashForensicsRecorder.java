package com.makethefuture.multiplayer;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.makethefuture.multiplayer.net.MultiplayerMessage;

/**
 * 1.1.0 Crash Forensics bounded ring buffer.
 *
 * Records a lightweight, thread-safe, fixed-capacity timeline of:
 *  - Recent inbound/outbound wire packets (strictly redacted & truncated)
 *  - Delta entity & fleet snapshot markers
 *  - Active screen / dialogue / market state transitions
 *  - Combat phase transitions
 *  - Critical errors, world-drift desyncs, and watchdog warnings
 *
 * Security invariants:
 *  - Zero java.io.File or java.lang.reflect usage (Starsector sandbox safe).
 *  - Passwords, room passwords, auth tokens, relay secrets, private keys, and
 *    Starsector serial keys are always redacted to [REDACTED].
 *  - Ring capacity, per-entry string length, field count, and total export byte
 *    size are strictly bounded so maliciously oversized payloads cannot OOM.
 */
public final class CrashForensicsRecorder {
    private static final Logger log = Logger.getLogger(CrashForensicsRecorder.class);

    public static final String FORMAT_VERSION = "mp-forensics-v1";
    public static final String REDACTED = "[REDACTED]";
    public static final String COMMON_FALLBACK_FILE = "multiplayer_last_crash_forensics.jsonl";

    public static final int DEFAULT_CAPACITY = 512;
    public static final int MIN_CAPACITY = 16;
    public static final int MAX_CAPACITY = 2048;
    public static final int MAX_SUMMARY_CHARS = 320;
    public static final int MAX_STACK_CHARS = 480;
    public static final int MAX_FIELD_CHARS = 96;
    public static final int MAX_PACKET_FIELDS = 12;
    public static final int MAX_SCAN_CHARS = 4096;
    public static final int MAX_BUNDLE_BYTES = 256 * 1024;
    public static final long DEFAULT_AUTO_DUMP_COOLDOWN_MS = 60_000L;
    public static final long SNAPSHOT_THROTTLE_MS = 2_000L;

    private static final int MAX_STACK_FRAMES = 6;

    public interface Clock {
        long nowMs();
    }

    public interface AutoDumpSink {
        void dump(String reason, String forensicsJsonl);
    }

    public enum Kind {
        PACKET, SNAPSHOT, SCREEN, COMBAT, ERROR
    }

    private static final class Entry {
        final long seq;
        final long tsMs;
        final Kind kind;
        final String dir;
        final String type;
        final String peer;
        final int epoch;
        final String detail;

        Entry(long seq, long tsMs, Kind kind, String dir, String type, String peer, int epoch, String detail) {
            this.seq = seq;
            this.tsMs = tsMs;
            this.kind = kind;
            this.dir = dir;
            this.type = type;
            this.peer = peer;
            this.epoch = epoch;
            this.detail = detail;
        }
    }

    // Secret redaction patterns (bounded input <= MAX_SCAN_CHARS before matching)
    private static final Pattern PAT_JSON_SECRET = Pattern.compile(
            "(?i)(\"(?:[a-z0-9_.-]*(?:password|passwd|passphrase|token|secret|serial|private[_-]?key|api[_-]?key|authorization|credential)[a-z0-9_.-]*|pass|pwd)\"\\s*:\\s*)\"[^\"]*\"");
    private static final Pattern PAT_KV_SECRET = Pattern.compile(
            "(?i)((?:\\b[a-z0-9_.-]*(?:password|passwd|passphrase|token|secret|serial|private[_-]?key|api[_-]?key|authorization|credential)[a-z0-9_.-]*|\\bpass|\\bpwd)\\s*(?:[:=])\\s*)(?:Bearer\\s+)?([^\\s,;\\]\\}\"']+)");
    private static final Pattern PAT_BEARER = Pattern.compile(
            "(?i)(Bearer\\s+)([^\\s,;\\]\\}\"']+)");
    private static final Pattern PAT_STARSECTOR_SERIAL = Pattern.compile(
            "(?i)\\b(?:SS-SERIAL-[A-Z0-9-]+|[A-Z0-9]{5}(?:-[A-Z0-9]{5}){3,4})\\b");

    private static final String[] SENSITIVE_KEY_TOKENS = {
            "password", "passwd", "passphrase", "token", "secret", "serial",
            "authorization", "private_key", "privatekey", "private-key",
            "api_key", "apikey", "api-key", "credential", "cookie"
    };

    private static final Clock SYSTEM_CLOCK = new Clock() {
        public long nowMs() { return System.currentTimeMillis(); }
    };

    private static final CrashForensicsRecorder INSTANCE =
            new CrashForensicsRecorder(DEFAULT_CAPACITY, DEFAULT_AUTO_DUMP_COOLDOWN_MS, SYSTEM_CLOCK);

    public static CrashForensicsRecorder get() { return INSTANCE; }

    private final Entry[] ring;
    private final int capacity;
    private final long autoDumpCooldownMs;
    private final Clock clock;

    private int head = 0;
    private int count = 0;
    private long totalRecorded = 0L;
    private long lastAutoDumpMs = Long.MIN_VALUE;
    private AutoDumpSink autoDumpSink = defaultSink();

    // Snapshot delta-throttling state
    private long lastSnapshotMs = Long.MIN_VALUE;
    private String lastSnapLoc = null;
    private boolean lastSnapPaused = false;
    private int lastSnapShips = -1;

    public CrashForensicsRecorder(int capacity, long autoDumpCooldownMs, Clock clock) {
        int cap = Math.max(MIN_CAPACITY, Math.min(MAX_CAPACITY, capacity));
        this.capacity = cap;
        this.ring = new Entry[cap];
        this.autoDumpCooldownMs = Math.max(0L, autoDumpCooldownMs);
        this.clock = clock == null ? SYSTEM_CLOCK : clock;
    }

    public synchronized int getCapacity() { return capacity; }
    public synchronized int getRetainedCount() { return count; }
    public synchronized long getTotalRecorded() { return totalRecorded; }

    public synchronized void setAutoDumpSink(AutoDumpSink sink) {
        this.autoDumpSink = sink == null ? defaultSink() : sink;
    }

    public synchronized void clear() {
        for (int i = 0; i < ring.length; i++) ring[i] = null;
        head = 0;
        count = 0;
        totalRecorded = 0L;
        lastSnapshotMs = Long.MIN_VALUE;
        lastSnapLoc = null;
        lastSnapShips = -1;
    }

    // ---- Recording APIs ----

    public void recordPacket(String direction, String peerId, MultiplayerMessage m) {
        if (m == null) return;
        String dir = "IN".equalsIgnoreCase(direction) ? "IN" : "OUT";
        String type = truncate(safeStr(m.type), MAX_FIELD_CHARS);
        String peer = truncate(redactText(safeStr(peerId)), MAX_FIELD_CHARS);
        String summary = summarizeMessage(m);
        append(Kind.PACKET, dir, type, peer, 0, summary);
    }

    public void recordFleetSnapshot(String locId, boolean paused, float x, float y, float vx, float vy, int ships) {
        long now = clock.nowMs();
        String loc = truncate(redactText(safeStr(locId)), MAX_FIELD_CHARS);
        synchronized (this) {
            boolean stateChanged = lastSnapLoc == null
                    || !loc.equals(lastSnapLoc)
                    || paused != lastSnapPaused
                    || ships != lastSnapShips;
            if (!stateChanged && lastSnapshotMs != Long.MIN_VALUE && (now - lastSnapshotMs) < SNAPSHOT_THROTTLE_MS) {
                return;
            }
            lastSnapshotMs = now;
            lastSnapLoc = loc;
            lastSnapPaused = paused;
            lastSnapShips = ships;
        }
        String detail = "loc=" + loc
                + " paused=" + paused
                + " pos=" + Math.round(x) + "," + Math.round(y)
                + " vel=" + Math.round(vx) + "," + Math.round(vy)
                + " ships=" + ships;
        append(Kind.SNAPSHOT, "", "FLEET_SNAPSHOT", "", 0, truncate(detail, MAX_SUMMARY_CHARS));
    }

    public void recordScreenTransition(String screenType, int dialogEpoch, String visualKind, String detail) {
        String type = truncate(redactText(safeStr(screenType)), MAX_FIELD_CHARS);
        String vis = truncate(redactText(safeStr(visualKind)), MAX_FIELD_CHARS);
        String cleanDetail = redactText(safeStr(detail));
        String full = vis.isEmpty() ? cleanDetail : ("visual=" + vis + (cleanDetail.isEmpty() ? "" : " " + cleanDetail));
        append(Kind.SCREEN, "", type, "", dialogEpoch, truncate(full, MAX_SUMMARY_CHARS));
    }

    public void recordCombatPhase(String phaseName, String battleId, int participantCount, String reason) {
        String type = truncate(redactText(safeStr(phaseName)), MAX_FIELD_CHARS);
        String bid = truncate(redactText(safeStr(battleId)), MAX_FIELD_CHARS);
        String r = redactText(safeStr(reason));
        String detail = "battleId=" + bid + " participants=" + Math.max(0, participantCount)
                + (r.isEmpty() ? "" : " reason=" + r);
        append(Kind.COMBAT, "", type, "", 0, truncate(detail, MAX_SUMMARY_CHARS));
    }

    public void recordWarning(String category, String detail) {
        String type = truncate(redactText(safeStr(category)), MAX_FIELD_CHARS);
        String clean = truncate(redactText(safeStr(detail)), MAX_SUMMARY_CHARS);
        append(Kind.ERROR, "", type, "", 0, clean);
    }

    /**
     * Records a critical error (with redacted message and compact stack trace summary)
     * and optionally triggers a rate-limited auto-dump.
     *
     * @return true if an auto-dump was triggered (false if not requested or rate-limited).
     */
    public boolean recordCriticalError(String reason, Throwable error, boolean triggerAutoDump) {
        String cleanReason = truncate(redactText(safeStr(reason)), MAX_FIELD_CHARS);
        if (cleanReason.isEmpty()) cleanReason = "critical_error";
        String summary = formatThrowableSummary(error);
        append(Kind.ERROR, "", cleanReason, "", 0, summary);
        if (!triggerAutoDump) return false;
        return maybeTriggerAutoDump(cleanReason);
    }

    /** Triggers a rate-limited auto-dump for a non-exception trigger (e.g. persistent desync / watchdog). */
    public boolean maybeTriggerAutoDump(String reason) {
        String cleanReason = truncate(redactText(safeStr(reason)), MAX_FIELD_CHARS);
        if (cleanReason.isEmpty()) cleanReason = "auto_dump";
        AutoDumpSink sink;
        String payload;
        int retainedSnapshot;
        long totalSnapshot;
        synchronized (this) {
            long now = clock.nowMs();
            if (lastAutoDumpMs != Long.MIN_VALUE && (now - lastAutoDumpMs) < autoDumpCooldownMs) {
                return false;
            }
            lastAutoDumpMs = now;
            sink = this.autoDumpSink;
            retainedSnapshot = this.count;
            totalSnapshot = this.totalRecorded;
            payload = exportJsonlLocked(now);
        }
        log.warn("Multiplayer: [FORENSICS] auto-dump triggered | reason=" + cleanReason
                + " retained=" + retainedSnapshot + " total=" + totalSnapshot);
        if (sink != null) {
            try {
                sink.dump(cleanReason, payload);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: [FORENSICS] auto-dump sink failed: " + e);
            }
        }
        return true;
    }

    private synchronized void append(Kind kind, String dir, String type, String peer, int epoch, String detail) {
        long now = clock.nowMs();
        long seq = ++totalRecorded;
        Entry e = new Entry(seq, now, kind, dir, type, peer, epoch, detail);
        ring[head] = e;
        head = (head + 1) % capacity;
        if (count < capacity) count++;
    }

    // ---- Export ----

    public synchronized String exportJsonl() {
        return exportJsonlLocked(clock.nowMs());
    }

    private String exportJsonlLocked(long exportedAtMs) {
        StringBuilder sb = new StringBuilder(Math.min(MAX_BUNDLE_BYTES, Math.max(256, count * 180)));
        sb.append("{\"format\":\"").append(FORMAT_VERSION)
          .append("\",\"capacity\":").append(capacity)
          .append(",\"totalRecorded\":").append(totalRecorded)
          .append(",\"retained\":").append(count)
          .append(",\"exportedAtMs\":").append(exportedAtMs)
          .append("}\n");

        int start = (count < capacity) ? 0 : head;
        for (int i = 0; i < count; i++) {
            Entry e = ring[(start + i) % capacity];
            if (e == null) continue;
            StringBuilder line = new StringBuilder(192);
            line.append("{\"seq\":").append(e.seq)
                .append(",\"tsMs\":").append(e.tsMs)
                .append(",\"kind\":\"");
            appendJsonEscaped(line, e.kind.name());
            line.append("\",\"dir\":\"");
            appendJsonEscaped(line, e.dir);
            line.append("\",\"type\":\"");
            appendJsonEscaped(line, redactText(e.type));
            line.append("\",\"peer\":\"");
            appendJsonEscaped(line, redactText(e.peer));
            line.append("\",\"epoch\":").append(e.epoch)
                .append(",\"detail\":\"");
            appendJsonEscaped(line, redactText(e.detail));
            line.append("\"}\n");

            if (sb.length() + line.length() > MAX_BUNDLE_BYTES) {
                break;
            }
            sb.append(line);
        }
        return sb.toString();
    }

    // ---- Redaction & formatting helpers ----

    public static boolean isSensitiveKey(String key) {
        if (key == null || key.isEmpty()) return false;
        String lo = key.trim().toLowerCase(Locale.ROOT);
        if ("pass".equals(lo) || "pwd".equals(lo) || "roompass".equals(lo) || "room_pass".equals(lo)) {
            return true;
        }
        for (int i = 0; i < SENSITIVE_KEY_TOKENS.length; i++) {
            if (lo.contains(SENSITIVE_KEY_TOKENS[i])) return true;
        }
        return false;
    }

    public static String redactText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        boolean clipped = raw.length() > MAX_SCAN_CHARS;
        String s = clipped ? raw.substring(0, MAX_SCAN_CHARS) : raw;
        s = s.replace('\r', ' ').replace('\n', ' ');
        s = PAT_JSON_SECRET.matcher(s).replaceAll("$1\"" + Matcher.quoteReplacement(REDACTED) + "\"");
        s = PAT_KV_SECRET.matcher(s).replaceAll("$1" + Matcher.quoteReplacement(REDACTED));
        s = PAT_BEARER.matcher(s).replaceAll("$1" + Matcher.quoteReplacement(REDACTED));
        s = PAT_STARSECTOR_SERIAL.matcher(s).replaceAll(Matcher.quoteReplacement(REDACTED));
        return clipped ? (s + "...[truncated]") : s;
    }

    static String summarizeMessage(MultiplayerMessage m) {
        StringBuilder sb = new StringBuilder(128);
        int included = 0;
        int totalFields = 0;
        for (String key : m.keys()) {
            totalFields++;
            if (included >= MAX_PACKET_FIELDS) continue;
            if (included > 0) sb.append(' ');
            String cleanKey = truncate(safeStr(key), 32);
            sb.append(cleanKey).append('=');
            if (isSensitiveKey(key)) {
                sb.append(REDACTED);
            } else {
                String val = redactText(safeStr(m.get(key, "")));
                sb.append(truncate(val, 64));
            }
            included++;
            if (sb.length() >= MAX_SUMMARY_CHARS) break;
        }
        if (totalFields > included) {
            sb.append(" +").append(totalFields - included).append("fields");
        }
        return truncate(sb.toString(), MAX_SUMMARY_CHARS);
    }

    static String formatThrowableSummary(Throwable error) {
        if (error == null) return "unknown error";
        StringBuilder sb = new StringBuilder(256);
        sb.append(error.getClass().getSimpleName());
        String msg = redactText(safeStr(error.getMessage()));
        if (!msg.isEmpty()) {
            sb.append(": ").append(truncate(msg, 180));
        }
        StackTraceElement[] stack = error.getStackTrace();
        if (stack != null && stack.length > 0) {
            sb.append(" | at ");
            int limit = Math.min(MAX_STACK_FRAMES, stack.length);
            for (int i = 0; i < limit; i++) {
                if (i > 0) sb.append(" <- ");
                StackTraceElement f = stack[i];
                String cls = f.getClassName();
                int dot = cls.lastIndexOf('.');
                String shortCls = dot >= 0 ? cls.substring(dot + 1) : cls;
                sb.append(shortCls).append('.').append(f.getMethodName())
                  .append(':').append(f.getLineNumber());
            }
        }
        return truncate(sb.toString(), MAX_STACK_CHARS);
    }

    static String truncate(String s, int maxChars) {
        if (s == null) return "";
        if (s.length() <= maxChars) return s;
        if (maxChars <= 14) return s.substring(0, Math.max(0, maxChars));
        return s.substring(0, maxChars - 14) + "...[truncated]";
    }

    private static String safeStr(String s) { return s == null ? "" : s; }

    private static void appendJsonEscaped(StringBuilder sb, String s) {
        if (s == null) return;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
    }

    private static AutoDumpSink defaultSink() {
        return new AutoDumpSink() {
            public void dump(String reason, String forensicsJsonl) {
                String summary = "";
                try {
                    if (Global.getSettings() != null) {
                        summary = MultiplayerMenuUI.debugBundleSummary()
                                + "Auto-dump reason: " + reason + "\n";
                    }
                } catch (RuntimeException ignored) {}
                try {
                    if (Global.getSettings() != null) {
                        Global.getSettings().writeTextFileToCommon(COMMON_FALLBACK_FILE, forensicsJsonl);
                    }
                } catch (Exception e) {
                    log.warn("Multiplayer: [FORENSICS] could not write fallback common snapshot: " + e);
                }
                try {
                    if (Global.getSettings() != null) {
                        String safeReason = reason.replaceAll("[^a-zA-Z0-9_-]", "_");
                        if (safeReason.length() > 32) safeReason = safeReason.substring(0, 32);
                        String outName = "multiplayer-forensics-" + safeReason + "-" + System.currentTimeMillis() + ".zip";
                        MultiplayerHelperClient.saveDebugBundleAsync(summary, forensicsJsonl, outName, null);
                    }
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: [FORENSICS] could not dispatch helper auto-dump: " + e);
                }
            }
        };
    }
}
