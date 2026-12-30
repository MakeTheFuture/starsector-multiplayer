package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 0.7.3: Pure-Java Per-Region Authority model (player-count agnostic: 2..8 players).
 *
 * - Star systems: one independent authority region per occupied star system ("sys:<locationId>").
 * - Hyperspace: dynamic proximity clusters based on visual/sensor range R = 3200 u with
 *   merge/split hysteresis (merge <= 1.25R = 4000 u; split > 1.75R = 5600 u) to prevent thrashing.
 * - Incumbent-first assignment: if a region's current authority is still in the region and not
 *   in a blocking state, the incumbent keeps authority even when other players jump in or merge.
 * - Blocking-state handoff: when an authority leaves, disconnects, or enters any blocking state,
 *   authority hands off deterministically to the next non-blocked peer in that region and
 *   increments the region epoch so stale packets from prior authorities are rejected cleanly.
 * - Global campaign clock: one coherent clock leader across all players (Host if unblocked,
 *   otherwise first unblocked peer).
 */
public final class RegionAuthorityModel {
    public static final String HYPERSPACE_LOC = "hyperspace";
    public static final String SYS_PREFIX = "sys:";
    public static final String HYP_PREFIX = "hyp:";
    public static final String HOST_PEER_ID = "host";

    /** Approximate Starsector hyperspace visual/sensor bubble radius (world units). */
    public static final float VISUAL_RANGE = 3200f;
    /** Two separate hyperspace clusters merge once players come within 1.25R (4000 u). */
    public static final float MERGE_DISTANCE = VISUAL_RANGE * 1.25f;
    /** Two players in the same hyperspace cluster split once separated beyond 1.75R (5600 u). */
    public static final float SPLIT_DISTANCE = VISUAL_RANGE * 1.75f;

    /** Input snapshot of one connected player for recomputing regions. */
    public static final class PlayerNode {
        public final String peerId;
        public final String name;
        public final String locationId;
        public final float x;
        public final float y;
        public final boolean blocked;
        public final long enteredRegionAtMs;
        public final boolean rider;
        public final boolean spectator;
        /** True when this player already holds the current NPC snapshot with real rosters for locationId. */
        public final boolean npcReady;

        public PlayerNode(String peerId, String name, String locationId, float x, float y,
                          boolean blocked, long enteredRegionAtMs) {
            this(peerId, name, locationId, x, y, blocked, enteredRegionAtMs, false);
        }

        public PlayerNode(String peerId, String name, String locationId, float x, float y,
                          boolean blocked, long enteredRegionAtMs, boolean rider) {
            this(peerId, name, locationId, x, y, blocked, enteredRegionAtMs, rider, false);
        }

        public PlayerNode(String peerId, String name, String locationId, float x, float y,
                          boolean blocked, long enteredRegionAtMs, boolean rider, boolean spectator) {
            this(peerId, name, locationId, x, y, blocked, enteredRegionAtMs, rider, spectator, true);
        }

        public PlayerNode(String peerId, String name, String locationId, float x, float y,
                          boolean blocked, long enteredRegionAtMs, boolean rider, boolean spectator,
                          boolean npcReady) {
            this.peerId = peerId == null ? "" : peerId;
            this.name = (name == null || name.trim().isEmpty()) ? "Player" : name.trim();
            this.locationId = locationId == null ? "" : locationId;
            this.x = x;
            this.y = y;
            this.blocked = blocked;
            this.enteredRegionAtMs = enteredRegionAtMs;
            this.rider = rider && !HOST_PEER_ID.equals(this.peerId);
            this.spectator = spectator && !HOST_PEER_ID.equals(this.peerId);
            this.npcReady = npcReady;
        }
    }

    /** Computed authority record for one active region (a star system or a hyperspace cluster). */
    public static final class RegionState {
        public final String regionId;
        public final String locationId;
        public final String authorityPeerId;
        public final int epoch;
        public final List<String> members;

