package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 0.5.0+: messages for trading with your partner. Pure Java, no game classes.
 *
 *   TRADE_OFFER              |id=<tradeId>|g=<bundle>                 what the sender offers to give
 *   TRADE_ACCEPT             |id=<tradeId>|g=<bundle>                 receiver accepts, optionally adding what they give back
 *   TRADE_DECLINE            |id=<tradeId>|why=<code>                 offer declined or cancelled
 *   TRADE_COMMIT             |id=<tradeId>                            sender has set aside its goods; the other side may hand over theirs
 *   TRADE_DONE               |id=<tradeId>                            sender received the goods and finished
 *   TRADE_ABORT              |id=<tradeId>|why=<code>                 trade stopped before finishing; set-aside goods are returned
 *   TRADE_INVITE             |id=<liveId>|from=<peer>|name=<name>     opens live trade window on partner
 *   TRADE_INVITE_DECLINE     |id=<liveId>|why=<code>                  declines or closes live trade window
 *   TRADE_INVENTORY_SNAPSHOT |id=<liveId>|g=<bundle>                  full live inventory (credits, cargo, ships) on open
 *   TRADE_DELTA              |id=<liveId>|seq=<n>|h=<0|1>|give=...|take=...|ch=<keys>  real-time two-way trade update
 *   TRADE_LIVE_OFFER         |id=<liveId>|g=<bundle>                  legacy/compat live staged offer update
 *   TRADE_CONFIRM            |id=<liveId>|ok=<0|1>|hash=<h>           Lock & Accept confirmation tied to exact trade state
 *
 * Bundle (what one side has or gives): records separated by ';', fields by '|':
 *   c|<credits>
 *   i|<cargo type>|<id>|<special data>|<count>
 *   s|<variant id or fit2:... design>|<hull id>|<ship name>
 * Separators inside values are escaped with a backslash.
 */
public final class TradeProtocol {
    public static final String TRADE_OFFER = "TRADE_OFFER";
    public static final String TRADE_ACCEPT = "TRADE_ACCEPT";
    public static final String TRADE_DECLINE = "TRADE_DECLINE";
    public static final String TRADE_COMMIT = "TRADE_COMMIT";
    public static final String TRADE_DONE = "TRADE_DONE";
    public static final String TRADE_ABORT = "TRADE_ABORT";
    public static final String TRADE_INVITE = "TRADE_INVITE";
    public static final String TRADE_INVITE_DECLINE = "TRADE_INVITE_DECLINE";
    public static final String TRADE_INVENTORY_SNAPSHOT = "TRADE_INVENTORY_SNAPSHOT";
    public static final String TRADE_DELTA = "TRADE_DELTA";
    public static final String TRADE_LIVE_OFFER = "TRADE_LIVE_OFFER";
    public static final String TRADE_CONFIRM = "TRADE_CONFIRM";

    public static final String DESIGN_V1_PREFIX = "fit:";
    public static final String DESIGN_V2_PREFIX = "fit2:";

    public static final String WHY_DECLINED = "declined";
    public static final String WHY_CANCELLED = "cancelled";
    public static final String WHY_MISSING = "missing";
    public static final String WHY_BUSY = "busy";
    public static final String WHY_LEFT = "left";
    public static final String WHY_TIMEOUT = "timeout";
    public static final String WHY_NAV_CANCELLED = "nav_cancelled";

    private TradeProtocol() {}

    public static boolean isTradeMessage(String type) {
        return TRADE_OFFER.equals(type) || TRADE_ACCEPT.equals(type) || TRADE_DECLINE.equals(type)
                || TRADE_COMMIT.equals(type) || TRADE_DONE.equals(type) || TRADE_ABORT.equals(type)
                || TRADE_INVITE.equals(type) || TRADE_INVITE_DECLINE.equals(type)
                || TRADE_INVENTORY_SNAPSHOT.equals(type) || TRADE_DELTA.equals(type)
                || TRADE_LIVE_OFFER.equals(type) || TRADE_CONFIRM.equals(type);
    }

    /** One thing in a trade inventory or offer. */
    public static final class Entry {
        /** 'c' credits, 'i' cargo item, 's' ship. */
        public final char kind;
        public final String type;
        public final String id;
        public final String data;
        public final double count;

