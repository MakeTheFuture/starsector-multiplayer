package com.makethefuture.multiplayer;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import com.fs.starfarer.api.campaign.SectorAPI;

/**
 * Central lifecycle registry for all stateful Multiplayer controllers.
 * Ensures every singleton resets cleanly on {@code onGameLoad()} (preventing cross-save
 * state leaks) and runs save-hygiene hooks in a single, auditable order.
 */
public final class ControllerLifecycle {

    public interface SectorAction {
        void run(SectorAPI sector);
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

    private static final List<Entry> ENTRIES = Collections.unmodifiableList(Arrays.asList(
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
            new Entry("WorldDriftChecksumController", s -> WorldDriftChecksumController.get().reset(), null, null)
    ));

    private ControllerLifecycle() {}

    public static List<Entry> entries() {
        return ENTRIES;
    }

    /** Resets all registered stateful controllers on game load (safe with null sector in headless tests). */
    public static void resetAll(SectorAPI sector) {
        for (Entry e : ENTRIES) {
            if (e.onLoad != null) e.onLoad.run(sector);
        }
    }

    /** Runs pre-save cleanup across all registered controllers. */
    public static void beforeSaveAll(SectorAPI sector) {
        HumanPortraitBadgeController.beforeSave(sector);
        try {
            for (Entry e : ENTRIES) {
                if (e.beforeSave != null) e.beforeSave.run(sector);
            }
        } finally {
            // Other save hooks may replace or restore captains; leave every portrait unbadged.
            HumanPortraitBadgeController.beforeSave(sector);
        }
    }

    /** Restores transient state after a save completes or fails. */
    public static void afterSaveAll() {
        try {
            for (Entry e : ENTRIES) {
                if (e.afterSave != null) e.afterSave.run();
            }
        } finally {
            HumanPortraitBadgeController.afterSave();
        }
    }
}