        public RegionState(String regionId, String locationId, String authorityPeerId, int epoch, List<String> members) {
            this.regionId = regionId;
            this.locationId = locationId;
            this.authorityPeerId = authorityPeerId;
            this.epoch = epoch;
            this.members = Collections.unmodifiableList(new ArrayList<String>(members));
        }

        public boolean hasMember(String peerId) {
            return peerId != null && members.contains(peerId);
        }
    }

    /** Full snapshot of all active regions, the Host's campaign clock, and world simulation authority. */
    public static final class Snapshot {
        public final String clockAuthorityPeerId;
        /** World simulation authority; may be delegated while the Host is blocked. */
        public final String worldAuthorityPeerId;
        public final Map<String, RegionState> regions; // keyed by regionId
        public final Map<String, String> peerToRegion; // peerId -> regionId

        public Snapshot(String clockAuthorityPeerId, Map<String, RegionState> regions) {
            this(clockAuthorityPeerId, clockAuthorityPeerId, regions);
        }

        public Snapshot(String clockAuthorityPeerId, String worldAuthorityPeerId, Map<String, RegionState> regions) {
            this.clockAuthorityPeerId = clockAuthorityPeerId == null ? HOST_PEER_ID : clockAuthorityPeerId;
            this.worldAuthorityPeerId = worldAuthorityPeerId == null || worldAuthorityPeerId.isEmpty()
                    ? HOST_PEER_ID : worldAuthorityPeerId;
            this.regions = Collections.unmodifiableMap(new LinkedHashMap<String, RegionState>(regions));
            Map<String, String> p2r = new LinkedHashMap<String, String>();
            for (RegionState rs : regions.values()) {
                for (String m : rs.members) p2r.put(m, rs.regionId);
            }
            this.peerToRegion = Collections.unmodifiableMap(p2r);
        }

        public RegionState regionOfPeer(String peerId) {
            String rid = peerToRegion.get(peerId);
            return rid == null ? null : regions.get(rid);
        }

        public RegionState regionForSystem(String locId) {
            if (locId == null || locId.isEmpty() || HYPERSPACE_LOC.equals(locId)) return null;
            return regions.get(SYS_PREFIX + locId);
        }

        /** True if peerId is currently the authority of ANY active region. */
        public boolean isPeerAnyRegionAuthority(String peerId) {
            if (peerId == null || peerId.isEmpty()) return false;
            for (RegionState rs : regions.values()) {
                if (peerId.equals(rs.authorityPeerId)) return true;
            }
            return false;
        }

        /** Set of all peerIds currently hosting an active region (rendered green in Player List). */
        public Set<String> allAuthorityPeers() {
            Set<String> out = new LinkedHashSet<String>();
            for (RegionState rs : regions.values()) {
                if (rs.authorityPeerId != null && !rs.authorityPeerId.isEmpty()) out.add(rs.authorityPeerId);
            }
            return out;
        }
    }

    /** Tracks accepted (epoch, seq) per region on receivers so stale pre-handoff packets are dropped. */

    /**
     * 0.7.4: Debounces transient pause/focus flickers (1400ms) and UI/combat transitions (300ms)
     * so switching windows or briefly tapping Spacebar never thrashes region authority.
     */
    public static final class BlockingDebouncer {
        public static final long PAUSE_DEBOUNCE_MS = 1400L;
        public static final long UI_BLOCK_DEBOUNCE_MS = 300L;
        /** 0.10.1: release-side hold. A blocked peer only counts as unblocked once it has stayed
         *  unblocked continuously for this long, so 100-200ms status flickers never flip authority. */
        public static final long UNBLOCK_DEBOUNCE_MS = 600L;

        private static final class PeerBlockState {
            boolean effectiveBlocked = false;
            long rawBlockedSinceMs = -1L;
            long rawUnblockedSinceMs = -1L;
        }

        private final Map<String, PeerBlockState> states = new HashMap<String, PeerBlockState>();

