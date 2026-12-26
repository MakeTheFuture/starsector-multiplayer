package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 0.8.0: Wire protocol and pure-Java trackers for live market economy and colony sync.
 *
 * Message types:
 *   MKT_TX      - Real-time player market transaction deltas (cargo stacks & ships bought/sold)
 *                 captured from ColonyInteractionListener.reportPlayerMarketTransaction.
 *   MKT_COLONY  - Generic colony & industry state diffs (faction, size, free port, player-owned,
 *                 stability/hazard, admin/governor, industries, AI cores, special items,
 *                 colony founding and decivilization/disruption).
 *
 * Pure Java (no Starsector API imports) so it can be unit-tested cleanly outside the game.
 */
public final class MarketEconomyProtocol {
    public static final String MKT_TX = "MKT_TX";
    public static final String MKT_COLONY = "MKT_COLONY";
    public static final String MKT_VAULT = "MKT_VAULT";

    public static final String CARGO_RESOURCE = "R";
    public static final String CARGO_WEAPON = "W";
    public static final String CARGO_FIGHTER = "F";
    public static final String CARGO_SPECIAL = "S";

    public static final int MAX_TX_ITEMS = 256;
    public static final int MAX_COLONY_ENTRIES = 64;

    private MarketEconomyProtocol() {}

    public static boolean isMarketEconomyMessage(String type) {
        return MKT_TX.equals(type) || MKT_COLONY.equals(type) || MKT_VAULT.equals(type);
    }

    /**
     * Player-owned colony Storage acts as a shared faction vault; NPC station Storage remains private.
     */
    public static boolean isSharedVaultSubmarket(String submarketId, boolean marketPlayerOwned) {
        return marketPlayerOwned && isPrivateSubmarket(submarketId);
    }

    /**
     * Computes the MonthlyReport adjustment so total net colony income/upkeep is split evenly
     * across all connected players (each player receives/pays 1/playerCount of the total).
     */
    public static float computeSharedColonySplitAdjustment(float netColonyIncome, int playerCount) {
        if (playerCount <= 1 || Math.abs(netColonyIncome) < 0.01f) return 0f;
        return -(netColonyIncome * (playerCount - 1) / (float) playerCount);
    }

    /** Returns true iff the synced colony's player-governor is the local player (for per-player governor caps). */
    public static boolean isLocalPlayerGovernor(String governorPeerId, String localPeerId) {
        return !isEmpty(governorPeerId) && governorPeerId.equals(localPeerId);
    }

    /**
     * Returns true if a submarket ID represents player-private storage that should not
     * be synced as shared market stock. Shared submarkets (open_market, black_market,
     * generic_military, and any modded shared submarkets) return false.
     */
    public static boolean isPrivateSubmarket(String submarketId) {
        if (submarketId == null || submarketId.isEmpty()) return true;
        String low = submarketId.toLowerCase(Locale.ROOT);
        return "storage".equals(low) || low.endsWith("_storage") || low.startsWith("storage_");
    }

    // ------------------------------------------------------------------ MKT_TX data types

    /** One cargo stack delta (commodity, weapon, fighter wing, or special item). */
    public static final class CargoDelta {
        public String type = CARGO_RESOURCE;
        public String id = "";
        public String data = "";
        public float qty = 0f;

        public CargoDelta() {}

        public CargoDelta(String type, String id, String data, float qty) {
            this.type = type == null ? CARGO_RESOURCE : type;
            this.id = id == null ? "" : id;
            this.data = data == null ? "" : data;
            this.qty = qty;
        }
    }

    /** One ship bought or sold on a submarket. */
    public static final class ShipDelta {
        public String variantId = "";
        public String hullId = "";

        public ShipDelta() {}

        public ShipDelta(String variantId, String hullId) {
            this.variantId = variantId == null ? "" : variantId;
            this.hullId = hullId == null ? "" : hullId;
        }
    }