        public Entry(char kind, String type, String id, String data, double count) {
            this.kind = kind;
            this.type = type == null ? "" : type;
            this.id = id == null ? "" : id;
            this.data = data == null ? "" : data;
            this.count = count;
        }

        public static Entry credits(long amount) { return new Entry('c', "", "", "", amount); }
        public static Entry item(String type, String id, String data, double count) { return new Entry('i', type, id, data, count); }
        public static Entry ship(String variantId, String hullId, String name) { return new Entry('s', variantId, hullId, name, 1); }

        /** Stable key for cargo items ("RESOURCES|supplies|"), credits ("CASH"), or ships ("SHIP|<shipId or fallback>"). */
        public String canonicalKey() {
            if (kind == 'c') return "CASH";
            if (kind == 'i') return type + "|" + id + "|" + data;
            String sid = ShipDesign.extractShipId(type);
            if (!sid.isEmpty()) return "SHIP|" + sid;
            return "SHIP|" + id + "|" + data + "|" + type;
        }
    }

    public static final class Bundle {
        public final List<Entry> entries = new ArrayList<Entry>();

        public long credits() {
            long c = 0;
            for (Entry e : entries) if (e.kind == 'c') c += (long) e.count;
            return c;
        }

        public int shipCount() {
            int n = 0;
            for (Entry e : entries) if (e.kind == 's') n++;
            return n;
        }

        public boolean isEmpty() {
            for (Entry e : entries) if (e.count > 0) return false;
            return true;
        }

        public Bundle copy() {
            Bundle out = new Bundle();
            for (Entry e : entries) {
                out.entries.add(new Entry(e.kind, e.type, e.id, e.data, e.count));
            }
            return out;
        }
    }

    /**
     * Pure-Java full ship design representation for generic, mod-agnostic ShipVariantAPI serialization:
     * weapons, fighter wings, hullmods (S-mods, D-mods/perma-mods, regular mods), flux vents & capacitors,
     * hull %, CR %, mothballed state, unique ship instance ID, weapon groups, and custom ship name.
     */
    public static final class ShipDesign {
        public String hullId = "";
        public String customName = "";
        public String shipId = "";
        /** Each entry is "slotId=weaponId". */
        public final List<String> weaponSlots = new ArrayList<String>();
        /** S-mod hullmod IDs. */
        public final List<String> sMods = new ArrayList<String>();
        /** Perma-mod & D-mod hullmod IDs (excluding S-mods). */
        public final List<String> permaMods = new ArrayList<String>();
        /** Regular non-built-in hullmod IDs. */
        public final List<String> regularMods = new ArrayList<String>();
        /** Fighter wing IDs in bay order ("" for an empty bay). */
        public final List<String> wings = new ArrayList<String>();
        public int fluxVents = 0;
        public int fluxCapacitors = 0;
        public float hullFraction = 1.0f;
        public float cr = 0.70f;
        public boolean mothballed = false;
        public boolean suspendRepairs = false;
        public boolean crashMothballed = false;
        /** Each entry is "<A|L><F|M>:slot1+slot2" (Alternating/Linked, autoFire/Manual). */
        public final List<String> weaponGroups = new ArrayList<String>();
        /** Vanilla variant identity and additional variant state. Empty for designs from earlier builds. */
        public String variantId = "";
        public String originalVariant = "";
        public String variantSource = "";
        public String variantDisplayName = "";
        public Boolean mayAutoAssignWeapons = null;
        public final List<String> sModdedBuiltIns = new ArrayList<String>();
        public final List<String> suppressedMods = new ArrayList<String>();
        public final List<String> variantTags = new ArrayList<String>();
        public final List<String> exactWings = new ArrayList<String>();
        /** Slot -> encoded design of an attached module. */
        public final java.util.Map<String, String> modules = new java.util.LinkedHashMap<String, String>();
        /** Set when the additional variant state on the wire is malformed. */
        public boolean malformedVariantMetadata = false;