        public synchronized boolean update(String peerId, boolean rawBlocked, boolean isTransientPause, long nowMs) {
            if (peerId == null || peerId.isEmpty()) return rawBlocked;
            PeerBlockState st = states.get(peerId);
            if (st == null) {
                st = new PeerBlockState();
                states.put(peerId, st);
            }
            if (!rawBlocked) {
                st.rawBlockedSinceMs = -1L;
                if (!st.effectiveBlocked) {
                    st.rawUnblockedSinceMs = -1L;
                    return false;
                }
                if (st.rawUnblockedSinceMs < 0L) st.rawUnblockedSinceMs = nowMs;
                if (nowMs - st.rawUnblockedSinceMs >= UNBLOCK_DEBOUNCE_MS) {
                    st.effectiveBlocked = false;
                    st.rawUnblockedSinceMs = -1L;
                    return false;
                }
                return true;
            }
            st.rawUnblockedSinceMs = -1L;
            if (st.effectiveBlocked) return true;
            if (st.rawBlockedSinceMs < 0L) {
                st.rawBlockedSinceMs = nowMs;
            }
            long delay = isTransientPause ? PAUSE_DEBOUNCE_MS : UI_BLOCK_DEBOUNCE_MS;
            if (nowMs - st.rawBlockedSinceMs >= delay) {
                st.effectiveBlocked = true;
            }
            return st.effectiveBlocked;
        }

        public synchronized void remove(String peerId) {
            states.remove(peerId);
        }

        public synchronized void clear() {
            states.clear();
        }
    }

    public static final class EpochTracker {
        private static final class Entry {
            int epoch = 0;
            long lastSeq = -1L;
        }
        private final Map<String, Entry> map = new HashMap<String, Entry>();

        /**
         * Returns true if a packet with (regionId, epoch, seq) should be accepted, false if stale.
         * When epoch advances, seq resets cleanly to accept the new authority's stream from seq 0/1.
         */
        public synchronized boolean accept(String regionId, int epoch, long seq) {
            if (regionId == null || regionId.isEmpty()) return true;
            Entry e = map.get(regionId);
            if (e == null) {
                e = new Entry();
                e.epoch = Math.max(0, epoch);
                e.lastSeq = seq;
                map.put(regionId, e);
                return true;
            }
            if (epoch < e.epoch) return false; // stale packet from prior authority
            if (epoch > e.epoch) {
                e.epoch = epoch;
                e.lastSeq = seq;
                return true;
            }
            if (seq >= 0L && e.lastSeq >= 0L && seq < e.lastSeq) return false;
            if (seq > e.lastSeq) e.lastSeq = seq;
            return true;
        }

        /** Raises the minimum accepted epoch for a region (e.g., when REGION_TABLE announces a handoff). */
        public synchronized void advanceMinEpoch(String regionId, int minEpoch) {
            if (regionId == null || regionId.isEmpty() || minEpoch <= 0) return;
            Entry e = map.get(regionId);
            if (e == null) {
                e = new Entry();
                e.epoch = minEpoch;
                e.lastSeq = -1L;
                map.put(regionId, e);
            } else if (minEpoch > e.epoch) {
                e.epoch = minEpoch;
                e.lastSeq = -1L;
            }
        }

        public synchronized void clear() { map.clear(); }
    }

    // Persistent state between recomputations (for incumbent retention & hysteresis)
    private final Map<String, RegionState> prevRegions = new LinkedHashMap<String, RegionState>();
    private final Map<String, String> prevPeerToRegion = new HashMap<String, String>();
    private final Map<String, Integer> regionEpochs = new HashMap<String, Integer>();
    private String clockAuthorityPeerId = HOST_PEER_ID;

    public synchronized void reset() {
        prevRegions.clear();
        prevPeerToRegion.clear();
        regionEpochs.clear();
        clockAuthorityPeerId = HOST_PEER_ID;
    }

