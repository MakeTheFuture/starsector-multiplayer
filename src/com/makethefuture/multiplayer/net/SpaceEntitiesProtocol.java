package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.List;

/**
 * 0.9.0: Wire protocol for world-space containers (dropped cargo pods & abandoned station storage),
 * unique megastructure memory flags (Gates, Cryosleepers, Coronal Hypershunts), and 0.98 Wormholes.
 * Pure Java (no Starsector API imports).
 */
public final class SpaceEntitiesProtocol {
    public static final String ENT_CARGO = "ENT_CARGO";
    public static final String ENT_MEGA = "ENT_MEGA";
    public static final String ENT_WORMHOLE = "ENT_WORMHOLE";
    public static final String ENT_VFX = "ENT_VFX";
    public static final String ENT_LOCK = "ENT_LOCK";

    public static final String VFX_BOMBARD = "bombard";
    public static final String VFX_RAID = "raid";

    private SpaceEntitiesProtocol() {}

    public static boolean isSpaceEntityMessage(String type) {
        return ENT_CARGO.equals(type) || ENT_MEGA.equals(type) || ENT_WORMHOLE.equals(type)
                || ENT_VFX.equals(type) || ENT_LOCK.equals(type);
    }

    public static MultiplayerMessage vfxMessage(String origin, String kind, String targetId, int count) {
        return new MultiplayerMessage(ENT_VFX)
                .put("origin", origin == null ? "" : origin)
                .put("kind", kind == null ? "" : kind)
                .put("tid", targetId == null ? "" : targetId)
                .put("n", Math.max(1, Math.min(60, count)));
    }

    public static MultiplayerMessage entityLockMessage(String origin, String entityId, boolean locked) {
        return new MultiplayerMessage(ENT_LOCK)
                .put("origin", origin == null ? "" : origin)
                .put("eid", entityId == null ? "" : entityId)
                .put("lk", locked);
    }

    public static final class ContainerSnapshot {
        public String entityId = "";
        public String locationId = "";
        public String kind = ""; // "pods" or "abandoned_station"
        public float x = 0f, y = 0f;
        public String orbitFocusId = "";
        public float orbitRadius = 0f;
        public float orbitAngle = 0f;
        public float orbitDays = 0f;
        public boolean removed = false;
        public String cargoEncoded = ""; // encoded MarketEconomyProtocol.CargoDelta list
        public boolean fromHost = true;

        public boolean hasOrbit() {
            return orbitFocusId != null && !orbitFocusId.isEmpty() && orbitDays > 0f;
        }

        /** Authoritative signature: orbiting pods key on orbit track (not live x/y/angle) so vanilla OrbitAPI runs smoothly without re-snapping. */
        public String signature() {
            if (hasOrbit()) {
                return entityId + "|" + locationId + "|" + kind
                        + "|orb:" + orbitFocusId + ":" + Math.round(orbitRadius) + ":" + Math.round(orbitDays * 10f)
                        + "|" + (removed ? "1" : "0") + "|" + cargoEncoded;
            }
            return entityId + "|" + locationId + "|" + kind + "|" + Math.round(x) + "|" + Math.round(y)
                    + "|" + (removed ? "1" : "0") + "|" + cargoEncoded;
        }

        /** Cargo-only signature used by Guests for already-synced pods so Guests never fight Host over pod position or orbit. */
        public String cargoSignature() {
            return entityId + "|" + locationId + "|" + kind + "|" + (removed ? "1" : "0") + "|" + cargoEncoded;
        }
    }

    public static final class MegaFlag {
        public final String entityId;
        public final String locationId;
        public final String key;
        public final String value; // "1", "0", or string

        public MegaFlag(String entityId, String locationId, String key, String value) {
            this.entityId = entityId == null ? "" : entityId;
            this.locationId = locationId == null ? "" : locationId;
            this.key = key == null ? "" : key;
            this.value = value == null ? "" : value;
        }
    }

    public static final class WormholePair {
        public final String idA;
        public final String locA;
        public final float xA, yA;
        public final String idB;
        public final String locB;
        public final float xB, yB;
        public final boolean stable;

        public WormholePair(String idA, String locA, float xA, float yA,
                            String idB, String locB, float xB, float yB, boolean stable) {
            this.idA = idA == null ? "" : idA;
            this.locA = locA == null ? "" : locA;
            this.xA = xA; this.yA = yA;
            this.idB = idB == null ? "" : idB;
            this.locB = locB == null ? "" : locB;
            this.xB = xB; this.yB = yB;
            this.stable = stable;
        }
    }

