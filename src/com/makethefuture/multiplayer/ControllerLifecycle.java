package com.makethefuture.multiplayer;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import com.fs.starfarer.api.campaign.SectorAPI;

/**
 * Central lifecycle registry for all stateful Multiplayer controllers.
 * Ensures every singleton resets cleanly on {@code onGameLoad()} (preventing cross-save
 * state leaks), runs save-hygiene hooks in a single, auditable order (both the full
 * campaign-save phase and the backup-safe registry phase), and centralizes disconnect cleanup.
 */
public final class ControllerLifecycle {

    public interface SectorAction {
        void run(SectorAPI sector);
    }

    public interface CampaignAction {
        void run(SectorAPI sector, PartnerFleetRegistry partnerRegistry);
    }

    public interface StepObserver {
        void onStep(String phase, String name);
    }

    public static final class Entry {
        public final String name;
        public final SectorAction onLoad;
        public final SectorAction beforeSave;
        public final Runnable afterSave;

        Entry(String name, SectorAction onLoad, SectorAction beforeSave, Runnable afterSave) {
            this.name = name;
            this.onLoad = onLoad;
            this.beforeSave = beforeSave;
            this.afterSave = afterSave;
        }
    }

    public static final class CampaignStep {
        public final String name;
        public final CampaignAction action;

        CampaignStep(String name, CampaignAction action) {
            this.name = name;
            this.action = action;
        }
    }

    public static final class SessionStep {
        public final String name;
        public final Runnable action;

        SessionStep(String name, Runnable action) {
            this.name = name;
            this.action = action;
        }
    }

    private static volatile StepObserver testObserver = null;