        private String encodeVariantMetadata() {
            if (variantId.isEmpty() && originalVariant.isEmpty() && variantSource.isEmpty()) return "";
            org.json.JSONObject o = new org.json.JSONObject();
            try {
                o.put("id", variantId);
                o.put("original", originalVariant);
                o.put("source", variantSource);
                o.put("display", variantDisplayName);
                if (mayAutoAssignWeapons != null) o.put("auto", mayAutoAssignWeapons.booleanValue());
                o.put("sbi", new org.json.JSONArray(sModdedBuiltIns));
                o.put("suppressed", new org.json.JSONArray(suppressedMods));
                o.put("tags", new org.json.JSONArray(variantTags));
                o.put("wings", new org.json.JSONArray(exactWings));
                if (!modules.isEmpty()) {
                    org.json.JSONArray ms = new org.json.JSONArray();
                    for (java.util.Map.Entry<String, String> m : modules.entrySet()) {
                        org.json.JSONArray pair = new org.json.JSONArray();
                        pair.put(m.getKey());
                        pair.put(m.getValue());
                        ms.put(pair);
                    }
                    o.put("modules", ms);
                }
            } catch (org.json.JSONException ex) {
                throw new IllegalStateException("Could not encode ship variant", ex);
            }
            return java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        private static void readList(org.json.JSONObject o, String key, List<String> out) throws org.json.JSONException {
            org.json.JSONArray a = o.optJSONArray(key);
            if (a == null) {
                if (o.has(key)) throw new org.json.JSONException("Invalid " + key);
                return;
            }
            if (a.length() > 256) throw new org.json.JSONException("Too many " + key);
            for (int i = 0; i < a.length(); i++) {
                Object v = a.get(i);
                if (!(v instanceof String) || ((String) v).length() > 256) throw new org.json.JSONException("Invalid " + key);
                out.add((String) v);
            }
        }

        private static String readString(org.json.JSONObject o, String key) throws org.json.JSONException {
            if (!o.has(key)) return "";
            Object v = o.get(key);
            if (!(v instanceof String) || ((String) v).length() > 256) throw new org.json.JSONException("Invalid " + key);
            return (String) v;
        }

        private void decodeVariantMetadata(String encoded) {
            try {
                if (encoded.length() > 262144) throw new IllegalArgumentException("Variant metadata too large");
                org.json.JSONObject o = new org.json.JSONObject(new String(
                        java.util.Base64.getUrlDecoder().decode(encoded), java.nio.charset.StandardCharsets.UTF_8));
                variantId = readString(o, "id");
                originalVariant = readString(o, "original");
                variantSource = readString(o, "source");
                variantDisplayName = readString(o, "display");
                if (o.has("auto")) {
                    Object a = o.get("auto");
                    if (!(a instanceof Boolean)) throw new org.json.JSONException("Invalid auto");
                    mayAutoAssignWeapons = (Boolean) a;
                }
                readList(o, "sbi", sModdedBuiltIns);
                readList(o, "suppressed", suppressedMods);
                readList(o, "tags", variantTags);
                readList(o, "wings", exactWings);
                if (o.has("modules")) {
                    org.json.JSONArray ms = o.getJSONArray("modules");
                    if (ms.length() > 64) throw new org.json.JSONException("Too many modules");
                    for (int i = 0; i < ms.length(); i++) {
                        org.json.JSONArray pair = ms.getJSONArray(i);
                        if (pair.length() != 2 || !(pair.get(0) instanceof String) || !(pair.get(1) instanceof String))
                            throw new org.json.JSONException("Invalid module");
                        String slot = pair.getString(0);
                        if (modules.containsKey(slot)) throw new org.json.JSONException("Duplicate module");
                        modules.put(slot, pair.getString(1));
                    }
                }
            } catch (org.json.JSONException | RuntimeException ex) {
                malformedVariantMetadata = true;
            }
        }

        public String encodeVariantField() {
            StringBuilder slots = new StringBuilder();
            for (String s : weaponSlots) {
                String c = cleanToken(s);
                if (c.isEmpty()) continue;
                if (slots.length() > 0) slots.append('~');
                slots.append(c);
            }
            StringBuilder mods = new StringBuilder();
            for (String h : sMods) {
                String c = cleanToken(h);
                if (c.isEmpty()) continue;
                if (mods.length() > 0) mods.append(',');
                mods.append("s:").append(c);
            }
            for (String h : permaMods) {
                String c = cleanToken(h);
                if (c.isEmpty()) continue;
                if (mods.length() > 0) mods.append(',');
                mods.append("p:").append(c);
            }
            for (String h : regularMods) {
                String c = cleanToken(h);
                if (c.isEmpty()) continue;
                if (mods.length() > 0) mods.append(',');
                mods.append(c);
            }
            StringBuilder wg = new StringBuilder();
            for (int i = 0; i < wings.size(); i++) {
                if (i > 0) wg.append(',');
                wg.append(cleanToken(wings.get(i)));
            }
            StringBuilder groups = new StringBuilder();
            for (String g : weaponGroups) {
                String c = cleanToken(g);
                if (c.isEmpty()) continue;
                if (groups.length() > 0) groups.append(',');
                groups.append(c);
            }
            String hullPm = ratio(Math.max(0.01f, Math.min(1.0f, hullFraction)));
            String crPm = ratio(Math.max(0.0f, Math.min(1.0f, cr)));
            String metadata = encodeVariantMetadata();
            return DESIGN_V2_PREFIX
                    + slots + "/"
                    + mods + "/"
                    + wg + "/"
                    + Math.max(0, fluxVents) + "/"
                    + Math.max(0, fluxCapacitors) + "/"
                    + hullPm + "/"
                    + crPm + "/"
                    + (mothballed ? "1" : "0") + "/"
                    + cleanToken(shipId) + "/"
                    + groups
                    + (!metadata.isEmpty()
                            ? ("/" + (suspendRepairs ? "1" : "0") + "/" + (crashMothballed ? "1" : "0") + "/" + metadata)
                            : (suspendRepairs || crashMothballed)
                            ? ("/" + (suspendRepairs ? "1" : "0") + (crashMothballed ? "/1" : ""))
                            : "");
        }

        public Entry toEntry() {
            return Entry.ship(encodeVariantField(), hullId, customName);
        }

        public static ShipDesign decodeVariantField(String variantField, String hullId, String customName) {
            ShipDesign d = new ShipDesign();
            d.hullId = hullId == null ? "" : hullId;
            d.customName = customName == null ? "" : customName;
            if (variantField == null) return d;
            boolean isV2 = variantField.startsWith(DESIGN_V2_PREFIX);
            boolean isV1 = !isV2 && variantField.startsWith(DESIGN_V1_PREFIX);
            if (!isV2 && !isV1) return d;
            String body = variantField.substring(isV2 ? DESIGN_V2_PREFIX.length() : DESIGN_V1_PREFIX.length());
            String[] parts = body.split("/", -1);
            if (parts.length > 0 && !parts[0].isEmpty()) {
                String sep = isV2 ? "~" : ";";
                for (String pair : parts[0].split(sep)) {
                    String t = pair.trim();
                    if (!t.isEmpty()) d.weaponSlots.add(t);
                }
            }
            if (parts.length > 1 && !parts[1].isEmpty()) {
                for (String raw : parts[1].split(",")) {
                    String t = raw.trim();
                    if (t.isEmpty()) continue;
                    if (t.startsWith("s:")) {
                        String id = t.substring(2).trim();
                        if (!id.isEmpty()) d.sMods.add(id);
                    } else if (t.startsWith("p:")) {
                        String id = t.substring(2).trim();
                        if (!id.isEmpty()) d.permaMods.add(id);
                    } else {
                        d.regularMods.add(t);
                    }
                }
            }
            if (parts.length > 2 && !parts[2].isEmpty()) {
                for (String w : parts[2].split(",", -1)) {
                    d.wings.add(w.trim());
                }
            }
            if (parts.length > 3) d.fluxVents = parseIntSafe(parts[3], 0);
            if (parts.length > 4) d.fluxCapacitors = parseIntSafe(parts[4], 0);
            if (isV2) {
                if (parts.length > 12) d.decodeVariantMetadata(parts[12]);
                if (parts.length > 5) d.hullFraction = Math.max(0.01f, Math.min(1.0f, parseRatioOrPermille(parts[5], 1000)));
                if (parts.length > 6) d.cr = Math.max(0.0f, Math.min(1.0f, parseRatioOrPermille(parts[6], 700)));
                if (parts.length > 7) d.mothballed = "1".equals(parts[7].trim());
                if (parts.length > 8) d.shipId = parts[8].trim();
                if (parts.length > 9 && !parts[9].isEmpty()) {
                    for (String g : parts[9].split(",")) {
                        String t = g.trim();
                        if (!t.isEmpty()) d.weaponGroups.add(t);
                    }
                }
                if (parts.length > 10) d.suspendRepairs = "1".equals(parts[10].trim());
                if (parts.length > 11) d.crashMothballed = "1".equals(parts[11].trim());
            }
            return d;
        }

        public static String extractShipId(String variantField) {
            if (variantField == null || !variantField.startsWith(DESIGN_V2_PREFIX)) return "";
            String[] parts = variantField.substring(DESIGN_V2_PREFIX.length()).split("/", -1);
            return parts.length > 8 ? parts[8].trim() : "";
        }

        public static boolean isDesignField(String variantField) {
            return variantField != null && (variantField.startsWith(DESIGN_V2_PREFIX) || variantField.startsWith(DESIGN_V1_PREFIX));
        }

        private static String cleanToken(String s) {
            if (s == null) return "";
            return s.replace('|', ' ').replace(';', ' ').replace('/', ' ').replace(',', ' ').replace('~', ' ').trim();
        }

        /**
         * 0.0-1.0 ratio at full finite float precision. Float.toString keeps a decimal point on whole
         * values ("1.0"), so legacy whole-number permille tokens stay distinguishable.
         */
        private static String ratio(float f) {
            return WireCodec.decimalRatio(f);
        }

        /** Current designs carry hull/CR as a decimal ratio; designs from earlier builds carried whole permille. */
        private static float parseRatioOrPermille(String s, int defPermille) {
            if (s == null || s.trim().isEmpty()) return defPermille / 1000f;
            String t = s.trim();
            if (t.indexOf('.') < 0 && t.indexOf('e') < 0 && t.indexOf('E') < 0) {
                return parseIntSafe(t, defPermille) / 1000f;
            }
            try {
                return WireCodec.parseFiniteFloat(t);
            } catch (NumberFormatException e) {
                return defPermille / 1000f;
            }
        }

        private static int parseIntSafe(String s, int def) {
            if (s == null || s.trim().isEmpty()) return def;
            try { return Math.max(0, Integer.parseInt(s.trim())); } catch (NumberFormatException e) { return def; }
        }
    }

