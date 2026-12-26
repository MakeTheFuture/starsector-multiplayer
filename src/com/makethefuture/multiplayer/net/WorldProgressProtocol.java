package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 0.8.0: Wire protocol and pure-Java trackers for shared world progress:
 *   WLD_SURVEY - Planet survey levels (NONE < SEEN < PRELIMINARY < FULL, strictly monotonic)
 *                and ruins-explored flags.
 *   WLD_ENTITY - Salvageable/derelict entities & inactive gates scanned/salvaged/removed.
 *   WLD_RELAY  - Stable-location structures (comm relays, nav buoys, sensor arrays):
 *                built, claimed, hacked/jammed, or destroyed.
 *   WLD_MEM    - Generic sector & faction MemoryAPI progression flags (allowlist/denylist filtered)
 *                plus bounty/base/cell intel completion events.
 *
 * Zero hardcoded vanilla IDs; pure Java (no Starsector API imports).
 */
public final class WorldProgressProtocol {
    public static final String WLD_SURVEY = "WLD_SURVEY";
    public static final String WLD_ENTITY = "WLD_ENTITY";
    public static final String WLD_RELAY = "WLD_RELAY";
    public static final String WLD_MEM = "WLD_MEM";

    public static final int SURVEY_NONE = 0;
    public static final int SURVEY_SEEN = 1;
    public static final int SURVEY_PRELIMINARY = 2;
    public static final int SURVEY_FULL = 3;

    public static final String STATE_REMOVED = "REMOVED";
    public static final String STATE_SALVAGED = "SALVAGED";
    public static final String STATE_EXPLORED = "EXPLORED";
    public static final String STATE_GATE_SCANNED = "GATE_SCANNED";

    public static final String MEM_BOOL = "B";
    public static final String MEM_INT = "I";
    public static final String MEM_FLOAT = "F";
    public static final String MEM_STRING = "S";
    public static final String MEM_UNSET = "U";

    public static final String REASON_COMPLETED = "COMPLETED";
    public static final String REASON_DESTROYED = "DESTROYED";
    public static final String REASON_EXPIRED = "EXPIRED";

    public static final int MAX_ENTRIES = 160;

    private WorldProgressProtocol() {}

    public static boolean isWorldProgressMessage(String type) {
        return WLD_SURVEY.equals(type)
                || WLD_ENTITY.equals(type)
                || WLD_RELAY.equals(type)
                || WLD_MEM.equals(type);
    }

    public static int clampSurveyRank(int rank) {
        if (rank < SURVEY_NONE) return SURVEY_NONE;
        if (rank > SURVEY_FULL) return SURVEY_FULL;
        return rank;
    }

    // ------------------------------------------------------------------ WLD_SURVEY

    public static final class SurveyProgress {
        public String marketId = "";
        public String planetEntityId = "";
        public int levelRank = SURVEY_NONE;
        public boolean ruinsExplored = false;

        public SurveyProgress() {}

        public SurveyProgress(String marketId, String planetEntityId, int levelRank, boolean ruinsExplored) {
            this.marketId = marketId == null ? "" : marketId;
            this.planetEntityId = planetEntityId == null ? "" : planetEntityId;
            this.levelRank = clampSurveyRank(levelRank);
            this.ruinsExplored = ruinsExplored;
        }
    }

    public static MultiplayerMessage buildSurveyMsg(String originPeerId, long seq, List<SurveyProgress> list) {
        MultiplayerMessage m = new MultiplayerMessage(WLD_SURVEY);
        m.put("origin", originPeerId == null ? "" : originPeerId);
        m.put("seq", seq);
        m.put("s", encodeSurveys(list));
        return m;
    }