    /** Full decoded MKT_TX event. */
    public static final class MarketTxEvent {
        public String originPeerId = "";
        public long seq = 0L;
        public String marketId = "";
        public String submarketId = "";
        public final List<CargoDelta> boughtCargo = new ArrayList<CargoDelta>();
        public final List<CargoDelta> soldCargo = new ArrayList<CargoDelta>();
        public final List<ShipDelta> shipsBought = new ArrayList<ShipDelta>();
        public final List<ShipDelta> shipsSold = new ArrayList<ShipDelta>();

        public boolean isEmpty() {
            return boughtCargo.isEmpty() && soldCargo.isEmpty()
                    && shipsBought.isEmpty() && shipsSold.isEmpty();
        }
    }

    public static MultiplayerMessage buildMarketTx(MarketTxEvent ev) {
        MultiplayerMessage m = new MultiplayerMessage(MKT_TX);
        m.put("origin", ev.originPeerId == null ? "" : ev.originPeerId);
        m.put("seq", ev.seq);
        m.put("mid", ev.marketId == null ? "" : ev.marketId);
        m.put("smid", ev.submarketId == null ? "" : ev.submarketId);
        m.put("bought", encodeCargoDeltas(ev.boughtCargo));
        m.put("sold", encodeCargoDeltas(ev.soldCargo));
        m.put("sbought", encodeShipDeltas(ev.shipsBought));
        m.put("ssold", encodeShipDeltas(ev.shipsSold));
        return m;
    }

    public static MarketTxEvent parseMarketTx(MultiplayerMessage m) {
        MarketTxEvent ev = new MarketTxEvent();
        if (m == null) return ev;
        ev.originPeerId = m.get("origin", "");
        ev.seq = m.getLong("seq", 0L);
        ev.marketId = m.get("mid", "");
        ev.submarketId = m.get("smid", "");
        ev.boughtCargo.addAll(decodeCargoDeltas(m.get("bought", "")));
        ev.soldCargo.addAll(decodeCargoDeltas(m.get("sold", "")));
        ev.shipsBought.addAll(decodeShipDeltas(m.get("sbought", "")));
        ev.shipsSold.addAll(decodeShipDeltas(m.get("ssold", "")));
        return ev;
    }

    /** Shared faction vault deposit/withdrawal event for player-owned colony Storage. */
    public static final class VaultEvent {
        public final MarketTxEvent tx = new MarketTxEvent();
        public String playerName = "";
        public String colonyName = "";
        public String summary = "";
    }

    public static MultiplayerMessage buildVaultSync(VaultEvent v) {
        MultiplayerMessage m = new MultiplayerMessage(MKT_VAULT);
        m.put("origin", v.tx.originPeerId == null ? "" : v.tx.originPeerId);
        m.put("seq", v.tx.seq);
        m.put("mid", v.tx.marketId == null ? "" : v.tx.marketId);
        m.put("smid", v.tx.submarketId == null ? "" : v.tx.submarketId);
        m.put("bought", encodeCargoDeltas(v.tx.boughtCargo));
        m.put("sold", encodeCargoDeltas(v.tx.soldCargo));
        m.put("sbought", encodeShipDeltas(v.tx.shipsBought));
        m.put("ssold", encodeShipDeltas(v.tx.shipsSold));
        m.put("by", v.playerName == null ? "" : v.playerName);
        m.put("col", v.colonyName == null ? "" : v.colonyName);
        m.put("sum", v.summary == null ? "" : v.summary);
        return m;
    }

    public static VaultEvent parseVaultSync(MultiplayerMessage m) {
        VaultEvent v = new VaultEvent();
        if (m == null) return v;
        MarketTxEvent parsed = parseMarketTx(m);
        v.tx.originPeerId = parsed.originPeerId;
        v.tx.seq = parsed.seq;
        v.tx.marketId = parsed.marketId;
        v.tx.submarketId = parsed.submarketId;
        v.tx.boughtCargo.addAll(parsed.boughtCargo);
        v.tx.soldCargo.addAll(parsed.soldCargo);
        v.tx.shipsBought.addAll(parsed.shipsBought);
        v.tx.shipsSold.addAll(parsed.shipsSold);
        v.playerName = m.get("by", "");
        v.colonyName = m.get("col", "");
        v.summary = m.get("sum", "");
        return v;
    }

