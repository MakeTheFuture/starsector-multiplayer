package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java wire protocol for Hyperspace 100% sync (0.5.0):
 *  - Active hyperspace slipstreams (segments, width, burn level, params)
 *  - Active hyperspace storm cells around active players
 *  - Jump point presence, position, and destination link parity
 *
 * No Starsector API imports, so it can be thoroughly tested outside the game.
 */
public final class HyperspaceProtocol {
    public static final String HYPER_SLIP_SNAPSHOT = "HYPER_SLIP_SNAPSHOT";
    public static final String HYPER_STORM_SNAPSHOT = "HYPER_STORM_SNAPSHOT";
    public static final String HYPER_JUMP_SNAPSHOT = "HYPER_JUMP_SNAPSHOT";
    public static final String HYPER_CLEAR = "HYPER_CLEAR";

    /** Hard caps to stay well within MultiplayerProtocol.MAX_LINE_CHARS. */
    public static final int MAX_SLIPSTREAMS = 40;
    public static final int MAX_SEGMENTS_PER_STREAM = 80;
    public static final int MAX_STORM_CELLS = 400;
    public static final int MAX_JUMP_POINTS = 120;

    /** CellState ordinal values matching HyperspaceTerrainPlugin.CellState. */
    public static final int CELL_OFF = 0;
    public static final int CELL_WAIT = 1;
    public static final int CELL_SIGNAL = 2;
    public static final int CELL_STORM = 3;
    public static final int CELL_STORM_WANE = 4;

    private HyperspaceProtocol() {}

    public static boolean isHyperspaceMessage(String type) {
        return HYPER_SLIP_SNAPSHOT.equals(type)
                || HYPER_STORM_SNAPSHOT.equals(type)
                || HYPER_JUMP_SNAPSHOT.equals(type)
                || HYPER_CLEAR.equals(type);
    }

    // ------------------------------------------------------------------ slipstreams

    public static final class SlipSegment {
        public float x, y, width, bMult;

        public SlipSegment() {
            this.bMult = 1f;
        }

