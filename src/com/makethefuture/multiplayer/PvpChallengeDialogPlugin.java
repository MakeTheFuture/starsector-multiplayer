package com.makethefuture.multiplayer;

import java.util.Map;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.7.0: shown automatically to the challenged player as soon as a player battle challenge arrives.
 *   Accept  - fight the challenger's fleet now
 *   Decline - politely decline the challenge
 * Closing it without choosing leaves the challenge open; it can still be answered from the partner's fleet menu.
 */
public final class PvpChallengeDialogPlugin implements InteractionDialogPlugin {
    static final String OPT_ACCEPT = "mp_pvp_popup_accept";
    static final String OPT_DECLINE = "mp_pvp_popup_decline";
    static final String OPT_LATER = "mp_pvp_popup_later";

    private final String battleId;
    private final String challengerPeerId;
    private final String challengerName;
    private InteractionDialogAPI dialog;

    public PvpChallengeDialogPlugin(String battleId) {
        this(battleId, LiveCombatController.get().getInviterPeerId(), LiveCombatController.get().getInviterName());
    }

    public PvpChallengeDialogPlugin(String battleId, String challengerPeerId, String challengerName) {
        this.battleId = battleId == null ? "" : battleId;
        this.challengerPeerId = challengerPeerId == null ? "" : challengerPeerId;
        this.challengerName = challengerName == null ? "" : challengerName;
    }

    /** Pure/N-player-safe challenger display name resolution. */
    public static String resolveChallengerName(String challengerPeerId, String challengerName, String fallbackName) {
        if (challengerName != null && !challengerName.trim().isEmpty()) return challengerName.trim();
        if (challengerPeerId != null && !challengerPeerId.trim().isEmpty()) {
            String n = PartnerInteractionDialogPlugin.partnerName(challengerPeerId);
            if (n != null && !n.trim().isEmpty()) return n.trim();
        }
        return (fallbackName != null && !fallbackName.trim().isEmpty()) ? fallbackName.trim() : "Partner";
    }

    public String getBattleId() { return battleId; }

    private boolean stillOpen() {
        LiveCombatController c = LiveCombatController.get();
        return c.getPhase() == LiveCombatController.Phase.PVP_RECEIVED && battleId.equals(c.getBattleId());
    }

    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI options = dialog.getOptionPanel();
        text.clear();
        options.clearOptions();
        String partner = resolveChallengerName(challengerPeerId, challengerName, PartnerInteractionDialogPlugin.partnerName());
        if (!stillOpen()) {
            text.addPara("This challenge is no longer open.");
            options.addOption("Close", OPT_LATER);
            dialog.setOptionOnEscape("Close", OPT_LATER);
            return;
        }
        boolean simulated = LiveCombatController.get().isSimulatedPvp();
        if (simulated) {
            text.addPara(partner + " challenged you to a Simulated PvP Battle.", Misc.getHighlightColor());
            text.addPara("Both fleets fight live with your real ships. Afterward, all ships, hull damage, crew, and combat readiness are fully restored with no lasting losses.");
            options.addOption("Accept Simulated Battle", OPT_ACCEPT, "Fight " + partner + "'s fleet in a live simulation (all ships and CR restored afterward).");
        } else {
            text.addPara(partner + " challenged you to a Real PvP Battle.", Misc.getHighlightColor());
            text.addPara("Standard player-versus-player combat with permanent ship, crew, and combat readiness outcomes.");
            options.addOption("Accept Real Battle", OPT_ACCEPT, "Fight " + partner + "'s fleet for real (damage and losses are permanent).");
        }
        options.addOption("Decline", OPT_DECLINE, "Politely decline the challenge.");
        options.addOption("Decide later", OPT_LATER, "Close this window. You can still answer by clicking "
                + partner + "'s fleet.");
        dialog.setOptionOnEscape("Decide later", OPT_LATER);
    }

    public void optionSelected(String optionText, Object optionData) {
        LiveCombatController c = LiveCombatController.get();
        if (OPT_ACCEPT.equals(optionData)) {
            LiveCombatGame.freezeLocalFleetBriefly();
            if (stillOpen()) {
                c.acceptPvp(LiveCombatGame.sender(), System.currentTimeMillis());
                LiveCombatGame.sendLocalRosterNow(MultiplayerSession.get(), c);
            }
            if (dialog != null) dialog.dismiss();
        } else if (OPT_DECLINE.equals(optionData)) {
            if (stillOpen()) c.declinePvp(LiveCombatGame.sender());
            if (dialog != null) dialog.dismiss();
        } else {
            if (dialog != null) dialog.dismiss();
        }
    }

    public void optionMousedOver(String optionText, Object optionData) {}

    public void advance(float amount) {
        // The challenger took the challenge back, or it ran out: close the window.
        if (dialog != null && !stillOpen()
                && LiveCombatController.get().getPhase() != LiveCombatController.Phase.IN_BATTLE) {
            dialog.dismiss();
        }
    }

    public void backFromEngagement(EngagementResultAPI battleResult) {
        if (dialog != null) dialog.dismiss();
    }

    public Object getContext() { return null; }
    public Map<String, MemoryAPI> getMemoryMap() { return null; }
}
