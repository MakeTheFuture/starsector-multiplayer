package com.makethefuture.multiplayer.net;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;

/**
 * 0.5.0: connection quality for the always-visible in-game readout and the Multiplayer window.
 * Pure Java (no game classes), so it can be tested outside the game.
 *
 * Tracks live round-trip time (ping), upload and download rates, and whether outgoing updates
 * are backing up. Decides between three looks:
 *   GOOD  - direct connection, healthy: shown muted
 *   RELAY - connected through the relay: shown amber
 *   SLOW  - ping above 250 ms, or outgoing updates backing up: shown red
 */
public final class ConnectionQuality {
    public static final int SLOW_PING_MS = 250;
    /** Outgoing messages waiting to be written for this long count as backing up. */
    public static final long BACKLOG_SLOW_MS = 2000L;
    /** Outgoing messages waiting at once that count as backing up. */
    public static final long BACKLOG_SLOW_COUNT = 40L;
    /** How much ping history is smoothed over. */
    private static final int PING_SAMPLES = 4;
    private static final long RATE_WINDOW_MS = 3000L;

    public enum Level { GOOD, RELAY, SLOW }

    public static final String DIRECT = "Direct";
    public static final String RELAYED = "Relayed";
    public static final String DIRECT_LAN = "Direct LAN";
    public static final String CONNECTED = "Connected";
    public static final String SLOW_TEXT = "Slow connection";

    private final Deque<Integer> pings = new ArrayDeque<Integer>();
    private int pingMs = -1;

    private long lastSampleMs = -1;
    private long lastUpBytes = 0;
    private long lastDownBytes = 0;
    private double upBytesPerSec = 0;
    private double downBytesPerSec = 0;

    private long backlogSinceMs = -1;
    private long lastHeartbeatMs = -1;
    private boolean backlogSlow = false;

    private String connectionType = CONNECTED;

    public void reset() {
        pings.clear();
        pingMs = -1;
        lastSampleMs = -1;
        lastUpBytes = 0;
        lastDownBytes = 0;
        upBytesPerSec = 0;
        downBytesPerSec = 0;
        backlogSinceMs = -1;
        lastHeartbeatMs = -1;
        backlogSlow = false;
        connectionType = CONNECTED;
    }

    /** Records one measured round trip in milliseconds (negative values are ignored). */
    public void addPingSample(long rttMs) {
        lastHeartbeatMs = System.currentTimeMillis();
        if (rttMs < 0) return;
        int v = (int) Math.min(rttMs, 60000L);
        pings.addLast(Integer.valueOf(v));
        while (pings.size() > PING_SAMPLES) pings.removeFirst();
        int sum = 0;
        for (Integer p : pings) sum += p.intValue();
        pingMs = Math.round(sum / (float) pings.size());
    }

    /** Uses a ping reported by the Multiplayer Helper, if it has one. */
    public void setHelperPing(int ms) {
        if (ms >= 0) addPingSample(ms);
    }

    public int getPingMs() { return pingMs; }
    /** Records an explicit heartbeat timestamp (also used by unit tests). */
    public void noteHeartbeat(long nowMs) { lastHeartbeatMs = nowMs; }
    /** True when at least one heartbeat was received and none has arrived for more than thresholdMs. */
    public boolean isStalled(long nowMs, long thresholdMs) {
        return lastHeartbeatMs > 0L && (nowMs - lastHeartbeatMs) > thresholdMs;
    }

    /**
     * Updates upload/download rates from total byte counters. Call regularly (about once a second).
     * Counters that went backwards (a new connection) restart the measurement.
     */
    public void sampleBytes(long nowMs, long totalUp, long totalDown) {
        if (lastSampleMs < 0 || totalUp < lastUpBytes || totalDown < lastDownBytes || nowMs < lastSampleMs) {
            lastSampleMs = nowMs;
            lastUpBytes = totalUp;
            lastDownBytes = totalDown;
            return;
        }
        long dt = nowMs - lastSampleMs;
        if (dt < 250L) return;
        double up = (totalUp - lastUpBytes) * 1000.0 / dt;
        double down = (totalDown - lastDownBytes) * 1000.0 / dt;
        // Smooth a little so the numbers do not jump about.
        double w = Math.min(1.0, dt / (double) RATE_WINDOW_MS);
        upBytesPerSec = lastUpBytes == totalUp && upBytesPerSec == 0 ? 0 : upBytesPerSec + (up - upBytesPerSec) * Math.max(w, 0.34);
        downBytesPerSec = lastDownBytes == totalDown && downBytesPerSec == 0 ? 0 : downBytesPerSec + (down - downBytesPerSec) * Math.max(w, 0.34);
        if (totalUp == lastUpBytes) upBytesPerSec *= 0.5;
        if (totalDown == lastDownBytes) downBytesPerSec *= 0.5;
        lastSampleMs = nowMs;
        lastUpBytes = totalUp;
        lastDownBytes = totalDown;
    }