    /** Pure-Java fleet safety rules for player trading (tested without game classes). */
    public static boolean canTradeOutShips(int totalLocalShips, int shipsGivenOut) {
        return shipsGivenOut <= 0 || (totalLocalShips - shipsGivenOut) >= 1;
    }

    /** Picks the first remaining ship ID to become the new flagship if the current flagship is traded away. */
    public static String chooseReplacementFlagship(List<String> shipIds, String tradedShipId) {
        if (shipIds == null) return null;
        for (String id : shipIds) {
            if (id != null && !id.isEmpty() && !id.equals(tradedShipId)) return id;
        }
        return null;
    }

    /** Deterministic canonical string for a bundle (order-independent) for anti-scam confirmation hashing. */
    public static String canonicalBundleString(Bundle b) {
        if (b == null || b.entries.isEmpty()) return "";
        List<String> parts = new ArrayList<String>();
        long totalCredits = 0L;
        for (Entry e : b.entries) {
            if (e == null || e.count <= 0 || Double.isNaN(e.count) || Double.isInfinite(e.count)) continue;
            if (e.kind == 'c') {
                totalCredits += (long) e.count;
            } else if (e.kind == 's') {
                parts.add("s|" + esc(e.type) + "|" + esc(e.id) + "|" + esc(e.data));
            } else {
                parts.add("i|" + esc(e.type) + "|" + esc(e.id) + "|" + esc(e.data) + "|" + num(e.count));
            }
        }
        if (totalCredits > 0L) parts.add("c|" + totalCredits);
        Collections.sort(parts);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(';');
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    /**
     * Direction-sensitive canonical hash for a two-way live trade state:
     * initiatorGive always comes first, responderGive always comes second, so both peers compute the exact same hash.
     */
    public static String canonicalExchangeHash(Bundle initiatorGive, Bundle responderGive) {
        return canonicalBundleString(initiatorGive) + "#" + canonicalBundleString(responderGive);
    }

    public static String encodeBundle(Bundle b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Entry e : b.entries) {
            if (e.count <= 0 || Double.isNaN(e.count) || Double.isInfinite(e.count)) continue;
            if (sb.length() > 0) sb.append(';');
            if (e.kind == 'c') {
                sb.append("c|").append((long) e.count);
            } else if (e.kind == 's') {
                sb.append("s|").append(esc(e.type)).append('|').append(esc(e.id)).append('|').append(esc(e.data));
            } else {
                sb.append("i|").append(esc(e.type)).append('|').append(esc(e.id)).append('|').append(esc(e.data))
                  .append('|').append(num(e.count));
            }
        }
        return sb.toString();
    }

