package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.makethefuture.multiplayer.net.RiderProtocol;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Host dialog asking whether a player may ride in the Host's fleet.
 * Shows the player's name, the ship they asked for, and the locked shared-rights notice.
 * When the rider brings ships and the fleet is at the ship limit, approving asks the Host which
 * of their own ships to shelve; shelved ships are stored safely and return when a slot opens.
 */
public final class RiderHostApprovalDialogPlugin implements InteractionDialogPlugin {
    public static final String OPT_APPROVE = "mp_rider_approve";
    public static final String OPT_CHOOSE_SHIP = "mp_rider_choose_ship";
    public static final String OPT_DECLINE = "mp_rider_decline";
    public static final String OPT_BACK = "mp_rider_approve_back";
    public static final String OPT_ASSIGN_PREV = "mp_rider_assign_prev";
    public static final String OPT_ASSIGN_NEXT = "mp_rider_assign_next";
    public static final String SHELVE_PREFIX = "mp_rider_shelve:";
    public static final String ASSIGN_PREFIX = "mp_rider_assign:";
    static final int ASSIGN_PER_PAGE = 6;

    public static final String LABEL_APPROVE = "Approve";
    public static final String LABEL_CHOOSE_SHIP = "Choose a different ship...";
    public static final String LABEL_DECLINE = "Decline";
    public static final String LABEL_BACK = "Back";

    /** One Host ship that may be shelved. */
    public static final class ShelveCandidate {
        public final String shipId;
        public final String label;
        public ShelveCandidate(String shipId, String label) {
            this.shipId = shipId == null ? "" : shipId;
            this.label = label == null ? "" : label;
        }
    }

    /** Everything the dialog shows about one pending request. */
    public static final class Request {
        public String peerId = "";
        public String riderName = "";
        public String requestedShip = "";
        public int fleetShips = 0;
        public int cap = RiderProtocol.FLEET_SHIP_CAP;
        public int shelveNeeded = 0;
        public final List<ShelveCandidate> shelveCandidates = new ArrayList<ShelveCandidate>();
        /** True when the rider asked the Host to assign a ship; lets the Host pick any eligible fleet ship. */
        public boolean chooseShip = false;
        public final List<ShelveCandidate> assignCandidates = new ArrayList<ShelveCandidate>();
    }

    private final Request request;
    private InteractionDialogAPI dialog;
    private boolean decided = false;
    private boolean approved = false;
    private boolean closed = false;
    private boolean choosingShelve = false;
    private boolean choosingAssign = false;
    private int assignPage = 0;
    private String chosenShipId = "";
    private final List<String> shelvePicks = new ArrayList<String>();

    public RiderHostApprovalDialogPlugin(Request request) {
        this.request = request == null ? new Request() : request;
    }

    public Request getRequest() { return request; }
    public boolean wasDecided() { return decided; }
    public boolean isApproved() { return approved; }
    /** True once the dialog is gone, whether decided or closed without a decision. */
    public boolean isClosed() { return closed || decided; }
    public List<String> getShelvePicks() { return new ArrayList<String>(shelvePicks); }
    public String getChosenShipId() { return chosenShipId; }

    private boolean canShelveEnough() {
        return request.shelveNeeded <= 0 || request.shelveCandidates.size() >= request.shelveNeeded;
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        showMain();
    }

    private void showMain() {
        choosingShelve = false;
        choosingAssign = false;
        shelvePicks.clear();
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();

        text.addParagraph(RiderProtocol.approvalHeading(request.riderName), Misc.getHighlightColor());
        text.addParagraph("Requested ship: " + (request.requestedShip == null || request.requestedShip.isEmpty()
                ? "A ship from your fleet, assigned by you" : request.requestedShip));
        text.addParagraph(RiderProtocol.approvalSharedRightsNotice(request.riderName), Misc.getHighlightColor());

        if (request.shelveNeeded > 0) {
            if (canShelveEnough()) {
                text.addParagraph("Your fleet has " + request.fleetShips + " of " + request.cap
                        + " ships, so " + request.shelveNeeded
                        + (request.shelveNeeded == 1 ? " of your ships needs" : " of your ships need")
                        + " to be shelved to make room. Shelved ships are stored safely and come back "
                        + "when a slot opens or the rider leaves.", Misc.getGrayColor());
            } else {
                text.addParagraph("Your fleet has " + request.fleetShips + " of " + request.cap
                        + " ships, and there is no ship that can be shelved to make room "
                        + "(your flagship and ships piloted by other riders are never shelved). "
                        + "You can decline this request.", Misc.getNegativeHighlightColor());
            }
        }

        if (canShelveEnough()) {
            opts.addOption(LABEL_APPROVE, OPT_APPROVE, Misc.getPositiveHighlightColor(),
                    request.shelveNeeded > 0
                            ? "Let this player ride in your fleet. Next, choose which ship to shelve."
                            : "Let this player ride in your fleet.");
            if (request.chooseShip && request.assignCandidates.size() > 1) {
                opts.addOption(LABEL_CHOOSE_SHIP, OPT_CHOOSE_SHIP, Misc.getHighlightColor(),
                        "Pick a specific ship from your fleet for " + RiderProtocol.riderDisplayName(request.riderName) + " to pilot.");
            }
        }
        opts.addOption(LABEL_DECLINE, OPT_DECLINE, Misc.getNegativeHighlightColor(),
                "Do not let this player ride in your fleet for now. They can choose another option.");
    }

