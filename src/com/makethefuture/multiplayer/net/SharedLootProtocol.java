package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java protocol, conservation-guaranteed distribution engine, ship recovery ledger,
 * and strict security validator for M5 Shared Loot & Rider Loot Preview.
 *
 * Zero Starsector API dependencies so it runs headless in unit tests and LoopbackProtocolTest.
 */
public final class SharedLootProtocol {
    // Host-only authoritative messages (SessionMessageRouter MUST drop if sent by any guest)
    public static final String LOOT_SHARE = "LOOT_SHARE";
    public static final String LOOT_RECOVERY_OFFER = "LOOT_RECOVERY_OFFER";
    public static final String LOOT_RECOVERY_RESULT = "LOOT_RECOVERY_RESULT";
    public static final String LOOT_RIDER_PREVIEW = "LOOT_RIDER_PREVIEW";
    public static final String LOOT_RIDER_PREVIEW_CLOSE = "LOOT_RIDER_PREVIEW_CLOSE";

    // Client-to-Host request messages (SessionMessageRouter MUST stamp authenticated sender & never broadcast)
    public static final String LOOT_RECOVERY_CLAIM = "LOOT_RECOVERY_CLAIM";

    // Strict security bounds against malicious Host OR malicious Guest payloads
    public static final int MAX_ITEMS_PER_MESSAGE = 256;
    public static final int MAX_STACK_QTY = 100_000;
    public static final int MAX_SPECIAL_QTY = 1_000;
    public static final long MAX_CREDITS_PER_SHARE = 50_000_000L;
    public static final int MAX_RECOVERABLE_SHIPS = 64;
    public static final int MAX_DEDUP_KEYS = 128;
    public static final int MAX_TOKEN_LEN = 96;

    public static final String CLOSE_REASON_FINISHED = "finished";
    public static final String CLOSE_REASON_COMBAT = "combat";

    private SharedLootProtocol() {}

    public static boolean isSharedLootMessage(String type) {
        return LOOT_SHARE.equals(type)
                || LOOT_RECOVERY_OFFER.equals(type)
                || LOOT_RECOVERY_CLAIM.equals(type)
                || LOOT_RECOVERY_RESULT.equals(type)
                || LOOT_RIDER_PREVIEW.equals(type)
                || LOOT_RIDER_PREVIEW_CLOSE.equals(type);
    }

    /** True for messages that ONLY the Host may originate. Guests sending these MUST be dropped. */
    public static boolean isHostOnlyMessage(String type) {
        return LOOT_SHARE.equals(type)
                || LOOT_RECOVERY_OFFER.equals(type)
                || LOOT_RECOVERY_RESULT.equals(type)
                || LOOT_RIDER_PREVIEW.equals(type)
                || LOOT_RIDER_PREVIEW_CLOSE.equals(type);
    }

    /** True for client-to-Host requests where the Host router stamps the authenticated sender ID. */
    public static boolean isClientRequestMessage(String type) {
        return LOOT_RECOVERY_CLAIM.equals(type);
    }

    public enum LootKind {
        COMMODITY,
        WEAPON,
        FIGHTER_WING,
        SPECIAL
    }

    public static final class LootEntry {
        public final LootKind kind;
        public final String itemId;
        public final String specialData;
        public final int quantity;
        public final int baseValuePerUnit;

        public LootEntry(LootKind kind, String itemId, String specialData, int quantity, int baseValuePerUnit) {
            if (kind == null) throw new IllegalArgumentException("kind");
            this.kind = kind;
            this.itemId = itemId == null ? "" : itemId.trim();
            this.specialData = specialData == null ? "" : specialData.trim();
            this.quantity = quantity;
            this.baseValuePerUnit = Math.max(0, baseValuePerUnit);
        }

        public String key() {
            return kind.name() + "|" + itemId + "|" + specialData;
        }
    }

    public static final class LootPool {
        public final long credits;
        public final List<LootEntry> entries;

        public LootPool(long credits, List<LootEntry> entries) {
            this.credits = Math.max(0L, credits);
            List<LootEntry> copy = new ArrayList<LootEntry>();
            if (entries != null) {
                for (LootEntry e : entries) {
                    if (e != null && !e.itemId.isEmpty() && e.quantity > 0) {
                        copy.add(e);
                    }
                }
            }
            this.entries = Collections.unmodifiableList(copy);
        }

