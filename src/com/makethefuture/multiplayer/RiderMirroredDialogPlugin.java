package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;

import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogOption;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogSnapshot;

/**
 * 100% Vanilla InteractionDialogAPI mirror plugin for Ride-Along players.
 *
 * ZERO custom dialogue UI or custom GL containers: opens via CampaignUIAPI.showInteractionDialog(...)
 * and feeds native TextPanelAPI, VisualPanelAPI, and OptionPanelAPI.
 *
 * Clicking a native option sends DIALOG_SUGGEST (authenticated peer + dialogEpoch) to the Host;
 * the Host retains final authority and annotates options with inline player tags like [Player 2].
 */
public final class RiderMirroredDialogPlugin implements InteractionDialogPlugin {
    private static final String OPTION_CLOSE_TEMPORARILY = "__mp_mirror_minimize__";

    private InteractionDialogAPI dialog;
    private DialogSnapshot currentSnapshot;
    private final Map<String, String> baseOptionLabels = new LinkedHashMap<String, String>();
    private final Map<String, String> activeSuggestionTags = new LinkedHashMap<String, String>();
    private String localSelectedOptionId = null;

    public RiderMirroredDialogPlugin(DialogSnapshot initialSnapshot) {
        this.currentSnapshot = initialSnapshot;
    }

    public InteractionDialogAPI getDialog() {
        return dialog;
    }

    public int getCurrentEpoch() {
        return currentSnapshot == null ? 0 : currentSnapshot.epoch;
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        renderSnapshot(currentSnapshot);
    }

    public void applySnapshot(DialogSnapshot snapshot) {
        this.currentSnapshot = snapshot;
        if (snapshot == null || !snapshot.active) {
            if (dialog != null) {
                dialog.dismiss();
            }
            return;
        }
        this.localSelectedOptionId = null;
        this.activeSuggestionTags.clear();
        renderSnapshot(snapshot);
    }

    public void applySuggestionTags(int epoch, Map<String, String> tagsByOptionId) {
        if (currentSnapshot == null || currentSnapshot.epoch != epoch) return;
        activeSuggestionTags.clear();
        if (tagsByOptionId != null) activeSuggestionTags.putAll(tagsByOptionId);
        if (dialog == null || dialog.getOptionPanel() == null) return;
        OptionPanelAPI opts = dialog.getOptionPanel();
        for (Map.Entry<String, String> e : baseOptionLabels.entrySet()) {
            String optId = e.getKey();
            String base = e.getValue();
            if (!opts.hasOption(optId)) continue;
            String tag = activeSuggestionTags.get(optId);
            String label = (tag == null || tag.isEmpty()) ? base : (base + " [" + tag + "]");
            opts.setOptionText(label, optId);
        }
    }

    private void renderSnapshot(DialogSnapshot snap) {
        if (dialog == null || snap == null) return;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();
        baseOptionLabels.clear();

        if (!snap.entityName.isEmpty()) {
            text.addPara(snap.entityName, Misc.getHighlightColor());
        }
        for (String para : snap.paragraphs) {
            if (para != null && !para.isEmpty()) {
                text.addPara(para);
            }
        }
        text.addPara("Click an option below to suggest it to the Host. The Host makes the final choice.",
                Misc.getGrayColor());

        String prompt = snap.prompt.isEmpty() ? "Suggest a response to the Host" : snap.prompt;
        dialog.setPromptText(prompt);

        for (DialogOption opt : snap.options) {
            if (opt.id.isEmpty()) continue;
            baseOptionLabels.put(opt.id, opt.baseLabel);
            String tag = activeSuggestionTags.get(opt.id);
            String label = (tag == null || tag.isEmpty()) ? opt.baseLabel : (opt.baseLabel + " [" + tag + "]");
            if (opt.tooltip != null && !opt.tooltip.isEmpty()) {
                opts.addOption(label, opt.id, opt.tooltip);
            } else {
                opts.addOption(label, opt.id);
            }
            if (!opt.enabled) {
                opts.setEnabled(opt.id, false);
            }
        }
        opts.addOption("Step out to Fleet / Refit / Cargo (Esc)", OPTION_CLOSE_TEMPORARILY,
                new Color(180, 195, 210), "Closes this view temporarily. Pressing Esc from Fleet, Refit, or Cargo returns here.");
        dialog.setOptionOnEscape("Step out to Fleet / Refit / Cargo (Esc)", OPTION_CLOSE_TEMPORARILY);
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (optionData == null || currentSnapshot == null) return;
        String optId = String.valueOf(optionData);
        if (OPTION_CLOSE_TEMPORARILY.equals(optId)) {
            if (dialog != null) dialog.dismiss();
            return;
        }
        if (!baseOptionLabels.containsKey(optId)) return;

        boolean clearing = optId.equals(localSelectedOptionId);
        localSelectedOptionId = clearing ? null : optId;

        MultiplayerSession session = MultiplayerSession.get();
        String myName = MultiplayerSession.localPlayerDisplayName();
        if (myName == null || myName.isEmpty()) myName = "Player";
        session.send(SharedScreenSyncProtocol.buildDialogSuggest(
                currentSnapshot.epoch, optId, myName, clearing));
    }

    @Override
    public void optionMousedOver(String optionText, Object optionData) {}

    @Override
    public void advance(float amount) {}

    @Override
    public void backFromEngagement(EngagementResultAPI battleResult) {}

    @Override
    public Object getContext() {
        return null;
    }

    @Override
    public Map<String, MemoryAPI> getMemoryMap() {
        return null;
    }
}
