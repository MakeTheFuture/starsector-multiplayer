package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.IdentityHashMap;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol.DisconnectChoice;
import com.makethefuture.multiplayer.net.RiderProtocol.ResourceBreakdown;
import com.makethefuture.multiplayer.net.RiderProtocol.RiderAssignment;
import com.makethefuture.multiplayer.net.RiderProtocol.RiderCombatResult;
import com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus;
import com.makethefuture.multiplayer.net.RiderProtocol.RiderRefit;
import com.makethefuture.multiplayer.net.RiderProtocol.ShipCandidate;
import com.makethefuture.multiplayer.net.TradeProtocol.ShipDesign;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;
import com.fs.starfarer.api.util.Misc;

/**
 * Campaign & combat controller for "Ride in Host's Fleet" (single-ship co-pilot mode).
 *
 * Host side:
 *  - Assigns a real FleetMemberAPI inside the Host's fleet to each joining rider peer and tags it
 *    with "$mp_riderOwner=<ownerKey>" on both the ship variant and fleet memory (persisted in saves).
 *    The ownerKey is the rider's stable nodeId (see RiderProtocol.ownerKeyFor), so it survives a
 *    disconnect and reconnect that assigns a new sequential peerId.
 *  - Applies validated RIDER_REFIT updates from the owning rider guest onto the real FleetMemberAPI.
 *  - Suppresses duplicate Host deployment of active rider ships during live co-op battles and
 *    writes post-battle hull, CR, destruction/disabled state, and refits back onto the real ship.
 *  - Shows a clean Host disconnect prompt (with fuel & supply breakdown) offering Keep,
 *    Keep & Mothball, or Remove Ship when a rider guest leaves.
 *
 * Guest side:
 *  - Maintains a zero-upkeep, invisible, non-colliding 1-ship local rider fleet locked to the
 *    Host's location, position, velocity, and facing.
 *  - Enforces market/refit ship-ownership isolation (guest can only refit their own rider ship;
 *    refit changes sync automatically to the Host via RIDER_REFIT).
 *  - Automatically joins the Host's co-op battles piloting only their single rider ship and
 *    reports post-battle state back to the Host via RIDER_COMBAT_RESULT.
 */
public final class RiderFleetController {
    private static final Logger log = Global.getLogger(RiderFleetController.class);
    private static final String MOD_ID = "mp_rider_zero_upkeep";
    private static final RiderFleetController INSTANCE = new RiderFleetController();

    public static RiderFleetController get() { return INSTANCE; }

    /** Host side: connected rider peerId -> assigned FleetMemberAPI id inside Host's fleet. */
    private final Map<String, String> hostRiderShips = new LinkedHashMap<String, String>();
    /** Host side: connected rider peerIds that already completed join approval in this session (may be shipless). */
    private final Set<String> activeRiderPeers = new LinkedHashSet<String>();
    /** Host side: shipless rider peerIds already notified of their current shipless state. */
    private final Set<String> shiplessNotifiedPeers = new LinkedHashSet<String>();
    /**
     * Host side: departed rider peerId -> stable owner key, kept from the disconnect event until the
     * Host answers the disconnect prompt (the PeerConn and its nodeId are gone by then).
     */
    private final Map<String, String> departedRiderOwnerKeys = new LinkedHashMap<String, String>();
    /**
     * Host side: rider peerId -> remembered-ship status captured before this connection's ship assignment,
     * so the RIDER_REJOIN_STATUS answer describes the ship remembered from earlier visits, not the ship
     * the silent assignment just handed out.
     */
    private final Map<String, RememberedShipStatus> rejoinSnapshots = new LinkedHashMap<String, RememberedShipStatus>();
    private final Map<String, String> rejoinSnapshotOwners = new LinkedHashMap<String, String>();
    /**
     * Host side: returning rider peerId -> time (ms) the Host started holding automatic ship assignment
     * while waiting for that rider's RIDER_REJOIN_CHOICE.
     */
    private final Map<String, Long> rejoinChoiceHolds = new LinkedHashMap<String, Long>();
    /** Host side: returning rider peerId -> choice received before the Host campaign tick could act on it. */
    private final Map<String, RiderProtocol.RiderRejoinChoice> pendingRejoinChoices =
            new LinkedHashMap<String, RiderProtocol.RiderRejoinChoice>();
    /** Safety timeout: a returning rider who never answers gets the normal Host assignment after this long. */
    static final long REJOIN_CHOICE_TIMEOUT_MS = 180_000L;
    /** Host side: pending disconnect prompts awaiting a free campaign UI moment. */
    private final List<ResourceBreakdown> pendingDisconnectPrompts = new ArrayList<ResourceBreakdown>();
    private RiderDisconnectDialogPlugin activeDisconnectDialog = null;
    /** Host side: riders whose approved rejoin choice is being executed right now. */
    private final Set<String> approvedRejoinExecutions = new LinkedHashSet<String>();

    /** Guest side: active rider assignment received from the Host. */
    private boolean localRiderActive = false;
    private String localRiderOf = "";
    private String localRiderShipId = "";
    private String localRiderShipName = "";
    private String localRiderLastFit = "";
    private String localRiderHullId = "";
    private boolean localAssignmentApplied = false;
    private long lastRefitCheckMs = 0L;

    private RiderFleetController() {}

    // ------------------------------------------------------------------ queries

    public synchronized boolean isLocalRider() {
        MultiplayerSession s = MultiplayerSession.get();
        if (!s.isLinked() || s.isHostSide()) return false;
        if (localRiderActive) return true;
        return RiderProtocol.CHOICE_RIDER.equalsIgnoreCase(MultiplayerConfig.get().guestStartChoice);
    }

    public synchronized String getLocalRiderOf() {
        return isLocalRider() ? (localRiderOf.isEmpty() ? MultiplayerSession.HOST_PEER_ID : localRiderOf) : "";
    }

    public synchronized String getLocalRiderShipId() {
        return localRiderShipId == null ? "" : localRiderShipId;
    }

    /** Guest side: optimistically updates the rider's assigned ship id after a valid Fleet-screen switch. */
    public synchronized void setLocalRiderShipId(String shipId) {
        if (shipId != null && !shipId.trim().isEmpty()) {
            localRiderShipId = shipId.trim();
        }
    }

