package com.makethefuture.multiplayer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.Global;
import com.makethefuture.multiplayer.net.RiderProtocol;

/** Host-side pending rider approvals, both before the save download and during the campaign. */
final class RiderApprovalQueue {
    private static final Logger log = Global.getLogger(RiderFleetController.class);
    private final Object lock;
    private final Map<String, RiderFleetController.PendingJoinRequest> pendingJoinRequests =
            new LinkedHashMap<String, RiderFleetController.PendingJoinRequest>();
    /** Riders the Host declined, held until they send a new choice. */
    private final Set<String> declinedJoinPeers = new LinkedHashSet<String>();
    private final List<String> approvalQueue = new ArrayList<String>();
    private final Map<String, String> hostChosenAssignShipByPeer = new LinkedHashMap<String, String>();
    private final ArrayDeque<MultiplayerHelperClient.PendingRiderApproval> preDownloadQueue =
            new ArrayDeque<MultiplayerHelperClient.PendingRiderApproval>();

    private final DecisionSlot campaignDecision = new DecisionSlot();
    private final DecisionSlot preDownloadDecision = new DecisionSlot();

    private static final class DecisionSlot {
        String id = "";
        boolean approved = false;
        String chosenShip = "";
        String approvedShips = "";

        void record(String id, boolean approved, String chosenShip, String approvedShips) {
            this.id = id == null ? "" : id;
            this.approved = approved;
            this.chosenShip = chosenShip == null ? "" : chosenShip.trim();
            this.approvedShips = approvedShips == null ? "" : approvedShips;
        }

        Decision take() {
            Decision d = new Decision(id, approved, chosenShip, approvedShips);
            id = "";
            chosenShip = "";
            approvedShips = "";
            return d;
        }
    }

    static final class Decision {
        final String peerId;
        final boolean approved;
        final String chosenShip;
        final String approvedShips;

        Decision(String peerId, boolean approved, String chosenShip, String approvedShips) {
            this.peerId = peerId;
            this.approved = approved;
            this.chosenShip = chosenShip;
            this.approvedShips = approvedShips == null ? "" : approvedShips;
        }
    }

    RiderApprovalQueue(Object lock) {
        this.lock = lock;
    }

    /** True when the given approval dialog plugin is still the active interaction dialog. */
    static boolean isDialogOpen(CampaignUIAPI ui, RiderHostApprovalDialogPlugin active) {
        if (ui == null || active == null) return false;
        InteractionDialogAPI cur = ui.getCurrentInteractionDialog();
        return cur != null && cur.getPlugin() == active;
    }

    /**
     * True when the campaign UI is free to open an approval interaction dialog.
     * Vanilla help pop-ups set isShowingDialog() without an interaction dialog; only a real
     * interaction dialog, a menu, or new-game advance holds the approval dialog back.
     */
    static boolean canShowDialog(SectorAPI sector, CampaignUIAPI ui) {
        return sector != null && ui != null
                && ui.getCurrentInteractionDialog() == null
                && !ui.isShowingMenu()
                && !sector.isInNewGameAdvance();
    }

    boolean isWaiting(String peerId) {
        synchronized (lock) {
            return pendingJoinRequests.containsKey(peerId) || declinedJoinPeers.contains(peerId);
        }
    }

    boolean enqueue(String peerId, String name, String request, String ships, boolean rejoinPath) {
        synchronized (lock) {
            if (pendingJoinRequests.containsKey(peerId)) return false;
            RiderFleetController.PendingJoinRequest p = new RiderFleetController.PendingJoinRequest();
            p.peerId = peerId;
            p.riderName = name == null ? "" : name;
            p.request = request == null || request.isEmpty() ? RiderProtocol.JOIN_REQUEST_FIRST : request;
            p.ships = ships == null ? "" : ships;
            p.rejoinPath = rejoinPath;
            pendingJoinRequests.put(peerId, p);
            approvalQueue.add(peerId);
            declinedJoinPeers.remove(peerId);
            return true;
        }
    }

    RiderFleetController.PendingJoinRequest take(String peerId) {
        synchronized (lock) {
            RiderFleetController.PendingJoinRequest p = pendingJoinRequests.remove(peerId);
            approvalQueue.remove(peerId);
            return p;
        }
    }