        public int quantityOf(LootKind kind, String itemId, String specialData) {
            String k = kind.name() + "|" + (itemId == null ? "" : itemId.trim())
                    + "|" + (specialData == null ? "" : specialData.trim());
            int total = 0;
            for (LootEntry e : entries) {
                if (e.key().equals(k)) total += e.quantity;
            }
            return total;
        }
    }

    public static final class FleetLootShare {
        public final String battleId;
        public final String recipientPeerId;
        public final long credits;
        public final List<LootEntry> entries;

        public FleetLootShare(String battleId, String recipientPeerId, long credits, List<LootEntry> entries) {
            this.battleId = battleId == null ? "" : battleId.trim();
            this.recipientPeerId = recipientPeerId == null ? "" : recipientPeerId.trim();
            this.credits = Math.max(0L, credits);
            this.entries = entries == null
                    ? Collections.<LootEntry>emptyList()
                    : Collections.unmodifiableList(new ArrayList<LootEntry>(entries));
        }

        public int quantityOf(LootKind kind, String itemId, String specialData) {
            String k = kind.name() + "|" + (itemId == null ? "" : itemId.trim())
                    + "|" + (specialData == null ? "" : specialData.trim());
            int total = 0;
            for (LootEntry e : entries) {
                if (e.key().equals(k)) total += e.quantity;
            }
            return total;
        }

        public boolean isEmpty() {
            return credits <= 0L && entries.isEmpty();
        }
    }

    public static final class DistributionResult {
        public final String battleId;
        public final Map<String, FleetLootShare> shares;
        public final int nextRoundRobinPointer;

        public DistributionResult(String battleId, Map<String, FleetLootShare> shares, int nextRoundRobinPointer) {
            this.battleId = battleId;
            this.shares = Collections.unmodifiableMap(shares);
            this.nextRoundRobinPointer = nextRoundRobinPointer;
        }
    }

    private static final class MutableFleetBucket {
        final String peerId;
        long credits = 0L;
        final Map<String, LootEntry> merged = new LinkedHashMap<String, LootEntry>();

        MutableFleetBucket(String peerId) {
            this.peerId = peerId;
        }

        void add(LootKind kind, String itemId, String specialData, int qty, int valuePerUnit) {
            if (qty <= 0 || itemId == null || itemId.isEmpty()) return;
            String k = kind.name() + "|" + itemId + "|" + (specialData == null ? "" : specialData);
            LootEntry prev = merged.get(k);
            if (prev == null) {
                merged.put(k, new LootEntry(kind, itemId, specialData, qty, valuePerUnit));
            } else {
                merged.put(k, new LootEntry(kind, itemId, specialData, prev.quantity + qty,
                        Math.max(prev.baseValuePerUnit, valuePerUnit)));
            }
        }
    }

