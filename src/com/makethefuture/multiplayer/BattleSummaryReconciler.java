package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetEncounterContextPlugin;
import com.fs.starfarer.api.campaign.FleetEncounterContextPlugin.DataForEncounterSide;
import com.fs.starfarer.api.campaign.FleetEncounterContextPlugin.EngagementOutcome;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.FleetEncounterContext;
import com.fs.starfarer.api.mission.FleetSide;
import com.makethefuture.multiplayer.net.CombatProtocol;

/**
 * Holistic vanilla-native reconciler for post-battle summary screens.
 *
 * Starsector computes {@link com.fs.starfarer.api.combat.EngagementResultAPI} independently on each
 * client from its local combat simulation, and {@link RiderMirroredDialogPlugin} previously passed
 * {@code null} for {@link FleetEncounterContextPlugin} to {@code VisualPanelAPI.showFleetInfo(...)}.
 *
 * This helper reconciles both surfaces from the Host/authority's authoritative {@link CombatProtocol.Aftermath}:
 * 1. Reconciles win/loss, surviving/deployed/reserve/retreated/disabled/destroyed ship counts, and
 *    damage/kill stats for {@link LiveBattleDialogPlugin} (Own-Fleet co-op joiners and PvP).
 * 2. Builds a vanilla-native {@link FleetEncounterContext} populated with per-side
 *    {@link FleetEncounterContextPlugin.DataForEncounterSide} (including {@code getOwnCasualties()},
 *    {@code getDeployedInLastEngagement()}, {@code getInReserveDuringLastEngagement()},
 *    {@code getRetreatedFromLastEngagement()}, {@code getDisabledInLastEngagement()}, and
 *    {@code getDestroyedInLastEngagement()}) so Starsector's native {@code VisualPanelAPI.showFleetInfo}
 *    renders the exact same post-battle summary panel on Ride-Along players as on the Host.
 */
public final class BattleSummaryReconciler {
    private BattleSummaryReconciler() {}

    /** Optional factory hook for creating display-only FleetMemberAPI instances for destroyed ships no longer in a fleet. */
    public interface MemberCreator {
        FleetMemberAPI create(String hullOrVariantId, String shipName, String key);
    }

    /** Authoritative, perspective-adjusted post-battle summary counts and stats. */
    public static final class ReconciledSummary {
        public final Boolean playerWon;
        public final int ownDeployed;
        public final int ownReserves;
        public final int ownRetreated;
        public final int ownDisabled;
        public final int ownDestroyed;
        public final int ownSurviving;
        public final float ownDamageDealt;
        public final int ownKills;

        public final int foeDeployed;
        public final int foeReserves;
        public final int foeRetreated;
        public final int foeDisabled;
        public final int foeDestroyed;
        public final int foeSurviving;
        public final float foeDamageDealt;
        public final int foeKills;

        public final String outcomeCode;
        public final boolean fromAuthoritativeAftermath;

        public ReconciledSummary(Boolean playerWon,
                                 int ownDeployed, int ownReserves, int ownRetreated,
                                 int ownDisabled, int ownDestroyed, int ownSurviving,
                                 float ownDamageDealt, int ownKills,
                                 int foeDeployed, int foeReserves, int foeRetreated,
                                 int foeDisabled, int foeDestroyed, int foeSurviving,
                                 float foeDamageDealt, int foeKills,
                                 String outcomeCode, boolean fromAuthoritativeAftermath) {
            this.playerWon = playerWon;
            this.ownDeployed = ownDeployed;
            this.ownReserves = ownReserves;
            this.ownRetreated = ownRetreated;
            this.ownDisabled = ownDisabled;
            this.ownDestroyed = ownDestroyed;
            this.ownSurviving = ownSurviving;
            this.ownDamageDealt = ownDamageDealt;
            this.ownKills = ownKills;
            this.foeDeployed = foeDeployed;
            this.foeReserves = foeReserves;
            this.foeRetreated = foeRetreated;
            this.foeDisabled = foeDisabled;
            this.foeDestroyed = foeDestroyed;
            this.foeSurviving = foeSurviving;
            this.foeDamageDealt = foeDamageDealt;
            this.foeKills = foeKills;
            this.outcomeCode = outcomeCode == null ? "" : outcomeCode;
            this.fromAuthoritativeAftermath = fromAuthoritativeAftermath;
        }
    }

