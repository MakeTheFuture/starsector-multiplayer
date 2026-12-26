package com.makethefuture.multiplayer;

import java.util.Map;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;

/**
 * Shown to a returning rider in Ride in Host's Fleet mode once the Host has answered with the
 * status of the ship they piloted last time. Offers four ways to enter the Host's fleet:
 *   - Rejoin your previous ship (grayed out unless that ship is still available)
 *   - Bring ships from one of your saves
 *   - Let the Host assign a ship
 *   - Start with a fresh ship
 * The choice is recorded on the rider's session for the next rejoin step to act on.
 */
public final class RiderRejoinChoiceDialogPlugin implements InteractionDialogPlugin {
    private static final Logger log = Logger.getLogger(RiderRejoinChoiceDialogPlugin.class);

    public static final String OPT_REJOIN = "mp_rider_rejoin_previous";
    public static final String OPT_IMPORT = "mp_rider_rejoin_import";
    public static final String OPT_HOST_ASSIGN = "mp_rider_rejoin_host_assign";
    public static final String OPT_FRESH = "mp_rider_rejoin_fresh";

    public static final String LABEL_REJOIN = "Rejoin your previous ship";
    public static final String LABEL_IMPORT = "Bring ships from one of your saves";
    public static final String LABEL_HOST_ASSIGN = "Let the Host assign a ship";
    public static final String LABEL_FRESH = "Start with a fresh ship";

    public static final String CHOICE_REJOIN = "rejoin";
    public static final String CHOICE_IMPORT = "import";
    public static final String CHOICE_HOST_ASSIGN = "host_assign";
    public static final String CHOICE_FRESH = "fresh";

    private final RememberedShipStatus remembered;
    private InteractionDialogAPI dialog;
    private boolean decided = false;
    private String choice = "";

    public RiderRejoinChoiceDialogPlugin(RememberedShipStatus remembered) {
        this.remembered = remembered == null ? new RememberedShipStatus() : remembered;
    }

    public RememberedShipStatus getRemembered() { return remembered; }
    public boolean wasDecided() { return decided; }
    public String getChoice() { return choice; }

    /** True when the returning rider has a remembered ship at all (anything other than NONE). */
    public static boolean shouldOffer(RememberedShipStatus s) {
        return s != null && !s.isNone();
    }

    /** The Rejoin option is selectable only while the remembered ship is still available. */
    public static boolean rejoinEnabled(RememberedShipStatus s) {
        return s != null && s.isAlive();
    }

    /** Label of the Rejoin option, naming the remembered ship when its name is known. */
    public static String rejoinLabel(RememberedShipStatus s) {
        String name = s == null || s.shipName == null ? "" : s.shipName.trim();
        return name.isEmpty() ? LABEL_REJOIN : LABEL_REJOIN + ": " + name;
    }

    /** Hover text for the Rejoin option, explaining why it is grayed out when it is. */
    public static String rejoinTooltip(RememberedShipStatus s) {
        if (rejoinEnabled(s)) return "Return to the ship you piloted the last time you rode in the Host's fleet.";
        if (s != null && s.isRemoved()) {
            return "Your previous ship was removed from the Host's fleet, so you cannot rejoin it. Choose another way to join.";
        }
        if (s != null && s.isUnavailable()) {
            return "Your previous ship is still in the Host's fleet, but it is the Host's flagship or another player is piloting it. Choose another way to join.";
        }
        return "Your previous ship was destroyed, so you cannot rejoin it. Choose another way to join.";
    }

    /** Line in the dialog text describing the remembered ship. */
    public static String statusLine(RememberedShipStatus s) {
        String name = s == null || s.shipName == null ? "" : s.shipName.trim();
        String ship = name.isEmpty() ? "Your previous ship" : "Your previous ship, " + name + ",";
        if (rejoinEnabled(s)) return ship + " is still in the Host's fleet and ready for you.";
        if (s != null && s.isRemoved()) return ship + " was removed from the Host's fleet.";
        if (s != null && s.isUnavailable()) return ship + " is still in the Host's fleet, but you cannot pilot it right now.";
        return ship + " was destroyed.";
    }

    /** Maps an option id to the recorded choice, or "" for unknown ids. */
    public static String choiceForOption(String optionId) {
        if (OPT_REJOIN.equals(optionId)) return CHOICE_REJOIN;
        if (OPT_IMPORT.equals(optionId)) return CHOICE_IMPORT;
        if (OPT_HOST_ASSIGN.equals(optionId)) return CHOICE_HOST_ASSIGN;
        if (OPT_FRESH.equals(optionId)) return CHOICE_FRESH;
        return "";
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();

        text.addParagraph("Welcome back to the Host's fleet");
        text.addParagraph(statusLine(remembered));
        text.addParagraph("How would you like to join the Host's fleet?");

        opts.addOption(rejoinLabel(remembered), OPT_REJOIN, rejoinTooltip(remembered));
        if (!rejoinEnabled(remembered)) {
            opts.setEnabled(OPT_REJOIN, false);
            opts.setTooltip(OPT_REJOIN, rejoinTooltip(remembered));
        }
        opts.addOption(LABEL_IMPORT, OPT_IMPORT, "Choose ships from one of your own saved games on this computer.");
        opts.addOption(LABEL_HOST_ASSIGN, OPT_HOST_ASSIGN, "Let the Host pick a ship from the fleet for you to pilot.");
        opts.addOption(LABEL_FRESH, OPT_FRESH, "Start with a new starter ship in the Host's fleet.");
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        String id = String.valueOf(optionData);
        String picked = choiceForOption(id);
        if (picked.isEmpty()) return;
        if (CHOICE_REJOIN.equals(picked) && !rejoinEnabled(remembered)) {
            // Grayed out: ignore, the rider must pick another way to join.
            return;
        }
        decided = true;
        choice = picked;
        MultiplayerSession.get().setRiderRejoinChoice(choice);
        log.info("Multiplayer: rider rejoin choice=" + choice + " remembered=" + remembered.status);
        if (dialog != null) dialog.dismiss();
    }

    @Override public void optionMousedOver(String optionText, Object optionData) {}
    @Override public void advance(float amount) {}
    @Override public void backFromEngagement(EngagementResultAPI battleResult) {
        if (dialog != null) dialog.dismiss();
    }
    @Override public Object getContext() { return null; }
    @Override public Map<String, MemoryAPI> getMemoryMap() { return null; }
}