    /** Recomputes all per-region authorities and the global campaign clock leader for the given players. */
    public synchronized Snapshot recompute(List<PlayerNode> players) {
        Map<String, RegionState> nextRegions = new LinkedHashMap<String, RegionState>();
        if (players == null || players.isEmpty()) {
            prevRegions.clear();
            prevPeerToRegion.clear();
            clockAuthorityPeerId = HOST_PEER_ID;
            return new Snapshot(HOST_PEER_ID, clockAuthorityPeerId, nextRegions);
        }

        // 1. World simulation authority (Host if unblocked, else first unblocked peer).
        // The campaign clock itself always belongs to the Host.
        clockAuthorityPeerId = pickClockAuthority(players);

        // 2. Partition players into star-system groups and hyperspace list
        Map<String, List<PlayerNode>> bySystem = new LinkedHashMap<String, List<PlayerNode>>();
        List<PlayerNode> hyperPlayers = new ArrayList<PlayerNode>();
        for (PlayerNode p : players) {
            if (p == null || p.peerId.isEmpty() || p.locationId.isEmpty()) continue;
            if (HYPERSPACE_LOC.equals(p.locationId)) {
                hyperPlayers.add(p);
            } else {
                List<PlayerNode> list = bySystem.get(p.locationId);
                if (list == null) {
                    list = new ArrayList<PlayerNode>();
                    bySystem.put(p.locationId, list);
                }
                list.add(p);
            }
        }

        // 3. Star system regions ("sys:<locId>")
        for (Map.Entry<String, List<PlayerNode>> e : bySystem.entrySet()) {
            String locId = e.getKey();
            String rid = SYS_PREFIX + locId;
            RegionState prev = prevRegions.get(rid);
            RegionState rs = electRegion(rid, locId, e.getValue(), prev == null ? null : prev.authorityPeerId);
            nextRegions.put(rid, rs);
        }

        // 4. Hyperspace proximity clusters with merge/split hysteresis
        List<List<PlayerNode>> clusters = buildHyperspaceClusters(hyperPlayers);
        for (List<PlayerNode> cluster : clusters) {
            // Find incumbent authority among any previous hyperspace region whose authority is in this cluster
            String incumbent = findBestHyperspaceIncumbent(cluster);
            List<PlayerNode> candidates = authorityCandidates(cluster);
            String anchor = incumbent != null ? incumbent
                    : (candidates.isEmpty() ? HOST_PEER_ID : pickDeterministicLeader(candidates));
            String rid = HYP_PREFIX + anchor;
            // Avoid rare regionId collision if two clusters somehow share an anchor
            while (nextRegions.containsKey(rid)) rid = rid + "_x";
            RegionState rs = electRegion(rid, HYPERSPACE_LOC, cluster, incumbent);
            nextRegions.put(rid, rs);
        }

        // 5. Persist state for next tick's incumbent retention & hysteresis
        prevRegions.clear();
        prevRegions.putAll(nextRegions);
        prevPeerToRegion.clear();
        for (RegionState rs : nextRegions.values()) {
            for (String m : rs.members) prevPeerToRegion.put(m, rs.regionId);
        }

        return new Snapshot(HOST_PEER_ID, clockAuthorityPeerId, nextRegions);
    }

    /** Ride-Along riders (and any spectator flagged as a rider) never drive the campaign clock. */
    private static boolean isClockCaptain(PlayerNode p) {
        return p != null && !p.rider && !p.spectator;
    }

    private String pickClockAuthority(List<PlayerNode> players) {
        // Prefer Host if present and not blocked
        for (PlayerNode p : players) {
            if (HOST_PEER_ID.equals(p.peerId) && !p.blocked) return HOST_PEER_ID;
        }
        // Keep current clock leader only if it is an unblocked fleet captain (never a rider/spectator)
        for (PlayerNode p : players) {
            if (isClockCaptain(p) && clockAuthorityPeerId.equals(p.peerId) && !p.blocked) return clockAuthorityPeerId;
        }
        // Otherwise pick first unblocked fleet captain deterministically
        List<PlayerNode> unblocked = new ArrayList<PlayerNode>();
        for (PlayerNode p : players) if (isClockCaptain(p) && !p.blocked) unblocked.add(p);
        if (!unblocked.isEmpty()) {
            sortDeterministic(unblocked);
            return unblocked.get(0).peerId;
        }
        // Every fleet captain is blocked: the Host keeps the (paused) clock. Riders/spectators never do.
        return HOST_PEER_ID;
    }