    /** True when the Aftermath contains per-ship authoritative side + status entries. */
    public static boolean hasAuthoritativeShipStatuses(CombatProtocol.Aftermath aftermath) {
        if (aftermath == null || aftermath.ships.isEmpty()) return false;
        for (CombatProtocol.ShipOutcome o : aftermath.ships) {
            if (o != null && (o.side == 0 || o.side == 1)) return true;
        }
        return false;
    }

    /**
     * Resolves the {@link FleetSide} that won from the local client's perspective so non-authority
     * clients can pass the authoritative winner to {@code engine.endCombat(0f, winningSide)}.
     */
    public static FleetSide winningFleetSideForLocal(CombatProtocol.Aftermath aftermath, boolean localIsSide0) {
        if (aftermath == null) return null;
        if ("0".equals(aftermath.winner)) {
            return localIsSide0 ? FleetSide.PLAYER : FleetSide.ENEMY;
        }
        if ("1".equals(aftermath.winner)) {
            return localIsSide0 ? FleetSide.ENEMY : FleetSide.PLAYER;
        }
        if (aftermath.enemyDefeated) {
            return localIsSide0 ? FleetSide.PLAYER : FleetSide.ENEMY;
        }
        return null;
    }

    /** Maps an authoritative {@link CombatProtocol.Aftermath} to Starsector's native {@link FleetEncounterContextPlugin.EngagementOutcome}. */
    public static FleetEncounterContextPlugin.EngagementOutcome outcomeFor(CombatProtocol.Aftermath aftermath) {
        if (aftermath == null) return null;
        if (aftermath.outcomeCode != null && !aftermath.outcomeCode.isEmpty()) {
            try {
                return FleetEncounterContextPlugin.EngagementOutcome.valueOf(aftermath.outcomeCode);
            } catch (IllegalArgumentException ignored) {}
        }
        if ("0".equals(aftermath.winner) || aftermath.enemyDefeated) {
            return aftermath.enemyDefeated
                    ? EngagementOutcome.BATTLE_PLAYER_WIN_TOTAL
                    : EngagementOutcome.BATTLE_PLAYER_WIN;
        }
        if ("1".equals(aftermath.winner)) {
            return EngagementOutcome.BATTLE_ENEMY_WIN;
        }
        return EngagementOutcome.BATTLE_PLAYER_WIN;
    }

