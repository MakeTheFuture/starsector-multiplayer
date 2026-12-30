package com.makethefuture.multiplayer;

import java.util.Map;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;

/**
 * Shown instead of the normal fleet encounter when the player clicks a Phase 1 mirrored
 * NPC fleet (a fleet shown from the partner's world). It only shows a short note and a
 * "Leave" option, so no empty battle can start.
 */
public final class NpcMirrorDialogPlugin implements InteractionDialogPlugin {
    public static final String MESSAGE = "Your partner is already fighting this fleet. Wait until that battle is over.";
    public static final String QUEST_MESSAGE = "This fleet is part of your partner's mission.";
    public static final String JOIN_BATTLE = "Join Battle";
    public static final String LEAVE = "Leave";
    private static final Object OPTION_JOIN = "multiplayer_mirror_join";
    private static final Object OPTION_LEAVE = "multiplayer_mirror_leave";

    private final String text;
    private InteractionDialogAPI dialog;

    public NpcMirrorDialogPlugin() {
        this(MESSAGE);
    }

    public NpcMirrorDialogPlugin(String text) {
        this.text = text == null || text.isEmpty() ? MESSAGE : text;
    }

    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        LiveCombatController live = LiveCombatController.get();
        if (MultiplayerSession.get().isLinked() && live.getPhase() == LiveCombatController.Phase.CAN_JOIN && !live.isPvp()
                && LiveCombatGame.matchesActiveCoopEnemy(dialog.getInteractionTarget())) {
            dialog.getTextPanel().addPara("Your partner is fighting this fleet. You can join the battle as an ally.");
            dialog.getOptionPanel().addOption(JOIN_BATTLE, OPTION_JOIN);
        } else {
            dialog.getTextPanel().addPara(text);
        }
        dialog.getOptionPanel().addOption(LEAVE, OPTION_LEAVE);
        dialog.setOptionOnEscape(LEAVE, OPTION_LEAVE);
    }

    public void optionSelected(String optionText, Object optionData) {
        if (OPTION_JOIN.equals(optionData)) {
            LiveCombatController.get().requestJoin(LiveCombatGame.sender(), System.currentTimeMillis());
        }
        if (dialog != null) dialog.dismiss();
    }

    public void optionMousedOver(String optionText, Object optionData) {}
    public void advance(float amount) {}
    public void backFromEngagement(EngagementResultAPI battleResult) {
        if (dialog != null) dialog.dismiss();
    }
    public Object getContext() { return null; }
    public Map<String, MemoryAPI> getMemoryMap() { return null; }
}
