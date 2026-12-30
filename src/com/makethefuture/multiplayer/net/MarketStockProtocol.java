package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Strict, bounded wire format for Host-authoritative submarket stock snapshots. */
public final class MarketStockProtocol {
    public static final String REQUEST = "MKT_STOCK_REQ";
    public static final String SNAPSHOT = "MKT_STOCK";
    public static final String REJECT = "MKT_STOCK_REJECT";
    public static final int MAX_CHUNK_CHARS = 12000;
    public static final int MAX_CHUNKS = 128;
    public static final int MAX_ENTRIES = 8192;
    public static final int MAX_SHIPS = 1024;
    public static final int MAX_PENDING = 32;
    public static final float MAX_QUANTITY = 100000000f;

    private MarketStockProtocol() {}

    public static boolean handles(String type) {
        return REQUEST.equals(type) || SNAPSHOT.equals(type) || REJECT.equals(type);
    }

    public static boolean validId(String s) {
        return text(s, 160) && !s.isEmpty();
    }

    public static boolean text(String s, int max) {
        if (s == null || s.length() > max) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isISOControl(c)) return false;
        }
        return true;
    }

    public static long number(String s, long min, long max) {
        if (s == null || s.isEmpty() || s.length() > 18) throw new IllegalArgumentException("invalid integer");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') throw new IllegalArgumentException("invalid integer");
        }
        long v = Long.parseLong(s);
        if (v < min || v > max) throw new IllegalArgumentException("integer out of range");
        return v;
    }

    public static float decimal(String s, float min, float max, boolean exclusiveMin) {
        if (s == null || s.isEmpty() || s.length() > 32 || !s.matches("[0-9]+(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) {
            throw new IllegalArgumentException("invalid number");
        }
        float v;
        double exact;
        try {
            v = WireCodec.parseFiniteFloat(s);
            exact = WireCodec.parseFiniteDouble(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("number out of range", e);
        }
        if (Float.isNaN(v) || Float.isInfinite(v) || v > max || v < min || exact > max || exact < min
                || (exclusiveMin && v == min)) {
            throw new IllegalArgumentException("number out of range");
        }
        return v;
    }

    public static String key(String market, String submarket) {
        return market.length() + ":" + market + submarket;
    }

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' || c == ',' || c == ';' || c == '|' || c == '=' || c == '\\') {
                b.append('%').append(HEX[(c >> 4) & 15]).append(HEX[c & 15]);
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    static String unescape(String s) {
        if (s.indexOf('%') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '%') {
                b.append(c);
                continue;
            }
            if (i + 2 >= s.length()) throw new IllegalArgumentException("invalid escape");
            int hi = Character.digit(s.charAt(i + 1), 16);
            int lo = Character.digit(s.charAt(i + 2), 16);
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("invalid escape");
            b.append((char) (hi * 16 + lo));
            i += 2;
        }
        return b.toString();
    }

    public static String encode(String... fields) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) b.append(',');
            b.append(escape(fields[i] == null ? "" : fields[i]));
        }
        return b.toString();
    }

    public static String[] decode(String record) {
        if (record.length() > MAX_CHUNK_CHARS) throw new IllegalArgumentException("record too large");
        String[] f = record.split(",", -1);
        for (int i = 0; i < f.length; i++) f[i] = unescape(f[i]);
        return f;
    }

    public static final class Snapshot {
        public String marketId = "";
        public String submarketId = "";
        public long revision;
        public float cargoTimer;
        public float shipTimer;
        public String acks = "";
        public final List<String[]> entries = new ArrayList<String[]>();

        public String content() {
            StringBuilder b = new StringBuilder();
            for (String[] e : entries) {
                if (b.length() > 0) b.append(';');
                b.append(encode(e));
            }
            return b.toString();
        }

        public long ack(String peer) {
            return parseAcks(acks).getOrDefault(peer, Long.valueOf(0L)).longValue();
        }
    }

    public static Map<String, Long> parseAcks(String raw) {
        Map<String, Long> out = new LinkedHashMap<String, Long>();
        if (raw == null || raw.length() > 8192) throw new IllegalArgumentException("invalid acknowledgements");
        if (raw.isEmpty()) return out;
        String[] parts = raw.split(",", -1);
        if (parts.length > 64) throw new IllegalArgumentException("too many acknowledgements");
        for (String p : parts) {
            int i = p.lastIndexOf(':');
            if (i <= 0) throw new IllegalArgumentException("invalid acknowledgement");
            String peer = p.substring(0, i);
            if (!validId(peer) || out.containsKey(peer)) throw new IllegalArgumentException("invalid acknowledgement");
            out.put(peer, Long.valueOf(number(p.substring(i + 1), 0, Long.MAX_VALUE)));
        }
        return out;
    }

    public static String encodeAcks(Map<String, Long> acks) {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, Long> e : acks.entrySet()) {
            if (b.length() > 0) b.append(',');
            b.append(e.getKey()).append(':').append(e.getValue().longValue());
        }
        return b.toString();
    }

    /** Validates one entry and its position relative to preceding entries. */
    public static void validateEntry(String[] f, List<String[]> previous, Set<String> seen) {
        if (f.length == 0) throw new IllegalArgumentException("empty entry");
        for (String v : f) {
            if (!text(v, 1024)) throw new IllegalArgumentException("invalid entry text");
        }
        String kind = f[0];
        if ("I".equals(kind)) {
            require(f.length == 5 && validId(f[2]), "invalid item");
            String t = f[1];
            require("RESOURCES".equals(t) || "WEAPONS".equals(t) || "FIGHTER_CHIP".equals(t) || "SPECIAL".equals(t),
                    "invalid item type");
            require("SPECIAL".equals(t) || f[3].isEmpty(), "unexpected item data");
            float q = decimal(f[4], 0f, MAX_QUANTITY, true);
            if ("WEAPONS".equals(t) || "FIGHTER_CHIP".equals(t)) {
                require(q == (float) Math.floor(q), "fractional discrete item");
            }
            require(seen.add(encode("I", f[1], f[2], f[3])), "duplicate item");
        } else if ("S".equals(kind)) {
            require(f.length == 11, "invalid ship");
            require("SHIP".equals(f[1]) || "FIGHTER_WING".equals(f[1]), "invalid ship type");
            require(text(f[2], 160) && validId(f[3]) && validId(f[4]) && text(f[5], 256), "invalid ship identity");
            decimal(f[6], 0f, 1f, false);
            decimal(f[7], 0f, 10f, false);
            number(f[8], 0, 7);
            number(f[9], 0, 10000);
            number(f[10], 0, 10000);
            if (!f[2].isEmpty()) require(seen.add(encode("S", f[2])), "duplicate ship");
            int ships = 0;
            for (String[] p : previous) if ("S".equals(p[0])) ships++;
            require(ships < MAX_SHIPS, "too many ships");
        } else if ("C".equals(kind)) {
            require(f.length == 4 && !previous.isEmpty(), "invalid ship component");
            String last = previous.get(previous.size() - 1)[0];
            require("S".equals(last) || "C".equals(last), "ship component without ship");
            String t = f[1];
            require(Arrays.asList("W", "S", "P", "R", "F", "G", "M").contains(t), "invalid ship component type");
            if ("F".equals(t)) {
                number(f[2], 0, 127);
                require(f[3].isEmpty() || validId(f[3]), "invalid fighter wing");
            } else if ("G".equals(t)) {
                require(f[2].matches("[AM][FM]") && !f[3].isEmpty(), "invalid weapon group");
                String[] slots = f[3].split(",", -1);
                require(slots.length <= 128, "too many weapon group slots");
                for (String slot : slots) require(validId(slot), "invalid weapon group slot");
            } else {
                require(validId(f[2]), "invalid ship component");
                if ("W".equals(t) || "M".equals(t)) require(validId(f[3]), "invalid ship component value");
                else require(f[3].isEmpty(), "unexpected ship component value");
            }
        } else {
            throw new IllegalArgumentException("unknown stock entry");
        }
    }

    static void require(boolean ok, String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }

    public static List<MultiplayerMessage> chunk(Snapshot s) {
        List<String> chunks = new ArrayList<String>();
        StringBuilder b = new StringBuilder();
        int bytes = 0;
        Set<String> seen = new HashSet<String>();
        List<String[]> checked = new ArrayList<String[]>();
        require(s.entries.size() <= MAX_ENTRIES, "too many stock entries");
        for (String[] e : s.entries) {
            validateEntry(e, checked, seen);
            checked.add(e);
            String rec = encode(e);
            int n = utf8(rec) + 1;
            require(n <= MAX_CHUNK_CHARS, "stock entry too large");
            if (b.length() > 0 && bytes + n > MAX_CHUNK_CHARS) {
                chunks.add(b.toString());
                b.setLength(0);
                bytes = 0;
            }
            if (b.length() > 0) b.append(';');
            b.append(rec);
            bytes += n;
        }
        chunks.add(b.toString());
        require(chunks.size() <= MAX_CHUNKS, "too many stock chunks");
        List<MultiplayerMessage> out = new ArrayList<MultiplayerMessage>();
        for (int i = 0; i < chunks.size(); i++) {
            out.add(new MultiplayerMessage(SNAPSHOT)
                    .put("origin", "host")
                    .put("mid", s.marketId)
                    .put("smid", s.submarketId)
                    .put("rev", s.revision)
                    .put("idx", i)
                    .put("count", chunks.size())
                    .put("ct", s.cargoTimer)
                    .put("sw", s.shipTimer)
                    .put("acks", s.acks)
                    .put("data", chunks.get(i)));
        }
        return out;
    }

    private static int utf8(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            n += c < 0x80 ? 1 : c < 0x800 ? 2 : 3;
        }
        return n;
    }

    /** Reassembles snapshots; nothing is exposed until every chunk has been validated. */
    public static final class Assembler {
        private final Map<String, Partial> pending = new LinkedHashMap<String, Partial>();
        private final Map<String, Long> applied = new LinkedHashMap<String, Long>();

        private static final class Partial {
            Snapshot snapshot = new Snapshot();
            int count;
            int next;
            Set<String> seen = new HashSet<String>();
        }

        public void clear() {
            pending.clear();
            applied.clear();
        }

        public void discard(MultiplayerMessage m) {
            if (m != null && m.get("mid") != null && m.get("smid") != null) {
                pending.remove(key(m.get("mid"), m.get("smid")));
            }
        }

        /** Returns a complete snapshot, or null while more chunks are needed. */
        public Snapshot accept(MultiplayerMessage m) {
            try {
                require(m != null && SNAPSHOT.equals(m.type), "not a stock snapshot");
                require("host".equals(m.get("origin")), "snapshot is not from Host");
                String mid = m.get("mid");
                String smid = m.get("smid");
                require(validId(mid) && validId(smid), "invalid market");
                long rev = number(m.get("rev"), 1, Long.MAX_VALUE);
                int count = (int) number(m.get("count"), 1, MAX_CHUNKS);
                int idx = (int) number(m.get("idx"), 0, count - 1);
                float ct = decimal(m.get("ct"), 0f, Float.MAX_VALUE, false);
                float sw = decimal(m.get("sw"), 0f, Float.MAX_VALUE, false);
                String acks = m.get("acks");
                parseAcks(acks);
                String data = m.get("data");
                require(data != null && data.length() <= MAX_CHUNK_CHARS && utf8(data) <= MAX_CHUNK_CHARS,
                        "stock chunk too large");
                String k = key(mid, smid);
                Long last = applied.get(k);
                require(last == null || rev > last.longValue(), "stale stock snapshot");

                Partial p;
                if (idx == 0) {
                    Partial old = pending.get(k);
                    require(old == null || rev > old.snapshot.revision, "replayed stock chunk");
                    pending.remove(k);
                    require(pending.size() < MAX_PENDING, "too many pending stock snapshots");
                    p = new Partial();
                    p.count = count;
                    p.snapshot.marketId = mid;
                    p.snapshot.submarketId = smid;
                    p.snapshot.revision = rev;
                    p.snapshot.cargoTimer = ct;
                    p.snapshot.shipTimer = sw;
                    p.snapshot.acks = acks;
                    pending.put(k, p);
                } else {
                    p = pending.get(k);
                    require(p != null && p.next == idx && p.count == count && p.snapshot.revision == rev
                            && Float.compare(p.snapshot.cargoTimer, ct) == 0
                            && Float.compare(p.snapshot.shipTimer, sw) == 0
                            && p.snapshot.acks.equals(acks), "inconsistent stock chunk");
                }
                if (!data.isEmpty()) {
                    for (String rec : data.split(";", -1)) {
                        require(p.snapshot.entries.size() < MAX_ENTRIES, "too many stock entries");
                        String[] e = decode(rec);
                        validateEntry(e, p.snapshot.entries, p.seen);
                        p.snapshot.entries.add(e);
                    }
                } else {
                    require(count == 1, "empty stock chunk");
                }
                p.next++;
                if (p.next < p.count) return null;
                pending.remove(k);
                applied.put(k, Long.valueOf(rev));
                return p.snapshot;
            } catch (RuntimeException e) {
                discard(m);
                throw e;
            }
        }
    }

    /** Strictly decodes a guest transaction. Any invalid entry rejects the whole transaction. */
    public static MarketEconomyProtocol.MarketTxEvent parseTransaction(MultiplayerMessage m) {
        MarketEconomyProtocol.MarketTxEvent ev = new MarketEconomyProtocol.MarketTxEvent();
        ev.originPeerId = m.get("origin", "");
        ev.seq = number(m.get("seq"), 1, Long.MAX_VALUE);
        ev.marketId = m.get("mid", "");
        ev.submarketId = m.get("smid", "");
        require(validId(ev.marketId) && validId(ev.submarketId), "invalid transaction market");
        readCargo(m.get("bought", ""), ev.boughtCargo);
        readCargo(m.get("sold", ""), ev.soldCargo);
        readShips(m.get("sbought", ""), ev.shipsBought);
        readShips(m.get("ssold", ""), ev.shipsSold);
        int total = ev.boughtCargo.size() + ev.soldCargo.size() + ev.shipsBought.size() + ev.shipsSold.size();
        require(total > 0 && total <= MarketEconomyProtocol.MAX_TX_ITEMS * 2, "invalid transaction size");
        return ev;
    }

    private static String[] records(String raw) {
        require(raw != null && raw.length() <= 32768, "transaction too large");
        if (raw.isEmpty()) return new String[0];
        String[] r = raw.split(";", -1);
        require(r.length <= MarketEconomyProtocol.MAX_TX_ITEMS, "too many transaction entries");
        return r;
    }

    private static void readCargo(String raw, List<MarketEconomyProtocol.CargoDelta> out) {
        for (String rec : records(raw)) {
            String[] f = rec.split(",", -1);
            require(f.length == 4, "invalid transaction item");
            for (int i = 0; i < f.length; i++) f[i] = unescape(f[i]);
            require(Arrays.asList("R", "W", "F", "S").contains(f[0]) && validId(f[1]) && text(f[2], 1024),
                    "invalid transaction item");
            require("S".equals(f[0]) || f[2].isEmpty(), "unexpected transaction item data");
            float q = decimal(f[3], 0f, MAX_QUANTITY, true);
            if ("W".equals(f[0]) || "F".equals(f[0])) require(q == (float) Math.floor(q), "fractional discrete item");
            out.add(new MarketEconomyProtocol.CargoDelta(f[0], f[1], f[2], q));
        }
    }

    private static void readShips(String raw, List<MarketEconomyProtocol.ShipDelta> out) {
        for (String rec : records(raw)) {
            String[] f = rec.split(",", -1);
            require(f.length == 2, "invalid transaction ship");
            String v = unescape(f[0]);
            String h = unescape(f[1]);
            require((v.isEmpty() || validId(v)) && (h.isEmpty() || validId(h)) && !(v.isEmpty() && h.isEmpty()),
                    "invalid transaction ship");
            out.add(new MarketEconomyProtocol.ShipDelta(v, h));
        }
    }

    /** Host-to-guest rejection of a shared-market transaction so the guest rolls back its fleet. */
    public static final class Reject {
        public String marketId = "";
        public String submarketId = "";
        public long seq;
        public String reason = "";
    }

    public static String sanitizeReason(String reason) {
        if (reason == null) return "";
        StringBuilder b = new StringBuilder(Math.min(reason.length(), 160));
        for (int i = 0; i < reason.length() && b.length() < 160; i++) {
            char c = reason.charAt(i);
            if (!Character.isISOControl(c)) b.append(c);
        }
        return b.toString().trim();
    }

    public static MultiplayerMessage rejectMessage(String marketId, String submarketId, long seq, String reason) {
        return new MultiplayerMessage(REJECT)
                .put("origin", "host")
                .put("mid", marketId == null ? "" : marketId)
                .put("smid", submarketId == null ? "" : submarketId)
                .put("seq", seq)
                .put("reason", sanitizeReason(reason));
    }

    public static Reject parseReject(MultiplayerMessage m) {
        require(m != null && REJECT.equals(m.type), "not a stock rejection");
        require("host".equals(m.get("origin")), "rejection is not from Host");
        Reject r = new Reject();
        r.marketId = m.get("mid", "");
        r.submarketId = m.get("smid", "");
        require(validId(r.marketId) && validId(r.submarketId), "invalid rejection market");
        r.seq = number(m.get("seq"), 1, Long.MAX_VALUE);
        r.reason = m.get("reason", "");
        require(text(r.reason, 200), "invalid rejection reason");
        return r;
    }
}
