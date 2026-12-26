package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol.DisconnectChoice;
import com.makethefuture.multiplayer.net.RiderProtocol.ResourceBreakdown;
import com.makethefuture.multiplayer.net.RiderProtocol.RiderAssignment;
import com.makethefuture.multiplayer.net.RiderProtocol.RiderCombatResult;
import com.makethefuture.multiplayer.net.RiderProtocol.RiderRefit;
import com.makethefuture.multiplayer.net.RiderProtocol.ShipCandidate;
import com.makethefuture.multiplayer.net.TradeProtocol.ShipDesign;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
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
    /**
     * Host side: departed rider peerId -> stable owner key, kept from the disconnect event until the
     * Host answers the disconnect prompt (the PeerConn and its nodeId are gone by then).
     */
    private final Map<String, String> departedRiderOwnerKeys = new LinkedHashMap<String, String>();
    /** Host side: pending disconnect prompts awaiting a free campaign UI moment. */
    private final List<ResourceBreakdown> pendingDisconnectPrompts = new ArrayList<ResourceBreakdown>();
    private RiderDisconnectDialogPlugin activeDisconnectDialog = null;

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

    public synchronized boolean isLocalAssignmentApplied() {
        return localAssignmentApplied;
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
        localRiderOf = "";
        localRiderShipId = "";
        localRiderShipName = "";
        localRiderLastFit = "";
        localRiderHullId = "";
        localAssignmentApplied = false;
        hostRiderShips.clear();
        departedRiderOwnerKeys.clear();
        activeDisconnectDialog = null;
    }

    public synchronized void reset() {
        onDisconnect();
        pendingDisconnectPrompts.clear();
    }

    public void beforeSave() {
        // Host's real FleetMemberAPI keeps its "$mp_riderOwner=<ownerKey>" tag in the save.
    }

    public void afterSave() {}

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
            }
        } catch (RuntimeException ignored) {}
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

        if (session.isHostSide()) {
            advanceHost(sector, session);
        } else if (session.isLinked()) {
            advanceGuest(sector, session, partnerRegistry);
        } else if (localRiderActive) {
            onDisconnect();
        }
    }

    private void advanceHost(SectorAPI sector, MultiplayerSession session) {
        CampaignFleetAPI hostFleet = sector.getPlayerFleet();
        if (hostFleet == null) return;

        // 1. Assign a real ship in Host's fleet to any newly linked rider peer.
        if (session.isLinked()) {
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp == null || !RiderProtocol.isRiderPeer(rp.riderOf)) continue;
                String existingId;
                synchronized (this) {
                    existingId = hostRiderShips.get(rp.id);
                }
                if (existingId == null || existingId.isEmpty()
                        || findRiderMember(hostFleet, existingId, ownerKeyForPeer(session, rp)) == null) {
                    assignRiderShipOnHost(sector, session, hostFleet, rp);
                }
            }
        }

        // 2. Drain rider disconnect events from MultiplayerSession and queue Host disconnect prompts.
        List<MultiplayerSession.DisconnectedRider> disconnected = session.drainDisconnectedRiders();
        for (MultiplayerSession.DisconnectedRider dr : disconnected) {
            if (dr == null) continue;
            String shipId = dr.shipId;
            synchronized (this) {
                String mapped = hostRiderShips.remove(dr.peerId);
                if ((shipId == null || shipId.isEmpty()) && mapped != null) shipId = mapped;
            }
            String ownerKey = dr.ownerKey();
            synchronized (this) {
                if (dr.peerId != null && !dr.peerId.isEmpty()) departedRiderOwnerKeys.put(dr.peerId, ownerKey);
            }
            FleetMemberAPI member = findRiderMember(hostFleet, shipId, ownerKey);
            if (member == null && !ownerKey.equals(dr.peerId)) {
                // Saves written before owner keys used nodeId tagged the ship with the session peerId.
                member = findRiderMember(hostFleet, shipId, dr.peerId);
            }
            if (member != null) {
                ResourceBreakdown b = buildResourceBreakdown(hostFleet, member, dr.peerId, dr.name);
                synchronized (this) {
                    pendingDisconnectPrompts.add(b);
                }
            }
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
                if (ui != null && !ui.isShowingDialog() && !ui.isShowingMenu() && !sector.isInNewGameAdvance()) {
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

    private void assignRiderShipOnHost(SectorAPI sector, MultiplayerSession session,
                                       CampaignFleetAPI hostFleet, MultiplayerSession.RemotePeer rp) {
        try {
            List<FleetMemberAPI> members = hostFleet.getFleetData().getMembersListCopy();
            if (members == null || members.isEmpty()) return;

            // Check if a ship in the save is already tagged for this rider (stable owner key).
            String ownerKey = ownerKeyForPeer(session, rp);
            FleetMemberAPI chosen = findRiderMember(hostFleet, rp.riderShipId, ownerKey);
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

            // If Host has only a single flagship (or all non-flagships are taken), clone a light escort
            // copy into Host's fleet so Host never loses their flagship.
            if (chosen == null) {
                FleetMemberAPI template = members.get(0);
                ShipDesign d = PlayerGoods.captureShipDesign(template);
                d.shipId = "";
                String riderLabel = (rp.name == null || rp.name.trim().isEmpty()) ? "Co-Pilot" : rp.name.trim();
                String hullName = template.getHullSpec() == null ? "Escort" : template.getHullSpec().getHullName();
                d.customName = riderLabel + "'s " + hullName;
                chosen = PlayerGoods.createShipFromDesign(d);
                if (chosen != null) {
                    hostFleet.getFleetData().addFleetMember(chosen);
                }
            }
            if (chosen == null) return;

            tagRiderOwner(hostFleet, chosen, ownerKey);
            synchronized (this) {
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
            assign.cr = chosen.getRepairTracker() == null ? 0.7f : chosen.getRepairTracker().getCR();
            session.send(assign.toMessage());

            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                MultiplayerChatUI.recordSystemNotice(rp.name + " is riding in your fleet aboard " + assign.shipName + ".");
                ui.addMessage("Multiplayer: " + rp.name + " is riding in your fleet aboard " + assign.shipName + ".",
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
     *   - KEEP: clears ownership tag so Host flies/uses it normally
     *   - KEEP_MOTHBALL: clears ownership tag and mothballs the ship
     *   - REMOVE: clears ownership tag and removes the ship from Host's fleet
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
        if (member == null) return false;

        String name = member.getShipName() == null ? "Rider Ship" : member.getShipName();
        // Existing behavior: every choice (Keep, Keep & Mothball, Remove) clears the ownership tag.
        clearRiderOwner(hostFleet, member);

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
        if (!isLocalRider()) return;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null) return;

        // 1. Keep zero-upkeep, invisible, non-colliding modifiers applied to Guest's 1-ship rider fleet.
        applyLocalRiderModifiers(pf);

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
                pf.clearAssignments();
                pf.setLocation(hostStandIn.getLocation().x, hostStandIn.getLocation().y);
                pf.setVelocity(0f, 0f);
                pf.setFacing(hostStandIn.getFacing());
                pf.setMoveDestination(hostStandIn.getLocation().x, hostStandIn.getLocation().y);
            } catch (RuntimeException ignored) {}
        } else if (pf.getLocation() != null) {
            // Never let a rider guest drift or steer while waiting for the first Host FLEET_STATE.
            try {
                pf.clearAssignments();
                pf.setVelocity(0f, 0f);
                pf.setMoveDestination(pf.getLocation().x, pf.getLocation().y);
            } catch (RuntimeException ignored) {}
        }

        // 3. Enforce ship-ownership isolation & detect refit changes on the guest's assigned rider ship.
        long now = System.currentTimeMillis();
        if (localAssignmentApplied && now - lastRefitCheckMs >= 400L) {
            lastRefitCheckMs = now;
            enforceGuestOwnershipAndSyncRefit(pf, session);
        }
    }

    private void applyLocalRiderModifiers(CampaignFleetAPI pf) {
        try {
            pf.setHidden(true);
            pf.setTransponderOn(false);
            pf.setNoAutoDespawn(true);
            if (pf.getMemoryWithoutUpdate() != null) {
                pf.getMemoryWithoutUpdate().set(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, true);
                pf.getMemoryWithoutUpdate().set(MemFlags.MEMORY_KEY_MAKE_ALLOW_DISENGAGE, true);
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

    private void clearLocalRiderModifiers(SectorAPI sector) {
        try {
            CampaignFleetAPI pf = sector == null ? null : sector.getPlayerFleet();
            if (pf == null) return;
            pf.setHidden(false);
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

            if (hostLoc != null && pf.getContainingLocation() != hostLoc) {
                LocationAPI cur = pf.getContainingLocation();
                if (cur != null) cur.removeEntity(pf);
                hostLoc.addEntity(pf);
                sector.setCurrentLocation(hostLoc);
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
            List<FleetMemberAPI> extras = new ArrayList<FleetMemberAPI>();
            for (FleetMemberAPI m : members) {
                if (m == null || m.isFighterWing()) continue;
                if (RiderProtocol.canGuestModifyShip(true, myShipId, m.getId())) {
                    riderShip = m;
                } else {
                    extras.add(m);
                }
            }
            // Enforce single-ship isolation: never allow non-rider ships to accumulate in the rider fleet.
            for (FleetMemberAPI extra : extras) {
                pf.getFleetData().removeFleetMember(extra);
            }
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
            float cr = m.getRepairTracker() == null ? 0.7f : m.getRepairTracker().getCR();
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
        }
    }

    private void applyAssignmentOnGuest(SectorAPI sector, RiderAssignment a) {
        if (a == null || a.shipId.isEmpty()) return;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null) return;
        try {
            ShipDesign d = ShipDesign.decodeVariantField(a.fit, a.hullId, a.shipName);
            d.shipId = a.shipId;
            FleetMemberAPI ship = PlayerGoods.createShipFromDesign(d);
            if (ship == null) return;
            ship.setId(a.shipId);
            if (ship.getStatus() != null) ship.getStatus().setHullFraction(a.hullFrac);
            if (ship.getRepairTracker() != null) ship.getRepairTracker().setCR(a.cr);

            // Replace Guest's local fleet with ONLY their single assigned rider ship.
            for (FleetMemberAPI old : new ArrayList<FleetMemberAPI>(pf.getFleetData().getMembersListCopy())) {
                pf.getFleetData().removeFleetMember(old);
            }
            pf.getFleetData().addFleetMember(ship);
            ship.setFlagship(true);

            synchronized (this) {
                localRiderActive = true;
                localRiderOf = a.hostPeerId.isEmpty() ? MultiplayerSession.HOST_PEER_ID : a.hostPeerId;
                localRiderShipId = a.shipId;
                localRiderShipName = ship.getShipName() == null ? a.shipName : ship.getShipName();
                localRiderHullId = a.hullId;
                localRiderLastFit = PlayerGoods.captureShipDesign(ship).encodeVariantField();
                localAssignmentApplied = true;
            }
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
}
