package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;

import com.makethefuture.multiplayer.MirrorShipFactory.MemberAdapter;
import com.makethefuture.multiplayer.MirrorShipFactory.ModuleStateData;
import com.makethefuture.multiplayer.MirrorShipFactory.OfficerData;
import com.makethefuture.multiplayer.MirrorShipFactory.ShipAdapter;
import com.makethefuture.multiplayer.MirrorShipFactory.ShipTargetResolver;
import com.makethefuture.multiplayer.MirrorShipFactory.WeaponGroupData;
import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.CombatProtocol.RosterShip;
import com.makethefuture.multiplayer.net.CombatProtocol.ShipState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.loading.WeaponGroupSpec;
import com.fs.starfarer.api.loading.WeaponGroupType;

/** Starsector game-side mirrored FleetMemberAPI construction, spawning, and live state application. */
public final class MirrorShipSpawner {
    private static final Logger log = Global.getLogger(MirrorShipSpawner.class);
    private MirrorShipSpawner() {}

    static boolean isSmoothMotionEnabled() {
        return Boolean.TRUE.equals(smoothMotionFlag.get());
    }

    /** Builds a FleetMemberAPI from a RosterShip and applies CR, hull, crew, flagship, officer, and weapon groups. */
    public static FleetMemberAPI buildFleetMember(RosterShip rs) {
        return buildFleetMember(rs, 0, false);
    }

    /** Pure: true when a RosterShip variant field carries an encoded ship design (fit2: or legacy fit:). */
    public static boolean isEncodedDesignVariant(String variant) {
        if (variant == null || variant.isEmpty()) return false;
        return variant.startsWith(com.makethefuture.multiplayer.net.TradeProtocol.DESIGN_V2_PREFIX)
                || variant.startsWith(PlayerGoods.DESIGN_PREFIX);
    }

    public static FleetMemberAPI buildFleetMember(RosterShip rs, int localSide, boolean ally) {
        if (rs == null) return null;
        try {
            boolean designV2 = rs.variant != null
                    && rs.variant.startsWith(com.makethefuture.multiplayer.net.TradeProtocol.DESIGN_V2_PREFIX);
            boolean designV1 = !designV2 && rs.variant != null
                    && rs.variant.startsWith(PlayerGoods.DESIGN_PREFIX);
            FleetMemberAPI m = null;
            if (designV2) {
                m = PlayerGoods.createShip(rs.variant, rs.hull, rs.name);
            } else if (!designV1 && rs.variant != null && !rs.variant.isEmpty()
                    && Global.getSettings().doesVariantExist(rs.variant)) {
                m = PlayerGoods.createShip(rs.variant, rs.hull, rs.name);
            } else if (designV1) {
                String[] parts = rs.variant.substring(PlayerGoods.DESIGN_PREFIX.length()).split("/", -1);
                m = PlayerGoods.createShipWithDesign(rs.hull, "", false, rs.name,
                        parts.length > 0 ? parts[0] : "", parts.length > 1 ? parts[1] : "",
                        parts.length > 2 ? parts[2] : "",
                        parts.length > 3 ? PlayerGoods.parseIntSafe(parts[3]) : 0,
                        parts.length > 4 ? PlayerGoods.parseIntSafe(parts[4]) : 0);
            }
            if (m == null) m = PlayerGoods.createShip(rs.hull + "_Hull", rs.hull, rs.name);
            if (m == null) return null;
            prepareCombatReadyMember(m, localSide, ally, rs.cr);
            MirrorShipFactory.applyRosterToMember(rs, MirrorShipGameAdapter.wrapMember(m));
            try {
                if (ally && localSide == 0) {
                    // Mirrored partner ships are never the local player's flagship and must cost 0 local DP.
                    m.setFlagship(false);
                }
                m.setStatUpdateNeeded(true);
                m.updateStats();
                if (ally && localSide == 0 && m.getStats() != null && m.getStats().getDynamic() != null) {
                    m.getStats().getDynamic().getMod("deployment_points_mod").modifyMult("mp_partner_dp_zero", 0f);
                }
            } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipSpawner", ignored); }
            return m;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: MirrorShipSpawner.buildFleetMember failed for " + rs.key, e);
            return null;
        }
    }

