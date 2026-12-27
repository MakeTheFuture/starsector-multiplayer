package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java wire protocol, trackers, and helpers for Co-op Quality-of-Life features:
 *  1. Shared Map Pings & Waypoints (MAP_PING)
 *  2. Shared Exploration & Planet Surveys (SYS_DISC + host toggle KEY_SHARED_SURVEYS)
 *  3. Automatic Co-op Bounty & Salvage Splitting (LOOT_SPLIT + host toggle KEY_LOOT_SPLIT)
 *  4. Teammate Low-Fuel / Low-Supply / Distress HUD Indicators
 *  5. Click-to-Navigate target resolution
 *
 * Pure Java: no Starsector API, so it runs headless in LoopbackProtocolTest.
 */
public final class MultiplayerQolProtocol {
    public static final String MAP_PING = "MAP_PING";
    public static final String SYSTEM_DISCOVERY = "SYS_DISC";
    public static final String LOOT_SPLIT = "LOOT_SPLIT";
    public static final String LOOT_CARGO_SPLIT = "LOOT_CARGO_SPLIT";

    /** HELLO / HELLO_ACK / ROSTER field keys for Host-configurable QoL toggles. */
    public static final String KEY_SHARED_SURVEYS = "ss";
    public static final String KEY_LOOT_SPLIT = "ls";

    public static final String KIND_WAYPOINT = "waypoint";
    public static final String KIND_DISTRESS = "distress";

    public static final String REASON_BOUNTY = "bounty";
    public static final String REASON_SALVAGE = "salvage";
    public static final String REASON_BATTLE = "battle";

    public static final long DEFAULT_WAYPOINT_DURATION_MS = 90_000L;
    public static final long DEFAULT_DISTRESS_DURATION_MS = 120_000L;
    public static final long MIN_PING_DURATION_MS = 5_000L;
    public static final long MAX_PING_DURATION_MS = 300_000L;
    public static final int MAX_ACTIVE_PINGS = 16;
    public static final int MAX_PING_LABEL_CHARS = 60;
    public static final int MAX_SYSTEMS_PER_MSG = 256;
    public static final int MAX_LOOT_DEDUP_KEYS = 128;

    /** Fuel or supply ratio strictly below 20% triggers a low-resource warning badge on the HUD. */
    public static final float LOW_FUEL_THRESHOLD = 0.20f;
    public static final float LOW_SUPPLY_THRESHOLD = 0.20f;
    /** Target reserve days used to normalize supply ratio when daily consumption is known. */
    public static final float SUPPLY_RESERVE_DAYS = 30f;

    private MultiplayerQolProtocol() {}

    public static boolean isQolMessage(String type) {
        return MAP_PING.equals(type) || SYSTEM_DISCOVERY.equals(type)
                || LOOT_SPLIT.equals(type) || LOOT_CARGO_SPLIT.equals(type);
    }

    /** Pure conserved integer split for salvaged cargo commodities. */
    public static int computeCargoShare(int totalGained, int participants) {
        if (totalGained <= 0 || participants < 2) return 0;
        return totalGained / participants;
    }

    public static int computeCargoEarnerDeduction(int totalGained, int participants) {
        int share = computeCargoShare(totalGained, participants);
        return share * Math.max(0, participants - 1);
    }

    public static MultiplayerMessage lootCargoSplitMessage(String battleId, String senderId, String senderName,
                                                           String commodityId, int shareQty, int participants) {
        return new MultiplayerMessage(LOOT_CARGO_SPLIT)
                .put("bid", battleId == null ? "" : battleId)
                .put("from", senderId == null ? "" : senderId)
                .put("name", senderName == null ? "" : senderName)
                .put("cid", commodityId == null ? "" : commodityId)
                .put("qty", shareQty)
                .put("n", participants);
    }

    /** Default Shared Surveys setting for a game mode: On in PvE, Off in PvP. */
    public static boolean defaultSharedSurveysForMode(boolean pvpEnabled) {
        return !pvpEnabled;
    }

    /** Default Loot Split setting for a game mode: Shared (true) in PvE, Finder's Keepers (false) in PvP. */
    public static boolean defaultLootSplitForMode(boolean pvpEnabled) {
        return !pvpEnabled;
    }

    // ------------------------------------------------------------------ 1. Shared Map Pings & Waypoints

    public static final class PingEntry {
        public final String id;
        public final String senderId;
        public final String senderName;
        public final String locId;
        public final float x;
        public final float y;
        public final String kind; // KIND_WAYPOINT or KIND_DISTRESS
        public final String label;
        public final long createdMs;
        public final long durationMs;

