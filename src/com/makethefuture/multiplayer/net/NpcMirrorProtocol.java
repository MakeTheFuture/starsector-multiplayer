package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Wire format for read-only NPC fleet mirroring (0.1.5, Phase 1). Pure Java, no game classes,
 * so it can be tested without Starsector.
 *
 * Commander -> Officer:
 *   NPC_SNAPSHOT|loc=<locationId>|seq=<n>|f=<record>;<record>;...
 *     record = id,x,y,vx,vy,facing,tp     (tp = 1 if the transponder is on)
 *     One snapshot per mirrored location, about 5 times per second. The full list of NPC
 *     fleets in that location is sent every time, so a fleet missing from a snapshot has
 *     left that location or despawned. An empty list means "no NPC fleets here".
 *   NPC_ROSTER|id=<fleetId>|loc=<locationId>|name=<name>|fac=<factionId>|flag=<index>|hulls=<h1,h2,...>
 *     Sent when a fleet first appears in a mirrored location and whenever its ships,
 *     name or faction change.
 *   NPC_CLEAR|loc=<locationId>
 *     Sent when a location stops being mirrored (for example the Officer jumped away).
 *
 * Separators inside fields: records are split on unescaped ';', fields on unescaped ','.
 * A literal ';', ',' or '\' inside a value is written with a leading '\'.
 */
public final class NpcMirrorProtocol {
    public static final String NPC_SNAPSHOT = "NPC_SNAPSHOT";
    public static final String NPC_ROSTER = "NPC_ROSTER";
    public static final String NPC_CLEAR = "NPC_CLEAR";
    /** 0.9.0: Freezes an NPC fleet on all peers while any player holds it in an interaction dialog. */
    public static final String NPC_DIALOG_HOLD = "NPC_DIALOG_HOLD";

    /** Most ships listed for one NPC fleet (keeps a single line well under the line limit). */
    public static final int MAX_NPC_SHIPS = 40;

    // 0.5.0: NPC hostility & posture bitmask (optional 8th field in NPC_SNAPSHOT records).
    public static final int POSTURE_HOSTILE_TO_PLAYER       = 1 << 0;
    public static final int POSTURE_MAKE_HOSTILE            = 1 << 1;
    public static final int POSTURE_MAKE_NON_HOSTILE        = 1 << 2;
    public static final int POSTURE_MAKE_AGGRESSIVE         = 1 << 3;
    public static final int POSTURE_MAKE_ALLOW_DISENGAGE    = 1 << 4;
    public static final int POSTURE_MAKE_PREVENT_DISENGAGE  = 1 << 5;
    public static final int POSTURE_MAKE_NON_AGGRESSIVE     = 1 << 6;
    public static final int POSTURE_MAKE_HOSTILE_WHILE_TOFF = 1 << 7;

    private NpcMirrorProtocol() {}

    /** Motion and posture of one NPC fleet inside a snapshot. */
    public static final class NpcState {
        public String id = "";
        public float x, y, vx, vy, facing;
        public boolean transponder = true;
        /** 0.5.0: bitmask of POSTURE_* flags reflecting the fleet's hostility/posture toward the player. */
        public int posture = 0;

        public NpcState() {}

        public NpcState(String id, float x, float y, float vx, float vy, float facing, boolean transponder) {
            this(id, x, y, vx, vy, facing, transponder, 0);
        }

        public NpcState(String id, float x, float y, float vx, float vy, float facing, boolean transponder, int posture) {
            this.id = id == null ? "" : id;
            this.x = x; this.y = y; this.vx = vx; this.vy = vy; this.facing = facing;
            this.transponder = transponder;
            this.posture = posture;
        }
    }

