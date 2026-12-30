package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java protocol, Host-arbitrated concurrency engines, unified Rider screen-stack guard,
 * and shared NPC/station dialogue mirroring state machine for Real-Time Shared Screen Sync.
 *
 * Zero Starsector API dependencies so every invariant and malicious-peer negative test runs
 * directly offline in SharedScreenSyncTest.
 */
public final class SharedScreenSyncProtocol {

    // ------------------------------------------------------------------ Message Types

    /** Host -> peers: sub-second live delta / open-screen refresh trigger. */
    public static final String SCREEN_SYNC_DELTA = "SCREEN_SYNC_DELTA";
    /** Client -> Host: atomic market Buy/Sell/Storage transaction request. */
    public static final String MARKET_TRADE_TX_REQ = "MARKET_TRADE_TX_REQ";
    /** Host -> requester/broadcast: atomic market transaction result + updated stock/cargo/credits. */
    public static final String MARKET_TRADE_TX_ACK = "MARKET_TRADE_TX_ACK";
    /** Host -> Ride-Along riders ONLY (never Own-Fleet): vanilla InteractionDialogAPI mirror state. */
    public static final String DIALOG_MIRROR_STATE = "DIALOG_MIRROR_STATE";
    /** Rider -> Host: rider clicked a native option in mirrored dialogue to suggest it. */
    public static final String DIALOG_SUGGEST = "DIALOG_SUGGEST";
    /** Host -> Ride-Along riders: aggregated inline option suggestion tags for current dialogEpoch. */
    public static final String DIALOG_SUGGEST_SYNC = "DIALOG_SUGGEST_SYNC";

    public static final int MAX_TX_QTY = 100_000;
    public static final int MAX_LABEL_LEN = 24;
    public static final int MAX_PARAGRAPHS = 40;
    /** Bounded capacity for native scrollable dialogue options. */
    public static final int MAX_OPTIONS = 128;
    public static final int MAX_OPTION_LABEL_CHARS = 2048;
    public static final int MAX_OPTION_TOOLTIP_CHARS = 16384;