    /**
     * Host-authoritative vanilla-first loot pool distribution across participating Separate Fleets.
     *
     * Rules:
     *  - Solo (<=1 fleet): 100% stays with that fleet, round-robin pointer unchanged.
     *  - Credits & commodities: split evenly across participating fleets, with indivisible
     *    remainder rotated deterministically from startingPointer for exact conservation.
     *  - Physical item drops (Weapons, Fighter Wings, Blueprints, Hullmod Specs, AI Cores,
     *    Colony/Special Items): sorted highest-to-lowest by baseValuePerUnit and dealt round-robin,
     *    advancing nextRoundRobinPointer across battles so odd leftovers rotate fairly.
     */
    public static DistributionResult distributePool(String battleId, LootPool pool,
                                                    List<String> fleetCommanderPeerIds,
                                                    int startingPointer) {
        String bid = battleId == null ? "" : battleId.trim();
        List<String> peers = new ArrayList<String>();
        if (fleetCommanderPeerIds != null) {
            Set<String> seen = new LinkedHashSet<String>();
            for (String p : fleetCommanderPeerIds) {
                if (p != null) {
                    String t = p.trim();
                    if (!t.isEmpty() && seen.add(t)) peers.add(t);
                }
            }
        }
        int n = peers.size();
        Map<String, FleetLootShare> out = new LinkedHashMap<String, FleetLootShare>();
        if (n == 0 || pool == null) {
            return new DistributionResult(bid, out, Math.max(0, startingPointer));
        }
        if (n == 1) {
            String sole = peers.get(0);
            out.put(sole, new FleetLootShare(bid, sole, pool.credits, pool.entries));
            return new DistributionResult(bid, out, Math.max(0, startingPointer));
        }

        int ptr = Math.floorMod(startingPointer, n);
        List<MutableFleetBucket> buckets = new ArrayList<MutableFleetBucket>(n);
        for (String p : peers) buckets.add(new MutableFleetBucket(p));

        // 1. Credits: even split + rotated remainder for strict conservation
        if (pool.credits > 0L) {
            long base = pool.credits / n;
            long rem = pool.credits % n;
            for (int i = 0; i < n; i++) {
                buckets.get(i).credits += base;
            }
            for (int r = 0; r < rem; r++) {
                buckets.get((ptr + r) % n).credits += 1L;
            }
        }

        // 2. Merge identical commodity entries & separate physical drops
        Map<String, LootEntry> commodities = new LinkedHashMap<String, LootEntry>();
        List<LootEntry> physicalDrops = new ArrayList<LootEntry>();
        for (LootEntry e : pool.entries) {
            if (e == null || e.quantity <= 0 || e.itemId.isEmpty()) continue;
            if (e.kind == LootKind.COMMODITY) {
                String k = e.key();
                LootEntry prev = commodities.get(k);
                if (prev == null) {
                    commodities.put(k, e);
                } else {
                    commodities.put(k, new LootEntry(e.kind, e.itemId, e.specialData,
                            prev.quantity + e.quantity, Math.max(prev.baseValuePerUnit, e.baseValuePerUnit)));
                }
            } else {
                physicalDrops.add(e);
            }
        }

        // 3. Commodities: even split per commodity + rotated remainder
        int commPtr = ptr;
        for (LootEntry c : commodities.values()) {
            int base = c.quantity / n;
            int rem = c.quantity % n;
            if (base > 0) {
                for (int i = 0; i < n; i++) {
                    buckets.get(i).add(c.kind, c.itemId, c.specialData, base, c.baseValuePerUnit);
                }
            }
            for (int r = 0; r < rem; r++) {
                buckets.get((commPtr + r) % n).add(c.kind, c.itemId, c.specialData, 1, c.baseValuePerUnit);
            }
            commPtr = (commPtr + rem) % n;
        }

        // 4. Physical drops: sort highest-to-lowest by credit value, deal unit-by-unit round-robin
        Collections.sort(physicalDrops, new Comparator<LootEntry>() {
            @Override
            public int compare(LootEntry a, LootEntry b) {
                int cmp = Integer.compare(b.baseValuePerUnit, a.baseValuePerUnit);
                if (cmp != 0) return cmp;
                cmp = a.kind.name().compareTo(b.kind.name());
                if (cmp != 0) return cmp;
                cmp = a.itemId.compareTo(b.itemId);
                if (cmp != 0) return cmp;
                return a.specialData.compareTo(b.specialData);
            }
        });

        for (LootEntry drop : physicalDrops) {
            int qty = drop.quantity;
            int fullRounds = qty / n;
            int rem = qty % n;
            if (fullRounds > 0) {
                for (int i = 0; i < n; i++) {
                    buckets.get(i).add(drop.kind, drop.itemId, drop.specialData, fullRounds, drop.baseValuePerUnit);
                }
            }
            for (int r = 0; r < rem; r++) {
                buckets.get(ptr).add(drop.kind, drop.itemId, drop.specialData, 1, drop.baseValuePerUnit);
                ptr = (ptr + 1) % n;
            }
        }

        for (MutableFleetBucket b : buckets) {
            out.put(b.peerId, new FleetLootShare(bid, b.peerId, b.credits,
                    new ArrayList<LootEntry>(b.merged.values())));
        }
        return new DistributionResult(bid, out, ptr);
    }

    /**
     * Mathematical conservation check: verifies total distributed credits and every item stack
     * across all participating fleets equals the original generated pool with zero duplication or loss.
     */
    public static boolean verifyConservation(LootPool pool, DistributionResult res) {
        if (pool == null || res == null) return false;
        long totalCredits = 0L;
        Map<String, Integer> distTotals = new LinkedHashMap<String, Integer>();
        for (FleetLootShare share : res.shares.values()) {
            if (share.credits < 0L) return false;
            totalCredits += share.credits;
            for (LootEntry e : share.entries) {
                if (e.quantity <= 0) return false;
                String k = e.key();
                Integer prev = distTotals.get(k);
                distTotals.put(k, (prev == null ? 0 : prev) + e.quantity);
            }
        }
        if (totalCredits != pool.credits) return false;

        Map<String, Integer> poolTotals = new LinkedHashMap<String, Integer>();
        for (LootEntry e : pool.entries) {
            if (e.quantity <= 0) return false;
            String k = e.key();
            Integer prev = poolTotals.get(k);
            poolTotals.put(k, (prev == null ? 0 : prev) + e.quantity);
        }
        return poolTotals.equals(distTotals);
    }