        public PingEntry(String id, String senderId, String senderName, String locId,
                         float x, float y, String kind, String label, long createdMs, long durationMs) {
            this.id = cleanToken(id, 48);
            this.senderId = cleanToken(senderId, 48);
            String nm = cleanText(senderName, 36);
            this.senderName = nm.isEmpty() ? "Teammate" : nm;
            this.locId = cleanToken(locId, 96);
            this.x = Float.isFinite(x) ? x : 0f;
            this.y = Float.isFinite(y) ? y : 0f;
            this.kind = KIND_DISTRESS.equalsIgnoreCase(kind) ? KIND_DISTRESS : KIND_WAYPOINT;
            this.label = cleanText(label, MAX_PING_LABEL_CHARS);
            this.createdMs = Math.max(0L, createdMs);
            long defDur = isDistress() ? DEFAULT_DISTRESS_DURATION_MS : DEFAULT_WAYPOINT_DURATION_MS;
            long d = durationMs <= 0L ? defDur : durationMs;
            this.durationMs = Math.max(MIN_PING_DURATION_MS, Math.min(MAX_PING_DURATION_MS, d));
        }

        public boolean isDistress() {
            return KIND_DISTRESS.equals(kind);
        }

        public long expiresAtMs() {
            return createdMs + durationMs;
        }

        public boolean isExpired(long nowMs) {
            return nowMs >= expiresAtMs();
        }

        public long remainingMs(long nowMs) {
            return Math.max(0L, expiresAtMs() - nowMs);
        }
    }

    public static MultiplayerMessage pingMessage(PingEntry p) {
        MultiplayerMessage m = new MultiplayerMessage(MAP_PING);
        if (p == null) return m;
        m.put("id", p.id);
        m.put("sid", p.senderId);
        m.put("sender", p.senderName);
        m.put("loc", p.locId);
        m.put("x", Math.round(p.x * 10f) / 10f);
        m.put("y", Math.round(p.y * 10f) / 10f);
        m.put("kind", p.kind);
        if (!p.label.isEmpty()) m.put("label", p.label);
        m.put("dur", p.durationMs);
        m.put("t", p.createdMs);
        return m;
    }

    public static PingEntry decodePing(MultiplayerMessage m, long fallbackNowMs) {
        if (m == null || !MAP_PING.equals(m.type)) return null;
        String id = m.get("id", "");
        String loc = m.get("loc", "");
        if (id.isEmpty() || loc.isEmpty()) return null;
        String kind = m.get("kind", KIND_WAYPOINT);
        long defDur = KIND_DISTRESS.equalsIgnoreCase(kind) ? DEFAULT_DISTRESS_DURATION_MS : DEFAULT_WAYPOINT_DURATION_MS;
        long dur = m.getLong("dur", defDur);
        long ts = m.getLong("t", fallbackNowMs);
        // Clamp clock skew so a ping from a peer with a slightly offset clock still lives for its intended duration.
        if (fallbackNowMs > 0L && Math.abs(fallbackNowMs - ts) > 30_000L) {
            ts = fallbackNowMs;
        }
        return new PingEntry(
                id,
                m.get("sid", ""),
                m.get("sender", "Teammate"),
                loc,
                m.getFloat("x", 0f),
                m.getFloat("y", 0f),
                kind,
                m.get("label", ""),
                ts,
                dur);
    }

    /** Tracks active map pings and cleanly expires old ones. */
    public static final class PingTracker {
        private final LinkedHashMap<String, PingEntry> active = new LinkedHashMap<String, PingEntry>();

        public synchronized boolean addOrUpdate(PingEntry entry, long nowMs) {
            if (entry == null || entry.id.isEmpty() || entry.locId.isEmpty()) return false;
            if (entry.isExpired(nowMs)) return false;
            pruneExpired(nowMs);
            active.put(entry.id, entry);
            while (active.size() > MAX_ACTIVE_PINGS) {
                Iterator<String> it = active.keySet().iterator();
                if (it.hasNext()) { it.next(); it.remove(); } else break;
            }
            return true;
        }

        public synchronized List<PingEntry> pruneExpired(long nowMs) {
            List<PingEntry> removed = new ArrayList<PingEntry>();
            Iterator<Map.Entry<String, PingEntry>> it = active.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, PingEntry> e = it.next();
                if (e.getValue().isExpired(nowMs)) {
                    removed.add(e.getValue());
                    it.remove();
                }
            }
            return removed;
        }

        public synchronized PingEntry remove(String pingId) {
            if (pingId == null || pingId.isEmpty()) return null;
            return active.remove(pingId);
        }