    /**
     * Pure: reconciles post-battle summary outcome, ship counts, and combat stats from the Host/authority's
     * authoritative {@link CombatProtocol.Aftermath}. Falls back to local counts only when no authoritative
     * aftermath is available or when an Own-Fleet co-op joiner withdrew early while the battle continues.
     */
    public static ReconciledSummary reconcileSummary(CombatProtocol.Aftermath aftermath,
                                                     boolean localIsSide0,
                                                     boolean withdrewEarly,
                                                     Boolean fallbackWon,
                                                     int fallbackOwnSurviving,
                                                     int fallbackOwnRetreated,
                                                     int fallbackOwnDisabled,
                                                     int fallbackOwnDestroyed,
                                                     int fallbackFoeSurviving,
                                                     int fallbackFoeDisabled,
                                                     int fallbackFoeDestroyed) {
        if (aftermath == null || withdrewEarly || !hasAuthoritativeShipStatuses(aftermath)) {
            int ownDep = Math.max(0, fallbackOwnSurviving - fallbackOwnRetreated);
            return new ReconciledSummary(
                    fallbackWon,
                    ownDep, 0, fallbackOwnRetreated, fallbackOwnDisabled, fallbackOwnDestroyed, fallbackOwnSurviving,
                    0f, 0,
                    fallbackFoeSurviving, 0, 0, fallbackFoeDisabled, fallbackFoeDestroyed, fallbackFoeSurviving,
                    0f, 0,
                    "", false);
        }

        int ownSide = localIsSide0 ? 0 : 1;
        int foeSide = localIsSide0 ? 1 : 0;

        Boolean won = fallbackWon;
        if ("0".equals(aftermath.winner)) {
            won = Boolean.valueOf(localIsSide0);
        } else if ("1".equals(aftermath.winner)) {
            won = Boolean.valueOf(!localIsSide0);
        } else if (aftermath.enemyDefeated) {
            won = Boolean.valueOf(localIsSide0);
        }

        int ownDep = 0, ownRes = 0, ownRet = 0, ownDis = 0, ownDest = 0, ownKills = 0;
        int foeDep = 0, foeRes = 0, foeRet = 0, foeDis = 0, foeDest = 0, foeKills = 0;
        float ownDmg = 0f, foeDmg = 0f;

        for (CombatProtocol.ShipOutcome o : aftermath.ships) {
            if (o == null || (o.side != 0 && o.side != 1)) continue;
            String st = CombatProtocol.normalizeShipStatus(o.status, o.lost);
            if (o.side == ownSide) {
                if (CombatProtocol.SHIP_STATUS_SURVIVING.equals(st)) ownDep++;
                else if (CombatProtocol.SHIP_STATUS_RESERVE.equals(st)) ownRes++;
                else if (CombatProtocol.SHIP_STATUS_RETREATED.equals(st)) ownRet++;
                else if (CombatProtocol.SHIP_STATUS_DISABLED.equals(st)) ownDis++;
                else if (CombatProtocol.SHIP_STATUS_DESTROYED.equals(st)) ownDest++;
                ownDmg += Math.max(0f, o.damageDealt);
                ownKills += Math.max(0, o.kills);
            } else if (o.side == foeSide) {
                if (CombatProtocol.SHIP_STATUS_SURVIVING.equals(st)) foeDep++;
                else if (CombatProtocol.SHIP_STATUS_RESERVE.equals(st)) foeRes++;
                else if (CombatProtocol.SHIP_STATUS_RETREATED.equals(st)) foeRet++;
                else if (CombatProtocol.SHIP_STATUS_DISABLED.equals(st)) foeDis++;
                else if (CombatProtocol.SHIP_STATUS_DESTROYED.equals(st)) foeDest++;
                foeDmg += Math.max(0f, o.damageDealt);
                foeKills += Math.max(0, o.kills);
            }
        }

        if (ownDmg <= 0f) ownDmg = localIsSide0 ? aftermath.totalDamageSide0 : aftermath.totalDamageSide1;
        if (foeDmg <= 0f) foeDmg = localIsSide0 ? aftermath.totalDamageSide1 : aftermath.totalDamageSide0;

        int ownSurv = ownDep + ownRes + ownRet;
        int foeSurv = foeDep + foeRes + foeRet;

        return new ReconciledSummary(
                won,
                ownDep, ownRes, ownRet, ownDis, ownDest, ownSurv, ownDmg, ownKills,
                foeDep, foeRes, foeRet, foeDis, foeDest, foeSurv, foeDmg, foeKills,
                aftermath.outcomeCode, true);
    }

    /**
     * Vanilla-native {@link FleetEncounterContext} populated from the Host's authoritative
     * {@link CombatProtocol.Aftermath}. Passed directly to {@code VisualPanelAPI.showFleetInfo(..., context)}
     * so Starsector's native {@code o00O} panel renders the exact Deployed / Held in reserve / Retreated /
     * Disabled or destroyed / Completely destroyed sections on Ride-Along and Joiner clients.
     */
    public static final class MirroredEncounterContext extends FleetEncounterContext {
        private final CampaignFleetAPI playerFleet;
        private final CampaignFleetAPI enemyFleet;
        private final DataForEncounterSide playerData;
        private final DataForEncounterSide enemyData;
        private final ReconciledSummary summary;

        MirroredEncounterContext(CampaignFleetAPI playerFleet,
                                 CampaignFleetAPI enemyFleet,
                                 DataForEncounterSide playerData,
                                 DataForEncounterSide enemyData,
                                 EngagementOutcome outcome,
                                 ReconciledSummary summary) {
            this.playerFleet = playerFleet;
            this.enemyFleet = enemyFleet;
            this.playerData = playerData;
            this.enemyData = enemyData;
            this.lastOutcome = outcome;
            this.engagedInHostilities = true;
            this.engagedInActualBattle = true;
            this.summary = summary;
        }