    // =========================================================================
    // Atomic First-In, First-Served Ship Recovery Ledger (Host-Authoritative)
    // =========================================================================

    public enum ClaimDecision {
        GRANTED,
        REJECTED_ALREADY_CLAIMED,
        REJECTED_UNAUTHORIZED,
        REJECTED_UNKNOWN_BATTLE,
        REJECTED_UNKNOWN_SHIP
    }

    public static final class ClaimOutcome {
        public final ClaimDecision decision;
        public final String battleId;
        public final String shipId;
        public final String claimedByPeerId;
        public final String claimedByName;
        public final boolean refundStoryPoint;
        public final List<String> remainingShipIds;

        public ClaimOutcome(ClaimDecision decision, String battleId, String shipId,
                            String claimedByPeerId, String claimedByName,
                            boolean refundStoryPoint, List<String> remainingShipIds) {
            this.decision = decision;
            this.battleId = battleId;
            this.shipId = shipId;
            this.claimedByPeerId = claimedByPeerId == null ? "" : claimedByPeerId;
            this.claimedByName = claimedByName == null ? "" : claimedByName;
            this.refundStoryPoint = refundStoryPoint;
            this.remainingShipIds = remainingShipIds == null
                    ? Collections.<String>emptyList()
                    : Collections.unmodifiableList(new ArrayList<String>(remainingShipIds));
        }
    }

    private static final class BattleRecoveryState {
        final Set<String> eligibleCommanders = new LinkedHashSet<String>();
        final Set<String> normalShips = new LinkedHashSet<String>();
        final Set<String> storyShips = new LinkedHashSet<String>();
        final Map<String, String> claimedByPeer = new LinkedHashMap<String, String>();
        final Map<String, String> claimedByName = new LinkedHashMap<String, String>();
    }

    public static final class ShipRecoveryLedger {
        private final Map<String, BattleRecoveryState> battles = new LinkedHashMap<String, BattleRecoveryState>();

        public synchronized void registerBattle(String battleId, List<String> eligibleCommanderPeerIds,
                                                List<String> normalShipIds, List<String> storyShipIds) {
            if (battleId == null || battleId.trim().isEmpty()) return;
            String bid = battleId.trim();
            BattleRecoveryState st = new BattleRecoveryState();
            if (eligibleCommanderPeerIds != null) {
                for (String p : eligibleCommanderPeerIds) {
                    if (p != null && !p.trim().isEmpty()) st.eligibleCommanders.add(p.trim());
                }
            }
            if (normalShipIds != null) {
                for (String s : normalShipIds) {
                    if (s != null && !s.trim().isEmpty() && st.normalShips.size() < MAX_RECOVERABLE_SHIPS) {
                        st.normalShips.add(s.trim());
                    }
                }
            }
            if (storyShipIds != null) {
                for (String s : storyShipIds) {
                    if (s != null && !s.trim().isEmpty() && !st.normalShips.contains(s.trim())
                            && st.storyShips.size() < MAX_RECOVERABLE_SHIPS) {
                        st.storyShips.add(s.trim());
                    }
                }
            }
            battles.put(bid, st);
            while (battles.size() > MAX_DEDUP_KEYS) {
                Iterator<String> it = battles.keySet().iterator();
                if (it.hasNext()) { it.next(); it.remove(); } else break;
            }
        }