    /** Registry-level onLoad and save-hygiene entries (also used directly by RollingExitBackupController). */
    private static final List<Entry> ENTRIES = Collections.unmodifiableList(Arrays.asList(
            new Entry("DirectSaveLoader", s -> DirectSaveLoader.clearTitleScreenCache(), null, null),
            new Entry("HumanPortraitBadgeController", s -> HumanPortraitBadgeController.onLoad(), null, null),
            new Entry("NativeTradeSession", s -> { if (s != null) NativeTradeSession.cleanupAllLeaks(s); },
                    s -> { if (s != null) NativeTradeSession.cleanupAllLeaks(s); }, null),
            new Entry("PartnerFleetController", s -> { if (s != null) PartnerFleetController.removeLeftovers(s); },
                    s -> { if (s != null) PartnerFleetController.removeLeftovers(s); }, null),
            new Entry("PartnerIntelPlugin", s -> { if (s != null) PartnerIntelPlugin.removeAll(); },
                    s -> PartnerIntelPlugin.removeAll(), null),
            new Entry("MapPingController", s -> { if (s != null) MapPingController.get().clearAll(s); }, null, null),
            new Entry("MultiplayerLootSplitController", s -> MultiplayerLootSplitController.get().reset(), null, null),
            new Entry("SharedLootController", s -> SharedLootController.get().reset(), null, null),
            new Entry("RiderLootPreviewController", s -> RiderLootPreviewController.get().reset(), null, null),
            new Entry("NpcMirrorController", s -> {
                NpcMirrorController.get().resetAll();
                if (s != null) NpcMirrorController.onLoad(s);
            }, s -> NpcMirrorController.get().beforeSave(), () -> NpcMirrorController.get().afterSave()),
            new Entry("CustomEntitySyncController", s -> {
                CustomEntitySyncController.get().resetAll();
                if (s != null) CustomEntitySyncController.onLoad(s);
            }, s -> CustomEntitySyncController.get().beforeSave(), () -> CustomEntitySyncController.get().afterSave()),
            new Entry("HyperspaceSyncController", s -> {
                HyperspaceSyncController.get().resetAll();
                if (s != null) HyperspaceSyncController.onLoad(s);
            }, s -> HyperspaceSyncController.get().beforeSave(), () -> HyperspaceSyncController.get().afterSave()),
            new Entry("FactionRepSyncController", s -> FactionRepSyncController.get().onLoad(),
                    s -> FactionRepSyncController.get().beforeSave(), () -> FactionRepSyncController.get().afterSave()),
            new Entry("WorldStateSyncController", s -> WorldStateSyncController.get().onLoad(),
                    s -> WorldStateSyncController.get().beforeSave(), () -> WorldStateSyncController.get().afterSave()),
            new Entry("MarketEconomySyncController", s -> { if (s != null) MarketEconomySyncController.get().onLoad(s); },
                    s -> MarketEconomySyncController.get().beforeSave(), () -> MarketEconomySyncController.get().afterSave()),
            new Entry("WorldProgressSyncController", s -> WorldProgressSyncController.get().onLoad(),
                    s -> WorldProgressSyncController.get().beforeSave(), () -> WorldProgressSyncController.get().afterSave()),
            new Entry("SharedMissionController", s -> { if (s != null) SharedMissionController.get().onLoad(s); },
                    s -> SharedMissionController.get().beforeSave(s), () -> SharedMissionController.get().afterSave()),
            new Entry("NpcBattleController", s -> NpcBattleController.get().onLoad(),
                    s -> NpcBattleController.get().beforeSave(), () -> NpcBattleController.get().afterSave()),
            new Entry("GuestFleetController", s -> GuestFleetController.get().onLoad(), null, null),
            new Entry("RiderFleetController", s -> RiderFleetController.get().onLoad(), null, null),
            new Entry("LiveCombatController", s -> LiveCombatController.get().resetForTests(), null, null),
            new Entry("MultiplayerChatUI", s -> MultiplayerChatUI.get().reset(), null, null),
            new Entry("SharedFleetMirrorController", s -> SharedFleetMirrorController.get().reset(), null, null),
            new Entry("SharedScreenSyncController", s -> SharedScreenSyncController.get().reset(), null, null),
            new Entry("RiderOfficerController", s -> RiderOfficerController.get().reset(), null, null),
            new Entry("RiderCombatParity", s -> RiderCombatParity.get().reset(), null, null),
            new Entry("MultiplayerHudPanel", s -> {
                MultiplayerHudPanel.get().hide();
            }, null, null),
            new Entry("OrbitAndClockSyncController", s -> OrbitAndClockSyncController.get().reset(), null, null),
            new Entry("FleetWarningPopupController", s -> FleetWarningPopupController.get().reset(), null, null),
            new Entry("CombatPauseController", s -> CombatPauseController.get().reset(), null, null),
            new Entry("CampaignSpeedAndPauseController", s -> CampaignSpeedAndPauseController.get().reset(s), null, null),
            new Entry("ContactsAndWorldManagersController", s -> ContactsAndWorldManagersController.get().resetAll(), null, null),
            new Entry("FollowLinesRenderer", s -> FollowLinesRenderer.get().reset(), null, null),
            new Entry("FollowPartnerController", s -> FollowPartnerController.get().reset(), null, null),
            new Entry("PartnerTradeController", s -> PartnerTradeController.get().resetForTests(), null, null),
            new Entry("PlayerFactionSyncController", s -> PlayerFactionSyncController.get().resetAll(), null, null),
            new Entry("RiderHostDisconnectController", s -> RiderHostDisconnectController.get().reset(), null, null),
            new Entry("RollingExitBackupController", s -> RollingExitBackupController.get().reset(), null, null),
            new Entry("RiderTradeLockController", s -> RiderTradeLockController.get().reset(), null, null),
            new Entry("SharedRadarController", s -> SharedRadarController.get().reset(), null, null),
            new Entry("SpaceEntitiesSyncController", s -> SpaceEntitiesSyncController.get().resetAll(), null, null),
            new Entry("WorldDriftChecksumController", s -> WorldDriftChecksumController.get().reset(), null, null),
            new Entry("MultiplayerSyncAPI", s -> com.makethefuture.multiplayer.api.MultiplayerSyncAPI.onGameLoad(), null, null)
    ));