    public static String encodeSurveys(List<SurveyProgress> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (SurveyProgress e : list) {
            if (e == null || (isEmpty(e.marketId) && isEmpty(e.planetEntityId))) continue;
            if (n >= MAX_ENTRIES) break;
            if (n > 0) sb.append(';');
            n++;
            sb.append(escape(e.marketId)).append(',')
              .append(escape(e.planetEntityId)).append(',')
              .append(clampSurveyRank(e.levelRank)).append(',')
              .append(e.ruinsExplored ? '1' : '0');
        }
        return sb.toString();
    }

    public static List<SurveyProgress> decodeSurveys(String encoded) {
        List<SurveyProgress> out = new ArrayList<SurveyProgress>();
        if (encoded == null || encoded.isEmpty()) return out;
        for (String rec : split(encoded, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 4) continue;
            String mid = unescape(f.get(0));
            String pid = unescape(f.get(1));
            if (mid.isEmpty() && pid.isEmpty()) continue;
            out.add(new SurveyProgress(mid, pid, parseInt(f.get(2), 0), "1".equals(f.get(3))));
            if (out.size() >= MAX_ENTRIES) break;
        }
        return out;
    }

    /** Monotonic survey & ruins tracker: never downgrades a higher survey level or un-explores ruins. */
    public static final class SurveyProgressTracker {
        private final Map<String, SurveyProgress> best = new LinkedHashMap<String, SurveyProgress>();

        public void reset() {
            best.clear();
        }

        private static String keyOf(SurveyProgress sp) {
            return !isEmpty(sp.marketId) ? sp.marketId : sp.planetEntityId;
        }

        /** Seeds and returns all entries with level > NONE or ruinsExplored. */
        public List<SurveyProgress> seedAndSnapshot(List<SurveyProgress> current) {
            best.clear();
            List<SurveyProgress> out = new ArrayList<SurveyProgress>();
            if (current == null) return out;
            for (SurveyProgress sp : current) {
                if (sp == null) continue;
                String k = keyOf(sp);
                if (k.isEmpty()) continue;
                SurveyProgress copy = new SurveyProgress(sp.marketId, sp.planetEntityId, sp.levelRank, sp.ruinsExplored);
                best.put(k, copy);
                if (copy.levelRank > SURVEY_NONE || copy.ruinsExplored) {
                    out.add(copy);
                }
            }
            return out;
        }

        /** Returns only strictly upgraded entries since last poll/apply. */
        public List<SurveyProgress> pollLocalUpgrades(List<SurveyProgress> current) {
            List<SurveyProgress> upgrades = new ArrayList<SurveyProgress>();
            if (current == null) return upgrades;
            for (SurveyProgress sp : current) {
                if (sp == null) continue;
                String k = keyOf(sp);
                if (k.isEmpty()) continue;
                SurveyProgress prev = best.get(k);
                int prevRank = prev == null ? SURVEY_NONE : prev.levelRank;
                boolean prevRuins = prev != null && prev.ruinsExplored;
                int nextRank = Math.max(prevRank, clampSurveyRank(sp.levelRank));
                boolean nextRuins = prevRuins || sp.ruinsExplored;
                if (nextRank > prevRank || (nextRuins && !prevRuins)) {
                    SurveyProgress merged = new SurveyProgress(sp.marketId, sp.planetEntityId, nextRank, nextRuins);
                    best.put(k, merged);
                    upgrades.add(merged);
                }
            }
            return upgrades;
        }

        /** Applies remote survey updates monotonically; returns only entries that actually upgraded local state. */
        public List<SurveyProgress> mergeRemote(List<SurveyProgress> incoming) {
            List<SurveyProgress> toApply = new ArrayList<SurveyProgress>();
            if (incoming == null) return toApply;
            for (SurveyProgress sp : incoming) {
                if (sp == null) continue;
                String k = keyOf(sp);
                if (k.isEmpty()) continue;
                SurveyProgress prev = best.get(k);
                int prevRank = prev == null ? SURVEY_NONE : prev.levelRank;
                boolean prevRuins = prev != null && prev.ruinsExplored;
                int nextRank = Math.max(prevRank, clampSurveyRank(sp.levelRank));
                boolean nextRuins = prevRuins || sp.ruinsExplored;
                if (nextRank > prevRank || (nextRuins && !prevRuins)) {
                    SurveyProgress merged = new SurveyProgress(sp.marketId, sp.planetEntityId, nextRank, nextRuins);
                    best.put(k, merged);
                    toApply.add(merged);
                }
            }
            return toApply;
        }
    }

