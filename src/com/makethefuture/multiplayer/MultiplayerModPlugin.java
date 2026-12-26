package com.makethefuture.multiplayer;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.BaseModPlugin;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorAPI;

/**
 * Mod entry point. Registers the co-op campaign loop and hotkeys on every
 * game load, and keeps the partner's stand-in fleet out of save files.
 */
public class MultiplayerModPlugin extends BaseModPlugin {
    public static final String MOD_VERSION = "1.1.0";
    private static final Logger log = Global.getLogger(MultiplayerModPlugin.class);

    private static MultiplayerCampaignScript script;

    @Override
    public void onApplicationLoad() throws Exception {
        StarterShipCatalog.warmCache();
        MultiplayerConfig cfg = MultiplayerConfig.get();
        log.info("Multiplayer " + MOD_VERSION + " loaded. Role setting: " + cfg.effectiveRoleSetting()
                + ", port " + cfg.port + ", host " + cfg.hostAddress);
    }

    @Override
    public void onGameLoad(boolean newGame) {
        SectorAPI sector = Global.getSector();
        if (sector == null) return;

        // Remove any stray trade Cash or temporary trade market that somehow ended up in a save.
        NativeTradeSession.cleanupAllLeaks(sector);
        // Remove any stand-in fleet that somehow ended up in a save.
        PartnerFleetController.removeLeftovers(sector);
        // Remove any partner or ping map markers that somehow ended up in a save.
        PartnerIntelPlugin.removeAll();
        MapPingController.get().clearAll(sector);
        MultiplayerLootSplitController.get().reset();
        // Remove leftover shown Commander NPC fleets and restore leftover hidden local NPC fleets.
        NpcMirrorController.get().resetAll();
        NpcMirrorController.onLoad(sector);
        // Remove leftover synced objects and restore objects changed or removed by co-op.
        CustomEntitySyncController.get().resetAll();
        CustomEntitySyncController.onLoad(sector);
        HyperspaceSyncController.get().resetAll();
        HyperspaceSyncController.onLoad(sector);
        FactionRepSyncController.get().onLoad();
        WorldStateSyncController.get().onLoad();
        MarketEconomySyncController.get().onLoad(sector);
        WorldProgressSyncController.get().onLoad();
        SharedMissionController.get().onLoad(sector);
        NpcBattleController.get().onLoad();
        GuestFleetController.get().onLoad();
        RiderFleetController.get().onLoad();
        GuestFleetController.applyConfiguredPlayerName(sector);

        sector.removeTransientScriptsOfClass(MultiplayerCampaignScript.class);
        script = new MultiplayerCampaignScript();
        sector.addTransientScript(script);

        sector.getListenerManager().removeListenerOfClass(MultiplayerHotkeyListener.class);
        sector.getListenerManager().addListener(new MultiplayerHotkeyListener(), true);

        MultiplayerHelperClient.setDefaultPortFromConfig(MultiplayerConfig.get().helperPort);
        MultiplayerSession.get().onCampaignLoaded();
        HostNewGameFlow.onCampaignLoaded();
        // Clicks on shown Commander NPC fleets open the normal encounter, unless that fleet is busy.
        MultiplayerCampaignPlugin.register(sector);

        if (sector.getCampaignUI() != null && !MultiplayerSession.get().isLinked()) {
            sector.getCampaignUI().addMessage(
                    "Multiplayer: Ctrl+Shift+F9 starts or ends the Multiplayer connection, Ctrl+Shift+F10 switches role.");
        }
    }

    @Override
    public void beforeGameSave() {
        if (script != null) script.beforeSave();
        SectorAPI sector = Global.getSector();
        if (sector != null) {
            NativeTradeSession.cleanupAllLeaks(sector);
            PartnerFleetController.removeLeftovers(sector);
        }
        PartnerIntelPlugin.removeAll();
        // Also sweep directly, in case the campaign loop is not running (for example saving from combat).
        NpcMirrorController.get().beforeSave();
        CustomEntitySyncController.get().beforeSave();
        NpcBattleController.get().beforeSave();
        HyperspaceSyncController.get().beforeSave();
        FactionRepSyncController.get().beforeSave();
        WorldStateSyncController.get().beforeSave();
        MarketEconomySyncController.get().beforeSave();
        WorldProgressSyncController.get().beforeSave();
        SharedMissionController.get().beforeSave(sector);
    }

    @Override
    public void afterGameSave() {
        if (script != null) script.afterSave();
        HostNewGameFlow.onAfterGameSave();
        NpcMirrorController.get().afterSave();
        CustomEntitySyncController.get().afterSave();
        NpcBattleController.get().afterSave();
        HyperspaceSyncController.get().afterSave();
        FactionRepSyncController.get().afterSave();
        WorldStateSyncController.get().afterSave();
        MarketEconomySyncController.get().afterSave();
        WorldProgressSyncController.get().afterSave();
        SharedMissionController.get().afterSave();
    }

    @Override
    public void onGameSaveFailed() {
        if (script != null) script.afterSave();
        HostNewGameFlow.onGameSaveFailed();
        NpcMirrorController.get().afterSave();
        CustomEntitySyncController.get().afterSave();
        NpcBattleController.get().afterSave();
        HyperspaceSyncController.get().afterSave();
        FactionRepSyncController.get().afterSave();
        WorldStateSyncController.get().afterSave();
        MarketEconomySyncController.get().afterSave();
        WorldProgressSyncController.get().afterSave();
        SharedMissionController.get().afterSave();
    }
}