    /** Accepts only relative image assets under the game's graphics directory. */
    public static boolean isSafeDialogPortrait(String path) {
        if (path == null || path.isEmpty()) return true;
        if (path.length() > 256 || !path.startsWith("graphics/") || path.contains("..")
                || path.contains("//") || !path.equals(path.trim())) return false;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (Character.isISOControl(c) || c == (char) 92 || c == ':' || c == '%' || c == '?' || c == '#') return false;
        }
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part)) return false;
        }
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp");
    }

    private static boolean boundedDialogText(String value, int max) {
        if (value.length() > max) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) return false;
        }
        return true;
    }

    private static boolean validDialogMetadataId(String value) {
        if (value.length() > 128) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '_' && c != '-' && c != '.') return false;
        }
        return !value.contains("..");
    }

    private static boolean validDialogCount(MultiplayerMessage m, String key, int max) {
        String v = m.get(key);
        if (v == null) return true;
        if (v.isEmpty() || v.length() > 4) return false;
        for (int i = 0; i < v.length(); i++) {
            if (v.charAt(i) < '0' || v.charAt(i) > '9') return false;
        }
        return Integer.parseInt(v) <= max;
    }

    private static boolean validDialogFlag(MultiplayerMessage m, String key) {
        String v = m.get(key);
        return v == null || "0".equals(v) || "1".equals(v);
    }

    /** Validates untrusted dialogue payloads before allocating or rendering any UI state. */
    private static boolean isValidDialogPayload(MultiplayerMessage m) {
        if (!validDialogCount(m, "oCount", MAX_OPTIONS)
                || !validDialogCount(m, "cdCount", MAX_COMM_DIR_ENTRIES)) return false;
        int count = m.getInt("oCount", 0);
        Set<String> ids = new HashSet<String>();
        for (int i = 0; i < count; i++) {
            String id = m.get("oi" + i, "").trim();
            if (!boundedDialogText(id, 256)
                    || m.get("ol" + i, "").length() > MAX_OPTION_LABEL_CHARS
                    || m.get("ot" + i, "").length() > MAX_OPTION_TOOLTIP_CHARS) return false;
            if (id.startsWith("__mp_mirror_")) return false;
            if (!id.isEmpty() && !ids.add(id)) return false;
        }
        int cd = m.getInt("cdCount", 0);
        for (int i = 0; i < cd; i++) {
            if (!isSafeDialogPortrait(m.get("cdPt" + i, ""))) return false;
        }
        String id = m.get("apId", "");
        String name = m.get("apName", "");
        String portrait = m.get("apPort", "");
        if (!boundedDialogText(id, 256) || !boundedDialogText(name, 256)
                || !isSafeDialogPortrait(portrait)) return false;
        for (String key : new String[] {"apRank", "apPost", "apFac"}) {
            if (!validDialogMetadataId(m.get(key, ""))) return false;
        }
        if (!validDialogFlag(m, "apMin") || !validDialogFlag(m, "apRel")) return false;
        boolean identified = !id.trim().isEmpty() || !name.trim().isEmpty() || !portrait.isEmpty();
        if (!identified) {
            if ("person".equals(m.get("vk", "")) || !m.get("apRank", "").isEmpty()
                    || !m.get("apPost", "").isEmpty() || !m.get("apFac", "").isEmpty()) return false;
        }
        return true;
    }

    private SharedScreenSyncProtocol() {}

    public static boolean isSharedScreenMessage(String type) {
        return SCREEN_SYNC_DELTA.equals(type)
                || MARKET_TRADE_TX_REQ.equals(type)
                || MARKET_TRADE_TX_ACK.equals(type)
                || DIALOG_MIRROR_STATE.equals(type)
                || DIALOG_SUGGEST.equals(type)
                || DIALOG_SUGGEST_SYNC.equals(type);
    }

    /** Security: packets that ONLY the Host may originate; guests injecting these are dropped. */
    public static boolean isHostOnlySharedScreenMessage(String type) {
        return SCREEN_SYNC_DELTA.equals(type)
                || MARKET_TRADE_TX_ACK.equals(type)
                || DIALOG_MIRROR_STATE.equals(type)
                || DIALOG_SUGGEST_SYNC.equals(type);
    }

    // ------------------------------------------------------------------ Shared Screen Surfaces

    public enum Surface {
        FLEET,
        OFFICERS,
        REFIT,
        CARGO,
        COLONY,
        MARKET_TRADE,
        DOCTRINE,
        PRODUCTION,
        BLUEPRINTS,
        INTEL,
        ABILITIES
    }

    public static Surface parseSurface(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            return Surface.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static MultiplayerMessage buildScreenDelta(Surface surface, long rev, String entityId, String detail) {
        MultiplayerMessage m = new MultiplayerMessage(SCREEN_SYNC_DELTA);
        m.put("surface", surface == null ? "" : surface.name());
        m.put("rev", Long.toString(Math.max(0L, rev)));
        if (entityId != null && !entityId.isEmpty()) m.put("entityId", entityId);
        if (detail != null && !detail.isEmpty()) m.put("detail", detail);
        return m;
    }

    // ------------------------------------------------------------------ Atomic Market Trade & Storage Arbitrator

    public enum TradeOp {
        BUY,
        SELL,
        STORAGE_IN,
        STORAGE_OUT,
        BUY_SHIP,
        SELL_SHIP
    }

    public static final class MarketTradeTxReq {
        public final String txId;
        public final String marketId;
        public final String submarketId;
        public static final String ITEM_TYPE_RESOURCES = "RESOURCES";
        public static final String ITEM_TYPE_WEAPONS = "WEAPONS";
        public static final String ITEM_TYPE_FIGHTER_CHIP = "FIGHTER_CHIP";
        public static final String ITEM_TYPE_SPECIAL = "SPECIAL";
        public static final String ITEM_TYPE_SHIP = "SHIP";

        public final TradeOp op;
        public final String itemType;
        public final String itemId;
        public final String itemData;
        public final int qty;
        public final int unitPrice;
        public final boolean allowClamp;

        public MarketTradeTxReq(String txId, String marketId, String submarketId, TradeOp op,
                String itemId, int qty, int unitPrice, boolean allowClamp) {
            this(txId, marketId, submarketId, op, ITEM_TYPE_RESOURCES, itemId, "", qty, unitPrice, allowClamp);
        }

        public MarketTradeTxReq(String txId, String marketId, String submarketId, TradeOp op,
                String itemType, String itemId, String itemData, int qty, int unitPrice, boolean allowClamp) {
            this.txId = txId == null ? "" : txId.trim();
            this.marketId = marketId == null ? "" : marketId.trim();
            this.submarketId = submarketId == null ? "" : submarketId.trim();
            this.op = op;
            String normType = itemType == null ? "" : itemType.trim().toUpperCase(java.util.Locale.ROOT);
            this.itemType = normType.isEmpty() ? ITEM_TYPE_RESOURCES : normType;
            this.itemId = itemId == null ? "" : itemId.trim();
            this.itemData = itemData == null ? "" : itemData.trim();
            this.qty = qty;
            this.unitPrice = unitPrice;
            this.allowClamp = allowClamp;
        }

        /** Stable key for AtomicMarketTradeArbitrator stock/cargo maps; plain itemId for RESOURCES. */
        public String arbitratorKey() {
            if (ITEM_TYPE_RESOURCES.equals(itemType) && itemData.isEmpty()) return itemId;
            return itemType + ":" + itemId + (itemData.isEmpty() ? "" : ":" + itemData);
        }

        public MultiplayerMessage toMessage() {
            MultiplayerMessage m = new MultiplayerMessage(MARKET_TRADE_TX_REQ);
            m.put("txId", txId);
            m.put("marketId", marketId);
            m.put("submarketId", submarketId);
            m.put("op", op == null ? "" : op.name());
            if (!ITEM_TYPE_RESOURCES.equals(itemType)) m.put("itemType", itemType);
            m.put("itemId", itemId);
            if (!itemData.isEmpty()) m.put("itemData", itemData);
            m.put("qty", Integer.toString(qty));
            m.put("unitPrice", Integer.toString(unitPrice));
            m.put("clamp", allowClamp ? "1" : "0");
            return m;
        }

        public static MarketTradeTxReq fromMessage(MultiplayerMessage m) {
            if (m == null) return null;
            TradeOp parsedOp = null;
            try {
                parsedOp = TradeOp.valueOf(m.get("op", "").trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException invalidOp) {
                parsedOp = null;
            }
            return new MarketTradeTxReq(
                    m.get("txId", ""),
                    m.get("marketId", ""),
                    m.get("submarketId", ""),
                    parsedOp,
                    m.get("itemType", ITEM_TYPE_RESOURCES),
                    m.get("itemId", ""),
                    m.get("itemData", ""),
                    m.getInt("qty", 0),
                    m.getInt("unitPrice", -1),
                    m.getInt("clamp", 1) != 0);
        }
    }

    public static final class MarketTradeTxResult {
        public final String txId;
        public final boolean accepted;
        public final int appliedQty;
        public final String reason;
        public final long newCredits;
        public final int newSubmarketQty;
        public final int newFleetQty;

        public MarketTradeTxResult(String txId, boolean accepted, int appliedQty, String reason,
                long newCredits, int newSubmarketQty, int newFleetQty) {
            this.txId = txId == null ? "" : txId;
            this.accepted = accepted;
            this.appliedQty = appliedQty;
            this.reason = reason == null ? "" : reason;
            this.newCredits = newCredits;
            this.newSubmarketQty = newSubmarketQty;
            this.newFleetQty = newFleetQty;
        }

        public MultiplayerMessage toMessage() {
            MultiplayerMessage m = new MultiplayerMessage(MARKET_TRADE_TX_ACK);
            m.put("txId", txId);
            m.put("accepted", accepted ? "1" : "0");
            m.put("appliedQty", Integer.toString(appliedQty));
            m.put("reason", reason);
            m.put("credits", Long.toString(newCredits));
            m.put("subQty", Integer.toString(newSubmarketQty));
            m.put("fleetQty", Integer.toString(newFleetQty));
            return m;
        }

        public static MarketTradeTxResult fromMessage(MultiplayerMessage m) {
            if (m == null) return null;
            return new MarketTradeTxResult(
                    m.get("txId", ""),
                    m.getInt("accepted", 0) != 0,
                    m.getInt("appliedQty", 0),
                    m.get("reason", ""),
                    m.getLong("credits", 0L),
                    m.getInt("subQty", 0),
                    m.getInt("fleetQty", 0));
        }
    }

    /**
     * Host-side atomic market trade & station storage arbitrator for free concurrent multi-player trading.
     * Guarantees zero item duplication, zero credit duplication, idempotency against txId replays,
     * and clean clamping or rejection on concurrent races.
     */
    public static final class AtomicMarketTradeArbitrator {
        private long sharedCredits;
        private final Map<String, Integer> fleetCargo = new LinkedHashMap<String, Integer>();
        private final Map<String, Map<String, Integer>> submarketStock = new LinkedHashMap<String, Map<String, Integer>>();
        private final Set<String> processedTxIds = new HashSet<String>();
        private final Set<String> authorizedPeers = new HashSet<String>();
        private long revision = 0L;

        public AtomicMarketTradeArbitrator(long initialCredits) {
            this.sharedCredits = Math.max(0L, initialCredits);
        }

        public synchronized void setAuthorizedPeers(Set<String> peers) {
            authorizedPeers.clear();
            if (peers != null) authorizedPeers.addAll(peers);
        }

        public synchronized void authorizePeer(String peerId) {
            if (peerId != null && !peerId.isEmpty()) authorizedPeers.add(peerId);
        }

        public synchronized void setCredits(long credits) {
            this.sharedCredits = Math.max(0L, credits);
        }

        public synchronized long getCredits() {
            return sharedCredits;
        }

        public synchronized long getRevision() {
            return revision;
        }

        public synchronized void setFleetCargo(String itemId, int qty) {
            if (itemId == null || itemId.isEmpty()) return;
            if (qty <= 0) fleetCargo.remove(itemId);
            else fleetCargo.put(itemId, qty);
        }

        public synchronized int getFleetCargo(String itemId) {
            Integer v = fleetCargo.get(itemId);
            return v == null ? 0 : v;
        }

        public synchronized void setSubmarketStock(String marketId, String submarketId, String itemId, int qty) {
            if (marketId == null || submarketId == null || itemId == null) return;
            String key = marketId + "::" + submarketId;
            Map<String, Integer> map = submarketStock.get(key);
            if (map == null) {
                map = new LinkedHashMap<String, Integer>();
                submarketStock.put(key, map);
            }
            if (qty <= 0) map.remove(itemId);
            else map.put(itemId, qty);
        }

        public synchronized int getSubmarketStock(String marketId, String submarketId, String itemId) {
            Map<String, Integer> map = submarketStock.get(marketId + "::" + submarketId);
            if (map == null) return 0;
            Integer v = map.get(itemId);
            return v == null ? 0 : v;
        }

        public synchronized MarketTradeTxResult processTransaction(MarketTradeTxReq req, String authenticatedPeerId) {
            if (req == null || req.txId.isEmpty() || req.marketId.isEmpty() || req.submarketId.isEmpty()
                    || req.itemId.isEmpty() || req.op == null) {
                return new MarketTradeTxResult(req == null ? "" : req.txId, false, 0,
                        "Invalid trade request.", sharedCredits, 0, 0);
            }
            final String itemKey = req.arbitratorKey();
            if (authenticatedPeerId == null || authenticatedPeerId.isEmpty()
                    || (!authorizedPeers.isEmpty() && !authorizedPeers.contains(authenticatedPeerId))) {
                return new MarketTradeTxResult(req.txId, false, 0,
                        "Not authorized to trade on this fleet.", sharedCredits,
                        getSubmarketStock(req.marketId, req.submarketId, itemKey),
                        getFleetCargo(itemKey));
            }
            if (processedTxIds.contains(req.txId)) {
                return new MarketTradeTxResult(req.txId, false, 0,
                        "Duplicate trade request ignored.", sharedCredits,
                        getSubmarketStock(req.marketId, req.submarketId, itemKey),
                        getFleetCargo(itemKey));
            }
            if (req.qty <= 0 || req.qty > MAX_TX_QTY) {
                return new MarketTradeTxResult(req.txId, false, 0,
                        "Invalid trade quantity.", sharedCredits,
                        getSubmarketStock(req.marketId, req.submarketId, itemKey),
                        getFleetCargo(itemKey));
            }
            boolean needsPrice = req.op == TradeOp.BUY || req.op == TradeOp.SELL
                    || req.op == TradeOp.BUY_SHIP || req.op == TradeOp.SELL_SHIP;
            if (needsPrice && req.unitPrice < 0) {
                return new MarketTradeTxResult(req.txId, false, 0,
                        "Invalid unit price.", sharedCredits,
                        getSubmarketStock(req.marketId, req.submarketId, itemKey),
                        getFleetCargo(itemKey));
            }
            if (needsPrice && req.unitPrice > 0 && (long) req.qty * (long) req.unitPrice > 1_000_000_000_000L) {
                return new MarketTradeTxResult(req.txId, false, 0,
                        "Trade total exceeds limits.", sharedCredits,
                        getSubmarketStock(req.marketId, req.submarketId, itemKey),
                        getFleetCargo(itemKey));
            }

            int subQty = getSubmarketStock(req.marketId, req.submarketId, itemKey);
            int fleetQty = getFleetCargo(itemKey);

            if (req.op == TradeOp.BUY || req.op == TradeOp.BUY_SHIP) {
                if (subQty <= 0) {
                    return new MarketTradeTxResult(req.txId, false, 0,
                            "Item is out of stock.", sharedCredits, subQty, fleetQty);
                }
                int maxAffordable = req.unitPrice == 0 ? req.qty : (int) Math.min(Integer.MAX_VALUE, sharedCredits / req.unitPrice);
                int maxPossible = Math.min(subQty, maxAffordable);
                if (maxPossible <= 0) {
                    return new MarketTradeTxResult(req.txId, false, 0,
                            "Not enough shared credits.", sharedCredits, subQty, fleetQty);
                }
                if (!req.allowClamp && maxPossible < req.qty) {
                    return new MarketTradeTxResult(req.txId, false, 0,
                            "Stock or credits changed before purchase completed.", sharedCredits, subQty, fleetQty);
                }
                int applied = Math.min(req.qty, maxPossible);
                long cost = (long) applied * (long) req.unitPrice;
                sharedCredits -= cost;
                setSubmarketStock(req.marketId, req.submarketId, itemKey, subQty - applied);
                setFleetCargo(itemKey, fleetQty + applied);
                processedTxIds.add(req.txId);
                revision++;
                String note = applied < req.qty ? "Purchased remaining available quantity." : "Purchase completed.";
                return new MarketTradeTxResult(req.txId, true, applied, note,
                        sharedCredits, subQty - applied, fleetQty + applied);
            } else if (req.op == TradeOp.SELL || req.op == TradeOp.SELL_SHIP) {
                if (fleetQty <= 0) {
                    return new MarketTradeTxResult(req.txId, false, 0,
                            "Item is no longer in shared cargo.", sharedCredits, subQty, fleetQty);
                }
                if (!req.allowClamp && fleetQty < req.qty) {
                    return new MarketTradeTxResult(req.txId, false, 0,
                            "Shared cargo quantity changed before sale completed.", sharedCredits, subQty, fleetQty);
                }
                int applied = Math.min(req.qty, fleetQty);
                long gain = (long) applied * (long) req.unitPrice;
                sharedCredits += gain;
                setFleetCargo(itemKey, fleetQty - applied);
                setSubmarketStock(req.marketId, req.submarketId, itemKey, subQty + applied);
                processedTxIds.add(req.txId);
                revision++;
                String note = applied < req.qty ? "Sold remaining available quantity." : "Sale completed.";
                return new MarketTradeTxResult(req.txId, true, applied, note,
                        sharedCredits, subQty + applied, fleetQty - applied);
            } else if (req.op == TradeOp.STORAGE_IN) {
                if (fleetQty <= 0 || (!req.allowClamp && fleetQty < req.qty)) {
                    return new MarketTradeTxResult(req.txId, false, 0,
                            "Item is no longer available in shared cargo.", sharedCredits, subQty, fleetQty);
                }
                int applied = Math.min(req.qty, fleetQty);
                setFleetCargo(itemKey, fleetQty - applied);
                setSubmarketStock(req.marketId, req.submarketId, itemKey, subQty + applied);
                processedTxIds.add(req.txId);
                revision++;
                return new MarketTradeTxResult(req.txId, true, applied, "Stored in station storage.",
                        sharedCredits, subQty + applied, fleetQty - applied);
            } else { // STORAGE_OUT
                if (subQty <= 0 || (!req.allowClamp && subQty < req.qty)) {
                    return new MarketTradeTxResult(req.txId, false, 0,
                            "Item is no longer in station storage.", sharedCredits, subQty, fleetQty);
                }
                int applied = Math.min(req.qty, subQty);
                setSubmarketStock(req.marketId, req.submarketId, itemKey, subQty - applied);
                setFleetCargo(itemKey, fleetQty + applied);
                processedTxIds.add(req.txId);
                revision++;
                return new MarketTradeTxResult(req.txId, true, applied, "Withdrawn from station storage.",
                        sharedCredits, subQty - applied, fleetQty + applied);
            }
        }
    }

    // ------------------------------------------------------------------ Host-Arbitrated Conflict Resolution (Refit/Cargo/Colony)

    public static final class EditResult {
        public final boolean accepted;
        public final String reason;
        public final long revision;

        public EditResult(boolean accepted, String reason, long revision) {
            this.accepted = accepted;
            this.reason = reason == null ? "" : reason;
            this.revision = revision;
        }
    }

    public static final class ShipRefitState {
        public final String shipId;
        public final int maxOp;
        public final int maxVents;
        public final int maxCaps;
        public int usedOp;
        public int vents;
        public int caps;
        public final Map<String, String> slotWeapons = new LinkedHashMap<String, String>();
        public final Map<String, Integer> slotWeaponOp = new LinkedHashMap<String, Integer>();
        public final Set<String> hullmods = new LinkedHashSet<String>();
        public final Map<String, Integer> weaponGroups = new LinkedHashMap<String, Integer>();

        public ShipRefitState(String shipId, int maxOp, int maxVents, int maxCaps) {
            this.shipId = shipId;
            this.maxOp = Math.max(0, maxOp);
            this.maxVents = Math.max(0, maxVents);
            this.maxCaps = Math.max(0, maxCaps);
        }
    }

    /**
     * Host-arbitrated conflict resolution across shared weapon/cargo pools, OP budgets,
     * and colony AI cores / special items. Prevents item/core duplication and OP overruns.
     */
    public static final class SharedConflictArbitrator {
        private final Map<String, Integer> weaponPool = new LinkedHashMap<String, Integer>();
        private final Map<String, Integer> specialItemPool = new LinkedHashMap<String, Integer>();
        private final Map<String, Integer> cargoPool = new LinkedHashMap<String, Integer>();
        private final Map<String, ShipRefitState> ships = new LinkedHashMap<String, ShipRefitState>();
        private final Map<String, String> industryAiCores = new LinkedHashMap<String, String>();
        private final Map<String, String> industrySpecialItems = new LinkedHashMap<String, String>();
        private final Set<String> authorizedPeers = new HashSet<String>();
        private long revision = 0L;

        public synchronized void authorizePeer(String peerId) {
            if (peerId != null && !peerId.isEmpty()) authorizedPeers.add(peerId);
        }

        public synchronized long getRevision() {
            return revision;
        }

        public synchronized void setWeaponPool(String weaponId, int count) {
            if (count <= 0) weaponPool.remove(weaponId);
            else weaponPool.put(weaponId, count);
        }

        public synchronized int getWeaponPool(String weaponId) {
            Integer v = weaponPool.get(weaponId);
            return v == null ? 0 : v;
        }

        public synchronized void setSpecialItemPool(String itemId, int count) {
            if (count <= 0) specialItemPool.remove(itemId);
            else specialItemPool.put(itemId, count);
        }

        public synchronized int getSpecialItemPool(String itemId) {
            Integer v = specialItemPool.get(itemId);
            return v == null ? 0 : v;
        }

        public synchronized void setCargoPool(String cargoId, int count) {
            if (count <= 0) cargoPool.remove(cargoId);
            else cargoPool.put(cargoId, count);
        }

        public synchronized int getCargoPool(String cargoId) {
            Integer v = cargoPool.get(cargoId);
            return v == null ? 0 : v;
        }

        public synchronized void registerShip(ShipRefitState ship) {
            if (ship != null && ship.shipId != null) ships.put(ship.shipId, ship);
        }

        public synchronized ShipRefitState getShip(String shipId) {
            return ships.get(shipId);
        }

        private boolean isAuthorized(String peerId) {
            return peerId != null && !peerId.isEmpty()
                    && (authorizedPeers.isEmpty() || authorizedPeers.contains(peerId));
        }

        public synchronized EditResult installWeapon(String peerId, String shipId, String slotId,
                String weaponId, int opCost) {
            if (!isAuthorized(peerId)) return new EditResult(false, "Not authorized to refit this fleet.", revision);
            if (shipId == null || slotId == null || weaponId == null || opCost < 0) {
                return new EditResult(false, "Invalid weapon refit request.", revision);
            }
            ShipRefitState ship = ships.get(shipId);
            if (ship == null) return new EditResult(false, "Ship not found in shared fleet.", revision);
            int avail = getWeaponPool(weaponId);
            if (avail <= 0) {
                return new EditResult(false, "Another player already installed that weapon.", revision);
            }
            String prevWeapon = ship.slotWeapons.get(slotId);
            int prevOp = ship.slotWeaponOp.containsKey(slotId) ? ship.slotWeaponOp.get(slotId) : 0;
            int newUsedOp = ship.usedOp - prevOp + opCost;
            if (newUsedOp > ship.maxOp) {
                return new EditResult(false, "Not enough ordnance points left on this ship.", revision);
            }
            // Atomic swap: return previous weapon to pool (if any), consume new weapon
            setWeaponPool(weaponId, avail - 1);
            if (prevWeapon != null && !prevWeapon.isEmpty()) {
                setWeaponPool(prevWeapon, getWeaponPool(prevWeapon) + 1);
            }
            ship.slotWeapons.put(slotId, weaponId);
            ship.slotWeaponOp.put(slotId, opCost);
            ship.usedOp = newUsedOp;
            revision++;
            return new EditResult(true, "Weapon installed.", revision);
        }

        public synchronized EditResult setVentsAndCaps(String peerId, String shipId, int newVents, int newCaps) {
            if (!isAuthorized(peerId)) return new EditResult(false, "Not authorized to refit this fleet.", revision);
            ShipRefitState ship = ships.get(shipId);
            if (ship == null) return new EditResult(false, "Ship not found in shared fleet.", revision);
            if (newVents < 0 || newCaps < 0 || newVents > ship.maxVents || newCaps > ship.maxCaps) {
                return new EditResult(false, "Flux vents or capacitors out of range.", revision);
            }
            int deltaOp = (newVents - ship.vents) + (newCaps - ship.caps);
            if (ship.usedOp + deltaOp > ship.maxOp) {
                return new EditResult(false, "Not enough ordnance points left on this ship.", revision);
            }
            ship.usedOp += deltaOp;
            ship.vents = newVents;
            ship.caps = newCaps;
            revision++;
            return new EditResult(true, "Flux stats updated.", revision);
        }

        public synchronized EditResult installColonyItem(String peerId, String colonyId, String industryId,
                String itemId, boolean isAiCore) {
            if (!isAuthorized(peerId)) return new EditResult(false, "Not authorized to manage colonies.", revision);
            if (colonyId == null || industryId == null || itemId == null || itemId.isEmpty()) {
                return new EditResult(false, "Invalid colony item request.", revision);
            }
            int avail = getSpecialItemPool(itemId);
            if (avail <= 0) {
                return new EditResult(false, "That item is already installed elsewhere.", revision);
            }
            String slotKey = colonyId + "::" + industryId;
            Map<String, String> targetMap = isAiCore ? industryAiCores : industrySpecialItems;
            String prev = targetMap.get(slotKey);
            setSpecialItemPool(itemId, avail - 1);
            if (prev != null && !prev.isEmpty()) {
                setSpecialItemPool(prev, getSpecialItemPool(prev) + 1);
            }
            targetMap.put(slotKey, itemId);
            revision++;
            return new EditResult(true, isAiCore ? "AI core installed." : "Special item installed.", revision);
        }

        public synchronized EditResult ejectCargo(String peerId, String cargoId, int qty) {
            if (!isAuthorized(peerId)) return new EditResult(false, "Not authorized to manage shared cargo.", revision);
            if (cargoId == null || cargoId.isEmpty() || qty <= 0 || qty > MAX_TX_QTY) {
                return new EditResult(false, "Invalid cargo quantity.", revision);
            }
            int avail = getCargoPool(cargoId);
            if (avail < qty) {
                return new EditResult(false, "Cargo quantity already changed.", revision);
            }
            setCargoPool(cargoId, avail - qty);
            revision++;
            return new EditResult(true, "Cargo updated.", revision);
        }

        public synchronized String getIndustryAiCore(String colonyId, String industryId) {
            return industryAiCores.get(colonyId + "::" + industryId);
        }

        public synchronized String getIndustrySpecialItem(String colonyId, String industryId) {
            return industrySpecialItems.get(colonyId + "::" + industryId);
        }
    }

    // ------------------------------------------------------------------ Unified Rider Screen-Stack Restore Guard

    /** Mirrors Starsector's 7 CoreUITabId values without importing Starsector API. */
    public enum TabId {
        CHARACTER,
        FLEET,
        REFIT,
        CARGO,
        MAP,
        INTEL,
        OUTPOSTS
    }

    public enum HostReturnTargetKind {
        NONE,
        DIALOGUE,
        MARKET
    }

    public enum RestoreAction {
        RETURN_TO_CAMPAIGN_MAP,
        RESTORE_DIALOGUE,
        RESTORE_MARKET_SUBMARKET,
        RESTORE_REFIT_TAB,
        AUTO_PULL_TO_REAL_COMBAT,
        STAY_IN_MIRRORED_DIALOGUE
    }

    public enum MapJumpPolicy {
        NORMAL,
        CAMERA_PEEK_ONLY
    }

    public enum EscapeMenuAction {
        SAVE,
        SAVE_COPY,
        SAVE_AND_EXIT,
        LOAD,
        QUICK_LOAD,
        SETTINGS,
        EXIT_TO_TITLE
    }

    public enum EscapeMenuPolicy {
        ALLOWED,
        BLOCKED_HOST_ONLY
    }

    /**
     * Unified Rider screen-stack return-target guard covering all 7 CoreUITabId tabs
     * (FLEET, REFIT, CARGO, CHARACTER, MAP, INTEL, OUTPOSTS) plus the 3 edge cases:
     * Refit Simulator, Codex (F2), and Intel/Map Jump & Escape Menu.
     */
    public static final class RiderScreenStackGuard {
        private HostReturnTargetKind hostTargetKind = HostReturnTargetKind.NONE;
        private int hostDialogEpoch = 0;
        private String hostEntityId = "";
        private String hostMarketId = "";
        private String hostSubmarketId = "";

        private TabId openRiderTab = null;
        private boolean inRefitSimulator = false;
        private boolean inCodex = false;
        private boolean inMirroredDialogue = false;

        public synchronized void setHostInCampaignMap() {
            this.hostTargetKind = HostReturnTargetKind.NONE;
            this.hostEntityId = "";
            this.hostMarketId = "";
            this.hostSubmarketId = "";
        }

        public synchronized void setHostInDialogue(int dialogEpoch, String entityId) {
            this.hostTargetKind = HostReturnTargetKind.DIALOGUE;
            this.hostDialogEpoch = dialogEpoch;
            this.hostEntityId = entityId == null ? "" : entityId;
            this.hostMarketId = "";
            this.hostSubmarketId = "";
        }

        public synchronized void setHostInMarket(String marketId, String submarketId) {
            this.hostTargetKind = HostReturnTargetKind.MARKET;
            this.hostMarketId = marketId == null ? "" : marketId;
            this.hostSubmarketId = submarketId == null ? "" : submarketId;
        }

        public synchronized void setInMirroredDialogue(boolean active) {
            this.inMirroredDialogue = active;
        }

        public synchronized boolean isInMirroredDialogue() {
            return inMirroredDialogue;
        }

        public synchronized HostReturnTargetKind getHostTargetKind() {
            return hostTargetKind;
        }

        public synchronized String getHostMarketId() {
            return hostMarketId;
        }

        public synchronized String getHostSubmarketId() {
            return hostSubmarketId;
        }

        public synchronized int getHostDialogEpoch() {
            return hostDialogEpoch;
        }

        public synchronized TabId getOpenRiderTab() {
            return openRiderTab;
        }

        public synchronized boolean isInRefitSimulator() {
            return inRefitSimulator;
        }

        public synchronized boolean isInCodex() {
            return inCodex;
        }

        public synchronized void onRiderOpenTab(TabId tab) {
            this.openRiderTab = tab;
        }

        /** Called when Rider presses Esc / closes any of the 7 CoreUITabId tabs. */
        public synchronized RestoreAction onRiderCloseTab(TabId closedTab) {
            this.openRiderTab = null;
            this.inRefitSimulator = false;
            if (hostTargetKind == HostReturnTargetKind.DIALOGUE) {
                this.inMirroredDialogue = true;
                return RestoreAction.RESTORE_DIALOGUE;
            }
            if (hostTargetKind == HostReturnTargetKind.MARKET) {
                return RestoreAction.RESTORE_MARKET_SUBMARKET;
            }
            this.inMirroredDialogue = false;
            return RestoreAction.RETURN_TO_CAMPAIGN_MAP;
        }

        // Edge case 1: Refit Simulator
        public synchronized void onEnterRefitSimulator() {
            this.openRiderTab = TabId.REFIT;
            this.inRefitSimulator = true;
        }

        public synchronized RestoreAction onExitRefitSimulator() {
            this.inRefitSimulator = false;
            return RestoreAction.RESTORE_REFIT_TAB;
        }

        public synchronized RestoreAction onHostEnteredRealCombat() {
            if (this.inRefitSimulator) {
                this.inRefitSimulator = false;
                this.openRiderTab = null;
                this.inMirroredDialogue = false;
                return RestoreAction.AUTO_PULL_TO_REAL_COMBAT;
            }
            return RestoreAction.RETURN_TO_CAMPAIGN_MAP;
        }

        // Edge case 2: Codex (F2)
        public synchronized void onOpenCodex() {
            this.inCodex = true;
        }

        public synchronized RestoreAction onCloseCodex() {
            this.inCodex = false;
            if (this.openRiderTab != null) {
                return this.openRiderTab == TabId.REFIT
                        ? RestoreAction.RESTORE_REFIT_TAB
                        : RestoreAction.STAY_IN_MIRRORED_DIALOGUE;
            }
            if (this.inMirroredDialogue && hostTargetKind == HostReturnTargetKind.DIALOGUE) {
                return RestoreAction.STAY_IN_MIRRORED_DIALOGUE;
            }
            if (hostTargetKind == HostReturnTargetKind.MARKET) {
                return RestoreAction.RESTORE_MARKET_SUBMARKET;
            }
            return RestoreAction.RETURN_TO_CAMPAIGN_MAP;
        }

        // Edge case 3: Intel/Map jump actions & Escape Menu
        public static MapJumpPolicy evaluateMapJumpAction(boolean isRideAlong) {
            return isRideAlong ? MapJumpPolicy.CAMERA_PEEK_ONLY : MapJumpPolicy.NORMAL;
        }

        public static EscapeMenuPolicy evaluateEscapeMenuAction(EscapeMenuAction action, boolean isHost) {
            if (action == null) return EscapeMenuPolicy.BLOCKED_HOST_ONLY;
            if (isHost) return EscapeMenuPolicy.ALLOWED;
            switch (action) {
                case SAVE:
                case SAVE_COPY:
                case SAVE_AND_EXIT:
                case LOAD:
                case QUICK_LOAD:
                    return EscapeMenuPolicy.BLOCKED_HOST_ONLY;
                case SETTINGS:
                case EXIT_TO_TITLE:
                default:
                    return EscapeMenuPolicy.ALLOWED;
            }
        }
    }

    // ------------------------------------------------------------------ Shared Station & NPC Dialogue Mirroring

    public static final int MAX_COMM_DIR_ENTRIES = 32;
    public static final String COMM_DIR_OPTION_PREFIX = "commdir:";

    public static final class VoterEntry {
        public final String peerId;
        public final String displayName;

        public VoterEntry(String peerId, String displayName) {
            this.peerId = peerId == null ? "" : peerId.trim();
            this.displayName = displayName == null ? "" : displayName.trim();
        }
    }

    public static final class VoteHighlightPlan {
        public final boolean[] mask;
        public final int[] colorIndices;
        public final List<VoterEntry> voters;
        /** True when a vanilla shortcut ("1.", "[Esc]") was preserved at color index voters.size(). */
        public final boolean hasShortcutHighlight;

        public VoteHighlightPlan(boolean[] mask, int[] colorIndices, List<VoterEntry> voters) {
            this(mask, colorIndices, voters, false);
        }

        public VoteHighlightPlan(boolean[] mask, int[] colorIndices, List<VoterEntry> voters, boolean hasShortcutHighlight) {
            this.mask = mask;
            this.colorIndices = colorIndices;
            this.voters = voters;
            this.hasShortcutHighlight = hasShortcutHighlight;
        }
    }

    /**
     * Pure: computes exact per-character highlight mask and 0-based voter color indices for a
     * rendered option string containing " [Name1, Name2]" (including before a trailing " [Esc]").
     * Highlights the player names inside the bracket tag in their distinct player colors, and
     * preserves vanilla shortcut highlights ("1.", "[Esc]") at color index voters.size().
     */
    public static VoteHighlightPlan computeVoteHighlightPlan(String renderedText, List<VoterEntry> voters) {
        if (renderedText == null || renderedText.isEmpty() || voters == null || voters.isEmpty()) {
            return null;
        }
        String clean = renderedText.replace("\n", "");
        StringBuilder suffix = new StringBuilder(" [");
        for (int i = 0; i < voters.size(); i++) {
            if (i > 0) suffix.append(", ");
            VoterEntry v = voters.get(i);
            suffix.append(v != null && !v.displayName.isEmpty() ? v.displayName : "Player");
        }
        suffix.append("]");
        String expectedSuffix = suffix.toString();
        int suffixStart = clean.lastIndexOf(expectedSuffix);
        if (suffixStart < 0) return null;

        boolean[] mask = new boolean[clean.length()];
        int[] colorIdx = new int[clean.length()];
        int shortcutColorIdx = voters.size();
        boolean hasShortcut = false;

        // Preserve leading vanilla numeric shortcut prefix (e.g. "1. ", "2. ", "10. ")
        int dotIdx = clean.indexOf(". ");
        if (dotIdx > 0 && dotIdx <= 2) {
            boolean allDigits = true;
            for (int i = 0; i < dotIdx; i++) {
                if (!Character.isDigit(clean.charAt(i))) { allDigits = false; break; }
            }
            if (allDigits) {
                for (int i = 0; i <= dotIdx; i++) {
                    mask[i] = true;
                    colorIdx[i] = shortcutColorIdx;
                }
                hasShortcut = true;
            }
        }

        // Preserve trailing vanilla shortcut tag (e.g. " [Esc]") after the vote tag
        int afterVote = suffixStart + expectedSuffix.length();
        if (afterVote < clean.length()) {
            int escStart = clean.indexOf(" [", afterVote);
            int escEnd = escStart >= 0 ? clean.indexOf(']', escStart + 2) : -1;
            if (escStart >= 0 && escEnd > escStart + 2) {
                for (int i = escStart + 2; i < escEnd; i++) {
                    mask[i] = true;
                    colorIdx[i] = shortcutColorIdx;
                }
                hasShortcut = true;
            }
        }

        int cursor = suffixStart + 2; // skip " ["
        for (int i = 0; i < voters.size(); i++) {
            if (i > 0) cursor += 2; // skip ", "
            VoterEntry v = voters.get(i);
            String name = (v != null && !v.displayName.isEmpty()) ? v.displayName : "Player";
            int end = Math.min(clean.length(), cursor + name.length());
            for (int c = cursor; c < end; c++) {
                mask[c] = true;
                colorIdx[c] = i;
            }
            cursor = end;
        }
        return new VoteHighlightPlan(mask, colorIdx, voters, hasShortcut);
    }

    /**
     * Pure: computes a shortcut-only highlight plan (leading "1.".. "9." and trailing "[Esc]")
     * for clearing voter tags without stripping vanilla shortcut color highlights.
     */
    public static VoteHighlightPlan computeShortcutOnlyHighlightPlan(String renderedText) {
        if (renderedText == null || renderedText.isEmpty()) return null;
        String clean = renderedText.replace("\n", "");
        boolean[] mask = new boolean[clean.length()];
        int[] colorIdx = new int[clean.length()];
        boolean hasShortcut = false;

        int dotIdx = clean.indexOf(". ");
        if (dotIdx > 0 && dotIdx <= 2) {
            boolean allDigits = true;
            for (int i = 0; i < dotIdx; i++) {
                if (!Character.isDigit(clean.charAt(i))) { allDigits = false; break; }
            }
            if (allDigits) {
                for (int i = 0; i <= dotIdx; i++) {
                    mask[i] = true;
                    colorIdx[i] = 0;
                }
                hasShortcut = true;
            }
        }
        int escStart = clean.lastIndexOf(" [");
        int escEnd = escStart >= 0 ? clean.indexOf(']', escStart + 2) : -1;
        if (escStart >= 0 && escEnd == clean.length() - 1 && escEnd > escStart + 2) {
            for (int i = escStart + 2; i < escEnd; i++) {
                mask[i] = true;
                colorIdx[i] = 0;
            }
            hasShortcut = true;
        }
        return hasShortcut ? new VoteHighlightPlan(mask, colorIdx, Collections.<VoterEntry>emptyList(), true) : null;
    }

    /** True when {@code rel} is a finite personal NPC reputation value within Starsector's [-1.0, 1.0] range. */
    public static boolean isValidPersonRel(float rel) {
        return !Float.isNaN(rel) && !Float.isInfinite(rel) && rel >= -1.0f && rel <= 1.0f;
    }

    /** Parses a wire personal NPC reputation value; returns null if missing, malformed, NaN/Infinite, or out of [-1, 1]. */
    public static Float parsePersonRel(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        try {
            float v = WireCodec.parseFiniteFloat(s);
            return isValidPersonRel(v) ? Float.valueOf(v) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Formats a validated personal NPC reputation value for wire transmission. */
    public static String formatPersonRel(float rel) {
        return String.format(java.util.Locale.US, "%.4f", Float.valueOf(rel));
    }

    public static final class CommDirEntrySnapshot {
        public final String personId;
        public final String name;
        public final String rankAndPost;
        public final String factionId;
        public final String factionName;
        public final String portraitSprite;
        public final boolean important;
        public final boolean hasRelToPlayer;
        public final float relToPlayer;

        public CommDirEntrySnapshot(String personId, String name, String rankAndPost,
                String factionId, String factionName, String portraitSprite, boolean important) {
            this(personId, name, rankAndPost, factionId, factionName, portraitSprite, important, false, 0f);
        }

        public CommDirEntrySnapshot(String personId, String name, String rankAndPost,
                String factionId, String factionName, String portraitSprite, boolean important,
                boolean hasRelToPlayer, float relToPlayer) {
            this.personId = personId == null ? "" : personId.trim();
            this.name = name == null ? "" : name.trim();
            this.rankAndPost = rankAndPost == null ? "" : rankAndPost.trim();
            this.factionId = factionId == null ? "" : factionId.trim();
            this.factionName = factionName == null ? "" : factionName.trim();
            this.portraitSprite = portraitSprite == null ? "" : portraitSprite.trim();
            this.important = important;
            if (hasRelToPlayer && isValidPersonRel(relToPlayer)) {
                this.hasRelToPlayer = true;
                this.relToPlayer = relToPlayer;
            } else {
                this.hasRelToPlayer = false;
                this.relToPlayer = 0f;
            }
        }

        public String voteOptionId() {
            return COMM_DIR_OPTION_PREFIX + personId;
        }
    }

    public static final class DialogOption {
        public final String id;
        public final String baseLabel;
        public final boolean enabled;
        public final String tooltip;
        /** Optional ARGB/RGB color (0 = default vanilla option color). */
        public final int colorRgb;
        /** True when this option is a Story Point action. */
        public final boolean storyPoint;

        public DialogOption(String id, String baseLabel, boolean enabled, String tooltip) {
            this(id, baseLabel, enabled, tooltip, 0, false);
        }

        public DialogOption(String id, String baseLabel, boolean enabled, String tooltip,
                int colorRgb, boolean storyPoint) {
            this.id = id == null ? "" : id.trim();
            this.baseLabel = baseLabel == null ? "" : baseLabel;
            this.enabled = enabled;
            this.tooltip = tooltip == null ? "" : tooltip;
            this.colorRgb = colorRgb;
            this.storyPoint = storyPoint;
        }
    }

    /** One inline highlight span [start, end) with RGB color on a mirrored dialogue paragraph. */
    public static final class ParagraphHighlight {
        public static final int MAX_SPANS_PER_PARA = 24;
        public final int start;
        public final int end;
        public final int colorRgb;

        public ParagraphHighlight(int start, int end, int colorRgb) {
            this.start = Math.max(0, start);
            this.end = Math.max(this.start, end);
            this.colorRgb = colorRgb & 0xFFFFFF;
        }

        public static String encodeList(List<ParagraphHighlight> spans) {
            if (spans == null || spans.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            int n = Math.min(spans.size(), MAX_SPANS_PER_PARA);
            for (int i = 0; i < n; i++) {
                ParagraphHighlight h = spans.get(i);
                if (h == null || h.end <= h.start) continue;
                if (sb.length() > 0) sb.append(';');
                sb.append(h.start).append(':').append(h.end).append(':').append(Integer.toHexString(h.colorRgb));
            }
            return sb.toString();
        }

        public static List<ParagraphHighlight> decodeList(String raw) {
            if (raw == null || raw.isEmpty()) return Collections.emptyList();
            List<ParagraphHighlight> out = new ArrayList<ParagraphHighlight>();
            String[] parts = raw.split(";");
            for (String p : parts) {
                if (out.size() >= MAX_SPANS_PER_PARA) break;
                if (p == null || p.isEmpty()) continue;
                String[] f = p.split(":");
                if (f.length < 2) continue;
                try {
                    int s = Integer.parseInt(f[0]);
                    int e = Integer.parseInt(f[1]);
                    int rgb = f.length >= 3 && !f[2].isEmpty() ? Integer.parseInt(f[2], 16) : 0;
                    if (s >= 0 && e > s) {
                        out.add(new ParagraphHighlight(s, e, rgb));
                    }
                } catch (NumberFormatException malformed) {
                    // Skip malformed highlight span token safely; remaining spans still decode.
                    continue;
                }
            }
            return out.isEmpty() ? Collections.<ParagraphHighlight>emptyList() : Collections.unmodifiableList(out);
        }
    }

    public static final class DialogSnapshot {
        public final int epoch;
        public final boolean active;
        public final String entityId;
        public final String entityName;
        public final String prompt;
        public final boolean npcDialogHold;
        public final List<String> paragraphs;
        public final List<DialogOption> options;
        public final String marketId;
        public final String activeSubmarketId;
        public final String activePersonId;
        public final String activePersonName;
        public final String activePersonPortrait;
        public final boolean commDirOpen;
        public final List<CommDirEntrySnapshot> commDirEntries;
        /** Stable for the lifetime of one Host interaction dialogue; 0 when no session is supplied. */
        private int dialogSessionId = 0;
        /** VisualPanel hint: "fleet", "person", "planet", "entity", or "". */
        private String visualKind = "";
        /** Parallel optional base RGB colors per paragraph (0 = default). */
        private List<Integer> paragraphColors = Collections.emptyList();
        private List<List<ParagraphHighlight>> paragraphHighlights = Collections.emptyList();
        private boolean personMinimalMode = false;
        private boolean personWithRelBar = true;
        /** Optional active person details so Rider comm-link portraits show Rank, Post, and Faction crest. */
        private String activePersonRank = "";
        private String activePersonPost = "";
        private String activePersonFactionId = "";
        private boolean hasActivePersonRel = false;
        private float activePersonRel = 0f;
        public int getDialogSessionId() {
            return dialogSessionId;
        }

        public String getVisualKind() {
            return visualKind;
        }

        public List<Integer> getParagraphColors() {
            return paragraphColors;
        }
        public List<List<ParagraphHighlight>> getParagraphHighlights() { return paragraphHighlights; }
        public boolean isPersonMinimalMode() { return personMinimalMode; }
        public boolean isPersonWithRelBar() { return personWithRelBar; }

        public void setParagraphHighlights(List<List<ParagraphHighlight>> highlights) {
            if (highlights == null || highlights.isEmpty()) {
                this.paragraphHighlights = Collections.emptyList();
                return;
            }
            List<List<ParagraphHighlight>> copy = new ArrayList<List<ParagraphHighlight>>(highlights.size());
            for (List<ParagraphHighlight> list : highlights) {
                copy.add(list == null || list.isEmpty()
                        ? Collections.<ParagraphHighlight>emptyList()
                        : Collections.unmodifiableList(new ArrayList<ParagraphHighlight>(list)));
            }
            this.paragraphHighlights = Collections.unmodifiableList(copy);
        }

        public void setPersonDisplayFlags(boolean minimalMode, boolean withRelBar) {
            this.personMinimalMode = minimalMode;
            this.personWithRelBar = withRelBar;
        }

        public String getActivePersonRank() {
            return activePersonRank;
        }

        public String getActivePersonPost() {
            return activePersonPost;
        }

        public String getActivePersonFactionId() {
            return activePersonFactionId;
        }

        public void setVisualMetadata(String visualKind, List<Integer> paragraphColors) {
            this.visualKind = visualKind == null ? "" : visualKind.trim();
            this.paragraphColors = paragraphColors == null ? Collections.<Integer>emptyList()
                    : Collections.unmodifiableList(new ArrayList<Integer>(paragraphColors));
        }

        public void setActivePersonMeta(String rankId, String postId, String factionId) {
            this.activePersonRank = rankId == null ? "" : rankId.trim();
            this.activePersonPost = postId == null ? "" : postId.trim();
            this.activePersonFactionId = factionId == null ? "" : factionId.trim();
        }

        public boolean hasActivePersonRel() {
            return hasActivePersonRel;
        }

        public float getActivePersonRel() {
            return activePersonRel;
        }

        public void setActivePersonRel(boolean hasRel, float rel) {
            if (hasRel && isValidPersonRel(rel)) {
                this.hasActivePersonRel = true;
                this.activePersonRel = rel;
            } else {
                this.hasActivePersonRel = false;
                this.activePersonRel = 0f;
            }
        }

        public DialogSnapshot(int epoch, boolean active, String entityId, String entityName,
                String prompt, boolean npcDialogHold, List<String> paragraphs, List<DialogOption> options) {
            this(epoch, active, entityId, entityName, prompt, npcDialogHold, paragraphs, options,
                    "", "", "", "", "", false, Collections.<CommDirEntrySnapshot>emptyList());
        }

        public DialogSnapshot(int epoch, boolean active, String entityId, String entityName,
                String prompt, boolean npcDialogHold, List<String> paragraphs, List<DialogOption> options,
                String marketId, String activeSubmarketId) {
            this(epoch, active, entityId, entityName, prompt, npcDialogHold, paragraphs, options,
                    marketId, activeSubmarketId, "", "", "", false, Collections.<CommDirEntrySnapshot>emptyList());
        }

        public DialogSnapshot(int epoch, boolean active, String entityId, String entityName,
                String prompt, boolean npcDialogHold, List<String> paragraphs, List<DialogOption> options,
                String marketId, String activeSubmarketId,
                String activePersonId, String activePersonName, String activePersonPortrait,
                boolean commDirOpen, List<CommDirEntrySnapshot> commDirEntries) {
            this.epoch = epoch;
            this.active = active;
            this.entityId = entityId == null ? "" : entityId;
            this.entityName = entityName == null ? "" : entityName;
            this.prompt = prompt == null ? "" : prompt;
            this.npcDialogHold = npcDialogHold;
            this.paragraphs = paragraphs == null ? Collections.<String>emptyList()
                    : Collections.unmodifiableList(new ArrayList<String>(paragraphs));
            this.options = options == null ? Collections.<DialogOption>emptyList()
                    : Collections.unmodifiableList(new ArrayList<DialogOption>(options));
            this.marketId = marketId == null ? "" : marketId.trim();
            this.activeSubmarketId = activeSubmarketId == null ? "" : activeSubmarketId.trim();
            this.activePersonId = activePersonId == null ? "" : activePersonId.trim();
            this.activePersonName = activePersonName == null ? "" : activePersonName.trim();
            this.activePersonPortrait = activePersonPortrait == null ? "" : activePersonPortrait.trim();
            this.commDirOpen = commDirOpen;
            this.commDirEntries = commDirEntries == null ? Collections.<CommDirEntrySnapshot>emptyList()
                    : Collections.unmodifiableList(new ArrayList<CommDirEntrySnapshot>(commDirEntries));
        }

        public boolean hasMarket() {
            return !marketId.isEmpty();
        }

        public boolean isMarketScreenOpen() {
            return !marketId.isEmpty() && !activeSubmarketId.isEmpty();
        }

        /** True only when the current Host dialogue offers trading or the Host has the market open. */
        public boolean offersMarketInteraction() {
            if (!active || !hasMarket()) return false;
            if (isMarketScreenOpen()) return true;
            if (commDirOpen || options == null) return false;
            for (DialogOption o : options) {
                if (isMarketTradeOption(o)) return true;
            }
            return false;
        }

        public static boolean isMarketTradeOption(DialogOption o) {
            if (o == null || !o.enabled || o.storyPoint || o.id.isEmpty()) return false;
            String label = o.baseLabel.trim().replaceFirst("^[0-9]+[.] +", "");
            String lower = label.toLowerCase(java.util.Locale.ROOT);
            // Vanilla reuses marketOpenCoreUI when the port refuses trade.
            if (lower.equals("view colony info")) return false;
            switch (o.id) {
                case "marketOpenCoreUI":
                case "marketOpenCargo":
                case "marketOpenFleet":
                case "marketTradeCargo":
                case "marketTradeShips":
                case "OPEN_MARKET":
                    return true;
                default:
                    break;
            }
            // Modded dialogue plugins can use their own option data for the same vanilla action.
            return lower.equals("open the market")
                    || lower.equals("open market")
                    || lower.equals("open the black market")
                    || lower.equals("open black market")
                    || lower.equals("access the market")
                    || lower.equals("access the black market")
                    || lower.equals("trade goods or hire crew [i], buy or sell ships [f], or refit [r]")
                    || lower.equals("trade goods or hire crew, buy or sell ships, or refit")
                    || lower.equals("trade goods or hire crew")
                    || lower.equals("transfer goods or ships");
        }

        public MultiplayerMessage toMessage() {
            MultiplayerMessage m = new MultiplayerMessage(DIALOG_MIRROR_STATE);
            m.put("epoch", Integer.toString(epoch));
            m.put("active", active ? "1" : "0");
            if (dialogSessionId != 0) m.put("dialogSessionId", Integer.toString(dialogSessionId));
            m.put("entityId", entityId);
            m.put("entityName", entityName);
            m.put("prompt", prompt);
            m.put("hold", npcDialogHold ? "1" : "0");
            if (!marketId.isEmpty()) m.put("marketId", marketId);
            if (!activeSubmarketId.isEmpty()) m.put("submarketId", activeSubmarketId);
            if (!activePersonId.isEmpty()) m.put("apId", activePersonId);
            if (!activePersonName.isEmpty()) m.put("apName", activePersonName);
            if (!activePersonPortrait.isEmpty()) m.put("apPort", activePersonPortrait);
            if (!activePersonRank.isEmpty()) m.put("apRank", activePersonRank);
            if (!activePersonPost.isEmpty()) m.put("apPost", activePersonPost);
            if (!activePersonFactionId.isEmpty()) m.put("apFac", activePersonFactionId);
            if (hasActivePersonRel && isValidPersonRel(activePersonRel)) {
                m.put("apRelVal", formatPersonRel(activePersonRel));
            }
            if (personMinimalMode) m.put("apMin", "1");
            if (!personWithRelBar) m.put("apRel", "0");
            m.put("cdOpen", commDirOpen ? "1" : "0");
            int cdCount = commDirOpen ? Math.min(commDirEntries.size(), MAX_COMM_DIR_ENTRIES) : 0;
            m.put("cdCount", Integer.toString(cdCount));
            for (int i = 0; i < cdCount; i++) {
                CommDirEntrySnapshot c = commDirEntries.get(i);
                m.put("cdId" + i, c.personId);
                m.put("cdNm" + i, c.name);
                if (!c.rankAndPost.isEmpty()) m.put("cdRp" + i, c.rankAndPost);
                if (!c.factionId.isEmpty()) m.put("cdFid" + i, c.factionId);
                if (!c.factionName.isEmpty()) m.put("cdFnm" + i, c.factionName);
                if (!c.portraitSprite.isEmpty()) m.put("cdPt" + i, c.portraitSprite);
                if (c.important) m.put("cdImp" + i, "1");
                if (c.hasRelToPlayer && isValidPersonRel(c.relToPlayer)) {
                    m.put("cdRel" + i, formatPersonRel(c.relToPlayer));
                }
            }
            if (!visualKind.isEmpty()) m.put("vk", visualKind);
            int pCount = Math.min(paragraphs.size(), MAX_PARAGRAPHS);
            m.put("pCount", Integer.toString(pCount));
            for (int i = 0; i < pCount; i++) {
                m.put("p" + i, paragraphs.get(i));
                if (i < paragraphColors.size()) {
                    Integer pc = paragraphColors.get(i);
                    if (pc != null && pc.intValue() != 0) m.put("pc" + i, Integer.toString(pc.intValue()));
                }
                if (i < paragraphHighlights.size() && paragraphHighlights.get(i) != null && !paragraphHighlights.get(i).isEmpty()) {
                    String enc = ParagraphHighlight.encodeList(paragraphHighlights.get(i));
                    if (!enc.isEmpty()) m.put("ph" + i, enc);
                }
            }
            int oCount = Math.min(options.size(), MAX_OPTIONS);
            m.put("oCount", Integer.toString(oCount));
            for (int i = 0; i < oCount; i++) {
                DialogOption opt = options.get(i);
                if (opt == null) continue;
                m.put("oi" + i, opt.id);
                m.put("ol" + i, opt.baseLabel);
                m.put("oe" + i, opt.enabled ? "1" : "0");
                if (!opt.tooltip.isEmpty()) m.put("ot" + i, opt.tooltip);
                if (opt.colorRgb != 0) m.put("oc" + i, Integer.toString(opt.colorRgb));
                if (opt.storyPoint) m.put("osp" + i, "1");
            }
            return m;
        }

        public static DialogSnapshot fromMessage(MultiplayerMessage m) {
            if (m == null || !isValidDialogPayload(m)) return null;
            int epoch = m.getInt("epoch", 0);
            boolean active = m.getInt("active", 0) != 0;
            int pCount = Math.max(0, Math.min(MAX_PARAGRAPHS, m.getInt("pCount", 0)));
            List<String> paras = new ArrayList<String>(pCount);
            List<Integer> pColors = new ArrayList<Integer>(pCount);
            List<List<ParagraphHighlight>> pHighlights = new ArrayList<List<ParagraphHighlight>>(pCount);
            for (int i = 0; i < pCount; i++) {
                paras.add(m.get("p" + i, ""));
                pColors.add(Integer.valueOf(m.getInt("pc" + i, 0)));
                pHighlights.add(ParagraphHighlight.decodeList(m.get("ph" + i, "")));
            }
            int oCount = Math.max(0, Math.min(MAX_OPTIONS, m.getInt("oCount", 0)));
            List<DialogOption> opts = new ArrayList<DialogOption>(oCount);
            for (int i = 0; i < oCount; i++) {
                opts.add(new DialogOption(
                        m.get("oi" + i, ""),
                        m.get("ol" + i, ""),
                        m.getInt("oe" + i, 1) != 0,
                        m.get("ot" + i, ""),
                        m.getInt("oc" + i, 0),
                        m.getInt("osp" + i, 0) != 0));
            }
            boolean cdOpen = m.getInt("cdOpen", 0) != 0;
            int cdCount = cdOpen ? Math.max(0, Math.min(MAX_COMM_DIR_ENTRIES, m.getInt("cdCount", 0))) : 0;
            List<CommDirEntrySnapshot> cdEntries = new ArrayList<CommDirEntrySnapshot>(cdCount);
            for (int i = 0; i < cdCount; i++) {
                String pid = m.get("cdId" + i, "");
                if (!pid.isEmpty()) {
                    Float cdRel = parsePersonRel(m.get("cdRel" + i, ""));
                    cdEntries.add(new CommDirEntrySnapshot(
                            pid,
                            m.get("cdNm" + i, ""),
                            m.get("cdRp" + i, ""),
                            m.get("cdFid" + i, ""),
                            m.get("cdFnm" + i, ""),
                            m.get("cdPt" + i, ""),
                            m.getInt("cdImp" + i, 0) != 0,
                            cdRel != null,
                            cdRel != null ? cdRel.floatValue() : 0f));
                }
            }
            DialogSnapshot decoded = new DialogSnapshot(epoch, active, m.get("entityId", ""), m.get("entityName", ""),
                    m.get("prompt", ""), m.getInt("hold", 0) != 0, paras, opts,
                    m.get("marketId", ""), m.get("submarketId", ""),
                    m.get("apId", ""), m.get("apName", ""), m.get("apPort", ""),
                    cdOpen, cdEntries);
            decoded.dialogSessionId = Math.max(0, m.getInt("dialogSessionId", 0));
            decoded.setVisualMetadata(m.get("vk", ""), pColors);
            decoded.setParagraphHighlights(pHighlights);
            decoded.setActivePersonMeta(m.get("apRank", ""), m.get("apPost", ""), m.get("apFac", ""));
            Float apRel = parsePersonRel(m.get("apRelVal", ""));
            decoded.setActivePersonRel(apRel != null, apRel != null ? apRel.floatValue() : 0f);
            decoded.setPersonDisplayFlags(m.getInt("apMin", 0) != 0, m.getInt("apRel", 1) != 0);
            return decoded;
        }
    }

    public static final class SuggestResult {
        public final boolean accepted;
        public final String reason;

        public SuggestResult(boolean accepted, String reason) {
            this.accepted = accepted;
            this.reason = reason == null ? "" : reason;
        }
    }

    /**
     * Host-authoritative dialogue mirror & inline player suggestion tracker.
     * Supports both native dialogue options and Comm Directory contact suggestions.
     */
    public static final class DialogueMirrorState {
        private int currentEpoch = 0;
        private int dialogSessionId = 0;
        private boolean newDialogSession = false;
        private boolean active = false;
        private DialogSnapshot snapshot = null;

        /** The Host opened a different interaction dialogue, possibly between two polls. */
        public synchronized void markNewDialogSession() {
            newDialogSession = true;
        }
        private final Map<String, DialogOption> optionById = new LinkedHashMap<String, DialogOption>();
        private final Set<String> commDirOptionIds = new LinkedHashSet<String>();
        // peerId -> optionId (one active suggestion per rider per dialog epoch)
        private final Map<String, String> peerSuggestedOption = new LinkedHashMap<String, String>();
        // peerId -> sanitized display name
        private final Map<String, String> peerDisplayName = new LinkedHashMap<String, String>();

        public synchronized int openOrAdvanceDialog(String entityId, String entityName, String prompt,
                boolean npcDialogHold, List<String> paragraphs, List<DialogOption> options) {
            return openOrAdvanceDialog(entityId, entityName, prompt, npcDialogHold, paragraphs, options,
                    "", "", "", "", "", false, Collections.<CommDirEntrySnapshot>emptyList());
        }

        public synchronized int openOrAdvanceDialog(String entityId, String entityName, String prompt,
                boolean npcDialogHold, List<String> paragraphs, List<DialogOption> options,
                String marketId, String activeSubmarketId) {
            return openOrAdvanceDialog(entityId, entityName, prompt, npcDialogHold, paragraphs, options,
                    marketId, activeSubmarketId, "", "", "", false, Collections.<CommDirEntrySnapshot>emptyList());
        }

        public synchronized int openOrAdvanceDialog(String entityId, String entityName, String prompt,
                boolean npcDialogHold, List<String> paragraphs, List<DialogOption> options,
                String marketId, String activeSubmarketId,
                String activePersonId, String activePersonName, String activePersonPortrait,
                boolean commDirOpen, List<CommDirEntrySnapshot> commDirEntries) {
            currentEpoch++;
            if (!active || newDialogSession) {
                dialogSessionId = dialogSessionId == Integer.MAX_VALUE ? 1 : dialogSessionId + 1;
                newDialogSession = false;
            }
            active = true;
            peerSuggestedOption.clear();
            optionById.clear();
            commDirOptionIds.clear();
            if (options != null) {
                for (DialogOption o : options) {
                    if (o != null && !o.id.isEmpty()) optionById.put(o.id, o);
                }
            }
            if (commDirOpen && commDirEntries != null) {
                for (CommDirEntrySnapshot c : commDirEntries) {
                    if (c != null && !c.personId.isEmpty()) commDirOptionIds.add(c.voteOptionId());
                }
            }
            snapshot = new DialogSnapshot(currentEpoch, true, entityId, entityName, prompt,
                    npcDialogHold, paragraphs, options, marketId, activeSubmarketId,
                    activePersonId, activePersonName, activePersonPortrait, commDirOpen, commDirEntries);
            snapshot.dialogSessionId = dialogSessionId;
            return currentEpoch;
        }

        /** Updates active market/submarket visibility on the current snapshot without resetting dialogue votes. */
        public synchronized boolean updateMarketState(String marketId, String activeSubmarketId) {
            if (!active || snapshot == null) return false;
            String mId = marketId == null ? "" : marketId.trim();
            String sId = activeSubmarketId == null ? "" : activeSubmarketId.trim();
            if (mId.equals(snapshot.marketId) && sId.equals(snapshot.activeSubmarketId)) return false;
            DialogSnapshot prev = snapshot;
            snapshot = new DialogSnapshot(prev.epoch, true, prev.entityId, prev.entityName,
                    prev.prompt, prev.npcDialogHold, prev.paragraphs, prev.options, mId, sId,
                    prev.activePersonId, prev.activePersonName, prev.activePersonPortrait,
                    prev.commDirOpen, prev.commDirEntries);
            snapshot.dialogSessionId = dialogSessionId;
            copySnapshotMetadata(prev, snapshot);
            return true;
        }

        /**
         * Updates Comm Directory popup visibility and contacts on the current snapshot without
         * resetting dialogue option votes. Clears stale comm-directory votes when closed.
         */
        public synchronized boolean updateCommDirState(boolean commDirOpen, List<CommDirEntrySnapshot> entries) {
            if (!active || snapshot == null) return false;
            List<CommDirEntrySnapshot> list = (commDirOpen && entries != null)
                    ? entries : Collections.<CommDirEntrySnapshot>emptyList();
            boolean changed = (commDirOpen != snapshot.commDirOpen)
                    || !sameCommDirEntries(snapshot.commDirEntries, list);
            if (!changed) return false;

            commDirOptionIds.clear();
            if (commDirOpen) {
                for (CommDirEntrySnapshot c : list) {
                    if (c != null && !c.personId.isEmpty()) commDirOptionIds.add(c.voteOptionId());
                }
            }
            // Clear any peer vote pointing at a comm-dir entry that is no longer open/present
            java.util.Iterator<Map.Entry<String, String>> it = peerSuggestedOption.entrySet().iterator();
            while (it.hasNext()) {
                String oid = it.next().getValue();
                if (oid != null && oid.startsWith(COMM_DIR_OPTION_PREFIX) && !commDirOptionIds.contains(oid)) {
                    it.remove();
                }
            }
            DialogSnapshot prev = snapshot;
            snapshot = new DialogSnapshot(prev.epoch, true, prev.entityId, prev.entityName,
                    prev.prompt, prev.npcDialogHold, prev.paragraphs, prev.options,
                    prev.marketId, prev.activeSubmarketId,
                    prev.activePersonId, prev.activePersonName, prev.activePersonPortrait,
                    commDirOpen, list);
            snapshot.dialogSessionId = dialogSessionId;
            copySnapshotMetadata(prev, snapshot);
            return true;
        }

        private static void copySnapshotMetadata(DialogSnapshot from, DialogSnapshot to) {
            if (from == null || to == null) return;
            to.setVisualMetadata(from.getVisualKind(), from.getParagraphColors());
            to.setParagraphHighlights(from.getParagraphHighlights());
            to.setActivePersonMeta(from.getActivePersonRank(), from.getActivePersonPost(), from.getActivePersonFactionId());
            to.setActivePersonRel(from.hasActivePersonRel(), from.getActivePersonRel());
            to.setPersonDisplayFlags(from.isPersonMinimalMode(), from.isPersonWithRelBar());
        }

        private static boolean sameCommDirEntries(List<CommDirEntrySnapshot> a, List<CommDirEntrySnapshot> b) {
            if (a.size() != b.size()) return false;
            for (int i = 0; i < a.size(); i++) {
                CommDirEntrySnapshot x = a.get(i);
                CommDirEntrySnapshot y = b.get(i);
                if (!x.personId.equals(y.personId) || !x.name.equals(y.name)
                        || !x.rankAndPost.equals(y.rankAndPost)
                        || !x.portraitSprite.equals(y.portraitSprite)
                        || x.important != y.important
                        || x.hasRelToPlayer != y.hasRelToPlayer
                        || (x.hasRelToPlayer && Math.abs(x.relToPlayer - y.relToPlayer) >= 0.0005f)) {
                    return false;
                }
            }
            return true;
        }

        public synchronized boolean removePeerSuggestions(String peerId) {
            if (peerId == null || peerId.isEmpty()) return false;
            return peerSuggestedOption.remove(peerId) != null;
        }

        public synchronized List<String> getOptionIds() {
            return new ArrayList<String>(optionById.keySet());
        }

        public synchronized void closeDialog() {
            currentEpoch++;
            active = false;
            peerSuggestedOption.clear();
            optionById.clear();
            commDirOptionIds.clear();
            snapshot = new DialogSnapshot(currentEpoch, false, "", "", "", false,
                    Collections.<String>emptyList(), Collections.<DialogOption>emptyList());
            snapshot.dialogSessionId = dialogSessionId;
        }

        public synchronized int getCurrentEpoch() {
            return currentEpoch;
        }

        public synchronized boolean isActive() {
            return active;
        }

        public synchronized DialogSnapshot getSnapshot() {
            return snapshot;
        }

        /** Own-Fleet players elsewhere are NEVER interrupted; only Ride-Along peers receive dialogue mirrors. */
        public static boolean shouldMirrorToPeer(String peerId, boolean isRiderOfHost) {
            return peerId != null && !peerId.isEmpty() && isRiderOfHost;
        }

        public static String sanitizePlayerTag(String raw, String fallback) {
            if (raw == null) return fallback;
            StringBuilder sb = new StringBuilder(MAX_LABEL_LEN);
            for (int i = 0; i < raw.length() && sb.length() < MAX_LABEL_LEN; i++) {
                char c = raw.charAt(i);
                if (c >= 0x20 && c != 0x7F && c != '[' && c != ']') {
                    sb.append(c);
                }
            }
            String s = sb.toString().trim();
            return s.isEmpty() ? fallback : s;
        }

        public synchronized SuggestResult recordSuggestion(String authenticatedPeerId, String rawPlayerName,
                int epoch, String optionId, boolean clear, Set<String> authorizedRiderPeers) {
            if (!active) {
                return new SuggestResult(false, "No dialogue is currently open.");
            }
            if (epoch != currentEpoch) {
                return new SuggestResult(false, "Dialogue already moved on.");
            }
            if (authenticatedPeerId == null || authenticatedPeerId.isEmpty()
                    || authorizedRiderPeers == null || !authorizedRiderPeers.contains(authenticatedPeerId)) {
                return new SuggestResult(false, "Only players riding in this fleet can suggest dialogue options.");
            }
            if (clear) {
                peerSuggestedOption.remove(authenticatedPeerId);
                return new SuggestResult(true, "Suggestion cleared.");
            }
            if (optionId != null && optionId.startsWith(COMM_DIR_OPTION_PREFIX)) {
                if (snapshot == null || !snapshot.commDirOpen || !commDirOptionIds.contains(optionId)) {
                    return new SuggestResult(false, "Contact is not available in the comm directory.");
                }
                peerDisplayName.put(authenticatedPeerId, sanitizePlayerTag(rawPlayerName, authenticatedPeerId));
                peerSuggestedOption.put(authenticatedPeerId, optionId);
                return new SuggestResult(true, "Contact suggestion recorded.");
            }
            DialogOption opt = optionId == null ? null : optionById.get(optionId);
            if (opt == null) {
                return new SuggestResult(false, "Option does not exist in this dialogue.");
            }
            if (!opt.enabled) {
                return new SuggestResult(false, "Disabled option cannot be suggested.");
            }
            peerDisplayName.put(authenticatedPeerId, sanitizePlayerTag(rawPlayerName, authenticatedPeerId));
            peerSuggestedOption.put(authenticatedPeerId, optionId);
            return new SuggestResult(true, "Suggestion recorded.");
        }

        public synchronized List<VoterEntry> getVoterEntriesForOption(String optionId) {
            if (optionId == null || optionId.isEmpty()) return Collections.emptyList();
            List<VoterEntry> voters = new ArrayList<VoterEntry>();
            for (Map.Entry<String, String> e : peerSuggestedOption.entrySet()) {
                if (optionId.equals(e.getValue())) {
                    String pid = e.getKey();
                    String name = peerDisplayName.get(pid);
                    voters.add(new VoterEntry(pid, name != null ? name : pid));
                }
            }
            return voters;
        }

        public synchronized List<String> getSuggestersForOption(String optionId) {
            List<VoterEntry> voters = getVoterEntriesForOption(optionId);
            if (voters.isEmpty()) return Collections.emptyList();
            List<String> names = new ArrayList<String>(voters.size());
            for (VoterEntry v : voters) names.add(v.displayName);
            return names;
        }

        /** Formats native vanilla option text with inline player tags, e.g. "Open comm directory [Player 2]". */
        public synchronized String formatAnnotatedOptionLabel(String optionId) {
            DialogOption opt = optionById.get(optionId);
            if (opt == null) return "";
            List<String> names = getSuggestersForOption(optionId);
            if (names.isEmpty()) return opt.baseLabel;
            StringBuilder sb = new StringBuilder(opt.baseLabel);
            sb.append(" [");
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(names.get(i));
            }
            sb.append("]");
            return sb.toString();
        }

        public synchronized MultiplayerMessage buildSuggestSyncMessage() {
            MultiplayerMessage m = new MultiplayerMessage(DIALOG_SUGGEST_SYNC);
            m.put("epoch", Integer.toString(currentEpoch));
            List<String> allIds = new ArrayList<String>(optionById.keySet());
            allIds.addAll(commDirOptionIds);
            int idx = 0;
            for (String optId : allIds) {
                List<VoterEntry> voters = getVoterEntriesForOption(optId);
                if (!voters.isEmpty()) {
                    m.put("oid" + idx, optId);
                    StringBuilder tag = new StringBuilder();
                    m.put("vc" + idx, Integer.toString(voters.size()));
                    for (int j = 0; j < voters.size(); j++) {
                        VoterEntry v = voters.get(j);
                        if (j > 0) tag.append(", ");
                        tag.append(v.displayName);
                        m.put("vp" + idx + "_" + j, v.peerId);
                        m.put("vn" + idx + "_" + j, v.displayName);
                    }
                    m.put("tag" + idx, tag.toString());
                    idx++;
                }
            }
            m.put("count", Integer.toString(idx));
            return m;
        }

        public static Map<String, String> parseSuggestSyncTags(MultiplayerMessage m) {
            Map<String, String> out = new LinkedHashMap<String, String>();
            if (m == null) return out;
            int max = MAX_OPTIONS + MAX_COMM_DIR_ENTRIES;
            int count = Math.max(0, Math.min(max, m.getInt("count", 0)));
            for (int i = 0; i < count; i++) {
                String oid = m.get("oid" + i, "");
                String tag = m.get("tag" + i, "");
                if (!oid.isEmpty() && !tag.isEmpty()) out.put(oid, tag);
            }
            return out;
        }

        public static Map<String, List<VoterEntry>> parseSuggestSyncVoters(MultiplayerMessage m) {
            Map<String, List<VoterEntry>> out = new LinkedHashMap<String, List<VoterEntry>>();
            if (m == null) return out;
            int max = MAX_OPTIONS + MAX_COMM_DIR_ENTRIES;
            int count = Math.max(0, Math.min(max, m.getInt("count", 0)));
            for (int i = 0; i < count; i++) {
                String oid = m.get("oid" + i, "");
                if (oid.isEmpty()) continue;
                int vc = Math.max(0, Math.min(16, m.getInt("vc" + i, 0)));
                List<VoterEntry> voters = new ArrayList<VoterEntry>();
                if (vc > 0) {
                    for (int j = 0; j < vc; j++) {
                        String pid = m.get("vp" + i + "_" + j, "");
                        String name = m.get("vn" + i + "_" + j, "");
                        if (!name.isEmpty()) {
                            voters.add(new VoterEntry(pid, name));
                        }
                    }
                } else {
                    String tag = m.get("tag" + i, "");
                    if (!tag.isEmpty()) {
                        for (String part : tag.split(",")) {
                            String trimmed = part.trim();
                            if (!trimmed.isEmpty()) voters.add(new VoterEntry("", trimmed));
                        }
                    }
                }
                if (!voters.isEmpty()) out.put(oid, voters);
            }
            return out;
        }
    }

    public static MultiplayerMessage buildDialogSuggest(int dialogEpoch, String optionId, String playerName, boolean clear) {
        MultiplayerMessage m = new MultiplayerMessage(DIALOG_SUGGEST);
        m.put("epoch", Integer.toString(dialogEpoch));
        m.put("optionId", optionId == null ? "" : optionId);
        m.put("playerName", DialogueMirrorState.sanitizePlayerTag(playerName, "Player"));
        m.put("clear", clear ? "1" : "0");
        return m;
    }
}