    /**
     * Host side: switches an already-connected rider to another eligible ship in the Host's fleet
     * (initiated from the Fleet screen under the single-editor lock).
     * Never allows taking the Host's flagship or a ship piloted by another rider.
     */
    public boolean reassignRiderShipOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet,
                                           String peerId, String targetShipId) {
        if (sector == null || session == null || hostFleet == null || peerId == null || targetShipId == null) return false;
        String target = targetShipId.trim();
        if (target.isEmpty()) return false;
        MultiplayerSession.RemotePeer rp = findPeer(session, peerId);
        if (rp == null || !RiderProtocol.isRiderPeer(rp.riderOf)) return false;
        FleetMemberAPI chosen = findRiderMember(hostFleet, target, "");
        if (chosen == null || chosen.isFighterWing()) return false;
        try { if (chosen.isFlagship()) return false; } catch (RuntimeException ignored) {}
        if (isPilotedByOtherRider(session, peerId, chosen.getId())) return false;
        try {
            if (chosen.isMothballed() && chosen.getRepairTracker() != null) {
                chosen.getRepairTracker().setMothballed(false);
            }
        } catch (RuntimeException ignored) {}
        String ownerKey = ownerKeyForPeer(session, rp);
        boolean hasPriorFlag = false;
        try {
            hasPriorFlag = hostFleet.getMemoryWithoutUpdate() != null
                    && hostFleet.getMemoryWithoutUpdate().contains(MEM_RIDER_BORROWED_PREFIX + chosen.getId());
        } catch (RuntimeException ignored) {}
        if (!hasPriorFlag) markBorrowedHostShip(hostFleet, chosen, true);
        tagRiderOwner(hostFleet, chosen, ownerKey);
        recordRiderShipAlive(hostFleet, ownerKey, chosen);
        synchronized (this) {
            activeRiderPeers.add(peerId);
            shiplessNotifiedPeers.remove(peerId);
            hostRiderShips.put(peerId, chosen.getId());
        }
        session.setPeerRiderShip(peerId, chosen.getId());
        ShipDesign design = PlayerGoods.captureShipDesign(chosen);
        RiderAssignment assign = new RiderAssignment();
        assign.riderPeerId = peerId;
        assign.hostPeerId = MultiplayerSession.HOST_PEER_ID;
        assign.shipId = chosen.getId();
        assign.shipName = chosen.getShipName() == null ? "" : chosen.getShipName();
        assign.hullId = chosen.getHullId() == null ? "" : chosen.getHullId();
        assign.fit = design.encodeVariantField();
        assign.hullFrac = chosen.getStatus() == null ? 1f : chosen.getStatus().getHullFraction();
        assign.cr = chosen.getRepairTracker() == null ? 0.7f : chosen.getRepairTracker().getBaseCR();
        session.send(assign.toMessage());
        log.info("Multiplayer: rider " + peerId + " switched piloted ship from Fleet screen to "
                + chosen.getId() + " '" + assign.shipName + "'");
        return true;
    }

    public synchronized boolean isLocalAssignmentApplied() {
        return localAssignmentApplied;
    }

    /** Host side: peer ids currently held while a returning rider chooses how to rejoin. */
    public synchronized java.util.Map<String, Long> getRejoinChoiceHolds() {
        return new LinkedHashMap<String, Long>(rejoinChoiceHolds);
    }

    /** Configured hold timeout in milliseconds (180 seconds). */
    public static long getRejoinChoiceTimeoutMs() {
        return REJOIN_CHOICE_TIMEOUT_MS;
    }

    /** Host side: returns a snapshot map of shipId -> ownerPeerId for all active rider ships. */
    public synchronized Map<String, String> getHostRiderShipToPeer() {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> e : hostRiderShips.entrySet()) {
            if (e.getValue() != null && !e.getValue().isEmpty()) {
                out.put(e.getValue(), e.getKey());
            }
        }
        return out;
    }

    /** Host side: returns the assigned shipId for a rider peer, or "". */
    public synchronized String getAssignedShipForPeer(String peerId) {
        if (peerId == null) return "";
        String v = hostRiderShips.get(peerId);
        return v == null ? "" : v;
    }

    /** Host side: ship IDs that must be suppressed from Host deployment during live co-op combat. */
    public synchronized Set<String> getSuppressedHostShipIds() {
        MultiplayerSession s = MultiplayerSession.get();
        if (!s.isLinked() || !s.isHostSide() || hostRiderShips.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> activeBattlePeers = new LinkedHashSet<String>();
        for (com.makethefuture.multiplayer.net.CombatProtocol.Participant p : LiveCombatController.get().getParticipants()) {
            if (p != null && p.peerId != null && !p.peerId.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(p.peerId)) {
                activeBattlePeers.add(p.peerId);
            }
        }
        // Also suppress any currently connected rider peer while Host is in a co-op battle
        // (they auto-join immediately, so suppress before their CB_JOIN finishes to prevent any frame-1 duplicate).
        if (!LiveCombatController.get().isPvp()) {
            for (MultiplayerSession.RemotePeer rp : s.getRemotePeers()) {
                if (rp != null && RiderProtocol.isRiderPeer(rp.riderOf)) {
                    activeBattlePeers.add(rp.id);
                }
            }
        }
        Map<String, String> shipToPeer = getHostRiderShipToPeer();
        Set<String> suppressed = new LinkedHashSet<String>();
        for (String shipId : shipToPeer.keySet()) {
            if (RiderProtocol.shouldSuppressHostCombatSpawn(shipId, shipToPeer, activeBattlePeers)) {
                suppressed.add(shipId);
            }
        }
        return suppressed;
    }

    public synchronized List<ResourceBreakdown> getPendingDisconnectBreakdowns() {
        return new ArrayList<ResourceBreakdown>(pendingDisconnectPrompts);
    }

    // ------------------------------------------------------------------ lifecycle

    public synchronized void onLoad() {
        reset();
    }

    public synchronized void onDisconnect() {
        if (localRiderActive) {
            clearLocalRiderModifiers(Global.getSector());
        }
        localRiderActive = false;
        FleetWarningPopupController.get().reset();
        localRiderOf = "";
        localRiderShipId = "";
        localRiderShipName = "";
        localRiderLastFit = "";
        localRiderHullId = "";
        localAssignmentApplied = false;
        hostRiderShips.clear();
        activeRiderPeers.clear();
        shiplessNotifiedPeers.clear();
        departedRiderOwnerKeys.clear();
        rejoinChoiceHolds.clear();
        pendingRejoinChoices.clear();
        activeDisconnectDialog = null;
    }

    public synchronized void reset() {
        SharedFleetMirrorController.get().reset();
        onDisconnect();
        RiderOfficerController.get().reset();
        pendingDisconnectPrompts.clear();
    }



    // ------------------------------------------------------------------ tagging helpers

    /**
     * Host side: stable owner key for a connected rider peer (nodeId when known, else the peerId).
     * Live session routing (hostRiderShips, messages) keeps using the peerId.
     */
    private static String ownerKeyForPeer(MultiplayerSession session, String peerId) {
        String nodeId = session == null ? "" : session.getPeerNodeId(peerId);
        return RiderProtocol.ownerKeyFor(nodeId, peerId);
    }

    /** Host side: stable owner key for a connected rider peer snapshot. */
    private static String ownerKeyForPeer(MultiplayerSession session, MultiplayerSession.RemotePeer rp) {
        if (rp == null) return "";
        String nodeId = rp.nodeId == null ? "" : rp.nodeId.trim();
        if (nodeId.isEmpty()) return ownerKeyForPeer(session, rp.id);
        return RiderProtocol.ownerKeyFor(nodeId, rp.id);
    }

    /** Tags a real FleetMemberAPI inside the Host's fleet with "$mp_riderOwner=<ownerKey>". */
    public static void tagRiderOwner(CampaignFleetAPI hostFleet, FleetMemberAPI member, String ownerKey) {
        if (member == null || ownerKey == null || ownerKey.trim().isEmpty()) return;
        String cleanPeer = ownerKey.trim();
        String tag = RiderProtocol.ownerTagFor(cleanPeer);
        try {
            ShipVariantAPI v = member.getVariant();
            if (v != null) {
                if (v.isStockVariant()) {
                    v = v.clone();
                    member.setVariant(v, false, false);
                }
                removeOwnerTagsFromVariant(v);
                v.addTag(tag);
            }
        } catch (RuntimeException ignored) {}
        try {
            if (hostFleet != null && hostFleet.getMemoryWithoutUpdate() != null && member.getId() != null) {
                hostFleet.getMemoryWithoutUpdate().set(RiderProtocol.MEM_RIDER_OWNER_PREFIX + member.getId(), cleanPeer);
            }
        } catch (RuntimeException ignored) {}
    }

    /** Clears all rider ownership tags from a FleetMemberAPI and the Host's fleet memory. */
    public static void clearRiderOwner(CampaignFleetAPI hostFleet, FleetMemberAPI member) {
        if (member == null) return;
        try {
            ShipVariantAPI v = member.getVariant();
            if (v != null) removeOwnerTagsFromVariant(v);
        } catch (RuntimeException ignored) {}
        try {
            if (hostFleet != null && hostFleet.getMemoryWithoutUpdate() != null && member.getId() != null) {
                hostFleet.getMemoryWithoutUpdate().unset(RiderProtocol.MEM_RIDER_OWNER_PREFIX + member.getId());
                hostFleet.getMemoryWithoutUpdate().unset(MEM_RIDER_BORROWED_PREFIX + member.getId());
            }
        } catch (RuntimeException ignored) {}
    }

    public static final String MEM_RIDER_BORROWED_PREFIX = "$mp_riderBorrowed_";

    /** Pure policy: borrowed Host ships return silently on disconnect; newly spawned Rider ships prompt Keep/Mothball/Remove. */
    public static boolean shouldPromptDisconnectForShip(boolean borrowedHostShip) {
        return !borrowedHostShip;
    }

    /**
     * Pure policy (1.1.0 single-screen rejoin): returning riders whose remembered ship is still in
     * the Host's fleet (ALIVE or MOTHBALLED) go straight to Host approval pre-selecting that ship;
     * everyone else goes straight to normal Host approval / ship selection (no separate rider popup).
     */
    public static String selectHostApprovalRequestForRider(RememberedShipStatus remembered) {
        if (remembered != null && remembered.isAlive()) {
            return RiderProtocol.REJOIN_CHOICE_REJOIN;
        }
        return RiderProtocol.JOIN_REQUEST_FIRST;
    }

    /** Records whether a Rider's ship was borrowed from Host's existing fleet (true) vs newly spawned (false). */
    public static void markBorrowedHostShip(CampaignFleetAPI hostFleet, FleetMemberAPI member, boolean borrowed) {
        if (hostFleet == null || member == null || member.getId() == null) return;
        try {
            if (hostFleet.getMemoryWithoutUpdate() != null) {
                hostFleet.getMemoryWithoutUpdate().set(MEM_RIDER_BORROWED_PREFIX + member.getId(), Boolean.valueOf(borrowed));
            }
        } catch (RuntimeException ignored) {}
    }

    /** True when the ship already has an explicit borrowed/spawned flag recorded in Host fleet memory. */
    public static boolean hasBorrowedHostShipFlag(CampaignFleetAPI hostFleet, FleetMemberAPI member) {
        if (hostFleet == null || member == null || member.getId() == null) return false;
        try {
            return hostFleet.getMemoryWithoutUpdate() != null
                    && hostFleet.getMemoryWithoutUpdate().contains(MEM_RIDER_BORROWED_PREFIX + member.getId());
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** True when the ship was borrowed from the Host's existing fleet rather than newly spawned for the Rider. */
    public static boolean isBorrowedHostShip(CampaignFleetAPI hostFleet, FleetMemberAPI member) {
        if (hostFleet == null || member == null || member.getId() == null) return false;
        try {
            if (hostFleet.getMemoryWithoutUpdate() != null) {
                return hostFleet.getMemoryWithoutUpdate().getBoolean(MEM_RIDER_BORROWED_PREFIX + member.getId());
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    private static void removeOwnerTagsFromVariant(ShipVariantAPI v) {
        if (v == null) return;
        Collection<String> tags = v.getTags();
        if (tags == null || tags.isEmpty()) return;
        List<String> toRemove = new ArrayList<String>();
        for (String t : tags) {
            if (t != null && t.startsWith(RiderProtocol.TAG_RIDER_OWNER_PREFIX)) {
                toRemove.add(t);
            }
        }
        for (String t : toRemove) v.removeTag(t);
    }

    /** Reads the "$mp_riderOwner=<ownerKey>" tag from a FleetMemberAPI (or fleet memory backup). */
    public static String getRiderOwner(CampaignFleetAPI hostFleet, FleetMemberAPI member) {
        if (member == null) return "";
        try {
            ShipVariantAPI v = member.getVariant();
            if (v != null && v.getTags() != null) {
                for (String t : v.getTags()) {
                    String owner = RiderProtocol.parseOwnerFromTag(t);
                    if (!owner.isEmpty()) return owner;
                }
            }
        } catch (RuntimeException ignored) {}
        try {
            if (hostFleet != null && hostFleet.getMemoryWithoutUpdate() != null && member.getId() != null) {
                Object o = hostFleet.getMemoryWithoutUpdate().get(RiderProtocol.MEM_RIDER_OWNER_PREFIX + member.getId());
                if (o instanceof String) return ((String) o).trim();
            }
        } catch (RuntimeException ignored) {}
        return "";
    }


    // ------------------------------------------------------------------ rider ship history (rejoin)

    /** Reads the persisted nodeId-to-ship history map from Host fleet memory (always a fresh copy). */
    static LinkedHashMap<String, String> readRiderHistory(CampaignFleetAPI hostFleet) {
        LinkedHashMap<String, String> out = new LinkedHashMap<String, String>();
        try {
            if (hostFleet == null || hostFleet.getMemoryWithoutUpdate() == null) return out;
            Object o = hostFleet.getMemoryWithoutUpdate().get(RiderProtocol.MEM_RIDER_HISTORY);
            if (o instanceof Map) {
                for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                    if (e.getKey() instanceof String && e.getValue() instanceof String) {
                        out.put((String) e.getKey(), (String) e.getValue());
                    }
                }
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    /** Host side: stored history entry for an owner key, or a NONE entry if there is none. */
    public static RememberedShipStatus getRiderHistory(CampaignFleetAPI hostFleet, String ownerKey) {
        if (ownerKey == null || ownerKey.trim().isEmpty()) return new RememberedShipStatus();
        String raw = readRiderHistory(hostFleet).get(ownerKey.trim());
        return RememberedShipStatus.deserialize(raw);
    }

    /** Host side: stores one history entry (plain Strings only, so the map saves cleanly). */
    static void putRiderHistory(CampaignFleetAPI hostFleet, String ownerKey, RememberedShipStatus entry) {
        if (hostFleet == null || ownerKey == null || ownerKey.trim().isEmpty() || entry == null) return;
        try {
            MemoryAPI mem = hostFleet.getMemoryWithoutUpdate();
            if (mem == null) return;
            LinkedHashMap<String, String> map = readRiderHistory(hostFleet);
            map.put(ownerKey.trim(), entry.serialize());
            mem.set(RiderProtocol.MEM_RIDER_HISTORY, map);
        } catch (RuntimeException ignored) {}
    }

    private static String safeName(FleetMemberAPI m) {
        try { return m == null || m.getShipName() == null ? "" : m.getShipName(); } catch (RuntimeException e) { return ""; }
    }

    private static String safeHull(FleetMemberAPI m) {
        try { return m == null || m.getHullId() == null ? "" : m.getHullId(); } catch (RuntimeException e) { return ""; }
    }

    /** Host side: records the rider's current ship as ALIVE in the history map. */
    static void recordRiderShipAlive(CampaignFleetAPI hostFleet, String ownerKey, FleetMemberAPI member) {
        if (member == null || ownerKey == null || ownerKey.trim().isEmpty()) return;
        RememberedShipStatus e = new RememberedShipStatus(RiderProtocol.REMEMBERED_ALIVE,
                member.getId(), safeName(member), safeHull(member));
        RememberedShipStatus prev = getRiderHistory(hostFleet, ownerKey);
        putRiderHistory(hostFleet, ownerKey, e);
        if (!prev.isAlive() || !e.shipId.equals(prev.shipId) || !e.shipName.equals(prev.shipName)) {
            log.info("Multiplayer: rider history " + ownerKey + " -> " + e);
        }
    }

    /**
     * Host side: marks the history entry for an owner key as DESTROYED or REMOVED, keeping the saved
     * ship name and hull. If no entry exists yet, one is created from the given ship when available.
     */
    static void markRiderHistory(CampaignFleetAPI hostFleet, String ownerKey, String status, FleetMemberAPI member) {
        if (ownerKey == null || ownerKey.trim().isEmpty()) return;
        RememberedShipStatus prev = getRiderHistory(hostFleet, ownerKey);
        RememberedShipStatus next;
        if (prev.isNone()) {
            if (member == null) return;
            next = new RememberedShipStatus(status, member.getId(), safeName(member), safeHull(member));
        } else {
            next = prev.withStatus(status);
            if (member != null) {
                if (safeName(member).length() > 0) next.shipName = safeName(member);
                if (safeHull(member).length() > 0) next.hullId = safeHull(member);
            }
        }
        putRiderHistory(hostFleet, ownerKey, next);
        log.info("Multiplayer: rider history " + ownerKey + " -> " + next);
    }

    /**
     * Host side: status of the ship remembered for a returning rider's stable owner key.
     * ALIVE (with live ship id/name/hull) when the remembered ship is still in the Host fleet, is not
     * the Host flagship, and is not piloted by another active connected rider; UNAVAILABLE (with live
     * ship details) when it is in the fleet but is the Host flagship or piloted by another rider;
     * DESTROYED or REMOVED (with saved name/hull) when it is gone or recorded destroyed/removed;
     * NONE when there is no history.
     */
    public synchronized RememberedShipStatus checkRememberedShipOnHost(CampaignFleetAPI hostFleet, String ownerKey) {
        if (hostFleet == null || ownerKey == null || ownerKey.trim().isEmpty()) return new RememberedShipStatus();
        String key = ownerKey.trim();
        RememberedShipStatus saved = getRiderHistory(hostFleet, key);
        if (saved.isNone()) return saved;

        FleetMemberAPI found = null;
        try {
            List<FleetMemberAPI> members = hostFleet.getFleetData().getMembersListCopy();
            if (!saved.shipId.isEmpty()) {
                for (FleetMemberAPI m : members) {
                    if (m != null && saved.shipId.equals(m.getId())) { found = m; break; }
                }
            }
            if (found == null) {
                for (FleetMemberAPI m : members) {
                    if (m != null && key.equals(getRiderOwner(hostFleet, m))) { found = m; break; }
                }
            }
        } catch (RuntimeException ignored) {}

        boolean available = false;
        if (found != null) {
            boolean flagship = false;
            try { flagship = found.isFlagship(); } catch (RuntimeException ignored) {}
            boolean otherRider = false;
            MultiplayerSession session = MultiplayerSession.get();
            for (Map.Entry<String, String> e : hostRiderShips.entrySet()) {
                if (e.getValue() == null || !e.getValue().equals(found.getId())) continue;
                String pilotKey = ownerKeyForPeer(session, e.getKey());
                if (!key.equals(pilotKey) && !key.equals(e.getKey())) otherRider = true;
            }
            available = !flagship && !otherRider;
        }
        return RiderProtocol.evaluateRememberedShip(saved, found != null, available,
                found == null ? "" : found.getId(),
                found == null ? null : safeName(found),
                found == null ? "" : safeHull(found));
    }

    /**
     * Finds a rider FleetMemberAPI in the Host's fleet by shipId or owner key.
     * ownerKey is the stable owner key written by tagRiderOwner (nodeId when known, else peerId).
     */
    public static FleetMemberAPI findRiderMember(CampaignFleetAPI hostFleet, String shipId, String ownerKey) {
        if (hostFleet == null || hostFleet.getFleetData() == null) return null;
        List<FleetMemberAPI> members = hostFleet.getFleetData().getMembersListCopy();
        if (shipId != null && !shipId.isEmpty()) {
            for (FleetMemberAPI m : members) {
                if (m != null && shipId.equals(m.getId())) return m;
            }
        }
        if (ownerKey != null && !ownerKey.isEmpty()) {
            for (FleetMemberAPI m : members) {
                if (m != null && ownerKey.equals(getRiderOwner(hostFleet, m))) return m;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ campaign tick

    public void advance(PartnerFleetRegistry partnerRegistry) {
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();

        // Drain incoming rider protocol messages (RIDER_ASSIGN, RIDER_REFIT, RIDER_COMBAT_RESULT).
        List<MultiplayerMessage> msgs = session.drainRiderMessages();
        for (MultiplayerMessage m : msgs) {
            handleMessage(sector, session, m);
        }
        RiderOfficerController.get().advance(msgs);

        if (session.isHostSide()) {
            advanceHost(sector, session);
        } else if (session.isLinked()) {
            advanceGuest(sector, session, partnerRegistry);
            RiderInputGuards.clearRiderCourses(sector);
            RiderInputGuards.suppressRiderAbilities(sector);
        } else {
            if (localRiderActive && RiderHostDisconnectController.get().shouldHoldRiderState()) {
                // Host link lost: keep the rider state intact during the reconnect grace window so a
                // returning Host resumes riding without re-applying anything.
            } else if (localRiderActive) {
                onDisconnect();
            } else {
                releaseRiderNoEngaging("session not linked");
            }
            // Guest campaign ticks do not run while unlinked, so clear the once-per-connection
            // rejoin choice here. Otherwise a later reconnect never offers the choice again.
            rejoinChoiceOffered = false;
            activeRejoinChoiceDialog = null;
            rejoinChoiceWasLinked = false;
        }
    }

    private void advanceHost(SectorAPI sector, MultiplayerSession session) {
        CampaignFleetAPI hostFleet = sector.getPlayerFleet();
        if (hostFleet == null) return;

        // 0. Capture each rider peer's remembered-ship status before any ship is assigned to it.
        // Gated on isHosting(), not isLinked(): when the last guest leaves, a Host drops from LINKED back to
        // HOSTING, and disconnect cleanup below must still run so a waiting rider's hold is released.
        if (session.isHosting()) {
            java.util.Set<String> liveRiderPeers = new LinkedHashSet<String>();
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp == null || !RiderProtocol.isRiderPeer(rp.riderOf)) continue;
                liveRiderPeers.add(rp.id);
                boolean known;
                synchronized (this) { known = rejoinSnapshots.containsKey(rp.id); }
                if (!known) {
                    String key = ownerKeyForPeer(session, rp);
                    RememberedShipStatus snap = checkRememberedShipOnHost(hostFleet, key);
                    synchronized (this) {
                        rejoinSnapshots.put(rp.id, snap);
                        rejoinSnapshotOwners.put(rp.id, key);
                    }
                    log.info("Multiplayer: rider rejoin snapshot " + rp.id + " owner=" + key + " -> " + snap);
                }
            }
            synchronized (this) {
                rejoinSnapshots.keySet().retainAll(liveRiderPeers);
                rejoinSnapshotOwners.keySet().retainAll(liveRiderPeers);
                activeRiderPeers.retainAll(liveRiderPeers);
                shiplessNotifiedPeers.retainAll(liveRiderPeers);
                // Disconnect cleanup: a rider who left while the Host was waiting never leaks hold state.
                for (String gone : new ArrayList<String>(rejoinChoiceHolds.keySet())) {
                    if (!liveRiderPeers.contains(gone)) {
                        rejoinChoiceHolds.remove(gone);
                        log.info("Multiplayer: rider rejoin hold released for " + gone + " (left before choosing)");
                    }
                }
                pendingRejoinChoices.keySet().retainAll(liveRiderPeers);
            }
        }

        // 0b. After post-battle recovery/aftermath is finished on the campaign map, resolve any case where
        // vanilla promoted a Rider-piloted surviving ship to be the Host's flagship.
        if (session.isLinked()) {
            reconcileHostFlagshipRiderConflict(sector, session, hostFleet);
        }

        // 1. Assign a real ship in Host's fleet to any newly linked rider peer, or auto-assign an
        // eligible spare ship to an already-joined shipless rider without asking for approval again.
        if (session.isLinked()) {
            boolean postBattleIdle = isCampaignPostBattleIdle(sector, hostFleet);
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp == null || !RiderProtocol.isRiderPeer(rp.riderOf)) continue;
                String existingId;
                boolean alreadyJoined;
                synchronized (this) {
                    existingId = hostRiderShips.get(rp.id);
                    alreadyJoined = activeRiderPeers.contains(rp.id);
                }
                if (existingId != null && !existingId.isEmpty()
                        && findRiderMember(hostFleet, existingId, ownerKeyForPeer(session, rp)) != null) {
                    continue;
                }
                if (alreadyJoined) {
                    // Already-joined Rider lost their ship (combat destruction, fleet wipe/respawn, or
                    // Host taking the last ship as flagship). Keep their membership without re-prompting
                    // for first_join approval; assign a spare eligible ship once one exists on campaign map.
                    if (existingId != null && !existingId.isEmpty()) {
                        synchronized (this) { hostRiderShips.remove(rp.id); }
                        RiderOfficerController.get().clearHostRiderShip(rp.id);
                        session.setPeerRiderShip(rp.id, "");
                    }
                    if (postBattleIdle) {
                        assignRiderShipOnHost(sector, session, hostFleet, rp);
                    }
                    continue;
                }
                boolean waiting;
                synchronized (this) {
                    waiting = approvals.isWaiting(rp.id);
                }
                if (waiting) continue;
                // Single-screen Host join approval & ship picker handles both first-time and returning riders:
                // if the rider's remembered ship is still in Host's fleet, pre-select it; otherwise fall back
                // to normal Host ship selection / approval.
                RememberedShipStatus remembered;
                synchronized (this) { remembered = rejoinSnapshots.get(rp.id); }
                String reqType = selectHostApprovalRequestForRider(remembered);
                boolean isRejoin = RiderProtocol.REJOIN_CHOICE_REJOIN.equals(reqType);
                queueJoinApprovalOnHost(session, hostFleet, rp, reqType, "", isRejoin);
            }
        }

        // 2. Drain rider disconnect events from MultiplayerSession and queue Host disconnect prompts.
        List<MultiplayerSession.DisconnectedRider> disconnected = session.drainDisconnectedRiders();
        for (MultiplayerSession.DisconnectedRider dr : disconnected) {
            if (dr == null) continue;
            String shipId = dr.shipId;
            synchronized (this) {
                String mapped = hostRiderShips.remove(dr.peerId);
                activeRiderPeers.remove(dr.peerId);
                shiplessNotifiedPeers.remove(dr.peerId);
                if ((shipId == null || shipId.isEmpty()) && mapped != null) shipId = mapped;
            }
            SharedFleetMirrorController.get().onPeerDisconnected(dr.peerId);
            String ownerKey = dr.ownerKey();
            synchronized (this) {
                if (dr.peerId != null && !dr.peerId.isEmpty()) departedRiderOwnerKeys.put(dr.peerId, ownerKey);
            }
            RiderOfficerController.get().onRiderDisconnectedOnHost(sector, dr.peerId, shipId);
            FleetMemberAPI member = findRiderMember(hostFleet, shipId, ownerKey);
            if (member == null && !ownerKey.equals(dr.peerId)) {
                // Saves written before owner keys used nodeId tagged the ship with the session peerId.
                member = findRiderMember(hostFleet, shipId, dr.peerId);
            }
            if (member != null) {
                if (shouldPromptDisconnectForShip(isBorrowedHostShip(hostFleet, member))) {
                    ResourceBreakdown b = buildResourceBreakdown(hostFleet, member, dr.peerId, dr.name);
                    synchronized (this) {
                        pendingDisconnectPrompts.add(b);
                    }
                } else {
                    clearRiderOwner(hostFleet, member);
                    String shipName = member.getShipName() == null ? "Ship" : member.getShipName();
                    CampaignUIAPI ui = sector.getCampaignUI();
                    String note = shipName + " has been returned to your fleet.";
                    MultiplayerChatUI.recordSystemNotice(note);
                    if (ui != null) ui.addMessage("Multiplayer: " + note, Misc.getPositiveHighlightColor());
                    log.info("Multiplayer: silently returned borrowed Host ship on rider disconnect | peer="
                            + dr.peerId + " shipId=" + member.getId() + " shipName=" + shipName);
                }
            }
        }

        // 2b. Host join approval for rider requests, and restoring shelved Host ships when a slot opens.
        if (session.isHosting()) {
            restoreShelvedShipsOnHost(sector, session, hostFleet);
            advanceJoinApprovalOnHost(sector, session, hostFleet);
        }

        // 3. Show queued disconnect prompt when campaign UI is free.
        if (activeDisconnectDialog != null && activeDisconnectDialog.wasDecided()) {
            activeDisconnectDialog = null;
        }
        if (activeDisconnectDialog == null) {
            ResourceBreakdown next = null;
            synchronized (this) {
                if (!pendingDisconnectPrompts.isEmpty()) next = pendingDisconnectPrompts.get(0);
            }
            if (next != null) {
                CampaignUIAPI ui = sector.getCampaignUI();
                // Vanilla help pop-ups (for example a low-CR fleet warning) set isShowingDialog() without
                // opening an interaction dialog. Those must not block the rider disconnect prompt.
                if (ui != null && ui.getCurrentInteractionDialog() == null && !ui.isShowingMenu()
                        && !sector.isInNewGameAdvance()) {
                    synchronized (this) {
                        if (!pendingDisconnectPrompts.isEmpty()) pendingDisconnectPrompts.remove(0);
                    }
                    // Make sure the ship is still in the Host's fleet before showing the dialog.
                    if (findRiderMember(hostFleet, next.shipId, departedOwnerKey(next.ownerPeerId)) != null
                            || findRiderMember(hostFleet, next.shipId, next.ownerPeerId) != null) {
                        activeDisconnectDialog = new RiderDisconnectDialogPlugin(next);
                        ui.showInteractionDialog(activeDisconnectDialog, hostFleet);
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ rejoin choice (step 5)

    /** True when shipId is currently assigned to a connected rider other than peerId. */
    private boolean isPilotedByOtherRider(MultiplayerSession session, String peerId, String shipId) {
        if (shipId == null || shipId.isEmpty()) return false;
        synchronized (this) {
            for (Map.Entry<String, String> e : hostRiderShips.entrySet()) {
                if (e.getKey() == null || e.getKey().equals(peerId)) continue;
                if (shipId.equals(e.getValue())) return true;
            }
        }
        return false;
    }

    /** Number of non-fighter ships in the fleet, for the 30-ship cap. */
    static int countFleetShips(CampaignFleetAPI fleet) {
        int n = 0;
        try {
            for (FleetMemberAPI m : fleet.getFleetData().getMembersListCopy()) {
                if (m != null && !m.isFighterWing()) n++;
            }
        } catch (RuntimeException ignored) {}
        return n;
    }

    /**
     * Host side: for a returning rider (remembered-ship status other than NONE) whose ship is not yet
     * assigned, holds automatic assignment until RIDER_REJOIN_CHOICE arrives, then executes the choice.
     * Returns true when assignment was held or handled here; false for first-time riders (NONE), which
     * keep the normal automatic assignment.
     */
    private boolean holdForRejoinChoiceOnHost(SectorAPI sector, MultiplayerSession session,
                                              CampaignFleetAPI hostFleet, MultiplayerSession.RemotePeer rp) {
        RememberedShipStatus snap;
        RiderProtocol.RiderRejoinChoice choice;
        boolean firstHold = false;
        long heldSince = 0L;
        synchronized (this) {
            snap = rejoinSnapshots.get(rp.id);
            if (snap == null || snap.isNone()) return false;
            choice = pendingRejoinChoices.remove(rp.id);
            if (choice == null) {
                Long since = rejoinChoiceHolds.get(rp.id);
                if (since == null) {
                    since = Long.valueOf(System.currentTimeMillis());
                    rejoinChoiceHolds.put(rp.id, since);
                    firstHold = true;
                }
                heldSince = since.longValue();
            }
        }
        if (choice != null) {
            synchronized (this) { rejoinChoiceHolds.remove(rp.id); }
            executeRejoinChoiceOnHost(sector, session, hostFleet, rp, choice, false);
            return true;
        }
        if (System.currentTimeMillis() - heldSince >= REJOIN_CHOICE_TIMEOUT_MS) {
            synchronized (this) { rejoinChoiceHolds.remove(rp.id); }
            log.info("Multiplayer: rider rejoin hold timed out for " + rp.id + " after "
                    + (REJOIN_CHOICE_TIMEOUT_MS / 1000L) + "s without a choice, using Host assignment");
            queueJoinApprovalOnHost(session, hostFleet, rp, RiderProtocol.REJOIN_CHOICE_HOST_ASSIGN, "", true);
            return true;
        }
        if (firstHold) {
            log.info("Multiplayer: rider rejoin hold " + rp.id + " owner=" + ownerKeyForPeer(session, rp)
                    + " remembered=" + snap.status + " waiting for RIDER_REJOIN_CHOICE");
        }
        return true;
    }

    /** Host side: stores a returning rider's RIDER_REJOIN_CHOICE; the next Host tick executes it. */
    private void receiveRejoinChoiceOnHost(SectorAPI sector, MultiplayerSession session,
                                           RiderProtocol.RiderRejoinChoice choice) {
        if (choice == null) return;
        String peerId = choice.riderPeerId == null ? "" : choice.riderPeerId.trim();
        if (peerId.isEmpty()) return;
        MultiplayerSession.RemotePeer rp = null;
        for (MultiplayerSession.RemotePeer p : session.getRemotePeers()) {
            if (p != null && peerId.equals(p.id)) { rp = p; break; }
        }
        if (rp == null || !RiderProtocol.isRiderPeer(rp.riderOf)) {
            log.info("Multiplayer: RIDER_REJOIN_CHOICE from " + peerId + " ignored (not a connected rider)");
            return;
        }
        String assigned;
        synchronized (this) {
            assigned = hostRiderShips.get(peerId);
            pendingRejoinChoices.put(peerId, choice);
            if (approvals.clearDeclined(peerId)) {
                log.info("Multiplayer: rider " + peerId + " sent a new choice after being declined");
            }
        }
        log.info("Multiplayer: RIDER_REJOIN_CHOICE received from " + peerId + " choice=" + choice.choice
                + (choice.ships == null || choice.ships.isEmpty() ? "" : " with imported ships")
                + (assigned == null || assigned.isEmpty() ? "" : " (already aboard " + assigned + ")"));
    }

    /**
     * Host side: executes a returning rider's choice.
     *   rejoin      - give back the remembered ship (un-mothballing it if needed); falls back to Host
     *                 assignment if it disappeared or became unavailable since the status check
     *   import      - add the ships from the rider's chosen save (up to the 30-ship cap) and pilot the first
     *   host_assign - the normal Host assignment
     *   fresh       - add a fresh starter ship (if under the 30-ship cap) and pilot it
     */
    private void executeRejoinChoiceOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet,
                                           MultiplayerSession.RemotePeer rp, RiderProtocol.RiderRejoinChoice c,
                                           boolean timedOut) {
        String choice = RiderProtocol.normalizeRejoinChoice(c == null ? "" : c.choice);
        String ownerKey = ownerKeyForPeer(session, rp);
        boolean approvedExecution = approvedRejoinExecutions.remove(rp.id);
        synchronized (this) { rejoinChoiceHolds.remove(rp.id); }
        if (!approvedExecution) {
            queueJoinApprovalOnHost(session, hostFleet, rp, choice, c == null ? "" : c.ships, true);
            return;
        }
        String hostPickedId;
        synchronized (this) { hostPickedId = approvals.takeChosenShip(rp.id); }
        if (hostPickedId != null && !hostPickedId.isEmpty()) {
            FleetMemberAPI picked = findRiderMember(hostFleet, hostPickedId, "");
            if (picked != null && !picked.isFlagship() && !isPilotedByOtherRider(session, rp.id, picked.getId())) {
                try {
                    if (picked.isMothballed() && picked.getRepairTracker() != null) {
                        picked.getRepairTracker().setMothballed(false);
                    }
                } catch (RuntimeException ignored) {}
                if (!hasBorrowedHostShipFlag(hostFleet, picked)) {
                    markBorrowedHostShip(hostFleet, picked, true);
                }
                log.info("Multiplayer: rider join/rejoin Host ship override assigned " + picked.getId()
                        + " '" + safeName(picked) + "' for " + rp.id + " owner=" + ownerKey
                        + " (overrode request=" + choice + ")");
                finishRiderAssignmentOnHost(sector, session, hostFleet, rp, ownerKey, picked);
                return;
            }
        }
        log.info("Multiplayer: rider rejoin executing " + choice + " for " + rp.id + " owner=" + ownerKey);
        if (RiderProtocol.REJOIN_CHOICE_REJOIN.equals(choice)) {
            if (rejoinRememberedShipOnHost(sector, session, hostFleet, rp, ownerKey)) return;
            log.info("Multiplayer: rider rejoin fallback for " + rp.id + " owner=" + ownerKey
                    + " (previous ship is no longer available), using Host assignment");
            assignRiderShipOnHost(sector, session, hostFleet, rp);
            return;
        }
        if (RiderProtocol.REJOIN_CHOICE_FRESH.equals(choice)) {
            if (addFreshStarterShipOnHost(sector, session, hostFleet, rp, ownerKey)) return;
            assignRiderShipOnHost(sector, session, hostFleet, rp);
            return;
        }
        if (RiderProtocol.REJOIN_CHOICE_IMPORT.equals(choice)) {
            if (importRiderShipsOnHost(sector, session, hostFleet, rp, ownerKey, c == null ? "" : c.ships)) return;
            assignRiderShipOnHost(sector, session, hostFleet, rp);
            return;
        }
        assignRiderShipOnHost(sector, session, hostFleet, rp);
    }

    /** Rejoin: re-attach the rider to the remembered ship. Returns false when it cannot be rejoined. */
    private boolean rejoinRememberedShipOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet,
                                               MultiplayerSession.RemotePeer rp, String ownerKey) {
        RememberedShipStatus saved = getRiderHistory(hostFleet, ownerKey);
        if (saved.isNone() || saved.isDestroyed() || saved.isRemoved()) return false;
        FleetMemberAPI found = null;
        try {
            List<FleetMemberAPI> members = hostFleet.getFleetData().getMembersListCopy();
            if (!saved.shipId.isEmpty()) {
                for (FleetMemberAPI m : members) {
                    if (m != null && saved.shipId.equals(m.getId())) { found = m; break; }
                }
            }
            if (found == null) {
                for (FleetMemberAPI m : members) {
                    if (m != null && ownerKey.equals(getRiderOwner(hostFleet, m))) { found = m; break; }
                }
            }
        } catch (RuntimeException ignored) {}
        if (found == null) return false;
        try { if (found.isFlagship()) return false; } catch (RuntimeException ignored) {}
        if (isPilotedByOtherRider(session, rp.id, found.getId())) return false;

        boolean wasMothballed = false;
        try { wasMothballed = found.isMothballed(); } catch (RuntimeException ignored) {}
        if (wasMothballed) {
            try {
                if (found.getRepairTracker() != null) found.getRepairTracker().setMothballed(false);
                log.info("Multiplayer: rider rejoin un-mothballed " + found.getId() + " '" + safeName(found)
                        + "' for " + rp.id + " owner=" + ownerKey);
            } catch (RuntimeException ignored) {}
        }
        if (!hasBorrowedHostShipFlag(hostFleet, found)) {
            markBorrowedHostShip(hostFleet, found, true);
        }
        finishRiderAssignmentOnHost(sector, session, hostFleet, rp, ownerKey, found);
        log.info("Multiplayer: rider rejoin restored " + rp.id + " to " + found.getId() + " '" + safeName(found) + "'"
                + (wasMothballed ? " (was mothballed)" : ""));
        return true;
    }

    /** Fresh: add the dynamic starter ship from StarterShipCatalog and assign it. Returns false to fall back. */
    private boolean addFreshStarterShipOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet,
                                              MultiplayerSession.RemotePeer rp, String ownerKey) {
        makeRoomForRiderShipsOnHost(session, hostFleet, rp, 1);
        int count = countFleetShips(hostFleet);
        if (RiderProtocol.shipsFittingUnderCap(count, 1) < 1) {
            log.info("Multiplayer: rider rejoin fresh for " + rp.id + " refused, Host fleet already has " + count
                    + " ships (limit " + RiderProtocol.FLEET_SHIP_CAP + "), using Host assignment");
            return false;
        }
        FleetMemberAPI ship = null;
        try {
            String starter = StarterShipCatalog.defaultStarterVariant();
            ship = PlayerGoods.createShip(starter, "", "");
            if (ship == null && !StarterShipCatalog.FALLBACK_VARIANT.equals(starter)) {
                ship = PlayerGoods.createShip(StarterShipCatalog.FALLBACK_VARIANT, "wolf", "");
            }
            if (ship != null) hostFleet.getFleetData().addFleetMember(ship);
        } catch (RuntimeException e) {
            ship = null;
        }
        if (ship == null) {
            log.info("Multiplayer: rider rejoin fresh for " + rp.id + " could not create a starter ship, using Host assignment");
            return false;
        }
        markBorrowedHostShip(hostFleet, ship, false);
        finishRiderAssignmentOnHost(sector, session, hostFleet, rp, ownerKey, ship);
        log.info("Multiplayer: rider rejoin fresh added " + ship.getId() + " '" + safeName(ship) + "' for " + rp.id
                + " (fleet now " + countFleetShips(hostFleet) + "/" + RiderProtocol.FLEET_SHIP_CAP + ")");
        return true;
    }

    /** Import: add ships from the rider's chosen save, up to the 30-ship cap, and pilot the first. */
    private boolean importRiderShipsOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet,
                                           MultiplayerSession.RemotePeer rp, String ownerKey, String fleetText) {
        GuestFleetController.FleetRecord rec = GuestFleetController.parse(fleetText == null ? "" : fleetText);
        if (rec == null || rec.ships.isEmpty()) {
            log.info("Multiplayer: rider rejoin import for " + rp.id + " carried no ships, using Host assignment");
            return false;
        }
        makeRoomForRiderShipsOnHost(session, hostFleet, rp, rec.ships.size());
        int count = countFleetShips(hostFleet);
        int fit = RiderProtocol.shipsFittingUnderCap(count, rec.ships.size());
        if (fit < 1) {
            log.info("Multiplayer: rider rejoin import for " + rp.id + " refused, Host fleet already has " + count
                    + " ships (limit " + RiderProtocol.FLEET_SHIP_CAP + "), using Host assignment");
            return false;
        }
        List<FleetMemberAPI> added = new ArrayList<FleetMemberAPI>();
        for (GuestFleetController.ShipRecord sr : rec.ships) {
            if (added.size() >= fit) break;
            if (sr == null) continue;
            FleetMemberAPI m = null;
            try {
                boolean stock = sr.stock || (sr.slots.isEmpty() && sr.hullmods.isEmpty() && sr.wings.isEmpty()
                        && sr.vents <= 0 && sr.caps <= 0);
                m = PlayerGoods.createShipWithDesign(sr.hull, sr.variant, stock, sr.name, sr.slots, sr.hullmods,
                        sr.wings, sr.vents, sr.caps);
                if (m != null) hostFleet.getFleetData().addFleetMember(m);
            } catch (RuntimeException e) {
                m = null;
            }
            if (m != null) added.add(m);
        }
        if (added.isEmpty()) {
            log.info("Multiplayer: rider rejoin import for " + rp.id + " could not build any ship, using Host assignment");
            return false;
        }
        // Every imported ship belongs to this rider; the first one is the ship they pilot.
        for (FleetMemberAPI m : added) markBorrowedHostShip(hostFleet, m, false);
        for (int i = 1; i < added.size(); i++) tagRiderOwner(hostFleet, added.get(i), ownerKey);
        finishRiderAssignmentOnHost(sector, session, hostFleet, rp, ownerKey, added.get(0));
        log.info("Multiplayer: rider rejoin import added " + added.size() + " of " + rec.ships.size() + " ship(s) for "
                + rp.id + " (fleet now " + countFleetShips(hostFleet) + "/" + RiderProtocol.FLEET_SHIP_CAP + "), piloting "
                + added.get(0).getId());
        return true;
    }

    /** Tags, records, maps, and sends RIDER_ASSIGN for a ship chosen by a rejoin path. */
    private void finishRiderAssignmentOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet,
                                             MultiplayerSession.RemotePeer rp, String ownerKey, FleetMemberAPI chosen) {
        tagRiderOwner(hostFleet, chosen, ownerKey);
        recordRiderShipAlive(hostFleet, ownerKey, chosen);
        synchronized (this) {
            activeRiderPeers.add(rp.id);
            shiplessNotifiedPeers.remove(rp.id);
            hostRiderShips.put(rp.id, chosen.getId());
        }
        session.setPeerRiderShip(rp.id, chosen.getId());
        ShipDesign design = PlayerGoods.captureShipDesign(chosen);
        RiderAssignment assign = new RiderAssignment();
        assign.riderPeerId = rp.id;
        assign.hostPeerId = MultiplayerSession.HOST_PEER_ID;
        assign.shipId = chosen.getId();
        assign.shipName = chosen.getShipName() == null ? "" : chosen.getShipName();
        assign.hullId = chosen.getHullId() == null ? "" : chosen.getHullId();
        assign.fit = design == null ? "" : design.encodeVariantField();
        assign.hullFrac = chosen.getStatus() == null ? 1f : chosen.getStatus().getHullFraction();
        assign.cr = chosen.getRepairTracker() == null ? 0.7f : chosen.getRepairTracker().getBaseCR();
        session.send(assign.toMessage());

        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        if (ui != null) {
            MultiplayerChatUI.recordSystemNotice(rp.name + " is riding in your fleet aboard " + assign.shipName + ". "
                        + com.makethefuture.multiplayer.net.SharedFleetProtocol.hostSharedRightsNotice(rp.name));
            ui.addMessage("Multiplayer: " + rp.name + " is riding in your fleet aboard " + assign.shipName + ". "
                        + com.makethefuture.multiplayer.net.SharedFleetProtocol.hostSharedRightsNotice(rp.name),
                    Misc.getPositiveHighlightColor());
        }
    }

    /** Pure: true when the Host is back on the campaign map after post-battle recovery/aftermath has finished. */
    public static boolean canReassignFlagshipOnCampaignMap(boolean onCampaignMap, boolean inBattle,
                                                           boolean showingDialog) {
        return onCampaignMap && !inBattle && !showingDialog;
    }

    /** Pure: true when a connected Rider should keep membership without re-triggering first_join approval. */
    public static boolean shouldKeepRiderMembershipWithoutApproval(boolean alreadyJoinedInSession) {
        return alreadyJoinedInSession;
    }

    static boolean isCampaignPostBattleIdle(SectorAPI sector, CampaignFleetAPI hostFleet) {
        if (sector == null || hostFleet == null) return false;
        try {
            boolean onMap = Global.getSettings().getCurrentState() == com.fs.starfarer.api.GameState.CAMPAIGN;
            boolean inBattle = hostFleet.getBattle() != null;
            CampaignUIAPI ui = sector.getCampaignUI();
            boolean dialogOpen = ui != null && ui.isShowingDialog();
            return canReassignFlagshipOnCampaignMap(onMap, inBattle, dialogOpen);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Host side: if back on the campaign map after post-battle recovery/aftermath and vanilla's chosen
     * flagship is currently piloted by a Rider, the Host claims that flagship (restoring the Host commander),
     * displaces the Rider onto an eligible spare ship if one exists (or shipless if none), and updates
     * assignments before any shared fleet snapshot is broadcast.
     */
    public boolean reconcileHostFlagshipRiderConflict(SectorAPI sector, MultiplayerSession session,
                                                      CampaignFleetAPI hostFleet) {
        if (sector == null || session == null || !session.isHostSide() || hostFleet == null) return false;
        if (!isCampaignPostBattleIdle(sector, hostFleet)) return false;
        FleetMemberAPI flagship = null;
        try { flagship = hostFleet.getFlagship(); } catch (RuntimeException ignored) {}
        if (flagship == null || flagship.getId() == null || flagship.getId().isEmpty()) return false;

        String flagId = flagship.getId();
        List<String> displacedPeers = new ArrayList<String>();
        synchronized (this) {
            for (Map.Entry<String, String> e : hostRiderShips.entrySet()) {
                if (flagId.equals(e.getValue())) displacedPeers.add(e.getKey());
            }
        }
        boolean captainIsRider = false;
        try {
            com.fs.starfarer.api.characters.PersonAPI cap = flagship.getCaptain();
            if (cap != null) {
                String memNode = cap.getMemoryWithoutUpdate() == null ? null : cap.getMemoryWithoutUpdate().getString(RiderProtocol.MEM_RIDER_OFFICER_NODE);
                captainIsRider = RiderProtocol.isRiderOfficerIdentity(cap.getId(), memNode);
            }
        } catch (RuntimeException ignored) {}

        if (displacedPeers.isEmpty() && !captainIsRider) return false;

        try {
            com.fs.starfarer.api.characters.PersonAPI hostPlayer = sector.getPlayerPerson();
            if (hostPlayer != null && flagship.getCaptain() != hostPlayer) {
                flagship.setCaptain(hostPlayer);
            }
        } catch (RuntimeException ignored) {}
        clearRiderOwner(hostFleet, flagship);

        for (String peerId : displacedPeers) {
            synchronized (this) {
                hostRiderShips.remove(peerId);
                activeRiderPeers.add(peerId);
                shiplessNotifiedPeers.remove(peerId);
            }
            RiderOfficerController.get().clearHostRiderShip(peerId);
            session.setPeerRiderShip(peerId, "");
            MultiplayerSession.RemotePeer displacedRp = null;
            for (MultiplayerSession.RemotePeer cand : session.getRemotePeers()) {
                if (cand != null && peerId.equals(cand.id)) { displacedRp = cand; break; }
            }
            String newShipId = "";
            if (displacedRp != null) {
                assignRiderShipOnHost(sector, session, hostFleet, displacedRp);
                synchronized (this) {
                    String s = hostRiderShips.get(peerId);
                    if (s != null) newShipId = s;
                }
            }
            log.info("Multiplayer: host flagship claimed | ship=" + flagId
                    + " displacedPeer=" + peerId
                    + " newShip=" + (newShipId.isEmpty() ? "shipless" : newShipId));
        }
        if (displacedPeers.isEmpty() && captainIsRider) {
            log.info("Multiplayer: host flagship claimed | ship=" + flagId + " displacedPeer=captain_only");
        }
        return true;
    }

    private void sendShiplessRiderAssignment(SectorAPI sector, MultiplayerSession session,
                                             MultiplayerSession.RemotePeer rp) {
        if (session == null || rp == null || rp.id == null) return;
        boolean firstNotice;
        synchronized (this) {
            activeRiderPeers.add(rp.id);
            hostRiderShips.remove(rp.id);
            firstNotice = shiplessNotifiedPeers.add(rp.id);
        }
        session.setPeerRiderShip(rp.id, "");
        RiderOfficerController.get().clearHostRiderShip(rp.id);
        if (!firstNotice) return;
        RiderAssignment assign = new RiderAssignment();
        assign.riderPeerId = rp.id;
        assign.hostPeerId = MultiplayerSession.HOST_PEER_ID;
        assign.shipId = "";
        assign.shipName = "";
        assign.hullId = "";
        assign.fit = "";
        session.send(assign.toMessage());
        log.info("Multiplayer: rider shipless | peer=" + rp.id + " reason=no_spare_ship");
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        if (ui != null) {
            String note = RiderProtocol.riderDisplayName(rp.name)
                    + " is riding in your fleet without a ship until a spare ship is available.";
            MultiplayerChatUI.recordSystemNotice(note);
            ui.addMessage("Multiplayer: " + note, Misc.getHighlightColor());
        }
    }

    private void assignRiderShipOnHost(SectorAPI sector, MultiplayerSession session,
                                       CampaignFleetAPI hostFleet, MultiplayerSession.RemotePeer rp) {
        try {
            List<FleetMemberAPI> members = hostFleet.getFleetData().getMembersListCopy();
            if (members == null || members.isEmpty()) {
                sendShiplessRiderAssignment(sector, session, rp);
                return;
            }

            // Check if the Host explicitly chose a ship in the join approval picker first.
            String ownerKey = ownerKeyForPeer(session, rp);
            String hostPickedId;
            synchronized (this) { hostPickedId = approvals.takeChosenShip(rp.id); }
            FleetMemberAPI chosen = null;
            if (hostPickedId != null && !hostPickedId.isEmpty()) {
                FleetMemberAPI picked = findRiderMember(hostFleet, hostPickedId, "");
                if (picked != null && !picked.isFlagship() && !isPilotedByOtherRider(session, rp.id, picked.getId())) {
                    try {
                        if (picked.isMothballed() && picked.getRepairTracker() != null) {
                            picked.getRepairTracker().setMothballed(false);
                        }
                    } catch (RuntimeException ignored) {}
                    chosen = picked;
                    log.info("Multiplayer: honoring Host-chosen ship for rider " + rp.id + " shipId=" + picked.getId());
                }
            }
            // Otherwise check if a ship in the save is already tagged for this rider (stable owner key).
            if (chosen == null) {
                chosen = findRiderMember(hostFleet, rp.riderShipId, ownerKey);
            }
            if (chosen != null && isPilotedByOtherRider(session, rp.id, chosen.getId())) chosen = null;
            if (chosen == null || chosen.isFlagship()) {
                List<ShipCandidate> candidates = new ArrayList<ShipCandidate>();
                for (FleetMemberAPI m : members) {
                    if (m == null || m.isFighterWing()) continue;
                    String sizeName = "";
                    int rank = 2;
                    try {
                        ShipAPI.HullSize hs = m.getHullSpec() == null ? null : m.getHullSpec().getHullSize();
                        if (hs != null) {
                            sizeName = hs.name();
                            rank = hullSizeRank(hs);
                        }
                    } catch (RuntimeException ignored) {}
                    candidates.add(new ShipCandidate(
                            m.getId(), m.getHullId(), m.getShipName(), sizeName, rank,
                            m.isFlagship(), m.isMothballed()));
                }
                Set<String> assigned;
                synchronized (this) {
                    assigned = new LinkedHashSet<String>(hostRiderShips.values());
                }
                ShipCandidate pick = RiderProtocol.pickRiderShip(candidates, assigned, rp.riderShipId);
                if (pick != null) {
                    chosen = findRiderMember(hostFleet, pick.id, "");
                }
            }

            // No free cloned replacement ship: when no unassigned non-flagship ship exists, keep the
            // Rider in the fleet shipless (riding along and watching battles) until a spare ship exists.
            if (chosen == null) {
                sendShiplessRiderAssignment(sector, session, rp);
                return;
            }
            boolean borrowedHostShip = true;

            // Preserve spawned-ship status if this ship was previously spawned for a rider; otherwise record borrowed flag.
            boolean hasPriorBorrowedFlag = false;
            try {
                hasPriorBorrowedFlag = hostFleet.getMemoryWithoutUpdate() != null
                        && hostFleet.getMemoryWithoutUpdate().contains(MEM_RIDER_BORROWED_PREFIX + chosen.getId());
            } catch (RuntimeException ignored) {}
            if (!hasPriorBorrowedFlag || !borrowedHostShip) {
                markBorrowedHostShip(hostFleet, chosen, borrowedHostShip);
            }
            tagRiderOwner(hostFleet, chosen, ownerKey);
            recordRiderShipAlive(hostFleet, ownerKey, chosen);
            synchronized (this) {
                activeRiderPeers.add(rp.id);
                shiplessNotifiedPeers.remove(rp.id);
                hostRiderShips.put(rp.id, chosen.getId());
            }
            session.setPeerRiderShip(rp.id, chosen.getId());

            ShipDesign design = PlayerGoods.captureShipDesign(chosen);
            RiderAssignment assign = new RiderAssignment();
            assign.riderPeerId = rp.id;
            assign.hostPeerId = MultiplayerSession.HOST_PEER_ID;
            assign.shipId = chosen.getId();
            assign.shipName = chosen.getShipName() == null ? "" : chosen.getShipName();
            assign.hullId = chosen.getHullId() == null ? "" : chosen.getHullId();
            assign.fit = design.encodeVariantField();
            assign.hullFrac = chosen.getStatus() == null ? 1f : chosen.getStatus().getHullFraction();
            assign.cr = chosen.getRepairTracker() == null ? 0.7f : chosen.getRepairTracker().getBaseCR();
            session.send(assign.toMessage());

            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                MultiplayerChatUI.recordSystemNotice(rp.name + " is riding in your fleet aboard " + assign.shipName + ". "
                        + com.makethefuture.multiplayer.net.SharedFleetProtocol.hostSharedRightsNotice(rp.name));
                ui.addMessage("Multiplayer: " + rp.name + " is riding in your fleet aboard " + assign.shipName + ". "
                        + com.makethefuture.multiplayer.net.SharedFleetProtocol.hostSharedRightsNotice(rp.name),
                        Misc.getPositiveHighlightColor());
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to assign rider ship for " + rp.id, e);
        }
    }

    /** Host side: owner key recorded when this rider peer disconnected, or the peerId itself if none. */
    private synchronized String departedOwnerKey(String peerId) {
        if (peerId == null) return "";
        String k = departedRiderOwnerKeys.get(peerId);
        return k == null || k.isEmpty() ? peerId : k;
    }

    /** Computes fuel/supply breakdown for a rider ship inside the Host's fleet. */
    public static ResourceBreakdown buildResourceBreakdown(CampaignFleetAPI hostFleet, FleetMemberAPI member,
                                                           String ownerPeerId, String ownerName) {
        float shipFuelCap = member.getFuelCapacity();
        float shipSupUse = member.getStats() == null ? 0f : member.getStats().getSuppliesPerMonth().getModifiedValue();
        float shipCrew = member.getMinCrew();

        float totalFuelCap = 0f;
        float totalSupUse = 0f;
        for (FleetMemberAPI m : hostFleet.getFleetData().getMembersListCopy()) {
            if (m == null || m.isFighterWing()) continue;
            totalFuelCap += Math.max(0f, m.getFuelCapacity());
            if (!m.isMothballed() && m.getStats() != null) {
                totalSupUse += Math.max(0f, m.getStats().getSuppliesPerMonth().getModifiedValue());
            }
        }
        CargoAPI cargo = hostFleet.getCargo();
        float curFuel = cargo == null ? 0f : cargo.getFuel();
        float curSup = cargo == null ? 0f : cargo.getSupplies();
        String hullName = member.getHullSpec() == null ? "" : member.getHullSpec().getHullName();

        return RiderProtocol.computeResourceBreakdown(
                member.getId(), member.getShipName(), hullName,
                ownerPeerId, ownerName,
                shipFuelCap, totalFuelCap, curFuel,
                shipSupUse, totalSupUse, curSup,
                shipCrew);
    }

    /**
     * Executes the Host's disconnect choice for a rider ship:
     *   - KEEP: keeps the rider's stable owner tag so the ship stays remembered for their return
     *   - KEEP_MOTHBALL: keeps the owner tag and mothballs the ship
     *   - REMOVE: clears the owner tag, removes the ship from Host's fleet, and records it as REMOVED
     */
    public boolean applyDisconnectChoice(SectorAPI sector, String shipId, String ownerPeerId, DisconnectChoice choice) {
        if (sector == null || choice == null) return false;
        CampaignFleetAPI hostFleet = sector.getPlayerFleet();
        if (hostFleet == null) return false;
        String ownerKey = departedOwnerKey(ownerPeerId);
        FleetMemberAPI member = findRiderMember(hostFleet, shipId, ownerKey);
        if (member == null) member = findRiderMember(hostFleet, shipId, ownerPeerId);
        synchronized (this) {
            if (ownerPeerId != null) {
                hostRiderShips.remove(ownerPeerId);
                departedRiderOwnerKeys.remove(ownerPeerId);
            }
            for (int i = pendingDisconnectPrompts.size() - 1; i >= 0; i--) {
                ResourceBreakdown b = pendingDisconnectPrompts.get(i);
                if ((shipId != null && shipId.equals(b.shipId))
                        || (ownerPeerId != null && ownerPeerId.equals(b.ownerPeerId))) {
                    pendingDisconnectPrompts.remove(i);
                }
            }
        }
        // Disconnect choice (Keep / Keep & Mothball / Remove): make sure no rider officer captain remains.
        RiderOfficerController.get().onRiderDisconnectedOnHost(sector, ownerPeerId, shipId);
        if (member == null) return false;

        String name = member.getShipName() == null ? "Rider Ship" : member.getShipName();
        String historyKey = ownerKey;
        String taggedOwner = getRiderOwner(hostFleet, member);
        if (!taggedOwner.isEmpty()) historyKey = taggedOwner;
        if (choice == DisconnectChoice.REMOVE) {
            markRiderHistory(hostFleet, historyKey, RiderProtocol.REMEMBERED_REMOVED, member);
            clearRiderOwner(hostFleet, member);
        } else {
            // Keep / Keep & Mothball: the persisted nodeId owner tag stays on the ship.
            if (taggedOwner.isEmpty() && historyKey != null && !historyKey.isEmpty()) {
                tagRiderOwner(hostFleet, member, historyKey);
            }
            recordRiderShipAlive(hostFleet, historyKey, member);
        }

        CampaignUIAPI ui = sector.getCampaignUI();
        if (choice == DisconnectChoice.REMOVE) {
            hostFleet.getFleetData().removeFleetMember(member);
            if (ui != null) {
                MultiplayerChatUI.recordSystemNotice("Removed " + name + " from your fleet.");
                ui.addMessage("Multiplayer: Removed " + name + " from your fleet.", Misc.getHighlightColor());
            }
        } else if (choice == DisconnectChoice.KEEP_MOTHBALL) {
            if (member.getRepairTracker() != null) {
                member.getRepairTracker().setMothballed(true);
            }
            if (ui != null) {
                MultiplayerChatUI.recordSystemNotice("Kept and mothballed " + name + " in your fleet.");
                ui.addMessage("Multiplayer: Kept and mothballed " + name + " in your fleet.", Misc.getHighlightColor());
            }
        } else {
            if (ui != null) {
                MultiplayerChatUI.recordSystemNotice(name + " is now under your command.");
                ui.addMessage("Multiplayer: " + name + " is now under your command.", Misc.getPositiveHighlightColor());
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ Guest side

    /** Pure helper: should campaign-map movement input be blocked for a rider guest? */
    public static boolean shouldBlockRiderMovementInput(boolean isLocalRider, boolean openCampaignFlight,
                                                        boolean isLeftMouseOrDrag, boolean isMovementKey) {
        return isLocalRider && openCampaignFlight && (isLeftMouseOrDrag || isMovementKey);
    }

    private void advanceGuest(SectorAPI sector, MultiplayerSession session, PartnerFleetRegistry partnerRegistry) {
        boolean localSpectator = session != null && session.isLocalSpectator();
        if (!isLocalRider() && !localSpectator) {
            // Switched back to Own Fleet while still linked: stop refreshing so the last timer expires.
            releaseRiderNoEngaging("guest is not riding");
            return;
        }
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null) return;

        // 1. Keep zero-upkeep, invisible, non-colliding modifiers applied to Guest's 1-ship rider fleet.
        applyLocalRiderModifiers(pf);
        suppressRiderSensorPings(sector);

        // 2. Lock Guest's local rider fleet position, velocity, facing, and location to Host's fleet/FLEET_STATE.
        String hostPeer = getLocalRiderOf();
        if (hostPeer == null || hostPeer.isEmpty()) hostPeer = MultiplayerSession.HOST_PEER_ID;
        PartnerFleetController hostCtrl = partnerRegistry == null ? null : partnerRegistry.getForPeer(hostPeer);
        CampaignFleetAPI hostStandIn = hostCtrl == null ? null : hostCtrl.getFleet();
        MultiplayerMessage hostState = hostCtrl == null ? null : hostCtrl.getLastState();
        if (hostState != null) {
            lockGuestFleetToHost(sector, pf, hostState, hostStandIn);
        } else if (hostStandIn != null && hostStandIn.isAlive() && hostStandIn.getLocation() != null) {
            try {
                LocationAPI standInLoc = hostStandIn.getContainingLocation();
                if (standInLoc != null && (pf.getContainingLocation() != standInLoc || sector.getCurrentLocation() != standInLoc)) {
                    LocationAPI prevView = sector.getCurrentLocation();
                    GuestFleetController.relocateLocalPlayerFleet(
                            sector, pf, standInLoc,
                            hostStandIn.getLocation().x, hostStandIn.getLocation().y,
                            0f, 0f, true, true);
                    pf.setFacing(hostStandIn.getFacing());
                    String fromId = prevView == null ? "none" : prevView.getId();
                    log.info("Multiplayer: rider view switched | from=" + fromId
                            + " to=" + standInLoc.getId()
                            + " pos=(" + Math.round(hostStandIn.getLocation().x) + "," + Math.round(hostStandIn.getLocation().y) + ")");
                } else {
                    pf.clearAssignments();
                    pf.setLocation(hostStandIn.getLocation().x, hostStandIn.getLocation().y);
                    pf.setVelocity(0f, 0f);
                    pf.setFacing(hostStandIn.getFacing());
                    pf.setMoveDestination(hostStandIn.getLocation().x, hostStandIn.getLocation().y);
                }
            } catch (RuntimeException ignored) {}
        } else if (pf.getLocation() != null) {
            // Never let a rider guest drift or steer while waiting for the first Host FLEET_STATE.
            try {
                pf.clearAssignments();
                pf.setVelocity(0f, 0f);
                pf.setMoveDestination(pf.getLocation().x, pf.getLocation().y);
            } catch (RuntimeException ignored) {}
        }

        // 1.1.0: Read-only Spectators track Host smoothly on campaign map without ship assignment or refit sync.
        if (localSpectator) return;

        // 2b. Returning rider: offer the rejoin choice once the Host has reported the remembered ship.
        maybeShowRejoinChoiceOnGuest(sector, session);
        maybeShowDeclinedChoiceOnGuest(sector, session);

        // 3. Enforce ship-ownership isolation & detect refit changes on the guest's assigned rider ship.
        long now = System.currentTimeMillis();
        if (localAssignmentApplied && now - lastRefitCheckMs >= 400L) {
            lastRefitCheckMs = now;
            enforceGuestOwnershipAndSyncRefit(pf, session);
        }
    }

    /** Pure: returning-rider rejoin choice applies ONLY when the player selected Ride in Host's Fleet on the Join screen. */
    public static boolean shouldOfferReturningRiderChoice(String guestStartChoice, RememberedShipStatus st) {
        if (!RiderProtocol.CHOICE_RIDER.equalsIgnoreCase(guestStartChoice)) return false;
        return RiderRejoinChoiceDialogPlugin.shouldOffer(st);
    }

    private boolean tryAutoResumeReturningRider(MultiplayerSession session, RememberedShipStatus st) {
        if (!RiderRejoinChoiceDialogPlugin.rejoinEnabled(st)) return false;
        rejoinChoiceOffered = true;
        session.sendRiderRejoinChoice(RiderRejoinChoiceDialogPlugin.CHOICE_REJOIN, "");
        log.info("Multiplayer: returning rider auto-resumed previous ship '" + st.shipName + "' seamlessly");
        return true;
    }

    private RiderRejoinChoiceDialogPlugin activeRejoinChoiceDialog = null;
    private boolean rejoinChoiceOffered = false;
    private boolean rejoinChoiceWasLinked = false;

    /**
     * Guest side: once per connection, a rider whose remembered ship status is anything other than NONE
     * is shown the rejoin choice dialog. First-time riders (NONE) and Own Fleet guests never see it.
     */
    @SuppressWarnings("deprecation")
    private void maybeShowRejoinChoiceOnGuest(SectorAPI sector, MultiplayerSession session) {
        // 1.1.0: Returning riders no longer see a separate 4-option rejoin popup; the Host's single
        // join-approval + ship-picker screen handles every Rider join and rejoin cleanly.
        if (true) return;
        boolean linked = session != null && session.isLinked() && !session.isHostSide();
        if (!linked) {
            if (rejoinChoiceWasLinked) {
                rejoinChoiceOffered = false;
                activeRejoinChoiceDialog = null;
            }
            rejoinChoiceWasLinked = false;
            return;
        }
        rejoinChoiceWasLinked = true;
        if (activeRejoinChoiceDialog != null) {
            CampaignUIAPI openUi = sector.getCampaignUI();
            if (openUi == null || openUi.getCurrentInteractionDialog() == null) {
                if (!activeRejoinChoiceDialog.wasDecided()) {
                    // Closed without choosing: keep the current Host-assigned ship.
                    session.sendRiderRejoinChoice(RiderRejoinChoiceDialogPlugin.CHOICE_HOST_ASSIGN, "");
                    log.info("Multiplayer: rider rejoin choice closed without a pick, asking the Host to assign a ship");
                }
                activeRejoinChoiceDialog = null;
            }
            return;
        }
        if (rejoinChoiceOffered) return;
        RememberedShipStatus st = session.getRiderRejoinStatus();
        if (!shouldOfferReturningRiderChoice(MultiplayerConfig.get().guestStartChoice, st)) return;
        if (tryAutoResumeReturningRider(session, st)) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null || ui.isShowingMenu() || sector.getPlayerFleet() == null) return;
        // Vanilla help pop-ups (for example the over-capacity cargo warning) set isShowingDialog()
        // without opening an interaction dialog. Those must not block the returning-rider choice.
        // An interaction dialog does block it, except the guest fleet setup dialog, which a rider
        // should not be kept behind.
        InteractionDialogAPI open = ui.getCurrentInteractionDialog();
        if (open != null) {
            if (open.getPlugin() instanceof GuestFleetSetupDialogPlugin
                    || open.getPlugin() instanceof FleetWarningPopupController.WarningDialogPlugin) {
                // A fleet warning dialog left open (for example across a disconnect) must not keep the
                // returning rider from choosing a ship; the Host hold would otherwise time out.
                open.dismiss();
                if (ui.getCurrentInteractionDialog() != null) return;
            } else {
                return;
            }
        }
        RiderRejoinChoiceDialogPlugin d = new RiderRejoinChoiceDialogPlugin(st);
        if (ui.showInteractionDialog(d, sector.getPlayerFleet())) {
            activeRejoinChoiceDialog = d;
            rejoinChoiceOffered = true;
            log.info("Multiplayer: rider rejoin choice shown, remembered=" + st.status
                    + (st.shipName == null || st.shipName.isEmpty() ? "" : " ship='" + st.shipName + "'")
                    + " rejoinEnabled=" + RiderRejoinChoiceDialogPlugin.rejoinEnabled(st));
        }
    }

    /**
     * Seconds passed to vanilla setNoEngaging(float) on every rider tick. Vanilla turns this into a
     * fade-in timer, so canBeEngaged() stays false for about this long after the last refresh.
     * Short on purpose: if a refresh is ever missed the protection still bridges many frames, and once the
     * rider leaves, the timer runs out within about a second.
     */
    static final float RIDER_NO_ENGAGING_REFRESH_SECONDS = 1.0f;

    /** True between the first refresh while riding and the release on disembark / disconnect. */
    private boolean riderNoEngagingHeld = false;
    private boolean riderNoEngagingRefreshFailed = false;
    private boolean riderTransponderSaved = false;
    private boolean riderTransponderWasOn = false;

    /**
     * Guest side: keep vanilla's no-engagement timer topped up on the rider's hidden local fleet so
     * BaseLocation combat initiation (which skips any fleet whose canBeEngaged() is false)
     * cannot start an encounter between an NPC patrol and the rider's shell.
     * setNoEngaging(float) is public on CampaignFleetAPI, so no reflection is needed.
     * Logs only on the transition into the protected state.
     */
    boolean refreshRiderNoEngaging(CampaignFleetAPI pf) {
        if (pf == null) return false;
        try {
            pf.setNoEngaging(RIDER_NO_ENGAGING_REFRESH_SECONDS);
        } catch (RuntimeException e) {
            if (!riderNoEngagingRefreshFailed) {
                riderNoEngagingRefreshFailed = true;
                log.warn("Multiplayer: rider no-engaging refresh failed: " + e);
            }
            return false;
        }
        if (!riderNoEngagingHeld) {
            riderNoEngagingHeld = true;
            log.info("Multiplayer: rider fleet engagement guard on (refreshing setNoEngaging "
                    + RIDER_NO_ENGAGING_REFRESH_SECONDS + "s while riding)");
        }
        return true;
    }

    /**
     * Guest side: stop holding the timer. Vanilla has no public clear, and setNoEngaging(0) still
     * restarts the visual pulse, so the last refresh (1s) is simply left to expire on its own.
     * Logs only on the transition out of the protected state.
     */
    void releaseRiderNoEngaging(String reason) {
        if (!riderNoEngagingHeld) return;
        riderNoEngagingHeld = false;
        riderNoEngagingRefreshFailed = false;
        log.info("Multiplayer: rider fleet engagement guard off (" + reason + "), last "
                + RIDER_NO_ENGAGING_REFRESH_SECONDS + "s refresh expires on its own");
    }

    synchronized boolean isRiderNoEngagingHeld() {
        return riderNoEngagingHeld;
    }

    /** Re-applies hidden/zero-upkeep rider modifiers after the shared fleet mirror replaced ships. */
    public void reapplyRiderModifiers() {
        if (!isLocalRider()) return;
        SectorAPI sector = Global.getSector();
        if (sector != null && sector.getPlayerFleet() != null) applyLocalRiderModifiers(sector.getPlayerFleet());
    }

    /** Combat scope: for a local rider only the assigned rider ship counts as the rider's own ship (none when shipless). */
    public boolean isLocalRiderCombatShip(FleetMemberAPI m) {
        if (!isLocalRider()) return true;
        String assigned = getLocalRiderShipId();
        if (m == null || assigned.isEmpty()) return false;
        return assigned.equals(m.getId());
    }

    /**
     * Negative extended-detected-at-range offset applied to the Rider's hidden local playerFleet.
     * In vanilla BaseCampaignEntity.getVisibilityLevelTo(other), maxLocRange = maxSensorRange + getExtendedDetectedAtRange();
     * when dist (>= 0) > maxLocRange, getVisibilityLevelTo returns VisibilityLevel.NONE immediately — before
     * MinVisualDetectionRange is ever applied, and before SensorContactIndicatorManager can construct any
     * noticed_player or lost_sight_of_player PingScript. Does not affect playerFleet's own sensorStrength.
     */
    public static final float RIDER_SUPPRESS_DETECTED_RANGE = -1_000_000f;

    /** Applies source-level sensor visibility suppression to the Rider's hidden local fleet. */
    public static void applyRiderSensorVisibilitySuppression(CampaignFleetAPI pf) {
        if (pf == null) return;
        pf.setExtendedDetectedAtRange(Float.valueOf(RIDER_SUPPRESS_DETECTED_RANGE));
        pf.setSensorProfile(Float.valueOf(0f));
    }

    /** Restores vanilla sensor visibility on the local fleet when leaving Ride-Along. */
    public static void clearRiderSensorVisibilitySuppression(CampaignFleetAPI pf) {
        if (pf == null) return;
        pf.setExtendedDetectedAtRange(null);
        pf.setSensorProfile(null);
    }

    private void applyLocalRiderModifiers(CampaignFleetAPI pf) {
        refreshRiderNoEngaging(pf);
        try {
            if (!riderTransponderSaved) {
                riderTransponderWasOn = pf.isTransponderOn();
                riderTransponderSaved = true;
            }
            pf.setHidden(true);
            // Block BaseCampaignEntity.getVisibilityLevelTo at the source (before MinVisualDetectionRange)
            // so SensorContactIndicatorManager never constructs noticed_player / lost_sight_of_player PingScripts.
            applyRiderSensorVisibilitySuppression(pf);
            pf.setTransponderOn(false);
            pf.setNoAutoDespawn(true);
            if (pf.getMemoryWithoutUpdate() != null) {
                pf.getMemoryWithoutUpdate().set(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, true);
                pf.getMemoryWithoutUpdate().set(MemFlags.MEMORY_KEY_MAKE_ALLOW_DISENGAGE, true);
                // Vanilla StrategicModule.isAllowedToEngage() refuses any target carrying this flag, so NPC
                // fleets and patrols never pick, chase, or engage the rider's hidden local fleet shell.
                pf.getMemoryWithoutUpdate().set(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS, true);
            }
            if (pf.getStats() != null) {
                pf.getStats().getDetectedRangeMod().modifyMult(MOD_ID, 0f);
                pf.getStats().getSensorProfileMod().modifyMult(MOD_ID, 0f);
                pf.getStats().getFuelUseNormalMult().modifyMult(MOD_ID, 0f);
                pf.getStats().getFuelUseHyperMult().modifyMult(MOD_ID, 0f);
            }
            for (FleetMemberAPI m : pf.getFleetData().getMembersListCopy()) {
                if (m == null || m.getStats() == null) continue;
                m.getStats().getSuppliesPerMonth().modifyMult(MOD_ID, 0f);
                m.getStats().getFuelUseMod().modifyMult(MOD_ID, 0f);
                m.getStats().getMinCrewMod().modifyMult(MOD_ID, 0f);
            }
        } catch (RuntimeException ignored) {}
    }

    /**
     * Guest side: the Host is gone and recovery chose to continue alone (or this player became the new
     * Host). Releases the rider's local fleet: visible again, normal upkeep, normal NPC engagement,
     * steering unlocked, camera back on the local fleet, and rider bookkeeping cleared.
     * Returns false when there is no usable local fleet, so the caller can exit to the main menu.
     */
    public boolean releaseRiderToSinglePlayer(SectorAPI sector) {
        CampaignFleetAPI pf;
        try {
            pf = sector == null ? null : sector.getPlayerFleet();
        } catch (RuntimeException e) {
            pf = null;
        }
        if (pf == null) return false;
        SharedFleetMirrorController.get().restorePreRideStoryPoints(sector);
        clearLocalRiderModifiers(sector);
        try {
            if (pf.getMemoryWithoutUpdate() != null) {
                pf.getMemoryWithoutUpdate().unset(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE);
                pf.getMemoryWithoutUpdate().unset(MemFlags.MEMORY_KEY_MAKE_ALLOW_DISENGAGE);
            }
            pf.clearAssignments();
            if (pf.getLocation() != null) pf.setMoveDestination(pf.getLocation().x, pf.getLocation().y);
        } catch (RuntimeException ignored) {}
        RiderHostDisconnectController.restoreCamera(sector, pf);
        synchronized (this) {
            localRiderActive = false;
            localRiderOf = "";
            localRiderShipId = "";
            localRiderShipName = "";
            localRiderLastFit = "";
            localRiderHullId = "";
            localAssignmentApplied = false;
            rejoinChoiceOffered = false;
            activeRejoinChoiceDialog = null;
        }
        try {
            boolean hasShip = !pf.getFleetData().getMembersListCopy().isEmpty();
            return hasShip && !pf.isHidden();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** True when this guest is currently riding, regardless of link state (used at Host link loss). */
    public synchronized boolean wasRidingBeforeLinkLoss() {
        if (localRiderActive) return true;
        return RiderProtocol.CHOICE_RIDER.equalsIgnoreCase(MultiplayerConfig.get().guestStartChoice);
    }

    private static final Set<String> RIDER_SUPPRESSED_PINGS = new LinkedHashSet<String>(java.util.Arrays.asList(
            "noticed_player", "lost_sight_of_player", "new_sensor_contact"));
    private static final Map<Class<?>, MethodHandle> PING_TYPE_GETTERS = new IdentityHashMap<Class<?>, MethodHandle>();
    private static final Map<Class<?>, MethodHandle> PING_SPEC_GETTERS = new IdentityHashMap<Class<?>, MethodHandle>();

    /**
     * Rider only: removes vanilla sensor-contact ping scripts (noticed_player / lost_sight_of_player /
     * new_sensor_contact) so the rider does not see purple radio waves the Host does not see.
     * Reads PingScript fields through MethodHandles only (java.lang.reflect is blocked by the mod sandbox).
     */
    private void suppressRiderSensorPings(SectorAPI sector) {
        if (sector == null || !isLocalRider()) return;
        try {
            List<com.fs.starfarer.api.EveryFrameScript> all = new ArrayList<com.fs.starfarer.api.EveryFrameScript>();
            if (sector.getScripts() != null) all.addAll(sector.getScripts());
            if (sector.getTransientScripts() != null) all.addAll(sector.getTransientScripts());
            for (com.fs.starfarer.api.EveryFrameScript s : all) {
                if (s == null) continue;
                String cn = s.getClass().getSimpleName();
                if (cn == null || !cn.contains("PingScript")) continue;
                String type = pingTypeOf(s);
                if (type == null || !RIDER_SUPPRESSED_PINGS.contains(type)) continue;
                try { sector.removeScript(s); } catch (RuntimeException ignored) {}
                try { sector.removeTransientScript(s); } catch (RuntimeException ignored) {}
            }
        } catch (Throwable ignored) {
            // never let ping inspection break the rider tick
        }
    }

    private static String pingTypeOf(Object ping) {
        try {
            Class<?> cls = ping.getClass();
            MethodHandle th = PING_TYPE_GETTERS.get(cls);
            if (th == null && !PING_TYPE_GETTERS.containsKey(cls)) {
                try {
                    th = MethodHandles.privateLookupIn(cls, MethodHandles.lookup())
                            .findVarHandle(cls, "pingType", String.class).toMethodHandle(java.lang.invoke.VarHandle.AccessMode.GET);
                } catch (Throwable t) { th = null; }
                PING_TYPE_GETTERS.put(cls, th);
            }
            if (th != null) {
                Object v = th.invoke(ping);
                if (v instanceof String && !((String) v).isEmpty()) return (String) v;
            }
            for (String f : new String[] {"custom", "spec"}) {
                MethodHandle sh = PING_SPEC_GETTERS.get(cls);
                if (sh == null && !PING_SPEC_GETTERS.containsKey(cls)) {
                    sh = null;
                }
                try {
                    MethodHandle h = MethodHandles.privateLookupIn(cls, MethodHandles.lookup())
                            .findGetter(cls, f, com.fs.starfarer.api.loading.CampaignPingSpec.class);
                    Object spec = h.invoke(ping);
                    if (spec instanceof com.fs.starfarer.api.loading.CampaignPingSpec) {
                        String id = ((com.fs.starfarer.api.loading.CampaignPingSpec) spec).getId();
                        if (id != null && !id.isEmpty()) return id;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void clearLocalRiderModifiers(SectorAPI sector) {
        releaseRiderNoEngaging("no longer riding");
        try {
            CampaignFleetAPI pf = sector == null ? null : sector.getPlayerFleet();
            if (pf == null) return;
            pf.setHidden(false);
            clearRiderSensorVisibilitySuppression(pf);
            pf.setSensorProfile(null);
            if (riderTransponderSaved) {
                if (riderTransponderWasOn) pf.setTransponderOn(true);
                riderTransponderSaved = false;
                riderTransponderWasOn = false;
            }
            if (pf.getMemoryWithoutUpdate() != null) {
                pf.getMemoryWithoutUpdate().unset(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS);
            }
            if (pf.getStats() != null) {
                pf.getStats().getDetectedRangeMod().unmodify(MOD_ID);
                pf.getStats().getSensorProfileMod().unmodify(MOD_ID);
                pf.getStats().getFuelUseNormalMult().unmodify(MOD_ID);
                pf.getStats().getFuelUseHyperMult().unmodify(MOD_ID);
            }
            for (FleetMemberAPI m : pf.getFleetData().getMembersListCopy()) {
                if (m == null || m.getStats() == null) continue;
                m.getStats().getSuppliesPerMonth().unmodify(MOD_ID);
                m.getStats().getFuelUseMod().unmodify(MOD_ID);
                m.getStats().getMinCrewMod().unmodify(MOD_ID);
            }
        } catch (RuntimeException ignored) {}
    }

    private void lockGuestFleetToHost(SectorAPI sector, CampaignFleetAPI pf, MultiplayerMessage hostState,
                                      CampaignFleetAPI hostStandIn) {
        try {
            String hostLocId = hostState.get("loc", "");
            LocationAPI hostLoc = PartnerFleetController.resolveLocation(sector, hostLocId);
            float hx = hostState.getFloat("x", 0f);
            float hy = hostState.getFloat("y", 0f);
            float hvx = hostState.getFloat("vx", 0f);
            float hvy = hostState.getFloat("vy", 0f);
            float hfacing = hostState.getFloat("facing", pf.getFacing());

            if (hostLoc != null && (pf.getContainingLocation() != hostLoc || sector.getCurrentLocation() != hostLoc)) {
                LocationAPI prevView = sector.getCurrentLocation();
                GuestFleetController.relocateLocalPlayerFleet(sector, pf, hostLoc, hx, hy, hvx, hvy, true, true);
                String fromId = prevView == null ? "none" : prevView.getId();
                log.info("Multiplayer: rider view switched | from=" + fromId
                        + " to=" + hostLoc.getId()
                        + " pos=(" + Math.round(hx) + "," + Math.round(hy) + ")");
            }
            // Prefer the Host's smoothly interpolated stand-in fleet coordinates when in the same location.
            if (hostStandIn != null && hostStandIn.isAlive()
                    && hostStandIn.getContainingLocation() == pf.getContainingLocation()
                    && hostStandIn.getLocation() != null) {
                hx = hostStandIn.getLocation().x;
                hy = hostStandIn.getLocation().y;
                hfacing = hostStandIn.getFacing();
                if (hostStandIn.getVelocity() != null) {
                    hvx = hostStandIn.getVelocity().x;
                    hvy = hostStandIn.getVelocity().y;
                }
            }
            pf.clearAssignments();
            pf.setLocation(hx, hy);
            pf.setVelocity(hvx, hvy);
            pf.setFacing(hfacing);
            pf.setMoveDestination(hx, hy);
        } catch (RuntimeException ignored) {}
    }

    private void enforceGuestOwnershipAndSyncRefit(CampaignFleetAPI pf, MultiplayerSession session) {
        try {
            String myShipId = getLocalRiderShipId();
            if (myShipId.isEmpty()) return;
            List<FleetMemberAPI> members = pf.getFleetData().getMembersListCopy();
            FleetMemberAPI riderShip = null;
            for (FleetMemberAPI m : members) {
                if (m == null || m.isFighterWing()) continue;
                if (RiderProtocol.canGuestModifyShip(true, myShipId, m.getId())) {
                    riderShip = m;
                }
            }
            // The rider's local fleet is a mirror of the Host's shared fleet, so other Host ships stay.
            // Only the assigned rider ship is watched for refit changes.
            // If the rider ship was somehow sold/removed in a market UI, restore it from the last known fit.
            if (riderShip == null && !localRiderLastFit.isEmpty()) {
                ShipDesign d = ShipDesign.decodeVariantField(localRiderLastFit, localRiderHullId, localRiderShipName);
                d.shipId = myShipId;
                riderShip = PlayerGoods.createShipFromDesign(d);
                if (riderShip != null) {
                    riderShip.setId(myShipId);
                    pf.getFleetData().addFleetMember(riderShip);
                    riderShip.setFlagship(true);
                }
                return;
            }
            if (riderShip == null) return;

            ShipDesign current = PlayerGoods.captureShipDesign(riderShip);
            String encoded = current.encodeVariantField();
            String curName = riderShip.getShipName() == null ? "" : riderShip.getShipName();
            if (!encoded.equals(localRiderLastFit) || !curName.equals(localRiderShipName)) {
                localRiderLastFit = encoded;
                localRiderShipName = curName;
                RiderRefit refit = new RiderRefit();
                refit.riderPeerId = session.getMyPeerId();
                refit.shipId = myShipId;
                refit.shipName = curName;
                refit.fit = encoded;
                session.send(refit.toMessage(getLocalRiderOf()));
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: rider refit sync error", e);
        }
    }

    /** Guest side: sends post-battle hull, CR, destruction/disabled state, and refit back to the Host. */
    public void sendPostBattleResult(SectorAPI sector, String battleId) {
        if (!isLocalRider() || sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        if (!session.isLinked()) return;
        String shipId = getLocalRiderShipId();
        if (shipId.isEmpty()) return;

        CampaignFleetAPI pf = sector.getPlayerFleet();
        FleetMemberAPI m = findRiderMember(pf, shipId, "");
        RiderCombatResult res = new RiderCombatResult();
        res.battleId = battleId == null ? "" : battleId;
        res.riderPeerId = session.getMyPeerId();
        res.shipId = shipId;
        if (m == null) {
            res.destroyed = true;
            res.hullFrac = 0f;
            res.cr = 0f;
        } else {
            float hf = m.getStatus() == null ? 1f : m.getStatus().getHullFraction();
            float cr = m.getRepairTracker() == null ? 0.7f : m.getRepairTracker().getBaseCR();
            res.hullFrac = Math.max(0f, Math.min(1f, hf));
            res.cr = Math.max(0f, Math.min(1f, cr));
            res.disabled = (hf <= 0.001f);
            res.destroyed = false;
            try {
                res.fit = PlayerGoods.captureShipDesign(m).encodeVariantField();
            } catch (RuntimeException ignored) {}
        }
        session.send(res.toMessage(getLocalRiderOf()));
    }

    // ------------------------------------------------------------------ incoming messages

    private void handleMessage(SectorAPI sector, MultiplayerSession session, MultiplayerMessage m) {
        if (m == null) return;
        String to = m.get("to", "").trim();
        String me = session == null ? "" : session.localPeerId();
        if (!to.isEmpty() && !me.isEmpty() && !to.equals(me)) return;
        if (com.makethefuture.multiplayer.net.SharedFleetProtocol.isSharedFleetMessage(m.type)) {
            SharedFleetMirrorController.get().enqueue(m);
            return;
        }
        if (RiderProtocol.RIDER_ASSIGN.equals(m.type)) {
            if (!session.isHostSide()) {
                RiderAssignment a = RiderAssignment.fromMessage(m);
                if (a != null && !a.riderPeerId.isEmpty() && !me.isEmpty() && !a.riderPeerId.equals(me)) return;
                applyAssignmentOnGuest(sector, a);
            }
        } else if (RiderProtocol.RIDER_REFIT.equals(m.type)) {
            if (session.isHostSide()) {
                applyRefitOnHost(sector, RiderRefit.fromMessage(m));
            }
        } else if (RiderProtocol.RIDER_COMBAT_RESULT.equals(m.type)) {
            if (session.isHostSide()) {
                applyCombatResultOnHost(sector, RiderCombatResult.fromMessage(m));
            }
        } else if (RiderProtocol.RIDER_REJOIN_CHECK.equals(m.type)) {
            if (session.isHostSide()) {
                answerRejoinCheckOnHost(sector, session, RiderProtocol.RiderRejoinCheck.fromMessage(m));
            }
        } else if (RiderProtocol.RIDER_REJOIN_CHOICE.equals(m.type)) {
            if (session.isHostSide()) {
                receiveRejoinChoiceOnHost(sector, session, RiderProtocol.RiderRejoinChoice.fromMessage(m));
            }
        } else if (RiderProtocol.RIDER_JOIN_DECISION.equals(m.type)) {
            if (!session.isHostSide()) {
                receiveJoinDecisionOnGuest(sector, session, m);
            }
        } else if (RiderProtocol.FLEET_WARNING_POPUP.equals(m.type)) {
            if (!session.isHostSide()) {
                FleetWarningPopupController.get().receiveOnRider(m);
            }
        }
    }

    /**
     * Host side: answers a rider guest's RIDER_REJOIN_CHECK with RIDER_REJOIN_STATUS for the ship
     * remembered under that guest's stable owner key (nodeId from HELLO, else its peerId).
     */
    private void answerRejoinCheckOnHost(SectorAPI sector, MultiplayerSession session, RiderProtocol.RiderRejoinCheck chk) {
        if (chk == null || session == null) return;
        String peerId = chk.riderPeerId == null ? "" : chk.riderPeerId.trim();
        if (peerId.isEmpty()) return;
        CampaignFleetAPI hostFleet = sector == null ? null : sector.getPlayerFleet();
        String ownerKey = ownerKeyForPeer(session, peerId);
        if (ownerKey.isEmpty()) ownerKey = peerId;
        RememberedShipStatus st;
        synchronized (this) {
            st = rejoinSnapshots.get(peerId);
        }
        if (st == null) {
            // No snapshot yet (check arrived before the first Host campaign tick): nothing has been
            // assigned to this connection yet, so the live history is the remembered state.
            st = checkRememberedShipOnHost(hostFleet, ownerKey);
            synchronized (this) {
                rejoinSnapshots.put(peerId, st);
                rejoinSnapshotOwners.put(peerId, ownerKey);
            }
        }
        RiderProtocol.RiderRejoinStatus reply = new RiderProtocol.RiderRejoinStatus();
        reply.riderPeerId = peerId;
        reply.ownerKey = ownerKey;
        reply.ship = st;
        session.send(reply.toMessage(peerId));
        log.info("Multiplayer: RIDER_REJOIN_CHECK from " + peerId + " owner=" + ownerKey + " -> RIDER_REJOIN_STATUS " + st);
    }

    private static boolean myShipIdEquals(FleetMemberAPI m, String id) {
        return m.getId() != null && m.getId().equals(id);
    }

    private void applyAssignmentOnGuest(SectorAPI sector, RiderAssignment a) {
        if (a == null) return;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null) return;
        if (a.shipId.isEmpty()) {
            boolean wasShipless;
            synchronized (this) {
                wasShipless = localRiderActive && localRiderShipId.isEmpty() && localAssignmentApplied;
                localRiderActive = true;
                localRiderOf = a.hostPeerId.isEmpty() ? MultiplayerSession.HOST_PEER_ID : a.hostPeerId;
                localRiderShipId = "";
                localRiderShipName = "";
                localRiderHullId = "";
                localRiderLastFit = "";
                localAssignmentApplied = true;
            }
            applyLocalRiderModifiers(pf);
            GuestFleetController.get().markReadyExternal();
            if (!wasShipless) {
                log.info("Multiplayer: rider shipless | local=true");
                CampaignUIAPI ui = sector.getCampaignUI();
                if (ui != null) {
                    String note = "Riding in Host's fleet without a ship. You can watch battles or take an AI ship until a spare ship is available.";
                    MultiplayerChatUI.recordSystemNotice(note);
                    ui.addMessage("Multiplayer: " + note, Misc.getHighlightColor());
                }
            }
            return;
        }
        try {
            ShipDesign d = ShipDesign.decodeVariantField(a.fit, a.hullId, a.shipName);
            d.shipId = a.shipId;
            FleetMemberAPI ship = PlayerGoods.createShipFromDesign(d);
            if (ship == null) return;
            ship.setId(a.shipId);
            if (ship.getStatus() != null) ship.getStatus().setHullFraction(a.hullFrac);
            if (ship.getRepairTracker() != null) ship.getRepairTracker().setCR(a.cr);

            // Mirrored playerFleet: keep the mirrored Host ships and make sure the assigned rider ship is present.
            FleetMemberAPI present = null;
            for (FleetMemberAPI old : new ArrayList<FleetMemberAPI>(pf.getFleetData().getMembersListCopy())) {
                if (old != null && myShipIdEquals(old, a.shipId)) present = old;
            }
            if (present == null) {
                pf.getFleetData().addFleetMember(ship);
                present = ship;
            }
            present.setFlagship(true);

            synchronized (this) {
                localRiderActive = true;
                localRiderOf = a.hostPeerId.isEmpty() ? MultiplayerSession.HOST_PEER_ID : a.hostPeerId;
                localRiderShipId = a.shipId;
                localRiderShipName = ship.getShipName() == null ? a.shipName : ship.getShipName();
                localRiderHullId = a.hullId;
                localRiderLastFit = PlayerGoods.captureShipDesign(ship).encodeVariantField();
                localAssignmentApplied = true;
            }
            SharedFleetMirrorController.get().restoreRiderCaptains(pf);
            RiderOfficerController.get().requestGuestOfficerResync();
            applyLocalRiderModifiers(pf);
            GuestFleetController.get().markReadyExternal();

            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                MultiplayerChatUI.recordSystemNotice("Riding in Host's fleet aboard " + localRiderShipName + ".");
                ui.addMessage("Multiplayer: Riding in Host's fleet aboard " + localRiderShipName + ".",
                        Misc.getPositiveHighlightColor());
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to apply rider assignment on guest", e);
        }
    }

    /** Host side: applies a validated refit from a rider guest onto the real FleetMemberAPI. */
    public boolean applyRefitOnHost(SectorAPI sector, RiderRefit refit) {
        if (sector == null || refit == null || refit.shipId.isEmpty() || refit.fit.isEmpty()) return false;
        CampaignFleetAPI hostFleet = sector.getPlayerFleet();
        if (hostFleet == null) return false;
        // Ownership isolation: verify this peer actually owns this rider ship.
        String assignedId = getAssignedShipForPeer(refit.riderPeerId);
        if (!RiderProtocol.canGuestModifyShip(true, assignedId, refit.shipId)) {
            log.warn("Multiplayer: blocked unauthorized rider refit from " + refit.riderPeerId + " for ship " + refit.shipId);
            return false;
        }
        String ownerKey = ownerKeyForPeer(MultiplayerSession.get(), refit.riderPeerId);
        FleetMemberAPI target = findRiderMember(hostFleet, refit.shipId, ownerKey);
        if (target == null) return false;

        try {
            ShipDesign d = ShipDesign.decodeVariantField(refit.fit, target.getHullId(), refit.shipName);
            FleetMemberAPI rebuilt = PlayerGoods.createShipFromDesign(d);
            if (rebuilt == null || rebuilt.getVariant() == null) return false;
            ShipVariantAPI v = rebuilt.getVariant().clone();
            target.setVariant(v, false, true);
            if (refit.shipName != null && !refit.shipName.trim().isEmpty()) {
                target.setShipName(refit.shipName.trim());
            }
            // Refit replaces the variant, so re-tag with the stable owner key.
            tagRiderOwner(hostFleet, target, ownerKey);
            recordRiderShipAlive(hostFleet, ownerKey, target);
            target.updateStats();
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to apply rider refit on Host", e);
            return false;
        }
    }

    /** Host side: writes post-battle hull, CR, destruction/disabled state, and refit onto the real FleetMemberAPI. */
    public boolean applyCombatResultOnHost(SectorAPI sector, RiderCombatResult res) {
        if (sector == null || res == null || res.shipId.isEmpty()) return false;
        CampaignFleetAPI hostFleet = sector.getPlayerFleet();
        if (hostFleet == null) return false;
        String assignedId = getAssignedShipForPeer(res.riderPeerId);
        if (!assignedId.isEmpty() && !RiderProtocol.canGuestModifyShip(true, assignedId, res.shipId)) {
            return false;
        }
        FleetMemberAPI target = findRiderMember(hostFleet, res.shipId,
                ownerKeyForPeer(MultiplayerSession.get(), res.riderPeerId));
        if (target == null) return false;

        try {
            if (res.destroyed) {
                String lostKey = ownerKeyForPeer(MultiplayerSession.get(), res.riderPeerId);
                String tagged = getRiderOwner(hostFleet, target);
                if (!tagged.isEmpty()) lostKey = tagged;
                markRiderHistory(hostFleet, lostKey, RiderProtocol.REMEMBERED_DESTROYED, target);
                clearRiderOwner(hostFleet, target);
                hostFleet.getFleetData().removeFleetMember(target);
                return true;
            }
            if (res.fit != null && !res.fit.isEmpty()) {
                RiderRefit rf = new RiderRefit();
                rf.riderPeerId = res.riderPeerId;
                rf.shipId = res.shipId;
                rf.shipName = target.getShipName();
                rf.fit = res.fit;
                applyRefitOnHost(sector, rf);
            }
            if (target.getStatus() != null) {
                if (res.disabled) {
                    target.getStatus().disable();
                } else {
                    target.getStatus().setHullFraction(res.hullFrac);
                }
            }
            if (target.getRepairTracker() != null) {
                target.getRepairTracker().setCR(res.cr);
            }
            target.updateStats();
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to apply rider combat result on Host", e);
            return false;
        }
    }

    private static int hullSizeRank(ShipAPI.HullSize hs) {
        if (hs == ShipAPI.HullSize.FRIGATE) return 1;
        if (hs == ShipAPI.HullSize.DESTROYER) return 2;
        if (hs == ShipAPI.HullSize.CRUISER) return 3;
        if (hs == ShipAPI.HullSize.CAPITAL_SHIP) return 4;
        return 2;
    }

    // ------------------------------------------------------------------ Host join approval & 30-ship shelving

    /** Host side: one rider request waiting for the Host's approval. */
    static final class PendingJoinRequest {
        String peerId = "";
        String riderName = "";
        /** first_join, rejoin, import, host_assign, or fresh. */
        String request = RiderProtocol.JOIN_REQUEST_FIRST;
        String ships = "";
        boolean rejoinPath = false;
    }

    private final RiderApprovalQueue approvals = new RiderApprovalQueue(this);
    private RiderHostApprovalDialogPlugin activeApprovalDialog = null;
    private String activeApprovalPeer = "";
    /** Host side: shelve picks chosen by the Host for the request currently being executed. */

    /** Guest side: the Host declined this rider's request; offer the ship options again. */
    private boolean guestDeclinedPending = false;
    private boolean guestWaitingForApproval = false;
    /**
     * When true, rider requests wait for an explicit Host decision even when there is no campaign UI
     * (used by unit tests). Otherwise, with no campaign UI (headless protocol tests), requests are auto-approved.
     */
    public static volatile boolean requireApprovalWithoutUi = false;

    static boolean hostApprovalInteractive() {
        if (requireApprovalWithoutUi) return true;
        try {
            SectorAPI sector = Global.getSector();
            return sector != null && sector.getCampaignUI() != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static int fleetShipCap() {
        try {
            int cap = Global.getSettings().getMaxShipsInFleet();
            if (cap > 0) return cap;
        } catch (RuntimeException ignored) {}
        return RiderProtocol.FLEET_SHIP_CAP;
    }

    private void queueJoinApprovalOnHost(MultiplayerSession session, CampaignFleetAPI hostFleet,
                                         MultiplayerSession.RemotePeer rp, String request, String ships,
                                         boolean rejoinPath) {
        if (rp == null || rp.id == null) return;
        if (RiderProtocol.JOIN_REQUEST_FIRST.equals(request == null || request.isEmpty() ? RiderProtocol.JOIN_REQUEST_FIRST : request)
                && isPreApprovedRiderNode(session == null ? "" : session.getPeerNodeId(rp.id))) {
            // 1.1.0: the Host already approved this rider (by stable nodeId) before the save download.
            PendingJoinRequest pre = new PendingJoinRequest();
            pre.peerId = rp.id;
            pre.riderName = rp.name == null ? "" : rp.name;
            pre.request = RiderProtocol.JOIN_REQUEST_FIRST;
            pre.ships = ships == null ? "" : ships;
            SectorAPI sec = null;
            try { sec = Global.getSector(); } catch (RuntimeException ignored) {}
            log.info("Multiplayer: rider " + rp.id + " was approved before the save download; in-game approval skipped");
            approveJoinRequestOnHost(sec, session, hostFleet, rp, pre, true);
            return;
        }
        synchronized (this) {
            if (!approvals.enqueue(rp.id, rp.name, request, ships, rejoinPath)) return;
        }
        log.info("Multiplayer: rider join request from " + rp.id + " '" + RiderProtocol.riderDisplayName(rp.name)
                + "' request=" + request + " awaiting Host approval (fleet " + countFleetShips(hostFleet) + "/"
                + fleetShipCap() + ")");
        if (!hostApprovalInteractive()) {
            PendingJoinRequest p;
            synchronized (this) {
                p = approvals.take(rp.id);
            }
            if (p == null) return;
            SectorAPI sector = null;
            try { sector = Global.getSector(); } catch (RuntimeException ignored) {}
            log.info("Multiplayer: rider join request from " + rp.id + " auto-approved (no campaign UI)");
            approveJoinRequestOnHost(sector, session, hostFleet, rp, p, true);
        }
    }

    /** Called by the approval dialog. Stored and applied on the next Host campaign tick. */
    public synchronized void onHostApprovalDecision(String peerId, boolean approved, String chosenShipId, String approvedShipsPayload) {
        approvals.recordDecision(peerId, approved, chosenShipId, approvedShipsPayload);
    }



    /** Host ships that may be shelved: not the flagship, not a fighter wing, not piloted or owned by a connected rider. */
    private List<FleetMemberAPI> shelvableHostShips(MultiplayerSession session, CampaignFleetAPI hostFleet) {
        List<FleetMemberAPI> out = new ArrayList<FleetMemberAPI>();
        Set<String> riderShips;
        synchronized (this) { riderShips = new LinkedHashSet<String>(hostRiderShips.values()); }
        try {
            for (FleetMemberAPI m : hostFleet.getFleetData().getMembersListCopy()) {
                if (m == null || m.isFighterWing() || m.isFlagship()) continue;
                if (riderShips.contains(m.getId())) continue;
                String owner = getRiderOwner(hostFleet, m);
                // Never shelve a ship tagged for a rider, connected or remembered for a returning rider.
                if (!owner.isEmpty()) continue;
                out.add(m);
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    private RiderHostApprovalDialogPlugin.Request buildApprovalView(MultiplayerSession session, CampaignFleetAPI hostFleet,
                                                                    PendingJoinRequest p) {
        RiderHostApprovalDialogPlugin.Request v = new RiderHostApprovalDialogPlugin.Request();
        v.peerId = p.peerId;
        v.riderName = p.riderName;
        String shipName = "";
        String pref = "";
        List<String> imported = new ArrayList<String>();
        MultiplayerSession.RemotePeer rp = findPeer(session, p.peerId);
        if (RiderProtocol.REJOIN_CHOICE_IMPORT.equals(p.request)) {
            v.incomingShipsPayload = p.ships == null ? "" : p.ships;
            GuestFleetController.FleetRecord rec = GuestFleetController.parse(p.ships);
            if (rec != null) {
                for (GuestFleetController.ShipRecord sr : rec.ships) {
                    if (sr == null) continue;
                    String n = sr.name == null || sr.name.trim().isEmpty() ? sr.hull : sr.name;
                    imported.add(n == null ? "" : n);
                }
            }
        } else if (RiderProtocol.REJOIN_CHOICE_REJOIN.equals(p.request)) {
            RememberedShipStatus st;
            synchronized (this) { st = rejoinSnapshots.get(p.peerId); }
            if (st != null) shipName = st.shipName == null ? "" : st.shipName;
        } else if (!RiderProtocol.REJOIN_CHOICE_FRESH.equals(p.request)) {
            pref = rp == null || rp.riderShipId == null ? "" : rp.riderShipId;
            FleetMemberAPI predicted = predictHostAssignedShip(session, hostFleet, rp);
            if (predicted != null) shipName = safeName(predicted);
        }
        if (hostFleet != null && hostFleet.getFleetData() != null) {
            Set<String> otherRiderShips = new LinkedHashSet<String>();
            synchronized (this) {
                for (Map.Entry<String, String> e : hostRiderShips.entrySet()) {
                    if (e.getKey() != null && !e.getKey().equals(p.peerId) && e.getValue() != null && !e.getValue().isEmpty()) {
                        otherRiderShips.add(e.getValue());
                    }
                }
            }
            List<FleetMemberAPI> eligible = RiderHostApprovalDialogPlugin.filterEligibleAssignMembers(
                    hostFleet.getFleetData().getMembersListCopy(), otherRiderShips);
            for (FleetMemberAPI m : eligible) {
                v.assignMembers.add(m);
                v.assignCandidates.add(new RiderHostApprovalDialogPlugin.ShipCandidate(m.getId(), safeName(m)));
            }
        }
        v.requestedShip = RiderProtocol.describeRequestedShip(p.request, shipName, imported, pref);
        return v;
    }

    private static MultiplayerSession.RemotePeer findPeer(MultiplayerSession session, String peerId) {
        if (session == null || peerId == null) return null;
        for (MultiplayerSession.RemotePeer p : session.getRemotePeers()) {
            if (p != null && peerId.equals(p.id)) return p;
        }
        return null;
    }

    /** Host side: the ship assignRiderShipOnHost would pick, without changing anything. */
    private FleetMemberAPI predictHostAssignedShip(MultiplayerSession session, CampaignFleetAPI hostFleet,
                                                   MultiplayerSession.RemotePeer rp) {
        if (rp == null || hostFleet == null) return null;
        try {
            String ownerKey = ownerKeyForPeer(session, rp);
            FleetMemberAPI chosen = findRiderMember(hostFleet, rp.riderShipId, ownerKey);
            if (chosen != null && isPilotedByOtherRider(session, rp.id, chosen.getId())) chosen = null;
            if (chosen != null && !chosen.isFlagship()) return chosen;
            List<ShipCandidate> candidates = new ArrayList<ShipCandidate>();
            for (FleetMemberAPI m : hostFleet.getFleetData().getMembersListCopy()) {
                if (m == null || m.isFighterWing()) continue;
                String sizeName = "";
                int rank = 2;
                ShipAPI.HullSize hs = m.getHullSpec() == null ? null : m.getHullSpec().getHullSize();
                if (hs != null) { sizeName = hs.name(); rank = hullSizeRank(hs); }
                candidates.add(new ShipCandidate(m.getId(), m.getHullId(), m.getShipName(), sizeName, rank,
                        m.isFlagship(), m.isMothballed()));
            }
            Set<String> assigned;
            synchronized (this) { assigned = new LinkedHashSet<String>(hostRiderShips.values()); }
            ShipCandidate pick = RiderProtocol.pickRiderShip(candidates, assigned, rp.riderShipId);
            return pick == null ? null : findRiderMember(hostFleet, pick.id, "");
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Host side: show queued approval dialogs, apply decisions, drop requests from riders who left. */
    private void advanceJoinApprovalOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet) {
        Set<String> live = new LinkedHashSet<String>();
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && RiderProtocol.isRiderPeer(rp.riderOf)) live.add(rp.id);
        }
        approvals.dropDeparted(live);
        RiderApprovalQueue.Decision decision = approvals.takeDecision();
        String dPeer = decision.peerId;
        boolean dApproved = decision.approved;
        String dApprovedShips = decision.approvedShips;
        String dChosenShip = decision.chosenShip;
        if (dPeer != null && !dPeer.isEmpty()) {
            PendingJoinRequest p;
            synchronized (this) {
                p = approvals.resolve(dPeer, dApproved, dChosenShip);
            }
            activeApprovalDialog = null;
            activeApprovalPeer = "";
            MultiplayerSession.RemotePeer rp = findPeer(session, dPeer);
            if (p != null && rp != null) {
                if (dApproved) {
                    if (dApprovedShips != null && !dApprovedShips.isEmpty()) p.ships = dApprovedShips;
                    approveJoinRequestOnHost(sector, session, hostFleet, rp, p, false);
                } else {
                    declineJoinRequestOnHost(sector, session, rp, p);
                }
            }
        }

        if (activeApprovalDialog != null) {
            CampaignUIAPI ui = sector.getCampaignUI();
            boolean stillOpen = RiderApprovalQueue.isDialogOpen(ui, activeApprovalDialog);
            if (stillOpen && !live.contains(activeApprovalPeer)) {
                // The rider left while the approval dialog was open; close the stale dialog so it cannot
                // linger or block the next rider's approval request.
                ui.getCurrentInteractionDialog().dismiss();
                activeApprovalDialog = null;
                activeApprovalPeer = "";
                return;
            }
            if (!stillOpen) {
                if (!activeApprovalDialog.wasDecided()) {
                    synchronized (this) {
                        approvals.requeueUndecided(activeApprovalPeer);
                    }
                    log.info("Multiplayer: rider join approval dialog for " + activeApprovalPeer
                            + " closed without a decision, will ask again");
                }
                activeApprovalDialog = null;
                activeApprovalPeer = "";
            }
            return;
        }
        if (activeDisconnectDialog != null) return;
        String next = approvals.next();
        if (next == null) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (!RiderApprovalQueue.canShowDialog(sector, ui)) {
            approvals.requeueFirst(next);
            return;
        }
        PendingJoinRequest p;
        p = approvals.get(next);
        if (p == null) return;
        RiderHostApprovalDialogPlugin d = new RiderHostApprovalDialogPlugin(buildApprovalView(session, hostFleet, p));
        if (ui.showInteractionDialog(d, hostFleet)) {
            activeApprovalDialog = d;
            activeApprovalPeer = next;
            RiderProtocol.RiderJoinDecision waiting = new RiderProtocol.RiderJoinDecision();
            waiting.riderPeerId = next;
            waiting.status = RiderProtocol.JOIN_STATUS_WAITING;
            session.send(waiting.toMessage());
            log.info("Multiplayer: rider join approval dialog shown for " + next + " request=" + p.request
                    + " ship='" + d.getRequest().requestedShip + "'");
        } else {
            approvals.requeueFirst(next);
        }
    }

    private void approveJoinRequestOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet,
                                          MultiplayerSession.RemotePeer rp, PendingJoinRequest p, boolean autoApproved) {
        if (p.rejoinPath) {
            RiderProtocol.RiderRejoinChoice c = new RiderProtocol.RiderRejoinChoice();
            c.riderPeerId = rp.id;
            c.choice = p.request;
            c.ships = p.ships;
            synchronized (this) { approvedRejoinExecutions.add(rp.id); }
            executeRejoinChoiceOnHost(sector, session, hostFleet, rp, c, false);
            synchronized (this) { approvedRejoinExecutions.remove(rp.id); }
        } else {
            assignRiderShipOnHost(sector, session, hostFleet, rp);
        }
        String assigned;
        boolean joinedActive;
        synchronized (this) {
            assigned = hostRiderShips.get(rp.id);
            joinedActive = activeRiderPeers.contains(rp.id);
        }
        RiderProtocol.RiderJoinDecision dec = new RiderProtocol.RiderJoinDecision();
        dec.riderPeerId = rp.id;
        boolean assignedOk = (assigned != null && !assigned.isEmpty()) || joinedActive;
        dec.status = assignedOk ? RiderProtocol.JOIN_STATUS_APPROVED : RiderProtocol.JOIN_STATUS_DECLINED;
        session.send(dec.toMessage());
        log.info("Multiplayer: rider join request from " + rp.id + " approved by Host request=" + p.request
                + " assigned=" + (assigned == null ? "" : assigned)
                + " (fleet " + countFleetShips(hostFleet) + "/" + fleetShipCap() + ")");
    }

    private void declineJoinRequestOnHost(SectorAPI sector, MultiplayerSession session, MultiplayerSession.RemotePeer rp,
                                          PendingJoinRequest p) {
        approvals.decline(rp.id);
        RiderProtocol.RiderJoinDecision dec = new RiderProtocol.RiderJoinDecision();
        dec.riderPeerId = rp.id;
        dec.status = RiderProtocol.JOIN_STATUS_DECLINED;
        session.send(dec.toMessage());
        log.info("Multiplayer: rider join request from " + rp.id + " declined by Host request=" + p.request);
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        String note = "You declined " + RiderProtocol.riderDisplayName(rp.name) + "'s request to ride in your fleet.";
        MultiplayerChatUI.recordSystemNotice(note);
        if (ui != null) ui.addMessage("Multiplayer: " + note, Misc.getHighlightColor());
    }


    /**
     * Host side: safety net right before rider ships are added. If the fleet filled up between the approval
     * dialog and execution, shelve eligible Host ships so the incoming ships still fit under the cap.
     */
    private void makeRoomForRiderShipsOnHost(MultiplayerSession session, CampaignFleetAPI hostFleet,
                                             MultiplayerSession.RemotePeer rp, int incoming) {
        int need = RiderProtocol.shipsToShelve(countFleetShips(hostFleet), incoming, fleetShipCap());
        if (need <= 0) return;
        List<FleetMemberAPI> eligible = shelvableHostShips(session, hostFleet);
        int done = 0;
        for (FleetMemberAPI m : eligible) {
            if (done >= need) break;
            if (shelveHostShip(hostFleet, m, rp.id)) done++;
        }
        if (done < need) {
            log.info("Multiplayer: could not shelve enough Host ships for rider " + rp.id + " (needed " + need
                    + ", shelved " + done + "); ships that do not fit are not added");
        }
    }


    // ---- shelved ship backup in Host fleet memory, so a rider edit push can never lose a shelved ship

    static final String MEM_SHELVED_BACKUP = "$mp_riderShelvedBackup";
    /** Host side: live shelved ship objects, so a wiped stored ship is put back exactly (fit, captain, CR). */
    private final Map<String, FleetMemberAPI> shelvedLive = new LinkedHashMap<String, FleetMemberAPI>();

    @SuppressWarnings("unchecked")
    static LinkedHashMap<String, String> readShelvedBackup(CampaignFleetAPI hostFleet) {
        LinkedHashMap<String, String> out = new LinkedHashMap<String, String>();
        try {
            Object o = hostFleet.getMemoryWithoutUpdate().get(MEM_SHELVED_BACKUP);
            if (o instanceof Map) {
                for (Map.Entry<Object, Object> e : ((Map<Object, Object>) o).entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    static void writeShelvedBackup(CampaignFleetAPI hostFleet, Map<String, String> backup) {
        try {
            if (backup == null || backup.isEmpty()) hostFleet.getMemoryWithoutUpdate().unset(MEM_SHELVED_BACKUP);
            else hostFleet.getMemoryWithoutUpdate().set(MEM_SHELVED_BACKUP, new LinkedHashMap<String, String>(backup));
        } catch (RuntimeException ignored) {}
    }

    static void saveShelvedBackup(CampaignFleetAPI hostFleet, FleetMemberAPI m) {
        try {
            ShipDesign d = PlayerGoods.captureShipDesign(m);
            String hull = m.getHullId() == null ? "" : m.getHullId();
            String name = m.getShipName() == null ? "" : m.getShipName();
            String fit = d == null ? "" : d.encodeVariantField();
            LinkedHashMap<String, String> b = readShelvedBackup(hostFleet);
            b.put(m.getId(), hull + "\n" + name + "\n" + fit);
            writeShelvedBackup(hostFleet, b);
        } catch (RuntimeException ignored) {}
    }

    /**
     * Host side: called after a rider's shared fleet edit is applied on the Host. Any shelved ship that the
     * edit removed from storage (or moved back into the fleet while it is still shelved) is put back into
     * storage, rebuilt from the Host fleet memory backup if the stored ship itself is gone.
     */
    public void protectShelvedShipsOnHost(CampaignFleetAPI hostFleet) {
        if (hostFleet == null || hostFleet.getFleetData() == null) return;
        List<String> ids = readShelvedIds(hostFleet);
        if (ids.isEmpty()) return;
        try {
            CargoAPI cargo = hostFleet.getCargo();
            if (cargo == null) return;
            if (cargo.getMothballedShips() == null) {
                cargo.initMothballedShips(com.fs.starfarer.api.impl.campaign.ids.Factions.PLAYER);
            }
            com.fs.starfarer.api.campaign.FleetDataAPI store = cargo.getMothballedShips();
            if (store == null) return;
            LinkedHashMap<String, String> backup = readShelvedBackup(hostFleet);
            for (String id : ids) {
                FleetMemberAPI inStore = null;
                for (FleetMemberAPI m : store.getMembersListCopy()) {
                    if (m != null && id.equals(m.getId())) { inStore = m; break; }
                }
                FleetMemberAPI inFleet = null;
                for (FleetMemberAPI m : hostFleet.getFleetData().getMembersListCopy()) {
                    if (m != null && id.equals(m.getId())) { inFleet = m; break; }
                }
                if (inFleet != null && !inFleet.isFlagship()) {
                    hostFleet.getFleetData().removeFleetMember(inFleet);
                    if (inStore == null) store.addFleetMember(inFleet);
                    log.info("Multiplayer: shelved Host ship " + id + " was moved back into the fleet by a shared edit, returned to shelved storage");
                    continue;
                }
                if (inStore != null) continue;
                FleetMemberAPI live = shelvedLive.get(id);
                if (live != null) {
                    store.addFleetMember(live);
                    log.info("Multiplayer: shelved Host ship " + id + " was removed by a shared fleet edit, returned to shelved storage");
                    continue;
                }
                String rec = backup.get(id);
                if (rec == null) {
                    log.warn("Multiplayer: shelved Host ship " + id + " is missing from storage and has no backup");
                    continue;
                }
                String[] parts = rec.split("\\n", -1);
                String hull = parts.length > 0 ? parts[0] : "";
                String name = parts.length > 1 ? parts[1] : "";
                String fit = parts.length > 2 ? parts[2] : "";
                ShipDesign d = ShipDesign.decodeVariantField(fit, hull, name);
                d.shipId = id;
                FleetMemberAPI rebuilt = PlayerGoods.createShipFromDesign(d);
                if (rebuilt == null) continue;
                rebuilt.setId(id);
                store.addFleetMember(rebuilt);
                log.info("Multiplayer: shelved Host ship " + id + " '" + name + "' was removed by a shared fleet edit, restored to shelved storage from backup");
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: protecting shelved Host ships failed", e);
        }
    }

    // ---- shelving storage: shelved Host ships live in the fleet cargo's stored-ships list, ids kept in fleet memory

    @SuppressWarnings("unchecked")
    static List<String> readShelvedIds(CampaignFleetAPI hostFleet) {
        List<String> out = new ArrayList<String>();
        try {
            Object o = hostFleet.getMemoryWithoutUpdate().get(RiderProtocol.MEM_SHELVED_SHIPS);
            if (o instanceof List) {
                for (Object x : (List<Object>) o) if (x != null) out.add(String.valueOf(x));
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    static void writeShelvedIds(CampaignFleetAPI hostFleet, List<String> ids) {
        try {
            if (ids == null || ids.isEmpty()) hostFleet.getMemoryWithoutUpdate().unset(RiderProtocol.MEM_SHELVED_SHIPS);
            else hostFleet.getMemoryWithoutUpdate().set(RiderProtocol.MEM_SHELVED_SHIPS, new ArrayList<String>(ids));
        } catch (RuntimeException ignored) {}
    }

    private boolean shelveHostShip(CampaignFleetAPI hostFleet, FleetMemberAPI m, String forRider) {
        if (hostFleet == null || m == null) return false;
        try {
            CargoAPI cargo = hostFleet.getCargo();
            if (cargo == null) return false;
            if (cargo.getMothballedShips() == null) {
                cargo.initMothballedShips(com.fs.starfarer.api.impl.campaign.ids.Factions.PLAYER);
            }
            com.fs.starfarer.api.campaign.FleetDataAPI store = cargo.getMothballedShips();
            if (store == null) return false;
            String name = safeName(m);
            hostFleet.getFleetData().removeFleetMember(m);
            store.addFleetMember(m);
            List<String> ids = readShelvedIds(hostFleet);
            if (!ids.contains(m.getId())) ids.add(m.getId());
            writeShelvedIds(hostFleet, ids);
            saveShelvedBackup(hostFleet, m);
            shelvedLive.put(m.getId(), m);
            log.info("Multiplayer: shelved Host ship " + m.getId() + " '" + name + "' to make room for rider " + forRider
                    + " (fleet " + countFleetShips(hostFleet) + "/" + fleetShipCap() + ", shelved total " + ids.size() + ")");
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to shelve Host ship " + m.getId(), e);
            return false;
        }
    }

    /** Pure: plain-English notice shown when legacy shelved ships from an older save are restored. */
    public static String formatLegacyShelvedRestoreNotice(List<String> restoredNames) {
        if (restoredNames == null || restoredNames.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("Restored ").append(restoredNames.size())
          .append(restoredNames.size() == 1 ? " legacy shelved ship to your fleet: " : " legacy shelved ships to your fleet: ");
        for (int i = 0; i < restoredNames.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(restoredNames.get(i));
        }
        sb.append(".");
        return sb.toString();
    }

    /**
     * One-time legacy restore: if an older save still carries MEM_SHELVED_SHIPS, move all of those
     * ships back into the Host's fleet immediately, clear MEM_SHELVED_SHIPS, and post a clear notice.
     * Custom ship shelving is retired and no new ships are ever shelved.
     */
    private void restoreShelvedShipsOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet) {
        List<String> ids = readShelvedIds(hostFleet);
        if (ids.isEmpty()) return;
        CargoAPI cargo = hostFleet.getCargo();
        com.fs.starfarer.api.campaign.FleetDataAPI store = cargo == null ? null : cargo.getMothballedShips();
        List<String> restoredNames = new ArrayList<String>();
        for (String id : new ArrayList<String>(ids)) {
            FleetMemberAPI found = null;
            if (store != null) {
                for (FleetMemberAPI m : store.getMembersListCopy()) {
                    if (m != null && id.equals(m.getId())) { found = m; break; }
                }
            }
            if (found != null) {
                String name = safeName(found);
                store.removeFleetMember(found);
                hostFleet.getFleetData().addFleetMember(found);
                restoredNames.add(name);
                log.info("Multiplayer: restored legacy shelved Host ship " + id + " '" + name + "'");
            }
        }
        writeShelvedIds(hostFleet, new ArrayList<String>());
        if (!restoredNames.isEmpty()) {
            String notice = formatLegacyShelvedRestoreNotice(restoredNames);
            MultiplayerChatUI.recordSystemNotice(notice);
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null) ui.addMessage(notice, Misc.getPositiveHighlightColor());
        }
    }

    /** Guest side: handle the Host's approval decision. */
    private void receiveJoinDecisionOnGuest(SectorAPI sector, MultiplayerSession session, MultiplayerMessage m) {
        RiderProtocol.RiderJoinDecision d = RiderProtocol.RiderJoinDecision.fromMessage(m);
        String me = session.localPeerId();
        if (!d.riderPeerId.isEmpty() && me != null && !me.isEmpty() && !d.riderPeerId.equals(me)) return;
        if (d.isWaiting()) {
            guestWaitingForApproval = true;
            log.info("Multiplayer: rider join request is waiting for the Host's approval");
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null) ui.addMessage("Multiplayer: Waiting for the Host to approve your request to ride in their fleet.",
                    Misc.getHighlightColor());
            return;
        }
        guestWaitingForApproval = false;
        if (d.isApproved()) {
            log.info("Multiplayer: Host approved rider join request");
            return;
        }
        guestDeclinedPending = true;
        log.info("Multiplayer: Host declined rider join request, offering ship options again");
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        if (ui != null) {
            MultiplayerChatUI.recordSystemNotice(RiderProtocol.declinedNotice());
            ui.addMessage("Multiplayer: " + RiderProtocol.declinedNotice(), Misc.getNegativeHighlightColor());
        }
    }

    /** Guest side: after a decline, show the ship options again so the rider can pick another option. */
    private void maybeShowDeclinedChoiceOnGuest(SectorAPI sector, MultiplayerSession session) {
        if (!guestDeclinedPending) return;
        if (activeRejoinChoiceDialog != null) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null || ui.isShowingMenu() || sector.getPlayerFleet() == null) return;
        InteractionDialogAPI open = ui.getCurrentInteractionDialog();
        if (open != null) {
            if (open.getPlugin() instanceof GuestFleetSetupDialogPlugin) {
                open.dismiss();
                if (ui.getCurrentInteractionDialog() != null) return;
            } else {
                return;
            }
        }
        RiderRejoinChoiceDialogPlugin d = new RiderRejoinChoiceDialogPlugin(session.getRiderRejoinStatus(), true);
        if (ui.showInteractionDialog(d, sector.getPlayerFleet())) {
            guestDeclinedPending = false;
            activeRejoinChoiceDialog = d;
            rejoinChoiceOffered = true;
            log.info("Multiplayer: rider ship options shown again after the Host declined");
        }
    }

    // ------------------------------------------------------------------ 1.1.0 pre-download rider approval

    /** Host side: timeout before an unjoined pre-approved rider entry is automatically cleared. */
    public static final long PRE_APPROVED_RIDER_TIMEOUT_MS = 120_000L;
    /** Host side: nodeIds the Host approved before the save download -> approval timestamp (ms). */
    private final Map<String, Long> preApprovedRiderNodeIds = new LinkedHashMap<String, Long>();
    private volatile List<MultiplayerHelperClient.PendingRiderApproval> preDownloadLatest = null;
    private volatile Set<String> preDownloadConnectedNodes = null;
    private volatile boolean preDownloadPollInFlight = false;
    private long preDownloadLastPollMs = 0L;
    private RiderHostApprovalDialogPlugin activePreDownloadDialog = null;
    private MultiplayerHelperClient.PendingRiderApproval activePreDownloadRequest = null;
    static final long PRE_DOWNLOAD_POLL_INTERVAL_MS = 1000L;

    /** Pure: true when this rider nodeId was already approved before downloading the save and has not expired. */
    public synchronized boolean isPreApprovedRiderNode(String nodeId) {
        return isPreApprovedRiderNode(nodeId, System.currentTimeMillis());
    }

    public synchronized boolean isPreApprovedRiderNode(String nodeId, long nowMs) {
        if (nodeId == null) return false;
        String id = nodeId.trim();
        if (id.isEmpty()) return false;
        Long ts = preApprovedRiderNodeIds.get(id);
        if (ts == null) return false;
        if (nowMs - ts.longValue() >= PRE_APPROVED_RIDER_TIMEOUT_MS) {
            preApprovedRiderNodeIds.remove(id);
            return false;
        }
        return true;
    }

    public synchronized void rememberPreApprovedRiderNode(String nodeId) {
        rememberPreApprovedRiderNode(nodeId, System.currentTimeMillis());
    }

    public synchronized void rememberPreApprovedRiderNode(String nodeId, long nowMs) {
        if (nodeId != null && !nodeId.trim().isEmpty()) {
            preApprovedRiderNodeIds.put(nodeId.trim(), Long.valueOf(nowMs));
        }
    }

    public synchronized void clearPreApprovedRiderNode(String nodeId) {
        if (nodeId != null && !nodeId.trim().isEmpty()) {
            preApprovedRiderNodeIds.remove(nodeId.trim());
        }
    }

    /**
     * Pure: clears any pre-approved rider whose helper tunnel disconnected before completing join
     * OR who timed out without completing HELLO join. Returns the number of entries cleared.
     */
    public synchronized int prunePreApprovedRiders(long nowMs, Set<String> liveHelperNodeIds, Set<String> greetedSessionNodeIds) {
        if (preApprovedRiderNodeIds.isEmpty()) return 0;
        int removed = 0;
        java.util.Iterator<Map.Entry<String, Long>> it = preApprovedRiderNodeIds.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            String node = e.getKey();
            long approvedAt = e.getValue() == null ? 0L : e.getValue().longValue();
            boolean greeted = greetedSessionNodeIds != null && greetedSessionNodeIds.contains(node);
            if (greeted) continue;
            boolean timedOut = nowMs - approvedAt >= PRE_APPROVED_RIDER_TIMEOUT_MS;
            boolean disconnected = liveHelperNodeIds != null && !liveHelperNodeIds.contains(node);
            if (timedOut || disconnected) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    /** Host side, campaign frame: poll riders waiting for approval before the save download and ask the Host. */
    public void pollPreDownloadRiderApprovals(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null || !session.isHostSide()) return;
        if (!HostNewGameFlow.isHostingRoom() && !session.isHosting()) return;
        long now = System.currentTimeMillis();
        if (!preDownloadPollInFlight && now - preDownloadLastPollMs >= PRE_DOWNLOAD_POLL_INTERVAL_MS) {
            preDownloadLastPollMs = now;
            preDownloadPollInFlight = true;
            MultiplayerHelperClient.fetchPendingRiderApprovalsAsync(new MultiplayerHelperClient.PendingApprovalsWithNodesCallback() {
                public void done(boolean ok, List<MultiplayerHelperClient.PendingRiderApproval> pending, Set<String> connectedNodeIds) {
                    if (ok) {
                        preDownloadLatest = pending;
                        preDownloadConnectedNodes = connectedNodeIds;
                    }
                    preDownloadPollInFlight = false;
                }
            });
        }
        List<MultiplayerHelperClient.PendingRiderApproval> latest = preDownloadLatest;
        Set<String> liveNodes = preDownloadConnectedNodes;
        if (latest != null) {
            preDownloadLatest = null;
            preDownloadConnectedNodes = null;
            Set<String> greeted = new LinkedHashSet<String>();
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp != null && rp.nodeId != null && !rp.nodeId.isEmpty()) greeted.add(rp.nodeId);
            }
            synchronized (this) {
                approvals.updatePreDownload(latest, activePreDownloadRequest);
                prunePreApprovedRiders(now, liveNodes, greeted);
            }
        } else {
            // Even between helper polls, expire any timed-out unjoined pre-approved riders.
            synchronized (this) {
                prunePreApprovedRiders(now, null, null);
            }
        }

        RiderApprovalQueue.Decision preDecision = approvals.takePreDownloadDecision();
        String dNode = preDecision.peerId;
        boolean dAllow = preDecision.approved;
        if (dNode != null && !dNode.isEmpty()) {
            if (dAllow) rememberPreApprovedRiderNode(dNode);
            MultiplayerHelperClient.sendRiderApprovalDecisionAsync(dNode, dAllow);
            log.info("Multiplayer: host " + (dAllow ? "approved" : "declined") + " a rider before the save download");
            activePreDownloadDialog = null;
            activePreDownloadRequest = null;
        }

        CampaignUIAPI ui = sector.getCampaignUI();
        if (activePreDownloadDialog != null) {
            if (!RiderApprovalQueue.isDialogOpen(ui, activePreDownloadDialog)) {
                if (!activePreDownloadDialog.wasDecided() && activePreDownloadRequest != null) {
                    synchronized (this) { approvals.requeuePreDownload(activePreDownloadRequest); }
                }
                activePreDownloadDialog = null;
                activePreDownloadRequest = null;
            }
            return;
        }
        if (activeApprovalDialog != null || activeDisconnectDialog != null) return;
        MultiplayerHelperClient.PendingRiderApproval next;
        next = approvals.nextPreDownload();
        if (next == null) return;
        if (!RiderApprovalQueue.canShowDialog(sector, ui)) {
            approvals.requeuePreDownload(next);
            return;
        }
        RiderHostApprovalDialogPlugin.Request v = new RiderHostApprovalDialogPlugin.Request();
        v.peerId = PRE_DOWNLOAD_PREFIX + next.nodeId;
        v.riderName = next.playerName;
        v.requestedShip = "";
        RiderHostApprovalDialogPlugin d = new RiderHostApprovalDialogPlugin(v);
        if (ui.showInteractionDialog(d, sector.getPlayerFleet())) {
            activePreDownloadDialog = d;
            activePreDownloadRequest = next;
            log.info("Multiplayer: rider approval dialog shown before save download for '"
                    + RiderProtocol.riderDisplayName(next.playerName) + "'");
        } else {
            approvals.requeuePreDownload(next);
        }
    }

    static final String PRE_DOWNLOAD_PREFIX = "predownload:";

    synchronized void onPreDownloadApprovalDecision(String nodeId, boolean allow) {
        approvals.recordPreDownloadDecision(nodeId, allow);
    }
}