    // ------------------------------------------------------------------ WLD_ENTITY

    public static final class EntityProgress {
        public String entityId = "";
        public String locationId = "";
        public String state = STATE_SALVAGED;
        public String memoryFlag = "";

        public EntityProgress() {}

        public EntityProgress(String entityId, String locationId, String state, String memoryFlag) {
            this.entityId = entityId == null ? "" : entityId;
            this.locationId = locationId == null ? "" : locationId;
            this.state = state == null ? STATE_SALVAGED : state;
            this.memoryFlag = memoryFlag == null ? "" : memoryFlag;
        }

        public String dedupKey() {
            return locationId + "|" + entityId + "|" + state + "|" + memoryFlag;
        }
    }

    public static MultiplayerMessage buildEntityMsg(String originPeerId, long seq, List<EntityProgress> list) {
        MultiplayerMessage m = new MultiplayerMessage(WLD_ENTITY);
        m.put("origin", originPeerId == null ? "" : originPeerId);
        m.put("seq", seq);
        m.put("e", encodeEntities(list));
        return m;
    }

    public static String encodeEntities(List<EntityProgress> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (EntityProgress e : list) {
            if (e == null || isEmpty(e.entityId)) continue;
            if (n >= MAX_ENTRIES) break;
            if (n > 0) sb.append(';');
            n++;
            sb.append(escape(e.entityId)).append(',')
              .append(escape(e.locationId)).append(',')
              .append(escape(e.state)).append(',')
              .append(escape(e.memoryFlag));
        }
        return sb.toString();
    }

    public static List<EntityProgress> decodeEntities(String encoded) {
        List<EntityProgress> out = new ArrayList<EntityProgress>();
        if (encoded == null || encoded.isEmpty()) return out;
        for (String rec : split(encoded, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 4) continue;
            String eid = unescape(f.get(0));
            if (eid.isEmpty()) continue;
            out.add(new EntityProgress(eid, unescape(f.get(1)), unescape(f.get(2)), unescape(f.get(3))));
            if (out.size() >= MAX_ENTRIES) break;
        }
        return out;
    }

    /** Tracks applied/emitted salvage & gate entity events for idempotence and echo suppression. */
    public static final class EntityProgressTracker {
        private final Set<String> seenKeys = new LinkedHashSet<String>();
        private final Map<String, EntityProgress> allKnown = new LinkedHashMap<String, EntityProgress>();

        public void reset() {
            seenKeys.clear();
            allKnown.clear();
        }

        public boolean recordIfNew(EntityProgress ep) {
            if (ep == null || isEmpty(ep.entityId)) return false;
            String k = ep.dedupKey();
            if (seenKeys.contains(k)) return false;
            seenKeys.add(k);
            allKnown.put(k, ep);
            return true;
        }

        public List<EntityProgress> snapshotAll() {
            return new ArrayList<EntityProgress>(allKnown.values());
        }
    }

    // ------------------------------------------------------------------ WLD_RELAY

    public static final class RelayState {
        public String entityId = "";
        public String locationId = "";
        public String customTypeId = "";
        public String factionId = "";
        public String orbitFocusId = "";
        public float orbitRadius = 0f;
        public float orbitAngle = 0f;
        public float orbitDays = 0f;
        public float x = 0f;
        public float y = 0f;
        public boolean makeshift = false;
        public boolean hacked = false;
        public boolean jammed = false;
        public boolean destroyed = false;
        public boolean sniffer = false;