    /**
     * 0.10.0: Ensures a mirrored FleetMemberAPI is 100% combat-ready (never mothballed, never 0 CR,
     * never 0 crew) so Starsector never draws the yellow double-lightning-bolt mothballed/0-CR icon.
     */
    public static void prepareCombatReadyMember(FleetMemberAPI m, int localSide, boolean ally, float requestedCr) {
        if (m == null) return;
        try {
            m.setOwner(localSide);
            m.setAlly(ally);
            if (m.getRepairTracker() != null) {
                m.getRepairTracker().setMothballed(false);
                m.getRepairTracker().setCrashMothballed(false);
                m.getRepairTracker().setSuspendRepairs(false);
                float cr = requestedCr >= 0.25f ? MirrorShipFactory.clamp01(requestedCr) : 0.7f;
                m.getRepairTracker().setCR(cr);
            }
            if (m.getCrewComposition() != null) {
                float need = Math.max(m.getMinCrew(), m.getNeededCrew());
                if (need > 0f && m.getCrewComposition().getCrew() < need) {
                    m.getCrewComposition().setCrew(need);
                }
            }
            if (ally && localSide == 0) {
                m.setFlagship(false);
            }
            m.setStatUpdateNeeded(true);
            m.updateStats();
            if (ally && localSide == 0 && m.getStats() != null && m.getStats().getDynamic() != null) {
                m.getStats().getDynamic().getMod("deployment_points_mod").modifyMult("mp_partner_dp_zero", 0f);
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipSpawner", ignored); }
    }

    /** Spawns a mirrored partner/opponent ship via CombatFleetManagerAPI with full state initialization. */
    public static ShipAPI spawnMirroredShip(CombatFleetManagerAPI fm, CombatEngineAPI engine,
                                            RosterShip rs, Vector2f at, float facing, int localSide) {
        return spawnMirroredShip(fm, engine, rs, at, facing, localSide, false);
    }

    public static ShipAPI spawnMirroredShip(CombatFleetManagerAPI fm, CombatEngineAPI engine,
                                            RosterShip rs, Vector2f at, float facing, int localSide, boolean ally) {
        if (fm == null || rs == null) return null;
        FleetMemberAPI m = buildFleetMember(rs, localSide, ally);
        if (m == null) return null;
        // 0.10.0: mirrored ships must never print vanilla "Incoming vessels:" feed rows.
        boolean prevSuppress = fm.isSuppressDeploymentMessages();
        fm.setSuppressDeploymentMessages(true);
        ShipAPI s;
        try {
            fm.addToReserves(m);
            s = fm.spawnFleetMember(m, at, facing, 0f);
        } finally {
            fm.setSuppressDeploymentMessages(prevSuppress);
        }
        if (s != null) {
            MirrorShipFactory.applySpawnedShipInit(rs, MirrorShipGameAdapter.wrapShip(s, engine), localSide);
            MirrorShipWeaponsSync.suppressMirroredCarrierLaunchBays(s, engine, null);
            try {
                s.setControlsLocked(false);
                if (s.getFluxTracker() != null && s.getFluxTracker().isOverloaded()) {
                    s.getFluxTracker().stopOverload();
                }
                if (s.getLocation() != null && at != null) s.getLocation().set(at.x, at.y);
                s.setFacing(facing);
            } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipSpawner", ignored); }
        }
        return s;
    }

    /** Dynamically spawns a single mirrored F_FIGHTER wing/drone from its variant or hull ID. */
    public static ShipAPI spawnMirroredFighter(CombatFleetManagerAPI fm, CombatEngineAPI engine,
                                               ShipState st, int localSide) {
        if (fm == null || st == null || st.hullOrWing == null || st.hullOrWing.isEmpty()) return null;
        try {
            SettingsAPI settings = Global.getSettings();
            Vector2f at = new Vector2f(st.x, st.y);
            ShipAPI spawned = null;
            // 0.10.0: mirrored fighters/drones must never print vanilla "Incoming vessels:" feed rows.
            boolean prevSuppress = fm.isSuppressDeploymentMessages();
            fm.setSuppressDeploymentMessages(true);
            try {
            if (settings.doesVariantExist(st.hullOrWing)) {
                spawned = fm.spawnShipOrWing(st.hullOrWing, at, st.facing);
            } else {
                ShipHullSpecAPI spec = null;
                try { spec = settings.getHullSpec(st.hullOrWing); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipSpawner", ignored); }
                if (spec != null) {
                    ShipVariantAPI v = settings.createEmptyVariant(st.hullOrWing + "_Hull", spec);
                    FleetMemberAPI fmShip = Global.getFactory().createFleetMember(FleetMemberType.SHIP, v);
                    if (fmShip != null) {
                        fmShip.getRepairTracker().setCR(0.7f);
                        spawned = fm.spawnFleetMember(fmShip, at, st.facing, 0f);
                    }
                }
            }
            } finally {
                fm.setSuppressDeploymentMessages(prevSuppress);
            }
            if (spawned != null) {
                // Vanilla carrier-launched fighters and ship-system drones are never registered in
                // CombatFleetManager.getDeployed(). CombatFleetManager.spawnShipOrWing(variantId, ...) creates a
                // FleetMemberType.SHIP entry when variantId does not end with "_wing", and shipDisabled()/shipDestroyed()
                // both return early for isFighter() -- leaving a stale deployed entry that permanently blocks
                // CombatEngine from ending the battle (no Victory/Defeat). Detach immediately while keeping the live
                // fighter entity in CombatEngine.getShips().
                detachFighterFromFleetManager(fm, spawned);
                spawned.setOwner(localSide);
                try {
                    spawned.setCRAtDeployment(0.7f);
                    spawned.setCurrentCR(0.7f);
                    spawned.setControlsLocked(false);
                } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipSpawner", ignored); }
                if (!(spawned.getShipAI() instanceof LiveCombatPlugin.RemoteMirrorShipAI)) {
                    spawned.setShipAI(new LiveCombatPlugin.RemoteMirrorShipAI());
                }
                MirrorShipConditionSync.disableSpuriousMalfunctions(spawned);
                MirrorShipFactory.applyShipState(st, MirrorShipGameAdapter.wrapShip(spawned, engine), localSide);
            }
            return spawned;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not spawn mirrored fighter " + st.hullOrWing, e);
            return null;
        }
    }

    /**
     * Unregisters a mirrored fighter/drone from CombatFleetManager deployed and reserve sets without removing
     * the live ShipAPI from CombatEngine, matching vanilla carrier fighter and drone bookkeeping.
     */
    public static void detachFighterFromFleetManager(CombatFleetManagerAPI fm, ShipAPI fighter) {
        if (fm == null || fighter == null || !fighter.isFighter()) return;
        try {
            fm.removeDeployed(fighter, false);
        } catch (RuntimeException ignored) {
            log.debug("Multiplayer: ignored mirrored fighter removeDeployed error in MirrorShipSpawner", ignored);
        }
        try {
            FleetMemberAPI m = fighter.getFleetMember();
            if (m != null && fm.getReservesCopy().contains(m)) {
                fm.removeFromReserves(m);
            }
        } catch (RuntimeException ignored) {
            log.debug("Multiplayer: ignored mirrored fighter removeFromReserves error in MirrorShipSpawner", ignored);
        }
    }

    /** Applies a ShipState to a live mirrored ShipAPI in the Starsector combat engine. */
    /**
     * Applies a (possibly interpolated) remote state. When smoothMotion is true, kinematics never snap for
     * moderate errors: the ship eases toward the target, and only jumps above SMOOTH_SNAP_DISTANCE are teleported.
     */
    public static void applyShipStateToGame(CombatEngineAPI engine, ShipState st, ShipAPI s, int localSide, boolean smoothMotion) {
        applyShipStateToGame(engine, st, s, localSide, smoothMotion, null);
    }

    public static void applyShipStateToGame(CombatEngineAPI engine, ShipState st, ShipAPI s, int localSide,
                                            boolean smoothMotion, ShipTargetResolver targetResolver) {
        if (st == null || s == null) return;
        try {
            FleetMemberAPI fm = s.getFleetMember();
            if (fm != null && fm.getRepairTracker() != null && fm.getRepairTracker().isMothballed()) {
                fm.getRepairTracker().setMothballed(false);
                fm.getRepairTracker().setCrashMothballed(false);
                fm.getRepairTracker().setSuspendRepairs(false);
            }
            if (s.isAlive() && !s.isHulk() && s.controlsLocked()) s.setControlsLocked(false);
            if (st.peakTime >= 0f && Math.abs(s.getTimeDeployedForCRReduction() - st.peakTime) > 1.5f) {
                s.setTimeDeployed(st.peakTime);
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipSpawner", ignored); }
        smoothMotionFlag.set(Boolean.valueOf(smoothMotion));
        try {
            if (st != null && st.has(CombatProtocol.F_ALIVE) && !st.has(CombatProtocol.F_DESTROYED) && !st.has(CombatProtocol.F_DISABLED)) { MirrorShipConditionSync.enableMirrorHullDeathGuard(s); }
            MirrorShipFactory.applyShipState(st, MirrorShipGameAdapter.wrapShip(s, engine, targetResolver), localSide);
        } finally {
            smoothMotionFlag.set(Boolean.FALSE);
        }
    }

    private static final ThreadLocal<Boolean> smoothMotionFlag = new ThreadLocal<Boolean>();
    public static final float SMOOTH_SNAP_DISTANCE = 200f;

    public static void applyShipStateToGame(CombatEngineAPI engine, ShipState st, ShipAPI s, int localSide) {
        if (st == null || s == null) return;
        try {
            FleetMemberAPI fm = s.getFleetMember();
            if (fm != null && fm.getRepairTracker() != null && fm.getRepairTracker().isMothballed()) {
                fm.getRepairTracker().setMothballed(false);
                fm.getRepairTracker().setCrashMothballed(false);
                fm.getRepairTracker().setSuspendRepairs(false);
            }
            if (s.isAlive() && !s.isHulk() && s.controlsLocked()) s.setControlsLocked(false);
            if (st.peakTime >= 0f && Math.abs(s.getTimeDeployedForCRReduction() - st.peakTime) > 1.5f) {
                s.setTimeDeployed(st.peakTime);
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipSpawner", ignored); }
        if (st != null && st.has(CombatProtocol.F_ALIVE) && !st.has(CombatProtocol.F_DESTROYED) && !st.has(CombatProtocol.F_DISABLED)) { MirrorShipConditionSync.enableMirrorHullDeathGuard(s); }
        MirrorShipFactory.applyShipState(st, MirrorShipGameAdapter.wrapShip(s, engine), localSide);
    }

}