    public static String encodeCargoDeltas(List<CargoDelta> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (CargoDelta d : list) {
            if (d == null || d.id == null || d.id.isEmpty() || d.qty <= 0f) continue;
            if (n >= MAX_TX_ITEMS) break;
            if (n > 0) sb.append(';');
            n++;
            sb.append(escape(d.type)).append(',')
              .append(escape(d.id)).append(',')
              .append(escape(d.data)).append(',')
              .append(fmtFloat(d.qty));
        }
        return sb.toString();
    }

    public static List<CargoDelta> decodeCargoDeltas(String encoded) {
        List<CargoDelta> out = new ArrayList<CargoDelta>();
        if (encoded == null || encoded.isEmpty()) return out;
        for (String rec : split(encoded, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 4) continue;
            float qty = parseFloat(f.get(3), 0f);
            if (qty <= 0f) continue;
            out.add(new CargoDelta(unescape(f.get(0)), unescape(f.get(1)), unescape(f.get(2)), qty));
            if (out.size() >= MAX_TX_ITEMS) break;
        }
        return out;
    }

    public static String encodeShipDeltas(List<ShipDelta> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (ShipDelta s : list) {
            if (s == null || (isEmpty(s.variantId) && isEmpty(s.hullId))) continue;
            if (n >= MAX_TX_ITEMS) break;
            if (n > 0) sb.append(';');
            n++;
            sb.append(escape(s.variantId)).append(',').append(escape(s.hullId));
        }
        return sb.toString();
    }

    public static List<ShipDelta> decodeShipDeltas(String encoded) {
        List<ShipDelta> out = new ArrayList<ShipDelta>();
        if (encoded == null || encoded.isEmpty()) return out;
        for (String rec : split(encoded, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 2) continue;
            String vid = unescape(f.get(0));
            String hid = unescape(f.get(1));
            if (vid.isEmpty() && hid.isEmpty()) continue;
            out.add(new ShipDelta(vid, hid));
            if (out.size() >= MAX_TX_ITEMS) break;
        }
        return out;
    }

    /**
     * Echo-suppression and deduplication guard for MKT_TX.
     * Prevents a peer from applying its own transactions or applying a relayed duplicate twice.
     */
    public static final class TxDedupGuard {
        private final Map<String, Long> maxSeqByPeer = new LinkedHashMap<String, Long>();

        public void clear() {
            maxSeqByPeer.clear();
        }

        public boolean shouldApply(String localPeerId, MarketTxEvent ev) {
            if (ev == null || ev.marketId == null || ev.marketId.isEmpty() || ev.isEmpty()) return false;
            if (ev.originPeerId != null && !ev.originPeerId.isEmpty() && ev.originPeerId.equals(localPeerId)) {
                return false;
            }
            if (isPrivateSubmarket(ev.submarketId)) return false;
            String peerKey = ev.originPeerId == null ? "" : ev.originPeerId;
            Long prev = maxSeqByPeer.get(peerKey);
            if (prev != null && ev.seq <= prev.longValue()) {
                return false;
            }
            maxSeqByPeer.put(peerKey, Long.valueOf(ev.seq));
            return true;
        }
    }

    // ------------------------------------------------------------------ MKT_COLONY data types

    /** One industry entry on a colony/market. */
    public static final class ColonyIndustry {
        public String id = "";
        public boolean building = false;
        public boolean upgrading = false;
        public boolean disrupted = false;
        public float disruptedDays = 0f;
        public String aiCoreId = "";
        public String specialItemId = "";
        public String specialItemData = "";
        public boolean improved = false;

        public String signature() {
            return id + "|" + (building ? "1" : "0") + "|" + (upgrading ? "1" : "0")
                    + "|" + (disrupted ? "1" : "0") + "|" + Math.round(disruptedDays * 10f)
                    + "|" + safe(aiCoreId) + "|" + safe(specialItemId) + "|" + safe(specialItemData)
                    + "|" + (improved ? "1" : "0");
        }
    }