        public synchronized ClaimOutcome tryClaim(String battleId, String authenticatedPeerId,
                                                  String claimantName, String shipId, boolean isStoryPoint) {
            String bid = battleId == null ? "" : battleId.trim();
            String sid = shipId == null ? "" : shipId.trim();
            String pid = authenticatedPeerId == null ? "" : authenticatedPeerId.trim();
            BattleRecoveryState st = battles.get(bid);
            if (st == null) {
                return new ClaimOutcome(ClaimDecision.REJECTED_UNKNOWN_BATTLE, bid, sid, "", "",
                        isStoryPoint, Collections.<String>emptyList());
            }
            if (pid.isEmpty() || !st.eligibleCommanders.contains(pid)) {
                return new ClaimOutcome(ClaimDecision.REJECTED_UNAUTHORIZED, bid, sid, "", "",
                        isStoryPoint, remainingShips(st));
            }
            boolean isNormal = st.normalShips.contains(sid);
            boolean isStory = st.storyShips.contains(sid);
            if (!isNormal && !isStory) {
                return new ClaimOutcome(ClaimDecision.REJECTED_UNKNOWN_SHIP, bid, sid, "", "",
                        isStoryPoint, remainingShips(st));
            }
            if (isStory && !isStoryPoint) {
                return new ClaimOutcome(ClaimDecision.REJECTED_UNAUTHORIZED, bid, sid, "", "",
                        false, remainingShips(st));
            }
            String existingPeer = st.claimedByPeer.get(sid);
            if (existingPeer != null) {
                return new ClaimOutcome(ClaimDecision.REJECTED_ALREADY_CLAIMED, bid, sid,
                        existingPeer, st.claimedByName.get(sid), isStoryPoint, remainingShips(st));
            }
            st.claimedByPeer.put(sid, pid);
            String cleanName = sanitizeToken(claimantName, 48);
            st.claimedByName.put(sid, cleanName.isEmpty() ? pid : cleanName);
            return new ClaimOutcome(ClaimDecision.GRANTED, bid, sid, pid,
                    st.claimedByName.get(sid), false, remainingShips(st));
        }

        private static List<String> remainingShips(BattleRecoveryState st) {
            List<String> rem = new ArrayList<String>();
            for (String s : st.normalShips) {
                if (!st.claimedByPeer.containsKey(s)) rem.add(s);
            }
            for (String s : st.storyShips) {
                if (!st.claimedByPeer.containsKey(s)) rem.add(s);
            }
            return rem;
        }

        public synchronized void reset() {
            battles.clear();
        }
    }

    // =========================================================================
    // Rider Read-Only Loot Preview Model
    // =========================================================================

    public static final class RiderPreviewItem {
        public final LootKind kind;
        public final String itemId;
        public final String specialData;
        public final int remainingQty;
        public final int takenQty;

        public RiderPreviewItem(LootKind kind, String itemId, String specialData, int remainingQty, int takenQty) {
            if (kind == null) throw new IllegalArgumentException("kind");
            this.kind = kind;
            this.itemId = itemId == null ? "" : itemId.trim();
            this.specialData = specialData == null ? "" : specialData.trim();
            this.remainingQty = Math.max(0, remainingQty);
            this.takenQty = Math.max(0, takenQty);
        }
    }

    public static final class RiderPreviewSnapshot {
        public final String battleId;
        public final int seq;
        public final String title;
        public final boolean hostFinished;
        public final List<RiderPreviewItem> items;

        public RiderPreviewSnapshot(String battleId, int seq, String title, boolean hostFinished,
                                    List<RiderPreviewItem> items) {
            this.battleId = battleId == null ? "" : battleId.trim();
            this.seq = Math.max(0, seq);
            this.title = title == null ? "Battle Loot" : title.trim();
            this.hostFinished = hostFinished;
            this.items = items == null
                    ? Collections.<RiderPreviewItem>emptyList()
                    : Collections.unmodifiableList(new ArrayList<RiderPreviewItem>(items));
        }
    }

    // =========================================================================
    // Replay / Double-Claim Deduplicator
    // =========================================================================

    public static final class LootClaimDeduplicator {
        private final LinkedHashSet<String> claimed = new LinkedHashSet<String>();

        public synchronized boolean tryMarkBattleClaimed(String battleId, String recipientPeerId) {
            String bid = sanitizeToken(battleId, 64);
            String pid = sanitizeToken(recipientPeerId, 48);
            if (bid.isEmpty() || pid.isEmpty()) return false;
            String key = bid + "|" + pid;
            if (claimed.contains(key)) return false;
            claimed.add(key);
            while (claimed.size() > MAX_DEDUP_KEYS) {
                Iterator<String> it = claimed.iterator();
                if (it.hasNext()) { it.next(); it.remove(); } else break;
            }
            return true;
        }