    /** Ship list and name of one NPC fleet. */
    public static final class NpcRoster {
        public String id = "";
        public String loc = "";
        public String name = "";
        public String faction = "";
        /** Index of the flagship in {@link #hulls}, or -1 if unknown. */
        public int flagship = -1;
        public final List<String> hulls = new ArrayList<String>();
        /**
         * 0.3.0: ship keys parallel to {@link #hulls} (variant id for stock variants, otherwise "h:" + hull),
         * so the Officer's copy can use the real fitted variant when both games have it.
         */
        public final List<String> variants = new ArrayList<String>();

        /** String that changes whenever anything in this roster changes. */
        public String signature() {
            StringBuilder sb = new StringBuilder();
            sb.append(name).append('|').append(faction).append('|').append(flagship).append('|');
            for (String h : hulls) sb.append(h).append(',');
            sb.append('|');
            for (String v : variants) sb.append(v).append(',');
            return sb.toString();
        }
    }

    // ------------------------------------------------------------------ snapshots

    public static MultiplayerMessage snapshotMessage(String loc, long seq, List<NpcState> states) {
        return snapshotMessage(loc, seq, states, false);
    }

    /**
     * Source-authoritative snapshot with explicit broadcaster pause flag.
     * While paused, callers pass effective (0, 0) velocity without mutating vanilla fleet velocities.
     */
    public static MultiplayerMessage snapshotMessage(String loc, long seq, List<NpcState> states, boolean paused) {
        MultiplayerMessage m = new MultiplayerMessage(NPC_SNAPSHOT);
        m.put("loc", loc == null ? "" : loc);
        m.put("seq", seq);
        m.put("f", encodeStates(states));
        m.put("t", System.currentTimeMillis());
        if (paused) m.put("paused", true);
        return m;
    }

    /** True when the broadcasting region authority marked this snapshot as paused. */
    public static boolean isSnapshotPaused(MultiplayerMessage m) {
        return m != null && m.getBool("paused", false);
    }

    /**
     * Pure: effective wire velocity for a fleet snapshot. When paused, serializes (0, 0)
     * without ever mutating the Starsector fleet's real velocity vector.
     */
    public static float[] effectiveVelocity(float vx, float vy, boolean paused) {
        return paused ? new float[] { 0f, 0f } : new float[] { vx, vy };
    }

    /**
     * Pure: broadcaster cadence gate. Fires immediately on pause/unpause transitions (eliminating
     * initial overshoot on pause and restoring motion on frame 1 of unpause), and throttles steady
     * paused broadcasts to a lightweight keepalive interval.
     */
    public static boolean shouldBroadcastSnapshot(long lastSentMs, long nowMs,
                                                  boolean paused, boolean lastBroadcastPaused,
                                                  long activeIntervalMs, long pausedIntervalMs) {
        if (paused != lastBroadcastPaused) return true;
        long interval = paused ? pausedIntervalMs : activeIntervalMs;
        return nowMs - lastSentMs >= interval;
    }

    public static String encodeStates(List<NpcState> states) {
        StringBuilder sb = new StringBuilder();
        if (states == null) return "";
        boolean first = true;
        for (NpcState s : states) {
            if (s == null || s.id == null || s.id.isEmpty()) continue;
            if (!first) sb.append(';');
            first = false;
            sb.append(escape(s.id)).append(',')
              .append(WireCodec.fixedTenths(s.x)).append(',')
              .append(WireCodec.fixedTenths(s.y)).append(',')
              .append(WireCodec.fixedTenths(s.vx)).append(',')
              .append(WireCodec.fixedTenths(s.vy)).append(',')
              .append(WireCodec.fixedTenths(s.facing)).append(',')
              .append(s.transponder ? '1' : '0').append(',')
              .append(s.posture);
        }
        return sb.toString();
    }

