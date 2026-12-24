package com.makethefuture.multiplayer;

import java.util.Map;

import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol.DisconnectChoice;
import com.makethefuture.multiplayer.net.RiderProtocol.ResourceBreakdown;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Host dialog shown when a co-pilot riding inside the Host's fleet disconnects.
 * Displays the rider ship's name and its fuel & supply breakdown, and lets the Host choose:
 *   - Keep (Host-controlled)  [default]
 *   - Keep & Mothball
 *   - Remove Ship
 */
public final class RiderDisconnectDialogPlugin implements InteractionDialogPlugin {
    public static final String OPT_KEEP = "mp_rider_keep";
    public static final String OPT_KEEP_MOTHBALL = "mp_rider_mothball";
    public static final String OPT_REMOVE = "mp_rider_remove";

    public static final String LABEL_KEEP = DisconnectChoice.KEEP.label;
    public static final String LABEL_KEEP_MOTHBALL = DisconnectChoice.KEEP_MOTHBALL.label;
    public static final String LABEL_REMOVE = DisconnectChoice.REMOVE.label;

    private final ResourceBreakdown breakdown;
    private InteractionDialogAPI dialog;
    private boolean decided = false;

    public RiderDisconnectDialogPlugin(ResourceBreakdown breakdown) {
        this.breakdown = breakdown;
    }

    public ResourceBreakdown getBreakdown() { return breakdown; }
    public boolean wasDecided() { return decided; }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();

        String heading = dialogHeading(breakdown);
        text.addParagraph(heading, Misc.getHighlightColor());
        text.addParagraph(RiderProtocol.formatDisconnectSummary(breakdown));
        text.addParagraph(
                "Choose what to do with this ship:\n"
                        + "  - " + LABEL_KEEP + ": keep the ship in your fleet under your command.\n"
                        + "  - " + LABEL_KEEP_MOTHBALL + ": keep the ship mothballed so it stops using supplies and crew.\n"
                        + "  - " + LABEL_REMOVE + ": remove the ship from your fleet.",
                Misc.getGrayColor());

        opts.addOption(LABEL_KEEP, OPT_KEEP, Misc.getPositiveHighlightColor(),
                "Keep this ship active in your fleet under your command.");
        opts.addOption(LABEL_KEEP_MOTHBALL, OPT_KEEP_MOTHBALL, Misc.getHighlightColor(),
                "Keep this ship in your fleet, mothballed to pause supply and crew upkeep.");
        opts.addOption(LABEL_REMOVE, OPT_REMOVE, Misc.getNegativeHighlightColor(),
                "Remove this ship from your fleet.");
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        String id = String.valueOf(optionData);
        DisconnectChoice choice = DisconnectChoice.KEEP;
        if (OPT_KEEP_MOTHBALL.equals(id)) {
            choice = DisconnectChoice.KEEP_MOTHBALL;
        } else if (OPT_REMOVE.equals(id)) {
            choice = DisconnectChoice.REMOVE;
        }
        decided = true;
        if (breakdown != null) {
            RiderFleetController.get().applyDisconnectChoice(
                    Global.getSector(), breakdown.shipId, breakdown.ownerPeerId, choice);
        }
        if (dialog != null) dialog.dismiss();
    }

    @Override public void optionMousedOver(String optionText, Object optionData) {}
    @Override public void advance(float amount) {}
    @Override public void backFromEngagement(EngagementResultAPI battleResult) {
        if (dialog != null) dialog.dismiss();
    }
    @Override public Object getContext() { return null; }
    @Override public Map<String, MemoryAPI> getMemoryMap() { return null; }

    /** Plain player-friendly dialog title. */
    public static String dialogHeading(ResourceBreakdown b) {
        if (b == null) return "Co-Pilot Left Your Fleet";
        return b.ownerName + " Left Your Fleet";
    }

    /** Computes recommended panel bounds for the disconnect summary card at any UI scale. */
    public static float[] computeSummaryBounds(float screenW, float screenH) {
        float w = Math.max(360f, Math.min(540f, screenW - 40f));
        float h = Math.max(180f, Math.min(260f, screenH - 40f));
        float x = Math.max(10f, Math.round((screenW - w) * 0.5f));
        float y = Math.max(10f, Math.round((screenH - h) * 0.5f));
        return new float[] { x, y, w, h };
    }
}