    private void showAssignShipChoice() {
        choosingAssign = true;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();
        text.addParagraph("Choose a ship to assign", Misc.getHighlightColor());
        text.addParagraph("Pick a ship from your fleet for " + RiderProtocol.riderDisplayName(request.riderName)
                + " to pilot. Your flagship and ships piloted by other riders are not listed.");
        int total = request.assignCandidates.size();
        int pages = (total + ASSIGN_PER_PAGE - 1) / ASSIGN_PER_PAGE;
        if (assignPage >= pages) assignPage = Math.max(0, pages - 1);
        for (int i = assignPage * ASSIGN_PER_PAGE; i < Math.min(total, (assignPage + 1) * ASSIGN_PER_PAGE); i++) {
            ShelveCandidate c = request.assignCandidates.get(i);
            opts.addOption("Assign " + c.label, ASSIGN_PREFIX + c.shipId, Misc.getPositiveHighlightColor(),
                    "Approve and assign " + c.label + " to " + RiderProtocol.riderDisplayName(request.riderName) + ".");
        }
        if (pages > 1) {
            opts.addOption("Previous ships", OPT_ASSIGN_PREV);
            opts.addOption("Next ships", OPT_ASSIGN_NEXT);
            if (assignPage == 0) opts.setEnabled(OPT_ASSIGN_PREV, false);
            if (assignPage >= pages - 1) opts.setEnabled(OPT_ASSIGN_NEXT, false);
        }
        opts.addOption(LABEL_BACK, OPT_BACK, "Go back without deciding.");
    }

    private void showShelveChoice() {
        choosingShelve = true;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();
        int remaining = request.shelveNeeded - shelvePicks.size();
        text.addParagraph("Choose a ship to shelve", Misc.getHighlightColor());
        text.addParagraph("Pick " + remaining + (remaining == 1 ? " ship" : " more ships")
                + " to store safely while " + RiderProtocol.riderDisplayName(request.riderName)
                + " rides in your fleet. Your flagship and ships piloted by other riders are not listed.");
        for (ShelveCandidate c : request.shelveCandidates) {
            if (shelvePicks.contains(c.shipId)) continue;
            opts.addOption("Shelve " + c.label, SHELVE_PREFIX + c.shipId, Misc.getHighlightColor(),
                    "Store " + c.label + " safely. It comes back when a slot opens or the rider leaves.");
        }
        opts.addOption(LABEL_BACK, OPT_BACK, "Go back without deciding.");
    }

    private void reportDecision(String peerId, boolean approved, List<String> shelvePicks) {
        if (peerId != null && peerId.startsWith(RiderFleetController.PRE_DOWNLOAD_PREFIX)) {
            RiderFleetController.get().onPreDownloadApprovalDecision(
                    peerId.substring(RiderFleetController.PRE_DOWNLOAD_PREFIX.length()), approved);
            return;
        }
        RiderFleetController.get().onHostApprovalDecision(peerId, approved, shelvePicks, chosenShipId);
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        String id = String.valueOf(optionData);
        if (OPT_DECLINE.equals(id)) {
            decided = true;
            approved = false;
            reportDecision(request.peerId, false, shelvePicks);
            if (dialog != null) dialog.dismiss();
            return;
        }
        if (OPT_APPROVE.equals(id)) {
            if (request.shelveNeeded > 0) {
                showShelveChoice();
                return;
            }
            decided = true;
            approved = true;
            reportDecision(request.peerId, true, shelvePicks);
            if (dialog != null) dialog.dismiss();
            return;
        }
        if (OPT_CHOOSE_SHIP.equals(id)) {
            assignPage = 0;
            showAssignShipChoice();
            return;
        }
        if (OPT_ASSIGN_PREV.equals(id)) {
            if (assignPage > 0) assignPage--;
            showAssignShipChoice();
            return;
        }
        if (OPT_ASSIGN_NEXT.equals(id)) {
            assignPage++;
            showAssignShipChoice();
            return;
        }
        if (id.startsWith(ASSIGN_PREFIX)) {
            chosenShipId = id.substring(ASSIGN_PREFIX.length());
            decided = true;
            approved = true;
            reportDecision(request.peerId, true, shelvePicks);
            if (dialog != null) dialog.dismiss();
            return;
        }
        if (OPT_BACK.equals(id)) {
            showMain();
            return;
        }
        if (id.startsWith(SHELVE_PREFIX)) {
            String shipId = id.substring(SHELVE_PREFIX.length());
            if (!shelvePicks.contains(shipId)) shelvePicks.add(shipId);
            if (shelvePicks.size() >= request.shelveNeeded) {
                decided = true;
                approved = true;
                reportDecision(request.peerId, true, shelvePicks);
                if (dialog != null) dialog.dismiss();
            } else {
                showShelveChoice();
            }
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