    /** Parses the "f" field. Bad records are skipped, never thrown. */
    public static List<NpcState> decodeStates(String f) {
        List<NpcState> out = new ArrayList<NpcState>();
        if (f == null || f.isEmpty()) return out;
        for (String rec : split(f, ';')) {
            List<String> p = split(rec, ',');
            if (p.size() < 7) continue;
            String id = unescapeField(p.get(0));
            if (id.isEmpty()) continue;
            try {
                int posture = p.size() >= 8 ? Integer.parseInt(p.get(7)) : 0;
                NpcState s = new NpcState(id, WireCodec.parseFiniteFloat(p.get(1)), WireCodec.parseFiniteFloat(p.get(2)),
                        WireCodec.parseFiniteFloat(p.get(3)), WireCodec.parseFiniteFloat(p.get(4)), WireCodec.parseFiniteFloat(p.get(5)),
                        !"0".equals(p.get(6)), posture);
                out.add(s);
            } catch (NumberFormatException e) {
                // skip malformed record
            }
        }
        return out;
    }

    /** Snapshot contents as a map by fleet id, in the order received. */
    public static Map<String, NpcState> statesById(List<NpcState> states) {
        Map<String, NpcState> out = new LinkedHashMap<String, NpcState>();
        if (states != null) for (NpcState s : states) if (s != null && !s.id.isEmpty()) out.put(s.id, s);
        return out;
    }

    // ------------------------------------------------------------------ rosters

    public static MultiplayerMessage rosterMessage(NpcRoster r) {
        MultiplayerMessage m = new MultiplayerMessage(NPC_ROSTER);
        m.put("id", r.id);
        m.put("loc", r.loc);
        m.put("name", r.name == null ? "" : r.name);
        m.put("fac", r.faction == null ? "" : r.faction);
        m.put("flag", r.flagship);
        m.put("hulls", encodeHulls(r.hulls));
        m.put("vars", encodeHulls(r.variants));
        return m;
    }

    public static NpcRoster rosterFromMessage(MultiplayerMessage m) {
        NpcRoster r = new NpcRoster();
        if (m == null) return r;
        r.id = m.get("id", "");
        r.loc = m.get("loc", "");
        r.name = m.get("name", "");
        r.faction = m.get("fac", "");
        r.flagship = m.getInt("flag", -1);
        r.hulls.addAll(decodeHulls(m.get("hulls", "")));
        r.variants.addAll(decodeHulls(m.get("vars", "")));
        if (r.flagship >= r.hulls.size()) r.flagship = -1;
        return r;
    }

    public static MultiplayerMessage clearMessage(String loc) {
        return new MultiplayerMessage(NPC_CLEAR).put("loc", loc == null ? "" : loc);
    }

    public static String encodeHulls(List<String> hulls) {
        StringBuilder sb = new StringBuilder();
        if (hulls == null) return "";
        int n = 0;
        for (String h : hulls) {
            if (h == null) continue;
            h = h.trim();
            if (h.isEmpty() || h.indexOf(',') >= 0) continue;
            if (n >= MAX_NPC_SHIPS) break;
            if (n > 0) sb.append(',');
            sb.append(h);
            n++;
        }
        return sb.toString();
    }

    public static List<String> decodeHulls(String csv) {
        List<String> out = new ArrayList<String>();
        if (csv == null) return out;
        for (String part : csv.split(",")) {
            String h = part.trim();
            if (h.isEmpty()) continue;
            out.add(h);
            if (out.size() >= MAX_NPC_SHIPS) break;
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers

    static String escape(String s) {
        return WireCodec.escapeBackslash(s, ",;");
    }

    static List<String> split(String s, char sep) {
        return WireCodec.splitBackslashRaw(s, sep);
    }

    /** Removes escape backslashes from one field after splitting. */
    static String unescapeField(String s) {
        return WireCodec.unescapeBackslashField(s);
    }

    /**
     * Pure diff: ids that are mirrored now but missing from the latest snapshot, i.e. mirrors to remove.
     */
    public static List<String> missingFrom(Iterable<String> mirroredIds, Map<String, NpcState> latest) {
        List<String> out = new ArrayList<String>();
        if (mirroredIds == null) return out;
        for (String id : mirroredIds) {
            if (latest == null || !latest.containsKey(id)) out.add(id);
        }
        return out;
    }
}