    public static Bundle decodeBundle(String s) {
        Bundle b = new Bundle();
        if (s == null || s.isEmpty()) return b;
        for (String rec : split(s, ';')) {
            List<String> f = split(rec, '|');
            if (f.isEmpty()) continue;
            String k = un(f.get(0));
            try {
                if ("c".equals(k) && f.size() >= 2) {
                    long c = Long.parseLong(un(f.get(1)).trim());
                    if (c > 0) b.entries.add(Entry.credits(c));
                } else if ("i".equals(k) && f.size() >= 5) {
                    double n = WireCodec.parseFiniteDouble(un(f.get(4)).trim());
                    if (n > 0 && !Double.isInfinite(n)) b.entries.add(Entry.item(un(f.get(1)), un(f.get(2)), un(f.get(3)), n));
                } else if ("s".equals(k) && f.size() >= 4) {
                    String v = un(f.get(1));
                    String h = un(f.get(2));
                    if (!v.isEmpty() || !h.isEmpty()) b.entries.add(Entry.ship(v, h, un(f.get(3))));
                }
            } catch (NumberFormatException e) {
                // skip a broken record
            }
        }
        return b;
    }

    public static MultiplayerMessage offer(String id, Bundle give) {
        return offer(id, give, "", "");
    }

    public static MultiplayerMessage offer(String id, Bundle give, String senderName, String senderPeerId) {
        MultiplayerMessage m = new MultiplayerMessage(TRADE_OFFER).put("id", id).put("g", encodeBundle(give));
        if (senderName != null && !senderName.isEmpty()) m.put("from", senderName);
        if (senderPeerId != null && !senderPeerId.isEmpty()) m.put("fromId", senderPeerId);
        return m;
    }

