package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CoreInteractionListener;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;

import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogOption;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogSnapshot;

/**
 * 100% vanilla InteractionDialogPlugin rendered on Ride-Along peers whenever the Host opens
 * a station, planet, or NPC dialogue.
 *
 * Uses only Starsector's native TextPanelAPI, VisualPanelAPI, and OptionPanelAPI — zero custom
 * dialogue windows, zero GL draw calls. Clicking a native option sends DIALOG_SUGGEST
 * (authenticated peer + dialogEpoch) to the Host; Host renders inline [PlayerName] tags on the
 * live vanilla option and broadcasts DIALOG_SUGGEST_SYNC to every ride-along peer.
 *
 * When docked at a station/planet with a market, supports automatic entry into the live shared
 * Market trading screen via VisualPanelAPI.showCore(CoreUITabId.CARGO, ...) so every ride-along
 * player can view and participate in trading live.
 */
public final class RiderMirroredDialogPlugin implements InteractionDialogPlugin {
    public static final String OPTION_CLOSE_TEMPORARILY = "__mp_mirror_close_temp__";
    public static final String OPTION_OPEN_SHARED_MARKET = "__mp_mirror_open_shared_market__";

    private InteractionDialogAPI dialog;
    private DialogSnapshot currentSnapshot;
    private final Map<String, String> baseOptionLabels = new LinkedHashMap<String, String>();
    private final Map<String, String> activeSuggestionTags = new LinkedHashMap<String, String>();
    private String localSelectedOptionId = null;
    private boolean sharedMarketCoreOpen = false;

    public RiderMirroredDialogPlugin(DialogSnapshot initialSnapshot) {
        this.currentSnapshot = initialSnapshot;
    }

    public DialogSnapshot getCurrentSnapshot() {
        return currentSnapshot;
    }

    public boolean isSharedMarketCoreOpen() {
        return sharedMarketCoreOpen;
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        renderSnapshot(currentSnapshot);
        if (currentSnapshot != null && currentSnapshot.isMarketScreenOpen()
                && !LiveCombatGame.isLaunchOrCombatJoinActive()) {
            openSharedMarketScreen(Global.getSector(), currentSnapshot.marketId, currentSnapshot.activeSubmarketId);
        }
    }

    public void applySnapshot(DialogSnapshot snapshot) {
        boolean sameEpoch = (this.currentSnapshot != null && snapshot != null
                && this.currentSnapshot.epoch == snapshot.epoch);
        this.currentSnapshot = snapshot;
        if (snapshot == null || !snapshot.active) {
            sharedMarketCoreOpen = false;
            if (dialog != null) {
                dialog.dismiss();
            }
            return;
        }
        if (!sameEpoch) {
            this.localSelectedOptionId = null;
            this.activeSuggestionTags.clear();
            renderSnapshot(snapshot);
        }
        if (snapshot.isMarketScreenOpen() && !sharedMarketCoreOpen
                && !LiveCombatGame.isLaunchOrCombatJoinActive()) {
            openSharedMarketScreen(Global.getSector(), snapshot.marketId, snapshot.activeSubmarketId);
        }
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

    /**
     * Opens Starsector's native Market / Cargo trading screen inside this mirrored station dialogue
     * and selects the Host's active submarket when available.
     */
    public boolean openSharedMarketScreen(SectorAPI sector, String marketId, String submarketId) {
        if (dialog == null || dialog.getVisualPanel() == null || sector == null) return false;
        if (LiveCombatGame.isLaunchOrCombatJoinActive()) return false;

        SectorEntityToken marketEntity = resolveMarketEntity(sector, marketId);
        if (marketEntity == null) return false;

        sharedMarketCoreOpen = true;
        dialog.getVisualPanel().showCore(CoreUITabId.CARGO, marketEntity,
                CampaignUIAPI.CoreUITradeMode.OPEN, new CoreInteractionListener() {
                    @Override
                    public void coreUIDismissed() {
                        sharedMarketCoreOpen = false;
                    }
                });

        if (submarketId != null && !submarketId.isEmpty() && marketEntity.getMarket() != null) {
            SubmarketAPI sub = marketEntity.getMarket().getSubmarket(submarketId);
            if (sub != null && sector.getCampaignUI() != null) {
                VanillaScreenRefreshBridge.selectSubmarket(sector.getCampaignUI(), sub);
            }
        }
        return true;
    }

    private SectorEntityToken resolveMarketEntity(SectorAPI sector, String marketId) {
        if (sector == null) return null;
        if (marketId != null && !marketId.isEmpty() && sector.getEconomy() != null) {
            MarketAPI m = sector.getEconomy().getMarket(marketId);
            if (m != null && m.getPrimaryEntity() != null) {
                return m.getPrimaryEntity();
            }
        }
        if (currentSnapshot != null && !currentSnapshot.entityId.isEmpty()) {
            SectorEntityToken ent = sector.getEntityById(currentSnapshot.entityId);
            if (ent != null) return ent;
        }
        return dialog != null ? dialog.getInteractionTarget() : null;
    }

    private void renderSnapshot(DialogSnapshot snap) {
        if (dialog == null || snap == null) return;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();
        baseOptionLabels.clear();

        if (!snap.entityName.isEmpty()) {
            text.addPara(snap.entityName, safeHighlightColor());
        }
        for (String para : snap.paragraphs) {
            if (para != null && !para.isEmpty()) {
                text.addPara(para);
            }
        }
        text.addPara("Click an option below to suggest it to the Host. The Host makes the final choice.",
                safeGrayColor());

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
        if (snap.hasMarket()) {
            opts.addOption("Open Shared Market Trade", OPTION_OPEN_SHARED_MARKET,
                    safeHighlightColor(),
                    "Opens this station's live shared market screen alongside the Host and other riders.");
        }
        opts.addOption("Step out to Fleet / Refit / Cargo (Esc)", OPTION_CLOSE_TEMPORARILY,
                new Color(180, 195, 210), "Closes this view temporarily. Pressing Esc from Fleet, Refit, or Cargo returns here.");
        dialog.setOptionOnEscape("Step out to Fleet / Refit / Cargo (Esc)", OPTION_CLOSE_TEMPORARILY);
    }

    private static Color safeHighlightColor() {
        return Global.getSettings() != null ? Misc.getHighlightColor() : new Color(255, 210, 100);
    }

    private static Color safeGrayColor() {
        return Global.getSettings() != null ? Misc.getGrayColor() : new Color(170, 175, 185);
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (optionData == null || currentSnapshot == null) return;
        String optId = String.valueOf(optionData);
        if (OPTION_CLOSE_TEMPORARILY.equals(optId)) {
            sharedMarketCoreOpen = false;
            if (dialog != null) dialog.dismiss();
            return;
        }
        if (OPTION_OPEN_SHARED_MARKET.equals(optId)) {
            openSharedMarketScreen(Global.getSector(), currentSnapshot.marketId, currentSnapshot.activeSubmarketId);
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
