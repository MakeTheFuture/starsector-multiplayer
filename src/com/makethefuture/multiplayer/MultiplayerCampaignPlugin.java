package com.makethefuture.multiplayer;

import com.fs.starfarer.api.PluginPick;
import com.fs.starfarer.api.campaign.BaseCampaignPlugin;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.BattleAutoresolverPlugin;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;

/**
 * Campaign plugin for clicks on shown Commander NPC fleets (0.3.0: normal battle, unless that fleet is locked).
 * Transient: never written into saves; added again on every game load.
 */
public final class MultiplayerCampaignPlugin extends BaseCampaignPlugin {
    public static final String ID = "multiplayer_campaign_plugin";

    @Override
    public String getId() { return ID; }

    @Override
    public boolean isTransient() { return true; }

    /** True if the clicked thing is a Phase 1 mirrored NPC fleet. */
    public static boolean isNpcMirror(SectorEntityToken target) {
        if (target == null) return false;
        try {
            return target.getMemoryWithoutUpdate() != null
                    && target.getMemoryWithoutUpdate().contains(NpcMirrorController.MIRROR_FLAG);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** True if the clicked fleet is a shown Officer mission/quest fleet on the Commander's map. */
    public static boolean isQuestNpcMirror(SectorEntityToken target) {
        if (target == null) return false;
        try {
            return target.getMemoryWithoutUpdate() != null
                    && target.getMemoryWithoutUpdate().contains(NpcMirrorController.QUEST_MIRROR_FLAG);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 0.3.0/0.4.0: shown Commander NPC fleets can be engaged normally unless another player is already
     * fighting that fleet; shown Officer mission fleets display a short note on the Commander's side.
     */
    @Override
    public PluginPick<InteractionDialogPlugin> pickInteractionDialogPlugin(SectorEntityToken interactionTarget) {
        if (isQuestNpcMirror(interactionTarget)) {
            return new PluginPick<InteractionDialogPlugin>(
                    new NpcMirrorDialogPlugin(NpcMirrorDialogPlugin.QUEST_MESSAGE), PickPriority.HIGHEST);
        }
        // 0.5.0: clicking your partner's fleet opens the partner menu.
        if (PartnerInteractionDialogPlugin.isPartnerFleet(interactionTarget) && MultiplayerSession.get().isLinked()) {
            return new PluginPick<InteractionDialogPlugin>(new PartnerInteractionDialogPlugin(), PickPriority.HIGHEST);
        }
        // 0.6.0 / 0.10.1: while a partner is fighting a mobile computer fleet here, clicking that
        // enemy fleet opens the Join Battle menu. NEVER intercept stations, planets, or markets —
        // clicking a station/planet/market must always open its own vanilla dialog.
        if (interactionTarget != null
                && MultiplayerSession.get().isLinked()
                && LiveCombatController.get().getPhase() == LiveCombatController.Phase.CAN_JOIN
                && shouldInterceptCoopTarget(interactionTarget)
                && (LiveCombatGame.matchesActiveCoopEnemy(interactionTarget)
                    || isPartnerFightingNear(interactionTarget))) {
            return new PluginPick<InteractionDialogPlugin>(new PartnerInteractionDialogPlugin(), PickPriority.HIGHEST);
        }
        if (isNpcMirror(interactionTarget) && NpcBattleController.get().isLockedForOfficer(interactionTarget)) {
            return new PluginPick<InteractionDialogPlugin>(new NpcMirrorDialogPlugin(), PickPriority.HIGHEST);
        }
        return null;
    }

    /**
     * Pure decision: returns true only for a non-player, non-station mobile CampaignFleetAPI that is not
     * attached to a colony market. Stations, planets, custom entities, and markets are never intercepted.
     */
    public static boolean shouldInterceptCoopTarget(boolean isPlayerFleet, boolean isCampaignFleet,
                                                    boolean isStationMode, boolean hasMarket) {
        return isCampaignFleet && !isPlayerFleet && !isStationMode && !hasMarket;
    }

    static boolean shouldInterceptCoopTarget(SectorEntityToken target) {
        if (target == null) return false;
        boolean isFleet = target instanceof CampaignFleetAPI;
        boolean isPlayer = isFleet && ((CampaignFleetAPI) target).isPlayerFleet();
        boolean isStation = isFleet && ((CampaignFleetAPI) target).isStationMode();
        boolean hasMarket = false;
        try { hasMarket = target.getMarket() != null; } catch (RuntimeException ignored) {}
        return shouldInterceptCoopTarget(isPlayer, isFleet, isStation, hasMarket);
    }

    /** True when the peer invited us to the current battle or is already participating in it. */
    static boolean isActiveCoopPeer(LiveCombatController live, String peerId) {
        if (live == null || peerId == null || peerId.isEmpty()) return false;
        if (peerId.equals(live.getInviterPeerId())) return true;
        for (com.makethefuture.multiplayer.net.CombatProtocol.Participant part : live.getParticipants()) {
            if (part != null && peerId.equals(part.peerId)) return true;
        }
        return false;
    }

    /** The clicked fleet is close to the partner's fleet, so it is likely the fleet the partner is fighting. */
    static boolean isPartnerFightingNear(SectorEntityToken target) {
        try {
            if (target == null || target.getContainingLocation() == null) return false;
            for (CampaignFleetAPI f : target.getContainingLocation().getFleets()) {
                if (f != null && PartnerInteractionDialogPlugin.isPartnerFleet(f) && f.getLocation() != null
                        && isActiveCoopPeer(LiveCombatController.get(), PartnerFleetController.peerIdOf(f))
                        && target.getLocation() != null
                        && com.fs.starfarer.api.util.Misc.getDistance(f.getLocation(), target.getLocation()) < 1500f) {
                    return true;
                }
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    /**
     * 0.10.1: Disables vanilla auto-resolve damage ticks for our campaign skirmish visual BattleAPI
     * (Battle.doAutoresolveRound immediately returns when pickAutoresolver returns null), while keeping
     * Starsector's authentic native crossed-swords battle icon and flashes intact.
     */
    @Override
    public PluginPick<BattleAutoresolverPlugin> pickBattleAutoresolverPlugin(BattleAPI battle) {
        if (LiveCombatGame.isVisualSkirmishBattle(battle)) {
            return new PluginPick<BattleAutoresolverPlugin>(null, PickPriority.HIGHEST);
        }
        return null;
    }

    /** Removes any earlier copy and registers a fresh transient copy. */
    public static void register(SectorAPI sector) {
        if (sector == null) return;
        sector.unregisterPlugin(ID);
        sector.registerPlugin(new MultiplayerCampaignPlugin());
    }

    /**
     * 0.10.0: When joining a live Co-op or PvP battle and we have received the Authority's CB_MAP
     * (map dimensions & Battle Objectives), supply a BattleCreationPlugin that initializes the exact
     * same map size and objective layout (180-degree flipped in PvP) so both players fight on an
     * identical tactical map.
     */
    @Override
    public PluginPick<com.fs.starfarer.api.campaign.BattleCreationPlugin> pickBattleCreationPlugin(SectorEntityToken opponent) {
        LiveCombatController lc = LiveCombatController.get();
        if (MultiplayerSession.get().isLinked() && lc != null && !lc.isAuthority() && lc.hasSyncedMap()
                && (lc.isInLiveBattle() || lc.getPhase() == LiveCombatController.Phase.JOIN_REQUESTED)) {
            return new PluginPick<com.fs.starfarer.api.campaign.BattleCreationPlugin>(
                    new SyncedBattleCreationPlugin(), PickPriority.MOD_SPECIFIC);
        }
        return null;
    }

    /** Pure: matches vanilla BattleCreationPluginImpl standoff range for synced battle maps. */
    public static float syncedStandoffRange(boolean hasObjectives, float mapHeight) {
        return hasObjectives ? Math.max(6000f, mapHeight - 4500f) : 6000f;
    }

    /** Initializes exact map dimensions and Battle Objectives from Authority's CB_MAP manifest. */
    private static final class SyncedBattleCreationPlugin extends com.fs.starfarer.api.impl.combat.BattleCreationPluginImpl {
        @Override
        public void initBattle(com.fs.starfarer.api.combat.BattleCreationContext context,
                               com.fs.starfarer.api.mission.MissionDefinitionAPI loader) {
            LiveCombatController lc = LiveCombatController.get();
            boolean prevObj = context != null && context.objectivesAllowed;
            if (context != null) context.objectivesAllowed = false;
            super.initBattle(context, loader);
            if (context != null) context.objectivesAllowed = prevObj;
            if (lc != null && lc.hasSyncedMap() && loader != null) {
                float mw = lc.getSyncedMapWidth();
                float mh = lc.getSyncedMapHeight();
                loader.initMap(-mw / 2f, mw / 2f, -mh / 2f, mh / 2f);
                if (context != null) {
                    context.setStandoffRange(syncedStandoffRange(!lc.getSyncedObjectives().isEmpty(), mh));
                    context.setFlankDeploymentDistance(mh / 2f);
                }
                boolean pvpFlip = com.makethefuture.multiplayer.net.CombatProtocol.shouldRotatePvpFrame(lc.isPvp(), lc.getLocalSide());
                for (com.makethefuture.multiplayer.net.CombatProtocol.ObjectiveState raw : lc.getSyncedObjectives()) {
                    com.makethefuture.multiplayer.net.CombatProtocol.ObjectiveState obj =
                            com.makethefuture.multiplayer.net.CombatProtocol.transformObjective(raw, pvpFlip);
                    if (obj == null || obj.type.isEmpty()) continue;
                    try {
                        loader.addObjective(obj.x, obj.y, obj.type);
                    } catch (RuntimeException ignored) {}
                }
            }
        }
    }
}