    public static MultiplayerMessage buildContainerMsg(String origin, long seq, ContainerSnapshot c) {
        MultiplayerMessage m = new MultiplayerMessage(ENT_CARGO);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        m.put("id", c.entityId);
        m.put("loc", c.locationId);
        m.put("k", c.kind);
        m.put("x", c.x);
        m.put("y", c.y);
        if (c.hasOrbit()) {
            m.put("of", c.orbitFocusId);
            m.put("or", c.orbitRadius);
            m.put("oa", c.orbitAngle);
            m.put("od", c.orbitDays);
        }
        m.put("rm", c.removed);
        m.put("c", c.cargoEncoded);
        return m;
    }

    public static ContainerSnapshot decodeContainerMsg(MultiplayerMessage m) {
        ContainerSnapshot c = new ContainerSnapshot();
        if (m == null) return c;
        c.entityId = m.get("id", "");
        c.locationId = m.get("loc", "");
        c.kind = m.get("k", "");
        c.x = m.getFloat("x", 0f);
        c.y = m.getFloat("y", 0f);
        c.orbitFocusId = m.get("of", "");
        c.orbitRadius = m.getFloat("or", 0f);
        c.orbitAngle = m.getFloat("oa", 0f);
        c.orbitDays = m.getFloat("od", 0f);
        c.removed = m.getBool("rm", false);
        c.cargoEncoded = m.get("c", "");
        String origin = m.get("origin", "");
        c.fromHost = origin.isEmpty() || "host".equals(origin);
        return c;
    }

    public static MultiplayerMessage buildMegaMsg(String origin, long seq, List<MegaFlag> flags) {
        MultiplayerMessage m = new MultiplayerMessage(ENT_MEGA);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < flags.size(); i++) {
            MegaFlag f = flags.get(i);
            if (i > 0) sb.append(';');
            sb.append(esc(f.entityId)).append(',')
              .append(esc(f.locationId)).append(',')
              .append(esc(f.key)).append(',')
              .append(esc(f.value));
        }
        m.put("f", sb.toString());
        return m;
    }

    public static List<MegaFlag> decodeMegaMsg(MultiplayerMessage m) {
        List<MegaFlag> out = new ArrayList<MegaFlag>();
        if (m == null) return out;
        String raw = m.get("f", "");
        if (raw.isEmpty()) return out;
        for (String rec : raw.split(";")) {
            String[] p = rec.split(",", -1);
            if (p.length < 4) continue;
            out.add(new MegaFlag(unesc(p[0]), unesc(p[1]), unesc(p[2]), unesc(p[3])));
        }
        return out;
    }

    public static MultiplayerMessage buildWormholeMsg(String origin, long seq, List<WormholePair> pairs) {
        MultiplayerMessage m = new MultiplayerMessage(ENT_WORMHOLE);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.size(); i++) {
            WormholePair w = pairs.get(i);
            if (i > 0) sb.append(';');
            sb.append(esc(w.idA)).append(',').append(esc(w.locA)).append(',')
              .append(Math.round(w.xA)).append(',').append(Math.round(w.yA)).append(',')
              .append(esc(w.idB)).append(',').append(esc(w.locB)).append(',')
              .append(Math.round(w.xB)).append(',').append(Math.round(w.yB)).append(',')
              .append(w.stable ? '1' : '0');
        }
        m.put("w", sb.toString());
        return m;
    }

    public static List<WormholePair> decodeWormholeMsg(MultiplayerMessage m) {
        List<WormholePair> out = new ArrayList<WormholePair>();
        if (m == null) return out;
        String raw = m.get("w", "");
        if (raw.isEmpty()) return out;
        for (String rec : raw.split(";")) {
            String[] p = rec.split(",", -1);
            if (p.length < 9) continue;
            out.add(new WormholePair(unesc(p[0]), unesc(p[1]), parseFloat(p[2]), parseFloat(p[3]),
                    unesc(p[4]), unesc(p[5]), parseFloat(p[6]), parseFloat(p[7]), "1".equals(p[8])));
        }
        return out;
    }

    private static String esc(String s) {
        return WireCodec.escapePercent(s, ",;");
    }

    private static String unesc(String s) {
        return WireCodec.unescapePercent(s, ",;");
    }

    private static float parseFloat(String s) {
        return WireCodec.parseFloat(s, 0f);
    }
}