    private List<List<PlayerNode>> buildHyperspaceClusters(List<PlayerNode> hyperPlayers) {
        List<List<PlayerNode>> out = new ArrayList<List<PlayerNode>>();
        int n = hyperPlayers.size();
        if (n == 0) return out;
        boolean[] visited = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (visited[i]) continue;
            List<PlayerNode> comp = new ArrayList<PlayerNode>();
            List<Integer> queue = new ArrayList<Integer>();
            queue.add(i);
            visited[i] = true;
            int head = 0;
            while (head < queue.size()) {
                int u = queue.get(head++);
                PlayerNode pu = hyperPlayers.get(u);
                comp.add(pu);
                String prevRu = prevPeerToRegion.get(pu.peerId);
                for (int v = 0; v < n; v++) {
                    if (visited[v]) continue;
                    PlayerNode pv = hyperPlayers.get(v);
                    String prevRv = prevPeerToRegion.get(pv.peerId);
                    boolean wereTogether = prevRu != null && prevRu.startsWith(HYP_PREFIX) && prevRu.equals(prevRv);
                    float threshold = wereTogether ? SPLIT_DISTANCE : MERGE_DISTANCE;
                    float dx = pu.x - pv.x;
                    float dy = pu.y - pv.y;
                    if (dx * dx + dy * dy <= threshold * threshold) {
                        visited[v] = true;
                        queue.add(v);
                    }
                }
            }
            out.add(comp);
        }
        return out;
    }

    private String findBestHyperspaceIncumbent(List<PlayerNode> cluster) {
        // Collect all non-blocked players in this cluster who were authority of a hyperspace cluster last tick
        List<PlayerNode> incumbents = new ArrayList<PlayerNode>();
        for (PlayerNode p : cluster) {
            if (p.blocked || p.rider || p.spectator) continue;
            String prevRid = prevPeerToRegion.get(p.peerId);
            if (prevRid == null || !prevRid.startsWith(HYP_PREFIX)) continue;
            RegionState prev = prevRegions.get(prevRid);
            if (prev != null && p.peerId.equals(prev.authorityPeerId)) {
                incumbents.add(p);
            }
        }
        if (incumbents.isEmpty()) return null;
        sortDeterministic(incumbents);
        return incumbents.get(0).peerId;
    }

    /** Ride-Along riders share the Host's fleet and never simulate a region themselves. */
    private static List<PlayerNode> authorityCandidates(List<PlayerNode> members) {
        List<PlayerNode> out = new ArrayList<PlayerNode>(members.size());
        for (PlayerNode p : members) {
            if (!p.rider && !p.spectator) out.add(p);
        }
        return out;
    }

    private RegionState electRegion(String regionId, String locId, List<PlayerNode> members, String incumbentPeerId) {
        // Check if incumbent is still in this region and either unblocked or no ready unblocked peer can take over.
        String chosen = null;
        List<PlayerNode> candidates = authorityCandidates(members);
        List<PlayerNode> readyCandidates = new ArrayList<PlayerNode>(candidates.size());
        List<PlayerNode> readyUnblocked = new ArrayList<PlayerNode>(candidates.size());
        for (PlayerNode p : candidates) {
            if (p.npcReady) {
                readyCandidates.add(p);
                if (!p.blocked) readyUnblocked.add(p);
            }
        }
        if (incumbentPeerId != null) {
            for (PlayerNode p : candidates) {
                if (incumbentPeerId.equals(p.peerId) && (!p.blocked || readyUnblocked.isEmpty())) {
                    chosen = incumbentPeerId;
                    break;
                }
            }
        }
        if (chosen == null) {
            // Prefer a peer that already holds the live NPC set + rosters (unblocked first, then any ready peer).
            // Fall back to unready candidates only when no ready peer is present (e.g. sole player in a system).
            if (!readyUnblocked.isEmpty()) {
                chosen = pickDeterministicLeader(readyUnblocked);
            } else if (!readyCandidates.isEmpty()) {
                chosen = pickDeterministicLeader(readyCandidates);
            } else {
                // A rider reporting a location before the Host catches up still cannot become authority.
                chosen = candidates.isEmpty() ? HOST_PEER_ID : pickDeterministicLeader(candidates);
            }
        }

        // Increment epoch whenever the authority changes (or on first creation of this region)
        RegionState prev = prevRegions.get(regionId);
        int prevEpoch = regionEpochs.containsKey(regionId) ? regionEpochs.get(regionId).intValue() : 0;
        int nextEpoch;
        if (prevEpoch <= 0) {
            nextEpoch = 1;
        } else if (prev != null && chosen.equals(prev.authorityPeerId)) {
            nextEpoch = prevEpoch;
        } else {
            nextEpoch = prevEpoch + 1;
        }
        regionEpochs.put(regionId, Integer.valueOf(nextEpoch));

        List<String> memberIds = new ArrayList<String>(members.size());
        for (PlayerNode p : members) memberIds.add(p.peerId);
        Collections.sort(memberIds);
        return new RegionState(regionId, locId, chosen, nextEpoch, memberIds);
    }

    private static String pickDeterministicLeader(List<PlayerNode> members) {
        if (members == null || members.isEmpty()) return HOST_PEER_ID;
        List<PlayerNode> unblocked = new ArrayList<PlayerNode>();
        for (PlayerNode p : members) if (!p.blocked) unblocked.add(p);
        List<PlayerNode> pool = unblocked.isEmpty() ? new ArrayList<PlayerNode>(members) : unblocked;
        sortDeterministic(pool);
        return pool.get(0).peerId;
    }

    private static void sortDeterministic(List<PlayerNode> list) {
        Collections.sort(list, new Comparator<PlayerNode>() {
            public int compare(PlayerNode a, PlayerNode b) {
                int c = Long.compare(a.enteredRegionAtMs, b.enteredRegionAtMs);
                if (c != 0) return c;
                boolean aHost = HOST_PEER_ID.equals(a.peerId);
                boolean bHost = HOST_PEER_ID.equals(b.peerId);
                if (aHost != bHost) return aHost ? -1 : 1;
                return a.peerId.compareTo(b.peerId);
            }
        });
    }

    // ------------------------------------------------------------------ Wire encoding / decoding

    /** Encodes a Snapshot's region map into compact string: "regionId|locId|authPeer|epoch|m1,m2;..." */
    public static String encodeRegions(Snapshot snap) {
        if (snap == null || snap.regions.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (RegionState rs : snap.regions.values()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(clean(rs.regionId)).append('|')
              .append(clean(rs.locationId)).append('|')
              .append(clean(rs.authorityPeerId)).append('|')
              .append(rs.epoch).append('|');
            for (int i = 0; i < rs.members.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(clean(rs.members.get(i)));
            }
        }
        return sb.toString();
    }

    /** Decodes a REGION_TABLE payload back into an immutable Snapshot. */
    public static Snapshot decodeRegions(String clockAuth, String raw) {
        return decodeRegions(clockAuth, clockAuth, raw);
    }

    public static Snapshot decodeRegions(String clockAuth, String worldAuth, String raw) {
        Map<String, RegionState> out = new LinkedHashMap<String, RegionState>();
        if (raw != null && !raw.isEmpty()) {
            String[] entries = raw.split(";");
            for (String e : entries) {
                String[] f = e.split("\\|", -1);
                if (f.length < 5) continue;
                String rid = f[0];
                String loc = f[1];
                String auth = f[2];
                int ep = 1;
                try { ep = Integer.parseInt(f[3]); } catch (NumberFormatException ignored) {}
                List<String> mems = new ArrayList<String>();
                if (!f[4].isEmpty()) {
                    for (String m : f[4].split(",")) {
                        if (!m.isEmpty()) mems.add(m);
                    }
                }
                if (!rid.isEmpty() && !auth.isEmpty()) {
                    out.put(rid, new RegionState(rid, loc, auth, ep, mems));
                }
            }
        }
        return new Snapshot(clockAuth == null || clockAuth.isEmpty() ? HOST_PEER_ID : clockAuth, worldAuth, out);
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace(';', '_').replace('|', '_').replace(',', '_');
    }
}