    RiderFleetController.PendingJoinRequest get(String peerId) {
        synchronized (lock) { return pendingJoinRequests.get(peerId); }
    }

    void recordDecision(String peerId, boolean approved, String chosenShipId, String approvedShips) {
        synchronized (lock) {
            campaignDecision.record(peerId, approved, chosenShipId, approvedShips);
        }
    }

    Decision takeDecision() {
        synchronized (lock) {
            return campaignDecision.take();
        }
    }

    void recordPreDownloadDecision(String nodeId, boolean allow) {
        synchronized (lock) {
            preDownloadDecision.record(nodeId, allow, "", "");
        }
    }

    Decision takePreDownloadDecision() {
        synchronized (lock) {
            return preDownloadDecision.take();
        }
    }

    RiderFleetController.PendingJoinRequest resolve(String peerId, boolean approved, String chosenShip) {
        synchronized (lock) {
            RiderFleetController.PendingJoinRequest p = take(peerId);
            if (approved && chosenShip != null && !chosenShip.isEmpty()) {
                hostChosenAssignShipByPeer.put(peerId, chosenShip);
            } else {
                hostChosenAssignShipByPeer.remove(peerId);
            }
            return p;
        }
    }

    String takeChosenShip(String peerId) {
        synchronized (lock) { return hostChosenAssignShipByPeer.remove(peerId); }
    }

    void decline(String peerId) {
        synchronized (lock) { declinedJoinPeers.add(peerId); }
    }

    boolean clearDeclined(String peerId) {
        synchronized (lock) { return declinedJoinPeers.remove(peerId); }
    }

    /** Requests expire when their rider leaves before the Host decides. */
    void dropDeparted(Set<String> live) {
        synchronized (lock) {
            for (String gone : new ArrayList<String>(pendingJoinRequests.keySet())) {
                if (!live.contains(gone)) {
                    pendingJoinRequests.remove(gone);
                    approvalQueue.remove(gone);
                    log.info("Multiplayer: rider join request from " + gone + " dropped (left before the Host decided)");
                }
            }
            declinedJoinPeers.retainAll(live);
        }
    }

    void requeueUndecided(String peerId) {
        synchronized (lock) {
            if (pendingJoinRequests.containsKey(peerId) && !approvalQueue.contains(peerId)) {
                approvalQueue.add(0, peerId);
            }
        }
    }

    void requeueFirst(String peerId) {
        synchronized (lock) { approvalQueue.add(0, peerId); }
    }

    String next() {
        synchronized (lock) {
            while (!approvalQueue.isEmpty()) {
                String id = approvalQueue.remove(0);
                if (pendingJoinRequests.containsKey(id)) return id;
            }
            return null;
        }
    }

    void updatePreDownload(List<MultiplayerHelperClient.PendingRiderApproval> latest,
                           MultiplayerHelperClient.PendingRiderApproval active) {
        synchronized (lock) {
            Set<String> stillPending = new LinkedHashSet<String>();
            for (MultiplayerHelperClient.PendingRiderApproval p : latest) stillPending.add(p.nodeId);
            java.util.Iterator<MultiplayerHelperClient.PendingRiderApproval> it = preDownloadQueue.iterator();
            while (it.hasNext()) {
                if (!stillPending.contains(it.next().nodeId)) it.remove();
            }
            for (MultiplayerHelperClient.PendingRiderApproval p : latest) {
                boolean queued = false;
                for (MultiplayerHelperClient.PendingRiderApproval q : preDownloadQueue) {
                    if (q.nodeId.equals(p.nodeId)) queued = true;
                }
                if (!queued && (active == null || !active.nodeId.equals(p.nodeId))) {
                    preDownloadQueue.add(p);
                }
            }
        }
    }

    void requeuePreDownload(MultiplayerHelperClient.PendingRiderApproval p) {
        synchronized (lock) { preDownloadQueue.addFirst(p); }
    }

    MultiplayerHelperClient.PendingRiderApproval nextPreDownload() {
        synchronized (lock) { return preDownloadQueue.poll(); }
    }
}