    /** Full generic colony/market state snapshot. */
    public static final class ColonySnapshot {
        public String marketId = "";
        public String planetEntityId = "";
        public String factionId = "";
        public int size = 0;
        public boolean freePort = false;
        public boolean playerOwned = false;
        /** Stability * 10 (e.g. 75 = 7.5). */
        public int stability10 = 0;
        /** Hazard * 100 (e.g. 125 = 125%). */
        public int hazard100 = 100;
        public String adminId = "";
        public String adminName = "";
        public String adminRank = "";
        public String adminAiCoreId = "";
        public String adminPortrait = "";
        public String adminSkills = "";
        public String governorPeerId = "";
        public String governorPlayerName = "";
        public int recentUnrestPenalty = 0;
        public int shippingDisruptionDays10 = 0;
        public boolean immigrationIncentives = false;
        public boolean immigrationClosed = false;
        public boolean decivilized = false;
        public final List<String> conditions = new ArrayList<String>();
        public final List<ColonyIndustry> industries = new ArrayList<ColonyIndustry>();

        public String signature() {
            StringBuilder sb = new StringBuilder();
            sb.append(safe(marketId)).append('|').append(safe(planetEntityId)).append('|')
              .append(safe(factionId)).append('|').append(size).append('|')
              .append(freePort ? '1' : '0').append('|').append(playerOwned ? '1' : '0').append('|')
              .append(stability10).append('|').append(hazard100).append('|')
              .append(safe(adminId)).append('|').append(safe(adminName)).append('|')
              .append(safe(adminRank)).append('|').append(safe(adminAiCoreId)).append('|')
              .append(safe(adminSkills)).append('|').append(safe(governorPeerId)).append('|')
              .append(safe(governorPlayerName)).append('|').append(recentUnrestPenalty).append('|')
              .append(shippingDisruptionDays10).append('|').append(immigrationIncentives ? '1' : '0').append('|')
              .append(immigrationClosed ? '1' : '0').append('|').append(decivilized ? '1' : '0');
            for (String cond : conditions) {
                sb.append('@').append(safe(cond));
            }
            for (ColonyIndustry ind : industries) {
                sb.append('#').append(ind.signature());
            }
            return sb.toString();
        }
    }

    public static MultiplayerMessage buildColonySync(String originPeerId, long seq, boolean fromAuthority, List<ColonySnapshot> entries) {
        MultiplayerMessage m = new MultiplayerMessage(MKT_COLONY);
        m.put("origin", originPeerId == null ? "" : originPeerId);
        m.put("seq", seq);
        m.put("auth", fromAuthority);
        m.put("c", encodeColonies(entries));
        return m;
    }

    public static String encodeColonies(List<ColonySnapshot> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (ColonySnapshot c : entries) {
            if (c == null || isEmpty(c.marketId)) continue;
            if (n >= MAX_COLONY_ENTRIES) break;
            if (n > 0) sb.append(';');
            n++;
            sb.append(escape(c.marketId)).append(',')
              .append(escape(c.planetEntityId)).append(',')
              .append(escape(c.factionId)).append(',')
              .append(c.size).append(',')
              .append(c.freePort ? '1' : '0').append(',')
              .append(c.playerOwned ? '1' : '0').append(',')
              .append(c.stability10).append(',')
              .append(c.hazard100).append(',')
              .append(escape(c.adminId)).append(',')
              .append(escape(c.adminName)).append(',')
              .append(escape(c.adminRank)).append(',')
              .append(c.decivilized ? '1' : '0').append(',')
              .append(encodeIndustries(c.industries)).append(',')
              .append(encodeConditions(c.conditions)).append(',')
              .append(c.immigrationIncentives ? '1' : '0').append(',')
              .append(c.immigrationClosed ? '1' : '0').append(',')
              .append(escape(c.adminAiCoreId)).append(',')
              .append(escape(c.adminPortrait)).append(',')
              .append(escape(c.adminSkills)).append(',')
              .append(escape(c.governorPeerId)).append(',')
              .append(escape(c.governorPlayerName)).append(',')
              .append(c.recentUnrestPenalty).append(',')
              .append(c.shippingDisruptionDays10);
        }
        return sb.toString();
    }

