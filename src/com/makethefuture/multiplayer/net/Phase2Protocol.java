package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Wire format and pure decision logic for the 0.3.0 features. Pure Java, no game classes,
 * so it can be tested without Starsector.
 *
 * 1. Custom campaign objects (derelicts, debris fields, comm relays, caches, ...):
 *   Commander -> Officer
 *     ENTITY_SNAPSHOT|loc=<locationId>|seq=<n>|e=<record>;<record>;...
 *       record = id,kind,type,name,fac,x,y,facing,radius,extra,flag
 *         kind  = c (custom campaign entity) or t (debris-field terrain)
 *         extra = optional detail: derelict ship "variantId/CONDITION", debris "bandWidth/density"
 *         flag  = 1 if a debris field was already salvaged
 *       The full list for a location is sent every time; an object missing from a snapshot is gone.
 *     ENTITY_CLEAR|loc=<locationId>      location is no longer shared.
 *   Officer -> Commander
 *     ENTITY_EVENT|loc=<locationId>|id=<objectId>|ev=removed|fac=<factionId>
 *     ENTITY_EVENT|loc=<locationId>|id=<objectId>|ev=faction|fac=<factionId>
 *       Sent when the Officer salvages/removes or captures an object, so the Commander applies it too.
 *
 * 2. Active fleet abilities: FLEET_STATE gains "ab=<id,id,...>" (ids of abilities that are active
 *    or in progress on the sender's fleet).
 *
 * 3. Officer battles against shown Commander NPC fleets:
 *   Officer -> Commander
 *     NPC_BATTLE_START|id=<npcId>
 *     NPC_BATTLE_RESULT|id=<npcId>|name=<fleetName>|defeated=0|1|left=<shipKey,shipKey,...>|n=<remainingShips>
 *       left = keys of the enemy ships still left after the battle (see shipKey()).
 *   Commander -> Officer
 *     NPC_BATTLE_LOCK|id=<npcId>|on=0|1
 *       on=1: another player is fighting this fleet, do not engage. on=0: free again.
 *
 * Separators inside lists: records split on unescaped ';', fields on unescaped ','.
 */
public final class Phase2Protocol {
    public static final String ENTITY_SNAPSHOT = "ENTITY_SNAPSHOT";
    public static final String ENTITY_CLEAR = "ENTITY_CLEAR";
    public static final String ENTITY_EVENT = "ENTITY_EVENT";
    public static final String NPC_BATTLE_START = "NPC_BATTLE_START";
    public static final String NPC_BATTLE_RESULT = "NPC_BATTLE_RESULT";
    public static final String NPC_BATTLE_LOCK = "NPC_BATTLE_LOCK";
    public static final String QUEST_NPC_SNAPSHOT = "QUEST_NPC_SNAPSHOT";
    public static final String QUEST_NPC_ROSTER = "QUEST_NPC_ROSTER";
    public static final String QUEST_NPC_CLEAR = "QUEST_NPC_CLEAR";

    public static final String EVENT_REMOVED = "removed";
    public static final String EVENT_FACTION = "faction";

    public static final String KIND_CUSTOM = "c";
    public static final String KIND_TERRAIN = "t";
    public static final String KIND_STATION = "s";

    /** Most objects listed for one location (keeps a line well under the line limit). */
    public static final int MAX_ENTITIES = 400;
    /** Most ability ids listed for one fleet. */
    public static final int MAX_ABILITIES = 20;
    /** Safety cap on shared battle XP from a single Officer battle. */
    public static final long MAX_SHARED_BATTLE_XP = 5_000_000L;

    private Phase2Protocol() {}

    // ====================================================================== custom objects

    /** One synced custom campaign object. */
    public static final class EntityState {
        public String id = "";
        public String kind = KIND_CUSTOM;
        public String type = "";
        public String name = "";
        public String faction = "";
        public float x, y, facing, radius;
        public String extra = "";
        public boolean flag = false;

        public EntityState() {}

        public EntityState copy() {
            EntityState s = new EntityState();
            s.id = id; s.kind = kind; s.type = type; s.name = name; s.faction = faction;
            s.x = x; s.y = y; s.facing = facing; s.radius = radius; s.extra = extra; s.flag = flag;
            return s;
        }
    }

    public static MultiplayerMessage entitySnapshotMessage(String loc, long seq, List<EntityState> list) {
        return new MultiplayerMessage(ENTITY_SNAPSHOT).put("loc", loc == null ? "" : loc).put("seq", seq)
                .put("e", encodeEntities(list));
    }

    public static MultiplayerMessage entityClearMessage(String loc) {
        return new MultiplayerMessage(ENTITY_CLEAR).put("loc", loc == null ? "" : loc);
    }

    public static MultiplayerMessage entityEventMessage(String loc, String id, String event, String faction) {
        return new MultiplayerMessage(ENTITY_EVENT).put("loc", loc == null ? "" : loc).put("id", id == null ? "" : id)
                .put("ev", event == null ? "" : event).put("fac", faction == null ? "" : faction);
    }

    public static String encodeEntities(List<EntityState> list) {
        StringBuilder sb = new StringBuilder();
        if (list == null) return "";
        int n = 0;
        for (EntityState s : list) {
            if (s == null || s.id == null || s.id.isEmpty()) continue;
            if (n >= MAX_ENTITIES) break;
            if (n > 0) sb.append(';');
            n++;
            sb.append(esc(s.id)).append(',').append(esc(s.kind)).append(',').append(esc(s.type)).append(',')
              .append(esc(s.name)).append(',').append(esc(s.faction)).append(',')
              .append(WireCodec.fixedTenths(s.x)).append(',').append(WireCodec.fixedTenths(s.y)).append(',')
              .append(WireCodec.fixedTenths(s.facing)).append(',').append(WireCodec.fixedTenths(s.radius)).append(',')
              .append(esc(s.extra)).append(',').append(s.flag ? '1' : '0');
        }
        return sb.toString();
    }

    /** Parses the "e" field. Bad records are skipped, never thrown. */
    public static List<EntityState> decodeEntities(String e) {
        List<EntityState> out = new ArrayList<EntityState>();
        if (e == null || e.isEmpty()) return out;
        for (String rec : NpcMirrorProtocol.split(e, ';')) {
            List<String> p = NpcMirrorProtocol.split(rec, ',');
            if (p.size() < 11) continue;
            EntityState s = new EntityState();
            s.id = NpcMirrorProtocol.unescapeField(p.get(0));
            if (s.id.isEmpty()) continue;
            s.kind = NpcMirrorProtocol.unescapeField(p.get(1));
            s.type = NpcMirrorProtocol.unescapeField(p.get(2));
            s.name = NpcMirrorProtocol.unescapeField(p.get(3));
            s.faction = NpcMirrorProtocol.unescapeField(p.get(4));
            try {
                s.x = WireCodec.parseFiniteFloat(p.get(5));
                s.y = WireCodec.parseFiniteFloat(p.get(6));
                s.facing = WireCodec.parseFiniteFloat(p.get(7));
                s.radius = WireCodec.parseFiniteFloat(p.get(8));
            } catch (NumberFormatException ex) {
                continue;
            }
            s.extra = NpcMirrorProtocol.unescapeField(p.get(9));
            s.flag = "1".equals(p.get(10));
            out.add(s);
            if (out.size() >= MAX_ENTITIES) break;
        }
        return out;
    }

    public static Map<String, EntityState> entitiesById(List<EntityState> list) {
        Map<String, EntityState> out = new LinkedHashMap<String, EntityState>();
        if (list != null) for (EntityState s : list) if (s != null && !s.id.isEmpty()) out.put(s.id, s);
        return out;
    }

    /** What one object looked like after the Officer last applied the Commander's list. */
    public static final class Known {
        public String faction;
        public boolean flag;
        public Known(String faction, boolean flag) { this.faction = faction == null ? "" : faction; this.flag = flag; }
    }

    /** Changes the Officer made locally since the last applied Commander list. */
    public static final class LocalChanges {
        public final List<String> removed = new ArrayList<String>();
        public final Map<String, String> factionChanged = new LinkedHashMap<String, String>();
        public final List<String> flagSet = new ArrayList<String>();
    }

    /**
     * Officer: compares what the Officer's game shows now with what was there after the last applied
     * Commander list. Objects we applied that are now gone were removed by the Officer (salvaged);
     * objects whose faction or salvaged flag changed were changed by the Officer.
     */
    public static LocalChanges detectLocalChanges(Map<String, Known> known, Map<String, EntityState> currentLocal) {
        LocalChanges c = new LocalChanges();
        if (known == null) return c;
        for (Map.Entry<String, Known> e : known.entrySet()) {
            EntityState now = currentLocal == null ? null : currentLocal.get(e.getKey());
            if (now == null) {
                c.removed.add(e.getKey());
                continue;
            }
            String f = now.faction == null ? "" : now.faction;
            if (!f.equals(e.getValue().faction)) c.factionChanged.put(e.getKey(), f);
            if (!KIND_STATION.equals(now.kind) && now.flag && !e.getValue().flag) c.flagSet.add(e.getKey());
        }
        return c;
    }

    /** Officer: what to do with the local objects to match the Commander's list. */
    public static final class ReconcilePlan {
        public final List<String> remove = new ArrayList<String>();
        public final List<EntityState> spawn = new ArrayList<EntityState>();
        public final Map<String, String> setFaction = new LinkedHashMap<String, String>();
        public final List<String> setFlag = new ArrayList<String>();
        public final List<EntityState> update = new ArrayList<EntityState>();
    }

    /**
     * Officer: plans how to bring the local objects in line with the Commander's list.
     * pendingRemoved: ids the Officer removed and reported, until the Commander stops listing them.
     * pendingFaction: id -> faction the Officer set and reported, until the Commander agrees.
     */
    public static ReconcilePlan planReconcile(Map<String, EntityState> commander, Map<String, EntityState> local,
                                              java.util.Set<String> pendingRemoved, Map<String, String> pendingFaction) {
        ReconcilePlan p = new ReconcilePlan();
        if (commander == null) commander = new LinkedHashMap<String, EntityState>();
        if (local == null) local = new LinkedHashMap<String, EntityState>();
        for (String id : local.keySet()) {
            if (!commander.containsKey(id)) p.remove.add(id);
        }
        for (EntityState c : commander.values()) {
            boolean pendingGone = pendingRemoved != null && pendingRemoved.contains(c.id);
            EntityState l = local.get(c.id);
            if (l == null) {
                if (!pendingGone) p.spawn.add(c);
                continue;
            }
            if (pendingGone) {
                // The Officer removed it but it is still there (for example restored by a save): remove again.
                p.remove.add(c.id);
                continue;
            }
            String want = c.faction == null ? "" : c.faction;
            String pend = pendingFaction == null ? null : pendingFaction.get(c.id);
            String have = l.faction == null ? "" : l.faction;
            if (pend != null) {
                if (!pend.equals(have)) p.setFaction.put(c.id, pend);
            } else if (!want.isEmpty() && !want.equals(have)) {
                p.setFaction.put(c.id, want);
            }
            if (!KIND_STATION.equals(c.kind) && c.flag && !l.flag) p.setFlag.add(c.id);
            p.update.add(c);
        }
        return p;
    }

    // ====================================================================== abilities

    public static String encodeAbilities(List<String> ids) {
        StringBuilder sb = new StringBuilder();
        if (ids == null) return "";
        int n = 0;
        for (String id : ids) {
            if (id == null) continue;
            id = id.trim();
            if (id.isEmpty() || id.indexOf(',') >= 0) continue;
            if (n >= MAX_ABILITIES) break;
            if (n > 0) sb.append(',');
            sb.append(id);
            n++;
        }
        return sb.toString();
    }

    public static List<String> decodeAbilities(String csv) {
        List<String> out = new ArrayList<String>();
        if (csv == null) return out;
        for (String part : csv.split(",")) {
            String h = part.trim();
            if (h.isEmpty() || out.contains(h)) continue;
            out.add(h);
            if (out.size() >= MAX_ABILITIES) break;
        }
        return out;
    }

    /** Abilities the stand-in fleet should switch on or off to match the partner. */
    public static final class AbilityPlan {
        public final List<String> activate = new ArrayList<String>();
        public final List<String> deactivate = new ArrayList<String>();
    }

    /**
     * wanted: ability ids active on the partner. ours: ability ids we switched on earlier on the stand-in.
     * activeNow: ability ids currently active on the stand-in.
     */
    public static AbilityPlan planAbilities(List<String> wanted, java.util.Set<String> ours, java.util.Set<String> activeNow) {
        AbilityPlan p = new AbilityPlan();
        List<String> w = wanted == null ? new ArrayList<String>() : wanted;
        for (String id : w) {
            if (activeNow == null || !activeNow.contains(id)) p.activate.add(id);
        }
        if (ours != null) {
            for (String id : ours) {
                if (!w.contains(id)) p.deactivate.add(id);
            }
        }
        return p;
    }

    // ====================================================================== battles

    public static MultiplayerMessage battleStartMessage(String npcId) {
        return new MultiplayerMessage(NPC_BATTLE_START).put("id", npcId == null ? "" : npcId);
    }

    public static MultiplayerMessage battleResultMessage(String npcId, String name, boolean defeated, List<String> left) {
        return battleResultMessage(npcId, name, defeated, left, "", 0f, 0L, defeated);
    }

    public static MultiplayerMessage battleResultMessage(String npcId, String name, boolean defeated, List<String> left,
                                                  String factionId, float repDelta, long xpDelta, boolean spawnDebris) {
        return new MultiplayerMessage(NPC_BATTLE_RESULT).put("id", npcId == null ? "" : npcId)
                .put("name", name == null ? "" : name).put("defeated", defeated)
                .put("left", encodeAbilities(left)).put("n", left == null ? 0 : left.size())
                .put("fac", factionId == null ? "" : factionId.trim())
                .put("rep", formatRepDelta(repDelta))
                .put("xp", clampSharedXp(xpDelta))
                .put("debris", spawnDebris);
    }

    public static long clampSharedXp(long xp) {
        if (xp <= 0L) return 0L;
        return xp > MAX_SHARED_BATTLE_XP ? MAX_SHARED_BATTLE_XP : xp;
    }

    public static float clampRepDelta(float delta) {
        if (Float.isNaN(delta) || Float.isInfinite(delta)) return 0f;
        if (Math.abs(delta) < 0.0001f) return 0f;
        if (delta > 2.0f) return 2.0f;
        if (delta < -2.0f) return -2.0f;
        return delta;
    }

    public static String formatRepDelta(float delta) {
        float d = clampRepDelta(delta);
        if (d == 0f) return "0";
        long scaled = Math.round(d * 10000.0);
        if (scaled == 0L) return "0";
        String sign = scaled < 0 ? "-" : "";
        long abs = Math.abs(scaled);
        long whole = abs / 10000L;
        long frac = abs % 10000L;
        String f = Long.toString(frac);
        while (f.length() < 4) f = "0" + f;
        return sign + whole + "." + f;
    }

    public static float parseRepDelta(String s) {
        if (s == null || s.trim().isEmpty()) return 0f;
        try {
            return clampRepDelta(WireCodec.parseFiniteFloat(s.trim()));
        } catch (NumberFormatException e) {
            return 0f;
        }
    }

    // ====================================================================== Officer -> Commander quest fleets

    public static MultiplayerMessage questSnapshotMessage(String loc, long seq, List<NpcMirrorProtocol.NpcState> list) {
        return new MultiplayerMessage(QUEST_NPC_SNAPSHOT)
                .put("loc", loc == null ? "" : loc)
                .put("seq", seq)
                .put("f", NpcMirrorProtocol.encodeStates(list))
                .put("t", System.currentTimeMillis());
    }

    public static MultiplayerMessage questRosterMessage(NpcMirrorProtocol.NpcRoster r) {
        MultiplayerMessage q = new MultiplayerMessage(QUEST_NPC_ROSTER);
        q.put("id", r.id);
        q.put("loc", r.loc);
        q.put("name", r.name == null ? "" : r.name);
        q.put("fac", r.faction == null ? "" : r.faction);
        q.put("flag", r.flagship);
        q.put("hulls", NpcMirrorProtocol.encodeHulls(r.hulls));
        q.put("vars", NpcMirrorProtocol.encodeHulls(r.variants));
        return q;
    }

    public static MultiplayerMessage questClearMessage(String loc) {
        return new MultiplayerMessage(QUEST_NPC_CLEAR).put("loc", loc == null ? "" : loc);
    }

    public static MultiplayerMessage battleLockMessage(String npcId, boolean on) {
        return new MultiplayerMessage(NPC_BATTLE_LOCK).put("id", npcId == null ? "" : npcId).put("on", on);
    }

    /**
     * Key used to match a ship between the two games: its variant id when that variant exists in
     * both games (stock variants), otherwise its base hull id prefixed with "h:".
     */
    public static String shipKey(String variantId, boolean stockVariant, String hullId) {
        if (stockVariant && variantId != null && !variantId.trim().isEmpty() && variantId.indexOf(',') < 0) {
            return variantId.trim();
        }
        String h = hullId == null ? "" : hullId.trim();
        if (h.isEmpty() || h.indexOf(',') >= 0) h = MultiplayerProtocol.PLACEHOLDER_HULL;
        return "h:" + h;
    }

    /**
     * Commander: given the keys of the authoritative fleet's ships (in order) and the keys of the
     * ships the Officer reported left, returns the indexes of ships to remove.
     * Ships are matched by exact key first, then by hull for keys that did not match exactly.
     */
    public static List<Integer> casualties(List<String> commanderShips, List<String> leftShips) {
        List<Integer> remove = new ArrayList<Integer>();
        if (commanderShips == null) return remove;
        List<String> left = new ArrayList<String>();
        if (leftShips != null) left.addAll(leftShips);
        boolean[] keep = new boolean[commanderShips.size()];
        // exact matches
        for (int i = 0; i < commanderShips.size(); i++) {
            int j = left.indexOf(commanderShips.get(i));
            if (j >= 0) {
                keep[i] = true;
                left.remove(j);
            }
        }
        // loose matches: same hull, or one side only knows the hull
        for (int i = 0; i < commanderShips.size(); i++) {
            if (keep[i]) continue;
            String hull = hullOf(commanderShips.get(i));
            for (int j = 0; j < left.size(); j++) {
                String other = left.get(j);
                boolean loose;
                if (commanderShips.get(i).startsWith("h:") && !other.startsWith("h:")) {
                    loose = variantLooksLikeHull(other, hull);
                } else if (other.startsWith("h:") && !commanderShips.get(i).startsWith("h:")) {
                    loose = variantLooksLikeHull(commanderShips.get(i), hullOf(other));
                } else {
                    loose = false;
                }
                if (loose) {
                    keep[i] = true;
                    left.remove(j);
                    break;
                }
            }
        }
        for (int i = 0; i < commanderShips.size(); i++) if (!keep[i]) remove.add(Integer.valueOf(i));
        return remove;
    }

    /** True if a stock variant id belongs to this hull: equal to it, or "<hull>_...". */
    static boolean variantLooksLikeHull(String variant, String hull) {
        if (variant == null || hull == null || hull.isEmpty()) return false;
        return variant.equals(hull) || variant.startsWith(hull + "_");
    }

    static String hullOf(String key) {
        if (key == null) return "";
        return key.startsWith("h:") ? key.substring(2) : key;
    }

    /** Commander: player-friendly campaign message after the Officer's battle. */
    public static String battleResultNotice(String fleetName, boolean defeated, int destroyed) {
        return battleResultNotice(fleetName, defeated, destroyed, 0L, 0f);
    }

    /** Commander: player-friendly campaign message including shared XP and standing updates. */
    public static String battleResultNotice(String fleetName, boolean defeated, int destroyed,
                                            long sharedXp, float repDelta) {
        String name = fleetName == null || fleetName.trim().isEmpty() ? "an enemy fleet" : fleetName.trim();
        String base;
        if (defeated) base = "Your partner defeated " + name + "!";
        else if (destroyed <= 0) base = "Your partner engaged " + name + ".";
        else base = "Your partner engaged " + name + " (" + destroyed + (destroyed == 1 ? " ship" : " ships") + " destroyed).";

        boolean hasXp = clampSharedXp(sharedXp) > 0L;
        boolean hasRep = clampRepDelta(repDelta) != 0f;
        if (hasXp && hasRep) return base + " (Shared XP & standing updated)";
        if (hasXp) return base + " (Shared XP updated)";
        if (hasRep) return base + " (Faction standing updated)";
        return base;
    }

    // ====================================================================== helpers

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 2);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == ',' || c == ';') sb.append('\\');
            if (c == '\n' || c == '\r') { sb.append(' '); continue; }
            sb.append(c);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ custom entity debris & orbit wire helpers

    /** "d2;band;density;middle;minSize;maxSize;source;radius;focus;orbitRadius;orbitAngle;orbitDays" */
    public static String encodeDebris(float band, float density, float middle, float minSize, float maxSize,
                                      String source, float entityRadius, String[] orbit) {
        String[] o = orbit == null ? new String[] {"", "0", "0", "0"} : orbit;
        return "d2;" + WireCodec.fixed2(band, "0.50") + ";" + WireCodec.fixed2(density, "0.50") + ";"
                + WireCodec.fixed2(middle, "0.50") + ";" + WireCodec.fixed2(minSize, "0.50") + ";"
                + WireCodec.fixed2(maxSize, "0.50") + ";" + (source == null ? "" : source) + ";"
                + WireCodec.fixed2(entityRadius, "0.50") + ";"
                + o[0] + ";" + o[1] + ";" + o[2] + ";" + o[3];
    }

    /** Encodes an orbit suffix "o;focus;radius;angle;days;mode;spin". */
    public static String encodeOrbitFields(String focus, String radius, String angle, String days, String mode, float spin) {
        if (focus == null || focus.isEmpty()) return "";
        return "o;" + focus + ";" + radius + ";" + angle + ";" + days + ";" + mode + ";" + WireCodec.fixed2(spin, "0.50");
    }

    /** Splits a delimited debris/orbit payload, preserving trailing empty fields. */
    public static List<String> splitExtraFields(String extra, char sep) {
        return WireCodec.splitChar(extra, sep);
    }
}