        public String signature() {
            return safe(entityId) + "|" + safe(locationId) + "|" + safe(customTypeId)
                    + "|" + safe(factionId) + "|" + (makeshift ? '1' : '0')
                    + "|" + (hacked ? '1' : '0') + "|" + (jammed ? '1' : '0')
                    + "|" + (destroyed ? '1' : '0') + "|" + (sniffer ? '1' : '0');
        }
    }

    public static MultiplayerMessage buildRelayMsg(String originPeerId, long seq, List<RelayState> list) {
        MultiplayerMessage m = new MultiplayerMessage(WLD_RELAY);
        m.put("origin", originPeerId == null ? "" : originPeerId);
        m.put("seq", seq);
        m.put("r", encodeRelays(list));
        return m;
    }

    public static String encodeRelays(List<RelayState> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (RelayState r : list) {
            if (r == null || isEmpty(r.entityId) || isEmpty(r.locationId)) continue;
            if (n >= MAX_ENTRIES) break;
            if (n > 0) sb.append(';');
            n++;
            sb.append(escape(r.entityId)).append(',')
              .append(escape(r.locationId)).append(',')
              .append(escape(r.customTypeId)).append(',')
              .append(escape(r.factionId)).append(',')
              .append(escape(r.orbitFocusId)).append(',')
              .append(fmtFloat(r.orbitRadius)).append(',')
              .append(fmtFloat(r.orbitAngle)).append(',')
              .append(fmtFloat(r.orbitDays)).append(',')
              .append(fmtFloat(r.x)).append(',')
              .append(fmtFloat(r.y)).append(',')
              .append(r.makeshift ? '1' : '0').append(',')
              .append(r.hacked ? '1' : '0').append(',')
              .append(r.jammed ? '1' : '0').append(',')
              .append(r.destroyed ? '1' : '0').append(',')
              .append(r.sniffer ? '1' : '0');
        }
        return sb.toString();
    }

    public static List<RelayState> decodeRelays(String encoded) {
        List<RelayState> out = new ArrayList<RelayState>();
        if (encoded == null || encoded.isEmpty()) return out;
        for (String rec : split(encoded, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 14) continue;
            RelayState r = new RelayState();
            r.entityId = unescape(f.get(0));
            r.locationId = unescape(f.get(1));
            if (r.entityId.isEmpty() || r.locationId.isEmpty()) continue;
            r.customTypeId = unescape(f.get(2));
            r.factionId = unescape(f.get(3));
            r.orbitFocusId = unescape(f.get(4));
            r.orbitRadius = parseFloat(f.get(5), 0f);
            r.orbitAngle = parseFloat(f.get(6), 0f);
            r.orbitDays = parseFloat(f.get(7), 0f);
            r.x = parseFloat(f.get(8), 0f);
            r.y = parseFloat(f.get(9), 0f);
            r.makeshift = "1".equals(f.get(10));
            r.hacked = "1".equals(f.get(11));
            r.jammed = "1".equals(f.get(12));
            r.destroyed = "1".equals(f.get(13));
            if (f.size() > 14) r.sniffer = "1".equals(f.get(14));
            out.add(r);
            if (out.size() >= MAX_ENTRIES) break;
        }
        return out;
    }

    /** Tracks stable-location structures (relays/buoys/arrays) with build/claim/hack/destroy diffs. */
    public static final class RelayProgressTracker {
        private final Map<String, RelayState> lastByKey = new LinkedHashMap<String, RelayState>();
        private final Map<String, String> lastSigByKey = new LinkedHashMap<String, String>();

        public void reset() {
            lastByKey.clear();
            lastSigByKey.clear();
        }

        private static String keyOf(RelayState r) {
            return r.locationId + "|" + r.entityId;
        }

        public void seed(List<RelayState> current) {
            lastByKey.clear();
            lastSigByKey.clear();
            if (current == null) return;
            for (RelayState r : current) {
                if (r == null || isEmpty(r.entityId) || isEmpty(r.locationId)) continue;
                String k = keyOf(r);
                lastByKey.put(k, r);
                lastSigByKey.put(k, r.signature());
            }
        }