        @Override
        public DataForEncounterSide getDataFor(CampaignFleetAPI fleet) {
            if (fleet == null) return null;
            if (fleet == playerFleet) return playerData;
            if (fleet == enemyFleet) return enemyData;
            if (playerFleet != null && playerFleet.getId() != null && playerFleet.getId().equals(fleet.getId())) {
                return playerData;
            }
            if (enemyFleet != null && enemyFleet.getId() != null && enemyFleet.getId().equals(fleet.getId())) {
                return enemyData;
            }
            return null;
        }

        @Override
        public EngagementOutcome getLastEngagementOutcome() {
            return lastOutcome;
        }

        public ReconciledSummary getReconciledSummary() {
            return summary;
        }
    }

    /**
     * Builds a vanilla-native {@link MirroredEncounterContext} for {@code VisualPanelAPI.showFleetInfo}.
     * Returns {@code null} when no authoritative aftermath is available.
     */
    public static MirroredEncounterContext buildMirroredEncounterContext(CombatProtocol.Aftermath aftermath,
                                                                         CampaignFleetAPI playerFleet,
                                                                         CampaignFleetAPI enemyFleet) {
        if (!hasAuthoritativeShipStatuses(aftermath)) return null;
        List<FleetMemberAPI> pMembers = safeMembers(playerFleet);
        List<FleetMemberAPI> eMembers = safeMembers(enemyFleet);
        return buildMirroredEncounterContext(aftermath, playerFleet, pMembers, enemyFleet, eMembers, defaultCreator());
    }

    /** Pure/headless-testable overload accepting explicit member lists and fallback display-member creator. */
    public static MirroredEncounterContext buildMirroredEncounterContext(CombatProtocol.Aftermath aftermath,
                                                                         CampaignFleetAPI playerFleet,
                                                                         List<FleetMemberAPI> playerMembers,
                                                                         CampaignFleetAPI enemyFleet,
                                                                         List<FleetMemberAPI> enemyMembers,
                                                                         MemberCreator fallbackCreator) {
        if (!hasAuthoritativeShipStatuses(aftermath)) return null;
        EngagementOutcome outcome = outcomeFor(aftermath);
        boolean playerWon = outcome == EngagementOutcome.BATTLE_PLAYER_WIN
                || outcome == EngagementOutcome.BATTLE_PLAYER_WIN_TOTAL
                || (outcome != EngagementOutcome.BATTLE_ENEMY_WIN
                        && outcome != EngagementOutcome.BATTLE_ENEMY_WIN_TOTAL
                        && "0".equals(aftermath.winner));

        DataForEncounterSide pData = new DataForEncounterSide(playerFleet);
        DataForEncounterSide eData = new DataForEncounterSide(enemyFleet);
        pData.setWonLastEngagement(playerWon);
        eData.setWonLastEngagement(!playerWon);

        populateSideData(pData, aftermath.ships, 0, playerMembers, fallbackCreator);
        populateSideData(eData, aftermath.ships, 1, enemyMembers, fallbackCreator);

        ReconciledSummary summary = reconcileSummary(
                aftermath, true, false, Boolean.valueOf(playerWon),
                0, 0, 0, 0, 0, 0, 0);
        return new MirroredEncounterContext(playerFleet, enemyFleet, pData, eData, outcome, summary);
    }