    public static List<ColonySnapshot> decodeColonies(String encoded) {
        List<ColonySnapshot> out = new ArrayList<ColonySnapshot>();
        if (encoded == null || encoded.isEmpty()) return out;
        for (String rec : split(encoded, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 13) continue;
            ColonySnapshot c = new ColonySnapshot();
            c.marketId = unescape(f.get(0));
            if (c.marketId.isEmpty()) continue;
            c.planetEntityId = unescape(f.get(1));
            c.factionId = unescape(f.get(2));
            c.size = parseInt(f.get(3), 0);
            c.freePort = "1".equals(f.get(4));
            c.playerOwned = "1".equals(f.get(5));
            c.stability10 = parseInt(f.get(6), 0);
            c.hazard100 = parseInt(f.get(7), 100);
            c.adminId = unescape(f.get(8));
            c.adminName = unescape(f.get(9));
            c.adminRank = unescape(f.get(10));
            c.decivilized = "1".equals(f.get(11));
            c.industries.addAll(decodeIndustries(f.get(12)));
            if (f.size() > 13) c.conditions.addAll(decodeConditions(f.get(13)));
            if (f.size() > 14) c.immigrationIncentives = "1".equals(f.get(14));
            if (f.size() > 15) c.immigrationClosed = "1".equals(f.get(15));
            if (f.size() > 16) c.adminAiCoreId = unescape(f.get(16));
            if (f.size() > 17) c.adminPortrait = unescape(f.get(17));
            if (f.size() > 18) c.adminSkills = unescape(f.get(18));
            if (f.size() > 19) c.governorPeerId = unescape(f.get(19));
            if (f.size() > 20) c.governorPlayerName = unescape(f.get(20));
            if (f.size() > 21) c.recentUnrestPenalty = parseInt(f.get(21), 0);
            if (f.size() > 22) c.shippingDisruptionDays10 = parseInt(f.get(22), 0);
            out.add(c);
            if (out.size() >= MAX_COLONY_ENTRIES) break;
        }
        return out;
    }