        /** Polls local structures; emits newly built, changed (claimed/hacked/jammed), or destroyed relays. */
        public List<RelayState> pollLocalChanges(List<RelayState> current) {
            List<RelayState> diffs = new ArrayList<RelayState>();
            Set<String> seenNow = new LinkedHashSet<String>();
            if (current != null) {
                for (RelayState r : current) {
                    if (r == null || isEmpty(r.entityId) || isEmpty(r.locationId)) continue;
                    String k = keyOf(r);
                    seenNow.add(k);
                    String sig = r.signature();
                    if (!sig.equals(lastSigByKey.get(k))) {
                        lastByKey.put(k, r);
                        lastSigByKey.put(k, sig);
                        diffs.add(r);
                    }
                }
            }
            for (Map.Entry<String, RelayState> e : new ArrayList<Map.Entry<String, RelayState>>(lastByKey.entrySet())) {
                if (!seenNow.contains(e.getKey()) && !e.getValue().destroyed) {
                    RelayState gone = new RelayState();
                    gone.entityId = e.getValue().entityId;
                    gone.locationId = e.getValue().locationId;
                    gone.customTypeId = e.getValue().customTypeId;
                    gone.factionId = e.getValue().factionId;
                    gone.destroyed = true;
                    lastByKey.put(e.getKey(), gone);
                    lastSigByKey.put(e.getKey(), gone.signature());
                    diffs.add(gone);
                }
            }
            return diffs;
        }

        /** Updates only the tracked factionId for an externally-synced relay so we never echo stale hacked=false back. */
        public void noteExternalFaction(String locationId, String entityId, String factionId) {
            if (isEmpty(locationId) || isEmpty(entityId)) return;
            String k = locationId + "|" + entityId;
            RelayState prev = lastByKey.get(k);
            if (prev != null) {
                prev.factionId = factionId == null ? "" : factionId;
                lastSigByKey.put(k, prev.signature());
            }
        }

        public boolean acceptRemote(RelayState remote) {
            if (remote == null || isEmpty(remote.entityId) || isEmpty(remote.locationId)) return false;
            String k = keyOf(remote);
            String sig = remote.signature();
            if (sig.equals(lastSigByKey.get(k))) return false;
            lastByKey.put(k, remote);
            lastSigByKey.put(k, sig);
            return true;
        }

        public List<RelayState> snapshotAll() {
            return new ArrayList<RelayState>(lastByKey.values());
        }
    }

    // ------------------------------------------------------------------ WLD_MEM

    public static final class MemoryFlagDelta {
        public String scope = "sector";
        public String key = "";
        public String valType = MEM_BOOL;
        public String value = "";

        public MemoryFlagDelta() {}

        public MemoryFlagDelta(String scope, String key, String valType, String value) {
            this.scope = scope == null || scope.isEmpty() ? "sector" : scope;
            this.key = key == null ? "" : key;
            this.valType = valType == null ? MEM_STRING : valType;
            this.value = value == null ? "" : value;
        }

        public String fullKey() {
            return scope + "|" + key;
        }

        public String valueSig() {
            return valType + ":" + value;
        }
    }

    public static final class BountyCompletionEvent {
        public String intelKey = "";
        public String intelClass = "";
        public String entityId = "";
        public String locationId = "";
        public String reason = REASON_COMPLETED;

        public BountyCompletionEvent() {}

        public BountyCompletionEvent(String intelKey, String intelClass, String entityId, String locationId, String reason) {
            this.intelKey = intelKey == null ? "" : intelKey;
            this.intelClass = intelClass == null ? "" : intelClass;
            this.entityId = entityId == null ? "" : entityId;
            this.locationId = locationId == null ? "" : locationId;
            this.reason = reason == null ? REASON_COMPLETED : reason;
        }
    }