        public SlipSegment(float x, float y, float width, float bMult) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.bMult = bMult;
        }
    }

    public static final class SlipstreamSpec {
        public String id = "";
        public String name = "";
        public int burnLevel = 20;
        public float baseWidth = 600f;
        public float widthForMaxSpeed = 600f;
        public float accelerationMult = 1f;
        public boolean slowDown = false;
        public boolean despawning = false;
        public final List<SlipSegment> segments = new ArrayList<SlipSegment>();

        public String signature() {
            StringBuilder sb = new StringBuilder();
            sb.append(id).append('|').append(name).append('|')
              .append(burnLevel).append('|').append(fmt(baseWidth)).append('|')
              .append(fmt(widthForMaxSpeed)).append('|').append(fmt(accelerationMult)).append('|')
              .append(slowDown ? '1' : '0').append('|').append(despawning ? '1' : '0').append('|')
              .append(segments.size());
            if (!segments.isEmpty()) {
                SlipSegment first = segments.get(0);
                SlipSegment last = segments.get(segments.size() - 1);
                sb.append('|').append(fmt(first.x)).append(',').append(fmt(first.y))
                  .append('|').append(fmt(last.x)).append(',').append(fmt(last.y));
            }
            return sb.toString();
        }
    }

    /**
     * Evenly downsamples segments to at most {@code maxCount} while always preserving the
     * first and last segment so the stream's start/end geometry stays exact.
     */
    public static List<SlipSegment> downsampleSegments(List<SlipSegment> raw, int maxCount) {
        List<SlipSegment> out = new ArrayList<SlipSegment>();
        if (raw == null || raw.isEmpty() || maxCount <= 0) return out;
        if (raw.size() <= maxCount) {
            out.addAll(raw);
            return out;
        }
        if (maxCount == 1) {
            out.add(raw.get(0));
            return out;
        }
        int lastIdx = raw.size() - 1;
        for (int k = 0; k < maxCount; k++) {
            int idx = (int) Math.round((double) k * lastIdx / (maxCount - 1));
            if (idx < 0) idx = 0;
            if (idx > lastIdx) idx = lastIdx;
            out.add(raw.get(idx));
        }
        return out;
    }

    public static MultiplayerMessage slipstreamSnapshot(long seq, List<SlipstreamSpec> streams) {
        MultiplayerMessage m = new MultiplayerMessage(HYPER_SLIP_SNAPSHOT);
        m.put("seq", seq);
        m.put("s", encodeSlipstreams(streams));
        return m;
    }

    public static String encodeSlipstreams(List<SlipstreamSpec> streams) {
        if (streams == null || streams.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (SlipstreamSpec sp : streams) {
            if (sp == null || sp.id == null || sp.id.isEmpty()) continue;
            if (count >= MAX_SLIPSTREAMS) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(escape(sp.id)).append(',')
              .append(escape(sp.name == null ? "" : sp.name)).append(',')
              .append(sp.burnLevel).append(',')
              .append(fmt(sp.baseWidth)).append(',')
              .append(fmt(sp.widthForMaxSpeed)).append(',')
              .append(fmt(sp.accelerationMult)).append(',')
              .append(sp.slowDown ? '1' : '0').append(',')
              .append(sp.despawning ? '1' : '0').append(',');
            List<SlipSegment> segs = downsampleSegments(sp.segments, MAX_SEGMENTS_PER_STREAM);
            for (int i = 0; i < segs.size(); i++) {
                SlipSegment seg = segs.get(i);
                if (seg == null) continue;
                if (i > 0) sb.append('|');
                sb.append(fmt(seg.x)).append(':')
                  .append(fmt(seg.y)).append(':')
                  .append(fmt(seg.width)).append(':')
                  .append(fmt(seg.bMult));
            }
        }
        return sb.toString();
    }

    public static List<SlipstreamSpec> decodeSlipstreams(String raw) {
        List<SlipstreamSpec> out = new ArrayList<SlipstreamSpec>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_SLIPSTREAMS) break;
            List<String> f = split(rec, ',');
            if (f.size() < 9) continue;
            String id = unescapeField(f.get(0));
            if (id.isEmpty()) continue;
            try {
                SlipstreamSpec sp = new SlipstreamSpec();
                sp.id = id;
                sp.name = unescapeField(f.get(1));
                sp.burnLevel = Integer.parseInt(f.get(2));
                sp.baseWidth = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(3));
                sp.widthForMaxSpeed = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(4));
                sp.accelerationMult = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(5));
                sp.slowDown = "1".equals(f.get(6));
                sp.despawning = "1".equals(f.get(7));
                String segBlob = f.get(8);
                if (!segBlob.isEmpty()) {
                    for (String segRec : split(segBlob, '|')) {
                        if (sp.segments.size() >= MAX_SEGMENTS_PER_STREAM) break;
                        List<String> p = split(segRec, ':');
                        if (p.size() < 4) continue;
                        sp.segments.add(new SlipSegment(
                                com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(p.get(0)),
                                com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(p.get(1)),
                                com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(p.get(2)),
                                com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(p.get(3))));
                    }
                }
                out.add(sp);
            } catch (NumberFormatException e) {
                // Skip malformed record safely.
            }
        }
        return out;
    }

    public static String slipstreamsSignature(List<SlipstreamSpec> streams) {
        if (streams == null || streams.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (SlipstreamSpec sp : streams) {
            if (sp == null) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(sp.signature());
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ hyperspace storms

    public static final class StormCell {
        public int i, j;
        public int state;
        public float wait, signal, wane;

        public StormCell() {}

        public StormCell(int i, int j, int state, float wait, float signal, float wane) {
            this.i = i;
            this.j = j;
            this.state = clampCellState(state);
            this.wait = wait;
            this.signal = signal;
            this.wane = wane;
        }
    }

    public static int clampCellState(int s) {
        if (s < CELL_OFF) return CELL_OFF;
        if (s > CELL_STORM_WANE) return CELL_STORM_WANE;
        return s;
    }

    /**
     * Storm snapshot covering one or two sync windows (Commander and/or Officer cell coords).
     * {@code win} is encoded as "i1,j1,r1" or "i1,j1,r1;i2,j2,r2".
     */
    public static MultiplayerMessage stormSnapshot(long seq, String windows, List<StormCell> cells) {
        MultiplayerMessage m = new MultiplayerMessage(HYPER_STORM_SNAPSHOT);
        m.put("seq", seq);
        m.put("w", windows == null ? "" : windows);
        m.put("c", encodeStormCells(cells));
        return m;
    }

    public static String encodeStormCells(List<StormCell> cells) {
        if (cells == null || cells.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (StormCell c : cells) {
            if (c == null) continue;
            if (count >= MAX_STORM_CELLS) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(c.i).append(',')
              .append(c.j).append(',')
              .append(clampCellState(c.state)).append(',')
              .append(fmt(c.wait)).append(',')
              .append(fmt(c.signal)).append(',')
              .append(fmt(c.wane));
        }
        return sb.toString();
    }

    public static List<StormCell> decodeStormCells(String raw) {
        List<StormCell> out = new ArrayList<StormCell>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_STORM_CELLS) break;
            List<String> f = split(rec, ',');
            if (f.size() < 6) continue;
            try {
                out.add(new StormCell(
                        Integer.parseInt(f.get(0)),
                        Integer.parseInt(f.get(1)),
                        Integer.parseInt(f.get(2)),
                        com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(3)),
                        com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(4)),
                        com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(5))));
            } catch (NumberFormatException e) {
                // Skip malformed record.
            }
        }
        return out;
    }

    /** Window rectangle/circle in tile coordinates for reconciling cleared cells. */
    public static final class StormWindow {
        public final int ci, cj, radius;

        public StormWindow(int ci, int cj, int radius) {
            this.ci = ci;
            this.cj = cj;
            this.radius = Math.max(0, radius);
        }

        public boolean contains(int i, int j) {
            return Math.abs(i - ci) <= radius && Math.abs(j - cj) <= radius;
        }
    }

    public static String encodeStormWindows(List<StormWindow> windows) {
        if (windows == null || windows.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int idx = 0; idx < windows.size(); idx++) {
            StormWindow w = windows.get(idx);
            if (w == null) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(w.ci).append(',').append(w.cj).append(',').append(w.radius);
        }
        return sb.toString();
    }

    public static List<StormWindow> decodeStormWindows(String raw) {
        List<StormWindow> out = new ArrayList<StormWindow>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            List<String> f = split(rec, ',');
            if (f.size() < 3) continue;
            try {
                out.add(new StormWindow(
                        Integer.parseInt(f.get(0)),
                        Integer.parseInt(f.get(1)),
                        Integer.parseInt(f.get(2))));
            } catch (NumberFormatException e) {
                // Skip malformed window.
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ jump points

    public static final class JumpPointSpec {
        public String id = "";
        public String name = "";
        public float x, y, radius;
        public boolean starAnchor;
        public boolean gasGiantAnchor;
        public boolean orbiting;
        public String destLocId = "";
        public String destEntityId = "";
        public String destLabel = "";

        public String signature() {
            // Orbiting jump points are smoothly synced by OrbitAndClockSyncController; omit live (x, y)
            // so their orbital motion does not trigger a HYPER_JUMP_SNAPSHOT every 2.5 seconds.
            String pos = orbiting ? "orbit" : (fmt(x) + "," + fmt(y));
            return id + "|" + name + "|" + pos + "," + fmt(radius)
                    + "|" + (starAnchor ? '1' : '0') + (gasGiantAnchor ? '1' : '0')
                    + "|" + destLocId + "|" + destEntityId + "|" + destLabel;
        }
    }

    public static MultiplayerMessage jumpPointSnapshot(String locId, long seq, List<JumpPointSpec> jumps) {
        MultiplayerMessage m = new MultiplayerMessage(HYPER_JUMP_SNAPSHOT);
        m.put("loc", locId == null ? "" : locId);
        m.put("seq", seq);
        m.put("j", encodeJumpPoints(jumps));
        return m;
    }

    public static String encodeJumpPoints(List<JumpPointSpec> jumps) {
        if (jumps == null || jumps.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (JumpPointSpec jp : jumps) {
            if (jp == null || jp.id == null || jp.id.isEmpty()) continue;
            if (count >= MAX_JUMP_POINTS) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(escape(jp.id)).append(',')
              .append(escape(jp.name == null ? "" : jp.name)).append(',')
              .append(fmt(jp.x)).append(',')
              .append(fmt(jp.y)).append(',')
              .append(fmt(jp.radius)).append(',')
              .append(jp.starAnchor ? '1' : '0').append(',')
              .append(jp.gasGiantAnchor ? '1' : '0').append(',')
              .append(escape(jp.destLocId == null ? "" : jp.destLocId)).append(',')
              .append(escape(jp.destEntityId == null ? "" : jp.destEntityId)).append(',')
              .append(escape(jp.destLabel == null ? "" : jp.destLabel));
        }
        return sb.toString();
    }

    public static List<JumpPointSpec> decodeJumpPoints(String raw) {
        List<JumpPointSpec> out = new ArrayList<JumpPointSpec>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_JUMP_POINTS) break;
            List<String> f = split(rec, ',');
            if (f.size() < 10) continue;
            String id = unescapeField(f.get(0));
            if (id.isEmpty()) continue;
            try {
                JumpPointSpec jp = new JumpPointSpec();
                jp.id = id;
                jp.name = unescapeField(f.get(1));
                jp.x = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(2));
                jp.y = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(3));
                jp.radius = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(4));
                jp.starAnchor = "1".equals(f.get(5));
                jp.gasGiantAnchor = "1".equals(f.get(6));
                jp.destLocId = unescapeField(f.get(7));
                jp.destEntityId = unescapeField(f.get(8));
                jp.destLabel = unescapeField(f.get(9));
                out.add(jp);
            } catch (NumberFormatException e) {
                // Skip malformed jump point.
            }
        }
        return out;
    }

    public static String jumpPointsSignature(List<JumpPointSpec> jumps) {
        if (jumps == null || jumps.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (JumpPointSpec jp : jumps) {
            if (jp == null) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(jp.signature());
        }
        return sb.toString();
    }

    public static MultiplayerMessage clearMessage() {
        return new MultiplayerMessage(HYPER_CLEAR);
    }

    // ------------------------------------------------------------------ formatting & escaping

    static String fmt(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) v = 0f;
        long t = Math.round(v * 10.0);
        boolean neg = t < 0;
        if (neg) t = -t;
        String s = (t / 10) + "." + (t % 10);
        return neg && t != 0 ? "-" + s : s;
    }

    static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == ',' || c == ';' || c == '|' || c == ':') sb.append('\\');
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
