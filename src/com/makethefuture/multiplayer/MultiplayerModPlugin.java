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
    public static final String MOD_VERSION = "2.0.0";
    private static final Logger log = Global.getLogger(MultiplayerModPlugin.class);

    private static MultiplayerCampaignScript script;

    @Override
    public void onApplicationLoad() throws Exception {
        StarterShipCatalog.warmCache();
        MultiplayerConfig cfg = MultiplayerConfig.get();
        // Guests can join from the main menu before any campaign is loaded.
        MultiplayerHelperClient.setDefaultPortFromConfig(cfg.helperPort);
        log.info("Multiplayer " + MOD_VERSION + " loaded. Role setting: " + cfg.effectiveRoleSetting()
                + ", port " + cfg.port + ", host " + cfg.hostAddress);
    }

    @Override
    public void onGameLoad(boolean newGame) {
        SectorAPI sector = Global.getSector();
        if (sector == null) return;

        ControllerLifecycle.resetAll(sector);
        GuestFleetController.applyConfiguredPlayerName(sector);

        sector.removeTransientScriptsOfClass(MultiplayerCampaignScript.class);
        script = new MultiplayerCampaignScript();
        sector.addTransientScript(script);

        sector.getListenerManager().removeListenerOfClass(MultiplayerHotkeyListener.class);
        sector.getListenerManager().addListener(new MultiplayerHotkeyListener(), true);
        sector.getListenerManager().removeListenerOfClass(RiderLootPreviewController.class);
        sector.getListenerManager().addListener(RiderLootPreviewController.get(), true);

        MultiplayerHelperClient.setDefaultPortFromConfig(MultiplayerConfig.get().helperPort);
        MultiplayerSession.get().onCampaignLoaded();
        HostNewGameFlow.onCampaignLoaded();
        // Clicks on shown Commander NPC fleets open the normal encounter, unless that fleet is busy.
        MultiplayerCampaignPlugin.register(sector);
    }

    @Override
    public void beforeGameSave() {
        if (script != null) script.beforeSave();
        ControllerLifecycle.beforeSaveAll(Global.getSector());
    }

    @Override
    public void afterGameSave() {
        if (script != null) script.afterSave();
        HostNewGameFlow.onAfterGameSave();
        ControllerLifecycle.afterSaveAll();
    }

    @Override
    public void onGameSaveFailed() {
        if (script != null) script.afterSave();
        HostNewGameFlow.onGameSaveFailed();
        ControllerLifecycle.afterSaveAll();
    }
}