    /**
     * Explicit generic denylist + safety filter for MemoryAPI keys.
     * Filters out transient, UI, camera, tutorial, player-local, and mod-internal keys
     * without hardcoding any vanilla quest IDs.
     */
    /** Supported memory scopes for story/quest flag sync: sector, faction:<id>, player, player_person, market:<id>. */
    public static boolean isSyncableScope(String scope) {
        if (scope == null || scope.isEmpty()) return false;
        if ("sector".equals(scope) || "player".equals(scope) || "player_person".equals(scope)) return true;
        if (scope.startsWith("faction:") && scope.length() > "faction:".length()) return true;
        if (scope.startsWith("market:") && scope.length() > "market:".length()) return true;
        return false;
    }

    public static boolean isSyncableMemoryKey(String key) {
        if (key == null || key.length() < 2 || key.length() > 96) return false;
        if (!key.startsWith("$")) return false;
        String low = key.toLowerCase(Locale.ROOT);
        // Never sync our own internal flags or transient/UI/player-local keys
        if (low.startsWith("$coop") || low.startsWith("$multiplayer")) return false;
        if (low.startsWith("$ui_") || low.startsWith("$dialog") || low.startsWith("$lastdialog")) return false;
        if (low.startsWith("$temp") || low.startsWith("$tmp") || low.startsWith("$cache")) return false;
        if (low.startsWith("$tutorial") || low.startsWith("$hint") || low.startsWith("$tooltip")) return false;
        if (low.startsWith("$player_") || low.startsWith("$local_") || low.startsWith("$camera")) return false;
        if (low.contains("cooldown") || low.contains("timestamp") || low.contains("lastseen")) return false;
        if (low.contains("recent") || low.contains("shown") || low.contains("offered")) return false;
        return true;
    }

    public static MultiplayerMessage buildMemoryMsg(String originPeerId, long seq,
            List<MemoryFlagDelta> flags, List<BountyCompletionEvent> bounties) {
        MultiplayerMessage m = new MultiplayerMessage(WLD_MEM);
        m.put("origin", originPeerId == null ? "" : originPeerId);
        m.put("seq", seq);
        m.put("f", encodeMemoryFlags(flags));
        m.put("b", encodeBounties(bounties));
        return m;
    }

    public static String encodeMemoryFlags(List<MemoryFlagDelta> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (MemoryFlagDelta d : list) {
            if (d == null || !isSyncableMemoryKey(d.key)) continue;
            if (n >= MAX_ENTRIES) break;
            if (n > 0) sb.append(';');
            n++;
            sb.append(escape(d.scope)).append(',')
              .append(escape(d.key)).append(',')
              .append(escape(d.valType)).append(',')
              .append(escape(d.value));
        }
        return sb.toString();
    }

    public static List<MemoryFlagDelta> decodeMemoryFlags(String encoded) {
        List<MemoryFlagDelta> out = new ArrayList<MemoryFlagDelta>();
        if (encoded == null || encoded.isEmpty()) return out;
        for (String rec : split(encoded, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 4) continue;
            String key = unescape(f.get(1));
            if (!isSyncableMemoryKey(key)) continue;
            out.add(new MemoryFlagDelta(unescape(f.get(0)), key, unescape(f.get(2)), unescape(f.get(3))));
            if (out.size() >= MAX_ENTRIES) break;
        }
        return out;
    }

    public static String encodeBounties(List<BountyCompletionEvent> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (BountyCompletionEvent b : list) {
            if (b == null || isEmpty(b.intelKey)) continue;
            if (n >= MAX_ENTRIES) break;
            if (n > 0) sb.append(';');
            n++;
            sb.append(escape(b.intelKey)).append(',')
              .append(escape(b.intelClass)).append(',')
              .append(escape(b.entityId)).append(',')
              .append(escape(b.locationId)).append(',')
              .append(escape(b.reason));
        }
        return sb.toString();
    }