    /** Ordered campaign-script pre-save phase (invoked by MultiplayerCampaignScript.beforeSave). */
    private static final List<CampaignStep> CAMPAIGN_BEFORE_SAVE = Collections.unmodifiableList(Arrays.asList(
            new CampaignStep("NpcMirrorController", (s, r) -> NpcMirrorController.get().beforeSave()),
            new CampaignStep("PartnerFleetRegistry", (s, r) -> { if (r != null) r.beforeSave(); }),
            new CampaignStep("GuestFleetController", (s, r) -> GuestFleetController.get().beforeSave()),
            new CampaignStep("CustomEntitySyncController", (s, r) -> CustomEntitySyncController.get().beforeSave()),
            new CampaignStep("NpcBattleController", (s, r) -> NpcBattleController.get().beforeSave()),
            new CampaignStep("HyperspaceSyncController", (s, r) -> HyperspaceSyncController.get().beforeSave()),
            new CampaignStep("FactionRepSyncController", (s, r) -> FactionRepSyncController.get().beforeSave()),
            new CampaignStep("MarketEconomySyncController", (s, r) -> MarketEconomySyncController.get().beforeSave()),
            new CampaignStep("WorldProgressSyncController", (s, r) -> WorldProgressSyncController.get().beforeSave()),
            new CampaignStep("PlayerFactionSyncController", (s, r) -> PlayerFactionSyncController.get().beforeSave()),
            new CampaignStep("SpaceEntitiesSyncController", (s, r) -> SpaceEntitiesSyncController.get().beforeSave()),
            new CampaignStep("ContactsAndWorldManagersController", (s, r) -> ContactsAndWorldManagersController.get().beforeSave()),
            new CampaignStep("CampaignSpeedAndPauseController", (s, r) -> CampaignSpeedAndPauseController.get().beforeSave(s)),
            new CampaignStep("SharedMissionController", (s, r) -> SharedMissionController.get().beforeSave(s)),
            new CampaignStep("MapPingController", (s, r) -> MapPingController.get().beforeSave(s)),
            new CampaignStep("FollowPartnerController", (s, r) -> FollowPartnerController.get().beforeSave()),
            new CampaignStep("MultiplayerHudPanel", (s, r) -> MultiplayerHudPanel.get().hide()),
            new CampaignStep("NativeTradeSession", (s, r) -> NativeTradeSession.cleanupAllLeaks(s)),
            new CampaignStep("LiveCombatGame", (s, r) -> LiveCombatGame.cleanupTempFleets())
    ));

    /** Ordered campaign-script post-save restore phase (invoked by MultiplayerCampaignScript.afterSave). */
    private static final List<CampaignStep> CAMPAIGN_AFTER_SAVE = Collections.unmodifiableList(Arrays.asList(
            new CampaignStep("PartnerFleetRegistry", (s, r) -> { if (r != null) r.afterSave(); }),
            new CampaignStep("NpcMirrorController", (s, r) -> NpcMirrorController.get().afterSave()),
            new CampaignStep("CustomEntitySyncController", (s, r) -> CustomEntitySyncController.get().afterSave()),
            new CampaignStep("NpcBattleController", (s, r) -> NpcBattleController.get().afterSave()),
            new CampaignStep("HyperspaceSyncController", (s, r) -> HyperspaceSyncController.get().afterSave()),
            new CampaignStep("FactionRepSyncController", (s, r) -> FactionRepSyncController.get().afterSave()),
            new CampaignStep("MarketEconomySyncController", (s, r) -> MarketEconomySyncController.get().afterSave()),
            new CampaignStep("WorldProgressSyncController", (s, r) -> WorldProgressSyncController.get().afterSave()),
            new CampaignStep("PlayerFactionSyncController", (s, r) -> PlayerFactionSyncController.get().afterSave()),
            new CampaignStep("SpaceEntitiesSyncController", (s, r) -> SpaceEntitiesSyncController.get().afterSave()),
            new CampaignStep("ContactsAndWorldManagersController", (s, r) -> ContactsAndWorldManagersController.get().afterSave()),
            new CampaignStep("SharedMissionController", (s, r) -> SharedMissionController.get().afterSave())
    ));

    /** Ordered campaign-tick disconnect cleanup (invoked on linked -> unlinked transition in MultiplayerCampaignScript.advance). */
    private static final List<CampaignStep> CAMPAIGN_DISCONNECT = Collections.unmodifiableList(Arrays.asList(
            new CampaignStep("SharedScreenSyncController", (s, r) -> SharedScreenSyncController.get().onCampaignDisconnect(s)),
            new CampaignStep("PartnerFleetRegistry", (s, r) -> { if (r != null) r.reset(); }),
            new CampaignStep("NativeTradeSession", (s, r) -> NativeTradeSession.cleanupAllLeaks(s))
    ));

