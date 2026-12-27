package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.makethefuture.multiplayer.net.RiderProtocol;
import com.fs.starfarer.api.campaign.FleetMemberPickerListener;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Lean Host approval dialog for a player requesting to ride in the Host's fleet.
 * Uses Starsector's native {@link InteractionDialogAPI#showFleetMemberPickerDialog} both for
 * assigning a ship from the Host's fleet (single-select) and for two-step approval when a rider
 * brings ships from their own save (multi-select with canConfirmEmpty = true; selecting none declines).
 */
public final class RiderHostApprovalDialogPlugin implements InteractionDialogPlugin {
    public static final String OPT_APPROVE = "mp_rider_approve";
    public static final String OPT_CHOOSE_SHIP = "mp_rider_choose_ship";
    public static final String OPT_DECLINE = "mp_rider_decline";

    public static final String LABEL_APPROVE = "Approve";
    public static final String LABEL_CHOOSE_SHIP = "Assign a ship from my fleet";
    public static final String LABEL_DECLINE = "Decline";

    public static final String PICKER_TITLE_ASSIGN = "Assign a ship from your fleet";
    public static final String PICKER_TITLE_ALLOW_SHIPS =
            "Select the ships you want to allow into your fleet (selecting none declines the request)";

    /** Lightweight ship entry kept for headless/unit-test inspection. */
    public static final class ShipCandidate {
        public final String shipId;
        public final String label;
        public ShipCandidate(String shipId, String label) {
            this.shipId = shipId == null ? "" : shipId;
            this.label = label == null ? "" : label;
        }
    }

    /** Everything the dialog needs for one pending rider request. */
    public static final class Request {
        public String peerId = "";
        public String riderName = "";
        public String requestedShip = "";
        /** Serialized save-import fleet payload when the rider is bringing ships into the Host's fleet. */
        public String incomingShipsPayload = "";
        /** Eligible Host fleet ships that can be assigned (excluding flagship and other riders' ships). */
        public final List<FleetMemberAPI> assignMembers = new ArrayList<FleetMemberAPI>();
        /** Headless mirror of assignMembers for unit tests. */
        public final List<ShipCandidate> assignCandidates = new ArrayList<ShipCandidate>();

        public boolean hasIncomingShips() {
            return incomingShipsPayload != null && GuestFleetController.hasShips(incomingShipsPayload);
        }
    }

    /** Pure result of resolving the Host's two-step incoming-ship picker selection. */
    public static final class TwoStepResolution {
        public final boolean approved;
        public final String filteredPayload;
        public TwoStepResolution(boolean approved, String filteredPayload) {
            this.approved = approved;
            this.filteredPayload = filteredPayload == null ? "" : filteredPayload;
        }
    }

    private final Request request;
    private InteractionDialogAPI dialog;
    private boolean decided = false;
    private boolean approved = false;
    private boolean closed = false;
    private String chosenShipId = "";
    private String approvedShipsPayload = "";

    public RiderHostApprovalDialogPlugin(Request request) {
        this.request = request == null ? new Request() : request;
    }

    public Request getRequest() { return request; }
    public boolean wasDecided() { return decided; }
    public boolean isApproved() { return approved; }
    public boolean isClosed() { return closed || decided; }
    public String getChosenShipId() { return chosenShipId; }
    public String getApprovedShipsPayload() { return approvedShipsPayload; }

    /** Pure: filters Host fleet members eligible for rider assignment (no fighters, no flagship, no other riders' ships). */
    public static List<FleetMemberAPI> filterEligibleAssignMembers(List<FleetMemberAPI> all, Set<String> otherRiderShipIds) {
        List<FleetMemberAPI> out = new ArrayList<FleetMemberAPI>();
        if (all == null) return out;
        for (FleetMemberAPI m : all) {
            if (m == null || m.isFighterWing() || m.isFlagship()) continue;
            String id = m.getId();
            if (id == null || id.isEmpty()) continue;
            if (otherRiderShipIds != null && otherRiderShipIds.contains(id)) continue;
            out.add(m);
        }
        return out;
    }

    /** Pure: resolves the Host's two-step ship picker confirmation (0 ships selected declines the request). */
    public static TwoStepResolution resolveTwoStepSelection(String rawFleet, List<Integer> selectedIndices) {
        if (selectedIndices == null || selectedIndices.isEmpty()) {
            return new TwoStepResolution(false, "");
        }
        String filtered = GuestFleetController.filterSerializedFleet(rawFleet, selectedIndices);
        if (filtered.isEmpty()) {
            return new TwoStepResolution(false, "");
        }
        return new TwoStepResolution(true, filtered);
    }

    /** Pure: lean 1-line dialog heading. */
    public static String headingText(String riderName, boolean bringingShips) {
        String who = RiderProtocol.riderDisplayName(riderName);
        return bringingShips
                ? (who + " wants to join and add ship(s) to your fleet")
                : (who + " wants to join your fleet");
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        showMain();
    }