        public synchronized void reset() {
            claimed.clear();
        }
    }

    // =========================================================================
    // Strict Wire Encoders & Decoders
    // =========================================================================

    public static MultiplayerMessage encodeLootShare(String battleId, FleetLootShare share) {
        MultiplayerMessage m = new MultiplayerMessage(LOOT_SHARE);
        if (share == null) return m;
        m.put("bid", sanitizeToken(battleId, 64));
        m.put("to", sanitizeToken(share.recipientPeerId, 48));
        m.put("cr", Long.toString(Math.max(0L, Math.min(MAX_CREDITS_PER_SHARE, share.credits))));
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (LootEntry e : share.entries) {
            if (e == null || e.quantity <= 0 || e.itemId.isEmpty()) continue;
            if (count >= MAX_ITEMS_PER_MESSAGE) break;
            if (sb.length() > 0) sb.append(';');
            sb.append(e.kind.name()).append('|')
              .append(sanitizeField(e.itemId)).append('|')
              .append(sanitizeField(e.specialData)).append('|')
              .append(e.quantity).append('|')
              .append(e.baseValuePerUnit);
            count++;
        }
        m.put("items", sb.toString());
        return m;
    }

    /**
     * Strictly decodes and validates a LOOT_SHARE message.
     * Returns null on ANY forged, malformed, negative, NaN, or inflated field.
     */
    public static FleetLootShare decodeLootShare(MultiplayerMessage m) {
        if (m == null || !LOOT_SHARE.equals(m.type)) return null;
        String bid = sanitizeToken(m.get("bid", ""), 64);
        String to = sanitizeToken(m.get("to", ""), 48);
        if (bid.isEmpty() || to.isEmpty()) return null;

        Long credits = parseStrictNonNegativeLong(m.get("cr", "0"), MAX_CREDITS_PER_SHARE);
        if (credits == null) return null;

        String rawItems = m.get("items", "");
        List<LootEntry> entries = new ArrayList<LootEntry>();
        if (!rawItems.isEmpty()) {
            String[] parts = rawItems.split(";");
            if (parts.length > MAX_ITEMS_PER_MESSAGE) return null;
            for (String part : parts) {
                if (part.isEmpty()) continue;
                String[] f = part.split("\\|", -1);
                if (f.length != 5) return null;
                LootKind kind = parseKind(f[0]);
                if (kind == null) return null;
                String itemId = sanitizeToken(f[1], MAX_TOKEN_LEN);
                String specialData = sanitizeToken(f[2], MAX_TOKEN_LEN);
                if (itemId.isEmpty()) return null;
                int maxQ = (kind == LootKind.SPECIAL) ? MAX_SPECIAL_QTY : MAX_STACK_QTY;
                Integer qty = parseStrictPositiveInt(f[3], maxQ);
                Integer val = parseStrictNonNegativeInt(f[4], 50_000_000);
                if (qty == null || val == null) return null;
                entries.add(new LootEntry(kind, itemId, specialData, qty, val));
            }
        }
        return new FleetLootShare(bid, to, credits, entries);
    }

    public static MultiplayerMessage encodeRiderPreview(RiderPreviewSnapshot snap) {
        MultiplayerMessage m = new MultiplayerMessage(LOOT_RIDER_PREVIEW);
        if (snap == null) return m;
        m.put("bid", sanitizeToken(snap.battleId, 64));
        m.put("seq", Integer.toString(Math.max(0, snap.seq)));
        m.put("title", sanitizeToken(snap.title, 80));
        m.put("done", snap.hostFinished ? "1" : "0");
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (RiderPreviewItem item : snap.items) {
            if (item == null || item.itemId.isEmpty()) continue;
            if (count >= MAX_ITEMS_PER_MESSAGE) break;
            if (sb.length() > 0) sb.append(';');
            sb.append(item.kind.name()).append('|')
              .append(sanitizeField(item.itemId)).append('|')
              .append(sanitizeField(item.specialData)).append('|')
              .append(item.remainingQty).append('|')
              .append(item.takenQty);
            count++;
        }
        m.put("items", sb.toString());
        return m;
    }

