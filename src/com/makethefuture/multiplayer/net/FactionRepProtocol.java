package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java wire protocol and anti-loop state tracker for Shared Faction Reputation (0.5.0).
 *
 * Design:
 *  - On connect, Commander sends REP_SNAPSHOT for all known factions generically.
 *  - Officer aligns local player-to-faction standings to Commander's snapshot (ignoring unknown factions).
 *  - During play, either player's local standing changes produce REP_DELTA messages.
 *  - Applying a remote snapshot or delta immediately updates the tracker's baseline so the next
 *    local poll never echoes the change back (zero ping-pong / feedback loops).
 */
public final class FactionRepProtocol {
    public static final String REP_SNAPSHOT = "REP_SNAPSHOT";
    public static final String REP_DELTA = "REP_DELTA";

    /** Minimum standing change required to emit a delta (filters floating-point noise). */
    public static final float EPSILON = 0.0005f;
    /** Hard cap on entries per message. */
    public static final int MAX_FACTIONS = 512;

    private FactionRepProtocol() {}

    public static boolean isFactionRepMessage(String type) {
        return REP_SNAPSHOT.equals(type) || REP_DELTA.equals(type);
    }

    public static float clampRel(float rel) {
        if (Float.isNaN(rel) || Float.isInfinite(rel)) return 0f;
        if (rel < -1f) return -1f;
        if (rel > 1f) return 1f;
        return rel;
    }

    public static final class FactionStanding {
        public final String factionId;
        public final float rel;

        public FactionStanding(String factionId, float rel) {
            this.factionId = factionId == null ? "" : factionId;
            this.rel = clampRel(rel);
        }
    }

    public static final class FactionDelta {
        public final String factionId;
        public final float delta;
        public final float resultingRel;

        public FactionDelta(String factionId, float delta, float resultingRel) {
            this.factionId = factionId == null ? "" : factionId;
            this.delta = Float.isNaN(delta) || Float.isInfinite(delta) ? 0f : delta;
            this.resultingRel = clampRel(resultingRel);
        }
    }

    // ------------------------------------------------------------------ messages

    public static MultiplayerMessage snapshotMessage(long seq, List<FactionStanding> standings) {
        MultiplayerMessage m = new MultiplayerMessage(REP_SNAPSHOT);
        m.put("seq", seq);
        m.put("r", encodeStandings(standings));
        return m;
    }