        public synchronized List<PingEntry> listActive(long nowMs) {
            pruneExpired(nowMs);
            return new ArrayList<PingEntry>(active.values());
        }

        public synchronized PingEntry get(String pingId) {
            return active.get(pingId);
        }

        public synchronized int size() {
            return active.size();
        }

        public synchronized void clear() {
            active.clear();
        }
    }

    // ------------------------------------------------------------------ 2. Shared System Exploration

    public static MultiplayerMessage systemDiscoveryMessage(Collection<String> systemIds) {
        MultiplayerMessage m = new MultiplayerMessage(SYSTEM_DISCOVERY);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        if (systemIds != null) {
            for (String id : systemIds) {
                String clean = cleanToken(id, 96);
                if (clean.isEmpty() || clean.indexOf(',') >= 0) continue;
                if (count >= MAX_SYSTEMS_PER_MSG) break;
                if (sb.length() > 0) sb.append(',');
                sb.append(clean);
                count++;
            }
        }
        m.put("sys", sb.toString());
        return m;
    }

    public static List<String> decodeSystemDiscoveries(MultiplayerMessage m) {
        List<String> out = new ArrayList<String>();
        if (m == null || !SYSTEM_DISCOVERY.equals(m.type)) return out;
        String raw = m.get("sys", "");
        if (raw.isEmpty()) return out;
        Set<String> seen = new LinkedHashSet<String>();
        for (String part : raw.split(",")) {
            String clean = cleanToken(part, 96);
            if (!clean.isEmpty() && seen.add(clean)) {
                out.add(clean);
                if (out.size() >= MAX_SYSTEMS_PER_MSG) break;
            }
        }
        return out;
    }

    /** Anti-loop tracker for visited / charted star systems. */
    public static final class SystemDiscoveryTracker {
        private final Set<String> known = new LinkedHashSet<String>();

        public synchronized List<String> snapshotAndSeed(Collection<String> localVisited) {
            List<String> out = new ArrayList<String>();
            if (localVisited == null) return out;
            for (String id : localVisited) {
                String clean = cleanToken(id, 96);
                if (!clean.isEmpty() && known.add(clean)) out.add(clean);
            }
            return out;
        }

        public synchronized List<String> pollLocal(Collection<String> localVisited) {
            List<String> newlyVisited = new ArrayList<String>();
            if (localVisited == null) return newlyVisited;
            for (String id : localVisited) {
                String clean = cleanToken(id, 96);
                if (!clean.isEmpty() && known.add(clean)) newlyVisited.add(clean);
            }
            return newlyVisited;
        }

        public synchronized List<String> applyRemote(Collection<String> remoteVisited) {
            List<String> toApply = new ArrayList<String>();
            if (remoteVisited == null) return toApply;
            for (String id : remoteVisited) {
                String clean = cleanToken(id, 96);
                if (!clean.isEmpty() && known.add(clean)) toApply.add(clean);
            }
            return toApply;
        }

        public synchronized void reset() {
            known.clear();
        }
    }

    // ------------------------------------------------------------------ 3. Automatic Co-op Bounty & Salvage Splitting

    public static final class LootSplitPayout {
        public final String battleId;
        public final String payerId;
        public final String payerName;
        public final long totalEarned;
        public final long sharePerPlayer;
        public final int participants;
        public final String reason; // REASON_BOUNTY, REASON_SALVAGE, REASON_BATTLE

        public LootSplitPayout(String battleId, String payerId, String payerName,
                               long totalEarned, long sharePerPlayer, int participants, String reason) {
            this.battleId = cleanToken(battleId, 64);
            this.payerId = cleanToken(payerId, 48);
            String nm = cleanText(payerName, 36);
            this.payerName = nm.isEmpty() ? "Teammate" : nm;
            this.totalEarned = Math.max(0L, totalEarned);
            this.sharePerPlayer = Math.max(0L, sharePerPlayer);
            this.participants = Math.max(1, participants);
            if (REASON_SALVAGE.equalsIgnoreCase(reason)) this.reason = REASON_SALVAGE;
            else if (REASON_BATTLE.equalsIgnoreCase(reason)) this.reason = REASON_BATTLE;
            else this.reason = REASON_BOUNTY;
        }
    }

    /**
     * Pure split calculation: returns the exact per-player credit share for each teammate.
     * The earner keeps {@code totalEarned - share * (participants - 1)}, so total credits across
     * all players are strictly conserved with zero double-counting and zero negative credits.
     */
    public static long computeLootShare(long totalEarned, int participants) {
        if (totalEarned <= 0L || participants < 2) return 0L;
        return totalEarned / participants;
    }

    /** Amount deducted from the earner so they keep their own share plus any indivisible remainder. */
    public static long computeEarnerDeduction(long totalEarned, int participants) {
        long share = computeLootShare(totalEarned, participants);
        if (share <= 0L) return 0L;
        long totalOut = share * (participants - 1L);
        return Math.min(totalEarned, Math.max(0L, totalOut));
    }

    public static MultiplayerMessage lootSplitMessage(LootSplitPayout p) {
        MultiplayerMessage m = new MultiplayerMessage(LOOT_SPLIT);
        if (p == null) return m;
        m.put("bid", p.battleId);
        m.put("pid", p.payerId);
        m.put("payer", p.payerName);
        m.put("tot", p.totalEarned);
        m.put("share", p.sharePerPlayer);
        m.put("n", p.participants);
        m.put("r", p.reason);
        return m;
    }

    public static LootSplitPayout decodeLootSplit(MultiplayerMessage m) {
        if (m == null || !LOOT_SPLIT.equals(m.type)) return null;
        String bid = m.get("bid", "");
        long share = m.getLong("share", 0L);
        int n = m.getInt("n", 0);
        if (bid.isEmpty() || share <= 0L || n < 2) return null;
        long tot = m.getLong("tot", share * n);
        // Guard against inflated share claims: share may never exceed tot / n when tot is supplied.
        long maxAllowed = computeLootShare(tot, n);
        if (maxAllowed > 0L && share > maxAllowed) share = maxAllowed;
        if (share <= 0L) return null;
        return new LootSplitPayout(
                bid,
                m.get("pid", ""),
                m.get("payer", "Teammate"),
                tot,
                share,
                n,
                m.get("r", REASON_BOUNTY));
    }

    /** Prevents duplicate credit application if a LOOT_SPLIT message is ever re-delivered. */
    public static final class LootSplitDeduplicator {
        private final LinkedHashSet<String> applied = new LinkedHashSet<String>();

        public synchronized boolean tryMarkApplied(String battleId, String payerId, String reason) {
            String key = cleanToken(battleId, 64) + "|" + cleanToken(payerId, 48) + "|" + cleanToken(reason, 16);
            if (applied.contains(key)) return false;
            applied.add(key);
            while (applied.size() > MAX_LOOT_DEDUP_KEYS) {
                Iterator<String> it = applied.iterator();
                if (it.hasNext()) { it.next(); it.remove(); } else break;
            }
            return true;
        }

        public synchronized void reset() {
            applied.clear();
        }
    }

    /** Player-friendly notice shown when receiving a shared battle bounty or salvage payout. */
    public static String formatLootShareNotice(LootSplitPayout p) {
        if (p == null || p.sharePerPlayer <= 0L) return "";
        String label = REASON_SALVAGE.equals(p.reason) ? "Shared battle salvage"
                : REASON_BATTLE.equals(p.reason) ? "Shared battle payout"
                : "Shared battle bounty";
        return label + ": +" + formatCreditsWhole(p.sharePerPlayer) + " credits";
    }

    public static String formatCreditsWhole(long credits) {
        String s = Long.toString(Math.max(0L, credits));
        if (s.length() <= 3) return s;
        StringBuilder sb = new StringBuilder();
        int rem = s.length() % 3;
        if (rem > 0) sb.append(s, 0, rem);
        for (int i = rem; i < s.length(); i += 3) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s, i, i + 3);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 4. Low-Fuel / Low-Supply / Distress HUD Indicators

    /** Fuel ratio in [0, 1], or -1 if maxFuel is unknown/non-positive. */
    public static float computeFuelRatio(float fuel, float maxFuel) {
        if (!Float.isFinite(fuel) || !Float.isFinite(maxFuel) || maxFuel <= 0f) return -1f;
        float r = Math.max(0f, Math.min(1f, fuel / maxFuel));
        return r; // full float precision (was rounded to 2 decimals)
    }

    /**
     * Supply ratio in [0, 1], or -1 if fleet capacity/consumption is unknown.
     * Uses days of supply against a 30-day reserve when daily consumption is positive,
     * falling back to cargo fraction when daily consumption is zero.
     */
    public static float computeSupplyRatio(float supplies, float dailySupplyUse, float maxCargoCapacity) {
        if (!Float.isFinite(supplies)) return -1f;
        float s = Math.max(0f, supplies);
        if (Float.isFinite(dailySupplyUse) && dailySupplyUse > 0.001f) {
            float days = s / dailySupplyUse;
            float r = Math.max(0f, Math.min(1f, days / SUPPLY_RESERVE_DAYS));
            return r; // full float precision (was rounded to 2 decimals)
        }
        if (Float.isFinite(maxCargoCapacity) && maxCargoCapacity > 0f) {
            float r = Math.max(0f, Math.min(1f, s / maxCargoCapacity));
            return r; // full float precision (was rounded to 2 decimals)
        }
        return -1f;
    }

    /** Days-of-supplies value meaning "no daily use" (supplies never run out). */
    public static final float SUPPLY_DAYS_UNLIMITED = 9999f;

    /** Days of supplies left = supplies / daily use; unlimited when nothing is used per day; -1 when unknown. */
    public static float computeSupplyDays(float supplies, float dailySupplyUse) {
        if (!Float.isFinite(supplies)) return -1f;
        float s = Math.max(0f, supplies);
        if (!Float.isFinite(dailySupplyUse)) return -1f;
        if (dailySupplyUse <= 0.001f) return s > 0f ? SUPPLY_DAYS_UNLIMITED : 0f;
        return s / dailySupplyUse;
    }

    public static boolean isLowFuel(float fuelRatio) {
        return Float.isFinite(fuelRatio) && fuelRatio >= 0f && fuelRatio < LOW_FUEL_THRESHOLD;
    }

    public static boolean isLowSupplies(float supplyRatio) {
        return Float.isFinite(supplyRatio) && supplyRatio >= 0f && supplyRatio < LOW_SUPPLY_THRESHOLD;
    }

    /** Compact HUD badge text (empty when no alert is active). */
    public static String formatAlertBadges(boolean distress, float fuelRatio, float supplyRatio) {
        boolean lf = isLowFuel(fuelRatio);
        boolean ls = isLowSupplies(supplyRatio);
        if (!distress && !lf && !ls) return "";
        StringBuilder sb = new StringBuilder();
        if (distress) sb.append("SOS");
        if (lf) {
            if (sb.length() > 0) sb.append(' ');
            sb.append("FUEL");
        }
        if (ls) {
            if (sb.length() > 0) sb.append(' ');
            sb.append("SUP");
        }
        return sb.toString();
    }

    /** Plain-English tooltip describing active teammate alerts, or empty when none. */
    public static String formatAlertTooltip(String playerName, boolean distress, float fuelRatio, float supplyRatio) {
        boolean lf = isLowFuel(fuelRatio);
        boolean ls = isLowSupplies(supplyRatio);
        if (!distress && !lf && !ls) return "";
        List<String> parts = new ArrayList<String>();
        if (distress) parts.add("Distress signal active");
        if (lf) parts.add("Low fuel (" + Math.round(fuelRatio * 100f) + "%)");
        if (ls) parts.add("Low supplies (" + Math.round(supplyRatio * 100f) + "%)");
        StringBuilder sb = new StringBuilder();
        if (playerName != null && !playerName.trim().isEmpty()) {
            sb.append(playerName.trim()).append(": ");
        }
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(" | ");
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 5. Click-to-Navigate target resolution

    public enum NavigateTargetKind {
        STAND_IN_FLEET,
        STAR_SYSTEM_ANCHOR,
        HYPERSPACE_POINT,
        NONE
    }

    /** Pure: chooses what Starsector entity to lay in course for when clicking a teammate in the HUD. */
    public static NavigateTargetKind resolveNavigateTargetKind(boolean sameLocation, boolean standInAlive,
                                                               boolean targetIsStarSystem, boolean targetInHyperspace) {
        if (sameLocation && standInAlive) return NavigateTargetKind.STAND_IN_FLEET;
        if (targetIsStarSystem) return NavigateTargetKind.STAR_SYSTEM_ANCHOR;
        if (targetInHyperspace) return NavigateTargetKind.HYPERSPACE_POINT;
        return NavigateTargetKind.NONE;
    }

    // ------------------------------------------------------------------ helpers

    private static String cleanToken(String s, int maxLen) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() > maxLen) t = t.substring(0, maxLen);
        return t;
    }

    private static String cleanText(String s, int maxLen) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t') c = ' ';
            if (c < 0x20 || c == 0x7f) continue;
            sb.append(c);
        }
        return sb.toString().trim();
    }

    public static String formatDurationShort(long ms) {
        long sec = Math.max(0L, (ms + 999L) / 1000L);
        if (sec >= 60L) {
            long m = sec / 60L;
            long r = sec % 60L;
            return String.format(Locale.US, "%dm %02ds", m, r);
        }
        return sec + "s";
    }
}