    public static RiderPreviewSnapshot decodeRiderPreview(MultiplayerMessage m) {
        if (m == null || !LOOT_RIDER_PREVIEW.equals(m.type)) return null;
        String bid = sanitizeToken(m.get("bid", ""), 64);
        if (bid.isEmpty()) return null;
        Integer seq = parseStrictNonNegativeInt(m.get("seq", "0"), 1_000_000);
        if (seq == null) return null;
        String title = sanitizeToken(m.get("title", "Battle Loot"), 80);
        boolean done = "1".equals(m.get("done", "0"));

        String rawItems = m.get("items", "");
        List<RiderPreviewItem> items = new ArrayList<RiderPreviewItem>();
        if (!rawItems.isEmpty()) {
            String[] parts = rawItems.split(";");
            if (parts.length > MAX_ITEMS_PER_MESSAGE) return null;
            for (String part : parts) {
                if (part.isEmpty()) continue;
                String[] f = part.split("\\|", -1);
                if (f.length != 5) return null;
                LootKind kind = parseKind(f[0]);
                if (kind == null) return null;
                String itemId = sanitizeToken(f[1], MAX_TOKEN_LEN);
                String specialData = sanitizeToken(f[2], MAX_TOKEN_LEN);
                if (itemId.isEmpty()) return null;
                int maxQ = (kind == LootKind.SPECIAL) ? MAX_SPECIAL_QTY : MAX_STACK_QTY;
                Integer rem = parseStrictNonNegativeInt(f[3], maxQ);
                Integer taken = parseStrictNonNegativeInt(f[4], maxQ);
                if (rem == null || taken == null) return null;
                items.add(new RiderPreviewItem(kind, itemId, specialData, rem, taken));
            }
        }
        return new RiderPreviewSnapshot(bid, seq, title, done, items);
    }

    public static MultiplayerMessage encodeRiderPreviewClose(String battleId, String reason) {
        return new MultiplayerMessage(LOOT_RIDER_PREVIEW_CLOSE)
                .put("bid", sanitizeToken(battleId, 64))
                .put("reason", CLOSE_REASON_COMBAT.equals(reason) ? CLOSE_REASON_COMBAT : CLOSE_REASON_FINISHED);
    }

    public static MultiplayerMessage encodeRecoveryClaim(String battleId, String shipId, boolean storyPoint) {
        return new MultiplayerMessage(LOOT_RECOVERY_CLAIM)
                .put("bid", sanitizeToken(battleId, 64))
                .put("ship", sanitizeToken(shipId, 64))
                .put("sp", storyPoint ? "1" : "0");
    }

    public static MultiplayerMessage encodeRecoveryResult(String toPeerId, ClaimOutcome outcome) {
        MultiplayerMessage m = new MultiplayerMessage(LOOT_RECOVERY_RESULT)
                .put("to", sanitizeToken(toPeerId, 48))
                .put("bid", sanitizeToken(outcome.battleId, 64))
                .put("ship", sanitizeToken(outcome.shipId, 64))
                .put("dec", outcome.decision.name())
                .put("by", sanitizeToken(outcome.claimedByPeerId, 48))
                .put("byName", sanitizeToken(outcome.claimedByName, 48))
                .put("refund", outcome.refundStoryPoint ? "1" : "0");
        StringBuilder sb = new StringBuilder();
        for (String s : outcome.remainingShipIds) {
            if (sb.length() > 0) sb.append(',');
            sb.append(sanitizeToken(s, 64));
        }
        m.put("rem", sb.toString());
        return m;
    }

    private static LootKind parseKind(String s) {
        if (s == null) return null;
        try {
            return LootKind.valueOf(s.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Long parseStrictNonNegativeLong(String raw, long maxVal) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        try {
            long v = Long.parseLong(t);
            if (v < 0L || v > maxVal) return null;
            return v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer parseStrictPositiveInt(String raw, int maxVal) {
        Integer v = parseStrictNonNegativeInt(raw, maxVal);
        if (v == null || v <= 0) return null;
        return v;
    }

    private static Integer parseStrictNonNegativeInt(String raw, int maxVal) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.isEmpty()) return null;
        try {
            int v = Integer.parseInt(t);
            if (v < 0 || v > maxVal) return null;
            return v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String sanitizeField(String s) {
        if (s == null) return "";
        return sanitizeToken(s.replace("|", "_").replace(";", "_"), MAX_TOKEN_LEN);
    }

    static String sanitizeToken(String s, int maxLen) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() > maxLen) t = t.substring(0, maxLen);
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= 0x20 && c != 0x7f && c != '\n' && c != '\r') {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