    private static String encodeConditions(List<String> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            String cid = list.get(i);
            if (cid == null || cid.isEmpty()) continue;
            if (sb.length() > 0) sb.append('~');
            sb.append(escapeInd(cid));
        }
        return sb.toString();
    }

    private static List<String> decodeConditions(String encoded) {
        List<String> out = new ArrayList<String>();
        if (encoded == null || encoded.isEmpty()) return out;
        for (String rec : split(encoded, '~')) {
            String cid = unescape(rec);
            if (!cid.isEmpty()) out.add(cid);
        }
        return out;
    }

    private static String encodeIndustries(List<ColonyIndustry> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            ColonyIndustry ind = list.get(i);
            if (ind == null || isEmpty(ind.id)) continue;
            if (sb.length() > 0) sb.append('~');
            sb.append(escapeInd(ind.id)).append(':')
              .append(ind.building ? '1' : '0').append(':')
              .append(ind.upgrading ? '1' : '0').append(':')
              .append(ind.disrupted ? '1' : '0').append(':')
              .append(fmtFloat(ind.disruptedDays)).append(':')
              .append(escapeInd(ind.aiCoreId)).append(':')
              .append(escapeInd(ind.specialItemId)).append(':')
              .append(escapeInd(ind.specialItemData)).append(':')
              .append(ind.improved ? '1' : '0');
        }
        return sb.toString();
    }

    private static List<ColonyIndustry> decodeIndustries(String encoded) {
        List<ColonyIndustry> out = new ArrayList<ColonyIndustry>();
        if (encoded == null || encoded.isEmpty()) return out;
        for (String rec : split(encoded, '~')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ':');
            if (f.size() < 8) continue;
            ColonyIndustry ind = new ColonyIndustry();
            ind.id = unescape(f.get(0));
            if (ind.id.isEmpty()) continue;
            ind.building = "1".equals(f.get(1));
            ind.upgrading = "1".equals(f.get(2));
            ind.disrupted = "1".equals(f.get(3));
            ind.disruptedDays = parseFloat(f.get(4), 0f);
            ind.aiCoreId = unescape(f.get(5));
            ind.specialItemId = unescape(f.get(6));
            ind.specialItemData = unescape(f.get(7));
            if (f.size() > 8) ind.improved = "1".equals(f.get(8));
            out.add(ind);
        }
        return out;
    }

    /**
     * Pure diff tracker for colonies with echo suppression and authority/last-writer-wins
     * conflict resolution.
     */
    public static final class ColonyDiffTracker {
        private final Map<String, String> lastSigByMarket = new LinkedHashMap<String, String>();
        private final Map<String, Long> lastVersionByMarket = new LinkedHashMap<String, Long>();

        public void reset() {
            lastSigByMarket.clear();
            lastVersionByMarket.clear();
        }

        public void seed(List<ColonySnapshot> current) {
            lastSigByMarket.clear();
            if (current == null) return;
            for (ColonySnapshot c : current) {
                if (c != null && !isEmpty(c.marketId)) {
                    lastSigByMarket.put(c.marketId, c.signature());
                }
            }
        }

        /** Returns only markets whose local signature changed since last poll/apply. */
        public List<ColonySnapshot> pollLocalChanges(List<ColonySnapshot> current) {
            List<ColonySnapshot> changed = new ArrayList<ColonySnapshot>();
            if (current == null) return changed;
            for (ColonySnapshot c : current) {
                if (c == null || isEmpty(c.marketId)) continue;
                String sig = c.signature();
                String prev = lastSigByMarket.get(c.marketId);
                if (!sig.equals(prev)) {
                    lastSigByMarket.put(c.marketId, sig);
                    changed.add(c);
                }
            }
            return changed;
        }

        /**
         * Authority / last-writer-wins check + echo suppression.
         * Returns true if the incoming snapshot should be applied locally.
         */
        public boolean acceptRemote(String localPeerId, String originPeerId, long seq, boolean fromAuthority, ColonySnapshot snap) {
            if (snap == null || isEmpty(snap.marketId)) return false;
            if (originPeerId != null && !originPeerId.isEmpty() && originPeerId.equals(localPeerId)) {
                return false;
            }
            Long prevVer = lastVersionByMarket.get(snap.marketId);
            if (!fromAuthority && prevVer != null && seq < prevVer.longValue()) {
                return false;
            }
            String sig = snap.signature();
            String prevSig = lastSigByMarket.get(snap.marketId);
            lastVersionByMarket.put(snap.marketId, Long.valueOf(seq));
            if (sig.equals(prevSig)) {
                return false;
            }
            lastSigByMarket.put(snap.marketId, sig);
            return true;
        }

        /** Records the post-apply local signature so applying remote state never echoes back. */
        public void recordAppliedSignature(ColonySnapshot postApply) {
            if (postApply != null && !isEmpty(postApply.marketId)) {
                lastSigByMarket.put(postApply.marketId, postApply.signature());
            }
        }

        public Set<String> trackedMarketIds() {
            return new LinkedHashSet<String>(lastSigByMarket.keySet());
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
        if (Math.abs(v - Math.round(v)) < 0.001f) return Integer.toString(Math.round(v));
        return String.format(Locale.ROOT, "%.2f", v);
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

    private static String escapeInd(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') sb.append("%25");
            else if (c == ';') sb.append("%3B");
            else if (c == ',') sb.append("%2C");
            else if (c == '~') sb.append("%7E");
            else if (c == ':') sb.append("%3A");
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
                if ("7E".equals(hex)) { sb.append('~'); i += 2; continue; }
                if ("3A".equals(hex)) { sb.append(':'); i += 2; continue; }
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