    public double getUpBytesPerSec() { return upBytesPerSec; }
    public double getDownBytesPerSec() { return downBytesPerSec; }

    /** Notes how many outgoing messages are still waiting to be written. */
    public void noteBacklog(long nowMs, long pendingMessages) {
        if (pendingMessages >= BACKLOG_SLOW_COUNT) {
            if (backlogSinceMs < 0) backlogSinceMs = nowMs - BACKLOG_SLOW_MS; // many at once: slow right away
        }
        if (pendingMessages > 0) {
            if (backlogSinceMs < 0) backlogSinceMs = nowMs;
            backlogSlow = nowMs - backlogSinceMs >= BACKLOG_SLOW_MS;
        } else {
            backlogSinceMs = -1;
            backlogSlow = false;
        }
    }

    public boolean isBacklogSlow() { return backlogSlow; }

    /**
     * Sets the connection type from the Multiplayer Helper's report ("direct", "relayed" or "none").
     * When the helper is not carrying the link (direct LAN play), the link is a direct local connection.
     */
    public void setConnectionType(String helperType, boolean helperCarriesLink) {
        connectionType = labelFor(helperType, helperCarriesLink);
    }

    public String getConnectionType() { return connectionType; }

    /** Pure: player-facing connection type name. */
    public static String labelFor(String helperType, boolean helperCarriesLink) {
        String t = helperType == null ? "" : helperType.trim().toLowerCase(Locale.ROOT);
        if ("relayed".equals(t) || "relay".equals(t)) return RELAYED;
        if ("direct".equals(t)) return DIRECT;
        if (!helperCarriesLink) return DIRECT_LAN;
        return CONNECTED;
    }

    public boolean isSlow() {
        return (pingMs > SLOW_PING_MS) || backlogSlow;
    }

    public Level level() {
        if (isSlow()) return Level.SLOW;
        if (RELAYED.equals(connectionType)) return Level.RELAY;
        return Level.GOOD;
    }

    /** Pure: formats bytes per second as KB/s, e.g. "0 KB/s", "4 KB/s", "12.5 KB/s" below 10. */
    public static String formatRate(double bytesPerSec) {
        if (Double.isNaN(bytesPerSec) || bytesPerSec < 0) bytesPerSec = 0;
        double kb = bytesPerSec / 1024.0;
        if (kb < 0.05) return "0 KB/s";
        if (kb < 10) return String.format(Locale.US, "%.1f KB/s", kb);
        return Math.round(kb) + " KB/s";
    }

    private String pingText() {
        return pingMs < 0 ? "" : pingMs + " ms";
    }

    /** Compact in-game readout, e.g. "Direct - 12 ms", "Relayed - 80 ms", "Slow connection - 310 ms". */
    public String compactText() {
        String p = pingText();
        if (isSlow()) return p.isEmpty() ? SLOW_TEXT : SLOW_TEXT + " - " + p;
        return p.isEmpty() ? connectionType : connectionType + " - " + p;
    }

    /** Full readout for the Multiplayer window, e.g. "Direct (12 ms) - Up 4 KB/s - Down 3 KB/s". */
    public String detailText() {
        StringBuilder sb = new StringBuilder();
        if (isSlow()) {
            sb.append(SLOW_TEXT).append(" - ").append(connectionType);
            if (pingMs >= 0) sb.append(" (").append(pingMs).append(" ms)");
        } else {
            sb.append(connectionType);
            if (pingMs >= 0) sb.append(" (").append(pingMs).append(" ms)");
        }
        sb.append(" - Up ").append(formatRate(upBytesPerSec));
        sb.append(" - Down ").append(formatRate(downBytesPerSec));
        return sb.toString();
    }
}