    public static MultiplayerMessage accept(String id, Bundle giveBack) {
        return accept(id, giveBack, false);
    }

    public static MultiplayerMessage accept(String id, Bundle giveBack, boolean rendezvous) {
        MultiplayerMessage m = new MultiplayerMessage(TRADE_ACCEPT).put("id", id).put("g", encodeBundle(giveBack));
        if (rendezvous) m.put("rv", true);
        return m;
    }

    public static MultiplayerMessage decline(String id, String why) {
        return new MultiplayerMessage(TRADE_DECLINE).put("id", id).put("why", why == null ? WHY_DECLINED : why);
    }

    public static MultiplayerMessage commit(String id) {
        return new MultiplayerMessage(TRADE_COMMIT).put("id", id);
    }

    public static MultiplayerMessage done(String id) {
        return new MultiplayerMessage(TRADE_DONE).put("id", id);
    }

    public static MultiplayerMessage abort(String id, String why) {
        return new MultiplayerMessage(TRADE_ABORT).put("id", id).put("why", why == null ? WHY_CANCELLED : why);
    }

    // ------------------------------------------------------------------ escaping

    static String num(double d) {
        return WireCodec.quantity(d);
    }

    static String esc(String s) {
        return WireCodec.escapeBackslash(s, "|;", true);
    }

    static String un(String s) {
        return WireCodec.unescapeBackslash(s);
    }

    static List<String> split(String s, char sep) {
        return WireCodec.splitBackslashRaw(s, sep);
    }