    private static void populateSideData(DataForEncounterSide data,
                                         List<CombatProtocol.ShipOutcome> outcomes,
                                         int side,
                                         List<FleetMemberAPI> fleetMembers,
                                         MemberCreator fallbackCreator) {
        Map<String, FleetMemberAPI> byId = new LinkedHashMap<String, FleetMemberAPI>();
        Map<String, FleetMemberAPI> byNameAndHull = new LinkedHashMap<String, FleetMemberAPI>();
        if (fleetMembers != null) {
            for (FleetMemberAPI m : fleetMembers) {
                if (m == null) continue;
                if (m.getId() != null && !m.getId().isEmpty()) {
                    byId.put(m.getId(), m);
                }
                String nh = nameHullKey(m.getShipName(), m.getHullId());
                if (!nh.isEmpty() && !byNameAndHull.containsKey(nh)) {
                    byNameAndHull.put(nh, m);
                }
            }
        }

        for (CombatProtocol.ShipOutcome o : outcomes) {
            if (o == null || o.side != side) continue;
            String st = CombatProtocol.normalizeShipStatus(o.status, o.lost);
            FleetMemberAPI member = matchMember(o, byId, byNameAndHull, fallbackCreator);
            if (member == null) continue;

            if (CombatProtocol.SHIP_STATUS_SURVIVING.equals(st)) {
                data.getDeployedInLastEngagement().add(member);
            } else if (CombatProtocol.SHIP_STATUS_RESERVE.equals(st)) {
                data.getInReserveDuringLastEngagement().add(member);
            } else if (CombatProtocol.SHIP_STATUS_RETREATED.equals(st)) {
                data.getRetreatedFromLastEngagement().add(member);
            } else if (CombatProtocol.SHIP_STATUS_DISABLED.equals(st)) {
                data.getDisabledInLastEngagement().add(member);
                data.addOwn(member, FleetEncounterContextPlugin.Status.DISABLED);
            } else if (CombatProtocol.SHIP_STATUS_DESTROYED.equals(st)) {
                data.getDestroyedInLastEngagement().add(member);
                data.addOwn(member, FleetEncounterContextPlugin.Status.DESTROYED);
            }
        }
    }

    private static FleetMemberAPI matchMember(CombatProtocol.ShipOutcome o,
                                              Map<String, FleetMemberAPI> byId,
                                              Map<String, FleetMemberAPI> byNameAndHull,
                                              MemberCreator fallbackCreator) {
        if (o.key != null && !o.key.isEmpty()) {
            FleetMemberAPI direct = byId.get(o.key);
            if (direct != null) return direct;
        }
        String nh = nameHullKey(o.name, o.hullId);
        if (!nh.isEmpty()) {
            FleetMemberAPI byName = byNameAndHull.get(nh);
            if (byName != null) return byName;
        }
        // Only reconstruct synthetic display members for casualties (disabled/destroyed) that may already
        // have been removed from the local campaign fleet; Starsector's o00O filters deployed/reserve/retreated
        // with retainAll(fleet.getFleetData().getMembersListCopy()).
        String st = CombatProtocol.normalizeShipStatus(o.status, o.lost);
        if ((CombatProtocol.SHIP_STATUS_DISABLED.equals(st) || CombatProtocol.SHIP_STATUS_DESTROYED.equals(st))
                && fallbackCreator != null && o.hullId != null && !o.hullId.isEmpty()) {
            try {
                return fallbackCreator.create(o.hullId, o.name, o.key);
            } catch (RuntimeException ignored) {}
        }
        return null;
    }

    private static String nameHullKey(String name, String hullId) {
        String n = name == null ? "" : name.trim();
        String h = hullId == null ? "" : hullId.trim();
        if (n.isEmpty() && h.isEmpty()) return "";
        return n + "|" + h;
    }

    private static List<FleetMemberAPI> safeMembers(CampaignFleetAPI fleet) {
        if (fleet == null) return new ArrayList<FleetMemberAPI>();
        try {
            if (fleet.getFleetData() != null && fleet.getFleetData().getMembersListCopy() != null) {
                return fleet.getFleetData().getMembersListCopy();
            }
        } catch (RuntimeException ignored) {}
        return new ArrayList<FleetMemberAPI>();
    }

    private static MemberCreator defaultCreator() {
        return new MemberCreator() {
            @Override
            public FleetMemberAPI create(String hullOrVariantId, String shipName, String key) {
                if (Global.getFactory() == null || hullOrVariantId == null || hullOrVariantId.isEmpty()) return null;
                String variantId = hullOrVariantId.endsWith("_Hull") ? hullOrVariantId : hullOrVariantId + "_Hull";
                FleetMemberAPI m = null;
                try {
                    m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, hullOrVariantId);
                } catch (RuntimeException ignored) {}
                if (m == null && !variantId.equals(hullOrVariantId)) {
                    try {
                        m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, variantId);
                    } catch (RuntimeException ignored) {}
                }
                if (m != null) {
                    if (shipName != null && !shipName.isEmpty()) m.setShipName(shipName);
                    if (key != null && !key.isEmpty()) m.setId(key);
                }
                return m;
            }
        };
    }
}