    /** Ordered session-shutdown disconnect cleanup (invoked by MultiplayerSession.shutdownAll). */
    private static final List<SessionStep> SESSION_DISCONNECT = Collections.unmodifiableList(Arrays.asList(
            new SessionStep("SharedScreenSyncController", () -> SharedScreenSyncController.get().onSessionDisconnect()),
            new SessionStep("HumanPortraitBadgeController", () -> HumanPortraitBadgeController.disconnect()),
            new SessionStep("MultiplayerSyncAPI", () -> com.makethefuture.multiplayer.api.MultiplayerSyncAPI.onSessionDisconnect())
    ));

    private ControllerLifecycle() {}

    public static List<Entry> entries() {
        return ENTRIES;
    }

    public static List<CampaignStep> campaignBeforeSaveSteps() {
        return CAMPAIGN_BEFORE_SAVE;
    }

    public static List<CampaignStep> campaignAfterSaveSteps() {
        return CAMPAIGN_AFTER_SAVE;
    }

    public static List<CampaignStep> campaignDisconnectSteps() {
        return CAMPAIGN_DISCONNECT;
    }

    public static List<SessionStep> sessionDisconnectSteps() {
        return SESSION_DISCONNECT;
    }

    public static void setStepObserverForTests(StepObserver observer) {
        testObserver = observer;
    }

    private static void notifyStep(String phase, String name) {
        StepObserver obs = testObserver;
        if (obs != null) obs.onStep(phase, name);
    }

    /** Resets all registered stateful controllers on game load (safe with null sector in headless tests). */
    public static void resetAll(SectorAPI sector) {
        for (Entry e : ENTRIES) {
            if (e.onLoad != null) {
                notifyStep("onLoad", e.name);
                e.onLoad.run(sector);
            }
        }
    }

    /** Runs the ordered campaign-script pre-save phase (preserving instance-specific PartnerFleetRegistry). */
    public static void beforeCampaignSave(SectorAPI sector, PartnerFleetRegistry partnerRegistry) {
        for (CampaignStep step : CAMPAIGN_BEFORE_SAVE) {
            notifyStep("campaignBeforeSave", step.name);
            step.action.run(sector, partnerRegistry);
        }
    }

    /** Runs the ordered campaign-script post-save restore phase (preserving instance-specific PartnerFleetRegistry). */
    public static void afterCampaignSave(PartnerFleetRegistry partnerRegistry) {
        for (CampaignStep step : CAMPAIGN_AFTER_SAVE) {
            notifyStep("campaignAfterSave", step.name);
            step.action.run(null, partnerRegistry);
        }
    }

    /** Runs pre-save cleanup across all registered controllers (used by both full saves and RollingExitBackupController). */
    public static void beforeSaveAll(SectorAPI sector) {
        notifyStep("beforeSaveAll", "HumanPortraitBadgeController:pre");
        HumanPortraitBadgeController.beforeSave(sector);
        try {
            for (Entry e : ENTRIES) {
                if (e.beforeSave != null) {
                    notifyStep("beforeSaveAll", e.name);
                    e.beforeSave.run(sector);
                }
            }
        } finally {
            // Other save hooks may replace or restore captains; leave every portrait unbadged.
            notifyStep("beforeSaveAll", "HumanPortraitBadgeController:post");
            HumanPortraitBadgeController.beforeSave(sector);
        }
    }

    /** Restores transient state after a save completes or fails (used by both full saves and RollingExitBackupController). */
    public static void afterSaveAll() {
        try {
            for (Entry e : ENTRIES) {
                if (e.afterSave != null) {
                    notifyStep("afterSaveAll", e.name);
                    e.afterSave.run();
                }
            }
        } finally {
            notifyStep("afterSaveAll", "HumanPortraitBadgeController");
            HumanPortraitBadgeController.afterSave();
        }
    }

    /** Runs registered campaign-level disconnect cleanup when a linked session ends. */
    public static void onCampaignDisconnect(SectorAPI sector, PartnerFleetRegistry partnerRegistry) {
        for (CampaignStep step : CAMPAIGN_DISCONNECT) {
            notifyStep("campaignDisconnect", step.name);
            step.action.run(sector, partnerRegistry);
        }
    }

    /** Runs registered session-level disconnect cleanup during MultiplayerSession.shutdownAll. */
    public static void onSessionDisconnect() {
        for (SessionStep step : SESSION_DISCONNECT) {
            notifyStep("sessionDisconnect", step.name);
            step.action.run();
        }
    }
}