    /** Decodes a comma-separated list of non-empty trimmed keys. */
    public static java.util.Set<String> decodeKeyCsv(String csv) {
        java.util.Set<String> out = new java.util.LinkedHashSet<String>();
        if (csv == null || csv.isEmpty()) return out;
        for (String k : WireCodec.splitChar(csv, ',')) {
            String t = k.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** Splits a legacy {@code fit:<slots>/<hullmods>/<wings>/<vents>/<caps>} payload, preserving trailing empty fields. */
    public static List<String> decodeLegacyDesignParts(String designPayload) {
        if (designPayload == null) return new ArrayList<String>();
        return WireCodec.splitChar(designPayload, '/');
    }

    /** Splits a pipe-delimited guest fleet record line, preserving trailing empty fields. */
    public static List<String> splitGuestFleetLine(String line) {
        return WireCodec.splitChar(line, '|');
    }

    public static MultiplayerMessage invite(String id, String fromPeerId, String fromName) {
        return new MultiplayerMessage(TRADE_INVITE)
                .put("id", id == null ? "" : id)
                .put("from", fromPeerId == null ? "" : fromPeerId)
                .put("name", fromName == null ? "Partner" : fromName);
    }

    public static MultiplayerMessage inviteDecline(String id, String why) {
        return new MultiplayerMessage(TRADE_INVITE_DECLINE)
                .put("id", id == null ? "" : id)
                .put("why", why == null ? WHY_DECLINED : why);
    }

    public static MultiplayerMessage inventorySnapshot(String id, Bundle fullInventory) {
        return new MultiplayerMessage(TRADE_INVENTORY_SNAPSHOT)
                .put("id", id == null ? "" : id)
                .put("g", encodeBundle(fullInventory));
    }

    public static MultiplayerMessage delta(String id, long seq, boolean fromHost, Bundle myGive, Bundle myTake, String changedKeysCsv) {
        MultiplayerMessage m = new MultiplayerMessage(TRADE_DELTA)
                .put("id", id == null ? "" : id)
                .put("seq", seq)
                .put("h", fromHost ? "1" : "0")
                .put("give", encodeBundle(myGive))
                .put("take", encodeBundle(myTake));
        if (changedKeysCsv != null && !changedKeysCsv.isEmpty()) {
            m.put("ch", changedKeysCsv);
        }
        return m;
    }

    /** 0.7.4: Compact one-line summary of what a partner is offering in the live trade window. */
    public static String summarizeOffer(String partnerName, Bundle offer) {
        String who = (partnerName == null || partnerName.trim().isEmpty()) ? "Partner" : partnerName.trim();
        if (offer == null || offer.isEmpty()) return who + " is picking items...";
        StringBuilder sb = new StringBuilder();
        long credits = 0L;
        int shown = 0;
        for (Entry e : offer.entries) {
            if (e.count <= 0) continue;
            if (e.kind == 'c') {
                credits += (long) e.count;
            } else if (e.kind == 'i') {
                if (shown < 4) {
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(Math.round(e.count)).append(' ').append(prettyItemId(e.id));
                }
                shown++;
            } else if (e.kind == 's') {
                if (shown < 4) {
                    if (sb.length() > 0) sb.append(", ");
                    sb.append(com.makethefuture.multiplayer.ShipTradeLabel.format(e));
                }
                shown++;
            }
        }
        if (shown > 4) {
            sb.append(" +").append(shown - 4).append(" more");
        }
        if (credits > 0L) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(String.format(java.util.Locale.US, "%,d", credits)).append('¢');
        }
        if (sb.length() == 0) return who + " is picking items...";
        return who + " is offering: " + sb.toString();
    }

    private static String prettyItemId(String id) {
        if (id == null || id.isEmpty()) return "Item";
        String[] parts = id.replace('_', ' ').trim().split("\\s+");
        StringBuilder out = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(p.charAt(0)));
            if (p.length() > 1) out.append(p.substring(1));
        }
        return out.length() == 0 ? "Item" : out.toString();
    }

    public static MultiplayerMessage liveOffer(String id, Bundle b) {
        return new MultiplayerMessage(TRADE_LIVE_OFFER)
                .put("id", id == null ? "" : id)
                .put("g", encodeBundle(b));
    }

    public static MultiplayerMessage confirm(String id, boolean confirmed) {
        return confirm(id, confirmed, "");
    }

    public static MultiplayerMessage confirm(String id, boolean confirmed, String stateHash) {
        MultiplayerMessage m = new MultiplayerMessage(TRADE_CONFIRM)
                .put("id", id == null ? "" : id)
                .put("ok", confirmed ? "1" : "0");
        if (stateHash != null && !stateHash.isEmpty()) {
            m.put("hash", stateHash);
        }
        return m;
    }
}