    private void showMain() {
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();

        boolean bringingShips = request.hasIncomingShips();
        text.addParagraph(headingText(request.riderName, bringingShips), Misc.getHighlightColor());
        if (!bringingShips && request.requestedShip != null && !request.requestedShip.isEmpty()) {
            text.addParagraph("Requested: " + request.requestedShip + " | Co-pilots share fleet management and combat controls.", Misc.getGrayColor());
        } else {
            text.addParagraph("Co-pilots share fleet management and combat controls.", Misc.getGrayColor());
        }

        opts.addOption(LABEL_APPROVE, OPT_APPROVE, Misc.getPositiveHighlightColor(),
                bringingShips
                        ? "Choose which of their ships to allow into your fleet."
                        : "Approve and let " + RiderProtocol.riderDisplayName(request.riderName) + " ride in your fleet.");
        if (!request.assignMembers.isEmpty() || !request.assignCandidates.isEmpty()) {
            opts.addOption(LABEL_CHOOSE_SHIP, OPT_CHOOSE_SHIP, Misc.getHighlightColor(),
                    "Pick a ship from your fleet for " + RiderProtocol.riderDisplayName(request.riderName) + " to pilot.");
        }
        opts.addOption(LABEL_DECLINE, OPT_DECLINE, Misc.getNegativeHighlightColor(),
                "Decline this request.");
    }

    private void showAssignShipPicker() {
        if (dialog == null || request.assignMembers.isEmpty()) {
            showMain();
            return;
        }
        dialog.showFleetMemberPickerDialog(
                PICKER_TITLE_ASSIGN, "Assign", "Cancel",
                3, 7, 58f, false, false,
                new ArrayList<FleetMemberAPI>(request.assignMembers),
                new FleetMemberPickerListener() {
                    @Override public void pickedFleetMembers(List<FleetMemberAPI> members) {
                        if (members == null || members.isEmpty() || members.get(0) == null) {
                            showMain();
                            return;
                        }
                        chosenShipId = members.get(0).getId() == null ? "" : members.get(0).getId();
                        decided = true;
                        approved = true;
                        reportDecision(request.peerId, true, chosenShipId, "");
                        if (dialog != null) dialog.dismiss();
                    }
                    @Override public void cancelledFleetMemberPicking() {
                        showMain();
                    }
                });
    }

    private void showIncomingShipApprovalPicker() {
        final List<Integer> previewIndices = new ArrayList<Integer>();
        final List<FleetMemberAPI> previews = GuestFleetController.materializePreviewShips(
                request.incomingShipsPayload, previewIndices);
        if (dialog == null || previews.isEmpty()) {
            decided = true;
            approved = true;
            approvedShipsPayload = request.incomingShipsPayload;
            reportDecision(request.peerId, true, "", approvedShipsPayload);
            if (dialog != null) dialog.dismiss();
            return;
        }
        final Map<FleetMemberAPI, Integer> indexByMember = new IdentityHashMap<FleetMemberAPI, Integer>();
        for (int i = 0; i < previews.size() && i < previewIndices.size(); i++) {
            indexByMember.put(previews.get(i), previewIndices.get(i));
        }
        dialog.showFleetMemberPickerDialog(
                PICKER_TITLE_ALLOW_SHIPS, "Confirm", "Cancel",
                3, 7, 58f, true, true,
                previews,
                new FleetMemberPickerListener() {
                    @Override public void pickedFleetMembers(List<FleetMemberAPI> members) {
                        List<Integer> picked = new ArrayList<Integer>();
                        if (members != null) {
                            for (FleetMemberAPI m : members) {
                                Integer idx = indexByMember.get(m);
                                if (idx != null) picked.add(idx);
                            }
                        }
                        TwoStepResolution res = resolveTwoStepSelection(request.incomingShipsPayload, picked);
                        decided = true;
                        approved = res.approved;
                        approvedShipsPayload = res.filteredPayload;
                        reportDecision(request.peerId, res.approved, "", res.filteredPayload);
                        if (dialog != null) dialog.dismiss();
                    }
                    @Override public void cancelledFleetMemberPicking() {
                        showMain();
                    }
                });
    }

    private void reportDecision(String peerId, boolean isApproved, String shipId, String shipsPayload) {
        if (peerId != null && peerId.startsWith(RiderFleetController.PRE_DOWNLOAD_PREFIX)) {
            RiderFleetController.get().onPreDownloadApprovalDecision(
                    peerId.substring(RiderFleetController.PRE_DOWNLOAD_PREFIX.length()), isApproved);
            return;
        }
        RiderFleetController.get().onHostApprovalDecision(peerId, isApproved, shipId, shipsPayload);
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        String id = String.valueOf(optionData);
        if (OPT_DECLINE.equals(id)) {
            decided = true;
            approved = false;
            reportDecision(request.peerId, false, "", "");
            if (dialog != null) dialog.dismiss();
            return;
        }
        if (OPT_APPROVE.equals(id)) {
            if (request.hasIncomingShips()) {
                showIncomingShipApprovalPicker();
            } else {
                decided = true;
                approved = true;
                reportDecision(request.peerId, true, "", "");
                if (dialog != null) dialog.dismiss();
            }
            return;
        }
        if (OPT_CHOOSE_SHIP.equals(id)) {
            showAssignShipPicker();
        }
    }

    @Override public void optionMousedOver(String optionText, Object optionData) {}
    @Override public void advance(float amount) {
        if (dialog != null && dialog.getPlugin() != this) closed = true;
    }
    @Override public void backFromEngagement(EngagementResultAPI battleResult) {
        if (dialog != null) dialog.dismiss();
    }
    @Override public Object getContext() { return null; }
    @Override public Map<String, MemoryAPI> getMemoryMap() { return null; }
}
