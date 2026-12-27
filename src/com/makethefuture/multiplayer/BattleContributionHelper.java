package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.List;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.impl.campaign.FleetEncounterContext;

/**
 * Ensures teammate player fleets count toward full player-side battle contribution
 * in vanilla FleetEncounterContext.generatePlayerLoot() so Starsector's
 * computePlayerContribFraction() never shrinks the drop pool compared to single-player.
 *
 * Uses {@link MethodHandles} exclusively (zero {@code java.lang.reflect.*} for Starsector mod sandbox compliance).
 */
public final class BattleContributionHelper {
    private static final Logger log = Global.getLogger(BattleContributionHelper.class);

    private static volatile boolean handlesResolved = false;
    private static MethodHandle getPlayerDmg;
    private static MethodHandle setPlayerDmg;
    private static MethodHandle getAllyDmg;
    private static MethodHandle setAllyDmg;

    private BattleContributionHelper() {}

    /**
     * Pure, headless-testable co-op contribution fraction.
     * Combines local player damage + teammate player fleet damage into the player-side
     * numerator while preserving vanilla's scaling when non-player NPC allies also fight.
     */
    public static float computeCoopPlayerContribFraction(float playerFPHullDamage,
                                                         float teammatePlayerFPHullDamage,
                                                         float npcAllyFPHullDamage) {
        float p = sanitizeNonNegative(playerFPHullDamage);
        float t = sanitizeNonNegative(teammatePlayerFPHullDamage);
        float npc = sanitizeNonNegative(npcAllyFPHullDamage);
        float playerSide = p + t;
        float total = playerSide + npc;
        if (total <= 0f) return 1.0f;
        float frac = playerSide / total;
        if (!Float.isFinite(frac)) return 1.0f;
        return Math.max(0f, Math.min(1.0f, frac));
    }

    private static float sanitizeNonNegative(float v) {
        if (!Float.isFinite(v) || v < 0f) return 0f;
        return v;
    }

    private static void ensureHandles() {
        if (handlesResolved) return;
        handlesResolved = true;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(FleetEncounterContext.class, MethodHandles.lookup());
            getPlayerDmg = lookup.findGetter(FleetEncounterContext.class, "playerFPHullDamageToEnemies", float.class);
            setPlayerDmg = lookup.findSetter(FleetEncounterContext.class, "playerFPHullDamageToEnemies", float.class);
            getAllyDmg = lookup.findGetter(FleetEncounterContext.class, "allyFPHullDamageToEnemies", float.class);
            setAllyDmg = lookup.findSetter(FleetEncounterContext.class, "allyFPHullDamageToEnemies", float.class);
        } catch (Throwable t) {
            log.debug("Multiplayer: FleetEncounterContext damage field handles unavailable: " + t.getMessage());
            getPlayerDmg = null;
            setPlayerDmg = null;
            getAllyDmg = null;
            setAllyDmg = null;
        }
    }

    /**
     * Runtime hook invoked before FleetEncounterContext.generatePlayerLoot():
     * If all non-local allied fleets on the player's side of the BattleAPI are teammate
     * player fleets (no NPC allies), folds allyFPHullDamageToEnemies into
     * playerFPHullDamageToEnemies so vanilla's computePlayerContribFraction() returns 1.0f
     * and generates the full 1x single-player drop pool.
     */
    public static boolean boostContextPlayerContribution(FleetEncounterContext ctx,
                                                         Set<String> teammateFleetIds) {
        if (ctx == null || teammateFleetIds == null || teammateFleetIds.isEmpty()) return false;
        try {
            BattleAPI battle = ctx.getBattle();
            if (battle == null) return false;
            List<CampaignFleetAPI> playerSide = battle.getPlayerSideSnapshot();
            if (playerSide == null || playerSide.size() <= 1) return false;

            boolean hasTeammate = false;
            boolean hasNpcAlly = false;
            for (CampaignFleetAPI f : playerSide) {
                if (f == null || f.isPlayerFleet()) continue;
                String fid = f.getId();
                if (fid != null && teammateFleetIds.contains(fid)) {
                    hasTeammate = true;
                } else {
                    hasNpcAlly = true;
                }
            }
            if (!hasTeammate) return false;

            ensureHandles();
            if (getPlayerDmg == null || setPlayerDmg == null || getAllyDmg == null || setAllyDmg == null) {
                return false;
            }

            float pDmg = sanitizeNonNegative((float) getPlayerDmg.invokeExact(ctx));
            float aDmg = sanitizeNonNegative((float) getAllyDmg.invokeExact(ctx));
            if (aDmg <= 0f) return false;

            if (!hasNpcAlly) {
                // Every allied fleet on the player side is a teammate player fleet -> 100% player contribution
                setPlayerDmg.invokeExact(ctx, pDmg + aDmg);
                setAllyDmg.invokeExact(ctx, 0f);
                return true;
            }
            return false;
        } catch (Throwable t) {
            log.warn("Multiplayer: could not boost FleetEncounterContext player contribution", t);
            return false;
        }
    }
}