    public static String encodeStandings(List<FactionStanding> standings) {
        if (standings == null || standings.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (FactionStanding s : standings) {
            if (s == null || s.factionId.isEmpty()) continue;
            if (count >= MAX_FACTIONS) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(escape(s.factionId)).append(',').append(fmt4(s.rel));
        }
        return sb.toString();
    }

    public static List<FactionStanding> decodeStandings(String raw) {
        List<FactionStanding> out = new ArrayList<FactionStanding>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_FACTIONS) break;
            List<String> f = split(rec, ',');
            if (f.size() < 2) continue;
            String id = unescapeField(f.get(0));
            if (id.isEmpty()) continue;
            try {
                out.add(new FactionStanding(id, com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(1))));
            } catch (NumberFormatException e) {
                // Skip malformed entry.
            }
        }
        return out;
    }

    public static MultiplayerMessage deltaMessage(long seq, List<FactionDelta> deltas) {
        MultiplayerMessage m = new MultiplayerMessage(REP_DELTA);
        m.put("seq", seq);
        m.put("d", encodeDeltas(deltas));
        return m;
    }

    public static String encodeDeltas(List<FactionDelta> deltas) {
        if (deltas == null || deltas.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (FactionDelta d : deltas) {
            if (d == null || d.factionId.isEmpty()) continue;
            if (count >= MAX_FACTIONS) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(escape(d.factionId)).append(',')
              .append(fmt4(d.delta)).append(',')
              .append(fmt4(d.resultingRel));
        }
        return sb.toString();
    }

    public static List<FactionDelta> decodeDeltas(String raw) {
        List<FactionDelta> out = new ArrayList<FactionDelta>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_FACTIONS) break;
            List<String> f = split(rec, ',');
            if (f.size() < 3) continue;
            String id = unescapeField(f.get(0));
            if (id.isEmpty()) continue;
            try {
                out.add(new FactionDelta(
                        id,
                        com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(1)),
                        com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(2))));
            } catch (NumberFormatException e) {
                // Skip malformed entry.
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ anti-loop sync tracker

    /**
     * Pure-Java anti-loop reputation state tracker shared between game controller and unit tests.
     */
    public static final class SyncTracker {
        private final Map<String, Float> baseline = new LinkedHashMap<String, Float>();
        private boolean initialized = false;

        public void reset() {
            baseline.clear();
            initialized = false;
        }

        public boolean isInitialized() {
            return initialized;
        }

        /** Seeds the baseline from local standings (used by Commander on link start). */
        public List<FactionStanding> seedFromLocal(Map<String, Float> localStandings) {
            baseline.clear();
            List<FactionStanding> snapshot = new ArrayList<FactionStanding>();
            if (localStandings != null) {
                for (Map.Entry<String, Float> e : localStandings.entrySet()) {
                    String id = e.getKey();
                    if (id == null || id.isEmpty() || e.getValue() == null) continue;
                    float rel = clampRel(e.getValue().floatValue());
                    baseline.put(id, Float.valueOf(rel));
                    snapshot.add(new FactionStanding(id, rel));
                }
            }
            initialized = true;
            return snapshot;
        }

        /**
         * Applies a Commander REP_SNAPSHOT to the Officer's known factions.
         * Returns the exact faction->rel updates that should be written to the game.
         * Unknown factions (not present in {@code localKnownFactions}) are safely ignored.
         */
        public Map<String, Float> applyRemoteSnapshot(
                List<FactionStanding> snapshot,
                Map<String, Float> localKnownFactions) {
            Map<String, Float> toWrite = new LinkedHashMap<String, Float>();
            baseline.clear();
            // Seed baseline with local values first so any local-only faction won't spuriously delta.
            if (localKnownFactions != null) {
                for (Map.Entry<String, Float> e : localKnownFactions.entrySet()) {
                    if (e.getKey() == null || e.getKey().isEmpty() || e.getValue() == null) continue;
                    baseline.put(e.getKey(), Float.valueOf(clampRel(e.getValue().floatValue())));
                }
            }
            if (snapshot != null) {
                for (FactionStanding s : snapshot) {
                    if (s == null || s.factionId.isEmpty()) continue;
                    if (localKnownFactions == null || !localKnownFactions.containsKey(s.factionId)) continue;
                    float target = clampRel(s.rel);
                    Float cur = localKnownFactions.get(s.factionId);
                    if (cur == null || Math.abs(cur.floatValue() - target) >= EPSILON) {
                        toWrite.put(s.factionId, Float.valueOf(target));
                    }
                    baseline.put(s.factionId, Float.valueOf(target));
                }
            }
            initialized = true;
            return toWrite;
        }

        /**
         * Polls current local standings against the baseline.
         * Returns deltas to send to the partner, and advances the baseline immediately.
         * Returns empty list if not yet initialized (e.g. Officer waiting for initial snapshot).
         */
        public List<FactionDelta> pollLocalChanges(Map<String, Float> localStandings) {
            List<FactionDelta> out = new ArrayList<FactionDelta>();
            if (!initialized || localStandings == null) return out;
            for (Map.Entry<String, Float> e : localStandings.entrySet()) {
                String id = e.getKey();
                if (id == null || id.isEmpty() || e.getValue() == null) continue;
                float cur = clampRel(e.getValue().floatValue());
                Float prev = baseline.get(id);
                if (prev == null) {
                    // Newly appearing dynamic faction: record baseline without spamming delta.
                    baseline.put(id, Float.valueOf(cur));
                    continue;
                }
                float diff = cur - prev.floatValue();
                if (Math.abs(diff) >= EPSILON) {
                    baseline.put(id, Float.valueOf(cur));
                    out.add(new FactionDelta(id, diff, cur));
                }
            }
            return out;
        }

        /**
         * Applies incoming REP_DELTA entries from the partner to local standings.
         * Returns the exact faction->newRel map to write into the game, and updates
         * the baseline so the next local poll will NOT echo the change back.
         */
        public Map<String, Float> applyRemoteDeltas(
                List<FactionDelta> deltas,
                Map<String, Float> localStandings) {
            Map<String, Float> toWrite = new LinkedHashMap<String, Float>();
            if (!initialized || deltas == null || localStandings == null) return toWrite;
            for (FactionDelta d : deltas) {
                if (d == null || d.factionId.isEmpty()) continue;
                if (!localStandings.containsKey(d.factionId)) continue; // ignore unknown faction safely
                Float curObj = localStandings.get(d.factionId);
                float cur = curObj == null ? 0f : clampRel(curObj.floatValue());
                float applied = clampRel(cur + d.delta);
                // If within small rounding drift of sender's resultingRel, snap to sender's exact value.
                if (Math.abs(applied - d.resultingRel) < 0.02f) {
                    applied = clampRel(d.resultingRel);
                }
                baseline.put(d.factionId, Float.valueOf(applied));
                if (Math.abs(applied - cur) >= EPSILON) {
                    toWrite.put(d.factionId, Float.valueOf(applied));
                }
            }
            return toWrite;
        }

        /** Read-only view of the tracked baseline for tests/diagnostics. */
        public Float getBaseline(String factionId) {
            return baseline.get(factionId);
        }
    }

    // ------------------------------------------------------------------ formatting & escaping

    static String fmt4(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) v = 0f;
        long t = Math.round(v * 10000.0);
        boolean neg = t < 0;
        if (neg) t = -t;
        long whole = t / 10000;
        long frac = t % 10000;
        StringBuilder sb = new StringBuilder();
        if (neg && t != 0) sb.append('-');
        sb.append(whole).append('.');
        if (frac < 1000) sb.append('0');
        if (frac < 100) sb.append('0');
        if (frac < 10) sb.append('0');
        sb.append(frac);
        return sb.toString();
    }

    static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == ',' || c == ';') sb.append('\\');
            sb.append(c);
        }
        return sb.toString();
    }

    static List<String> split(String s, char sep) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                cur.append('\\').append(c);
                esc = false;
            } else if (c == '\\') {
                esc = true;
            } else if (c == sep) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (esc) cur.append('\\');
        out.add(cur.toString());
        return out;
    }

    static String unescapeField(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                sb.append(c);
                esc = false;
            } else if (c == '\\') {
                esc = true;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