    public static List<BountyCompletionEvent> decodeBounties(String encoded) {
        List<BountyCompletionEvent> out = new ArrayList<BountyCompletionEvent>();
        if (encoded == null || encoded.isEmpty()) return out;
        for (String rec : split(encoded, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 5) continue;
            String key = unescape(f.get(0));
            if (key.isEmpty()) continue;
            out.add(new BountyCompletionEvent(key, unescape(f.get(1)), unescape(f.get(2)), unescape(f.get(3)), unescape(f.get(4))));
            if (out.size() >= MAX_ENTRIES) break;
        }
        return out;
    }

    /** Tracks safe MemoryAPI flags with echo suppression. */
    public static final class MemoryProgressTracker {
        private final Map<String, String> lastValByKey = new LinkedHashMap<String, String>();

        public void reset() {
            lastValByKey.clear();
        }

        public void seed(List<MemoryFlagDelta> current) {
            lastValByKey.clear();
            if (current == null) return;
            for (MemoryFlagDelta d : current) {
                if (d != null && isSyncableMemoryKey(d.key)) {
                    lastValByKey.put(d.fullKey(), d.valueSig());
                }
            }
        }

        public List<MemoryFlagDelta> pollLocalChanges(List<MemoryFlagDelta> current) {
            List<MemoryFlagDelta> diffs = new ArrayList<MemoryFlagDelta>();
            if (current == null) return diffs;
            for (MemoryFlagDelta d : current) {
                if (d == null || !isSyncableMemoryKey(d.key)) continue;
                String fk = d.fullKey();
                String vs = d.valueSig();
                if (!vs.equals(lastValByKey.get(fk))) {
                    lastValByKey.put(fk, vs);
                    diffs.add(d);
                }
            }
            return diffs;
        }

        public boolean acceptRemote(MemoryFlagDelta remote) {
            if (remote == null || !isSyncableMemoryKey(remote.key)) return false;
            String fk = remote.fullKey();
            String vs = remote.valueSig();
            if (vs.equals(lastValByKey.get(fk))) return false;
            lastValByKey.put(fk, vs);
            return true;
        }
    }

    // ------------------------------------------------------------------ helpers

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static String fmtFloat(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return "0";
        if (Math.abs(v - Math.round(v)) < 0.01f) return Integer.toString(Math.round(v));
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static float parseFloat(String s, float def) {
        try {
            if (s == null || s.isEmpty()) return def;
            float v = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(s.trim());
            return (Float.isNaN(v) || Float.isInfinite(v)) ? def : v;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return (s == null || s.isEmpty()) ? def : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    static String escape(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') sb.append("%25");
            else if (c == ';') sb.append("%3B");
            else if (c == ',') sb.append("%2C");
            else if (c == '|') sb.append("%7C");
            else if (c == '=') sb.append("%3D");
            else if (c == '\n') sb.append("%0A");
            else if (c == '\r') sb.append("%0D");
            else sb.append(c);
        }
        return sb.toString();
    }

    static String unescape(String s) {
        if (s == null || s.indexOf('%') < 0) return s == null ? "" : s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                String hex = s.substring(i + 1, i + 3).toUpperCase(Locale.ROOT);
                if ("25".equals(hex)) { sb.append('%'); i += 2; continue; }
                if ("3B".equals(hex)) { sb.append(';'); i += 2; continue; }
                if ("2C".equals(hex)) { sb.append(','); i += 2; continue; }
                if ("7C".equals(hex)) { sb.append('|'); i += 2; continue; }
                if ("3D".equals(hex)) { sb.append('='); i += 2; continue; }
                if ("0A".equals(hex)) { sb.append('\n'); i += 2; continue; }
                if ("0D".equals(hex)) { sb.append('\r'); i += 2; continue; }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static List<String> split(String s, char sep) {
        List<String> out = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == sep) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }
}
