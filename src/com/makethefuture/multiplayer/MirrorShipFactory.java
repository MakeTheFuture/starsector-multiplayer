package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;

import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.CombatProtocol.RosterShip;
import com.makethefuture.multiplayer.net.CombatProtocol.ShipState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.AmmoTrackerAPI;
import com.fs.starfarer.api.combat.ArmorGridAPI;
import com.fs.starfarer.api.combat.FighterLaunchBayAPI;
import com.fs.starfarer.api.combat.FighterWingAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.DamageType;
import com.fs.starfarer.api.combat.MutableShipStatsAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipCommand;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipSystemAPI;
import com.fs.starfarer.api.combat.ShipEngineControllerAPI.ShipEngineAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.combat.WeaponAPI;
import com.fs.starfarer.api.combat.WeaponGroupAPI;
import com.fs.starfarer.api.combat.listeners.HullDamageAboutToBeTakenListener;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.loading.WeaponGroupSpec;
import com.fs.starfarer.api.loading.WeaponGroupType;

/**
 * Unified, 100% generic mirror-ship factory & combat state applier for co-op and PvP battles.
 *
 * Uses only public Starsector APIs with zero hardcoded vanilla ship/weapon/hullmod/wing/skill IDs
 * so vanilla and modded ships mirror identically. The core applier methods operate on thin adapter
 * interfaces ({@link MemberAdapter}, {@link ShipAdapter}, {@link FighterSpawner}) so automated
 * round-trip parity tests can verify every single field outside the game.
 */
public final class MirrorShipFactory {
    private static final Logger log = Global.getLogger(MirrorShipFactory.class);

    public static final String MALFUNCTION_MOD_ID = "mp_mirror_sync";

    private MirrorShipFactory() {}

    // ------------------------------------------------------------------ pure data structs & codecs

    public static final class OfficerData {
        public final String name;
        public final String portrait;
        public final int level;
        public final String personality;
        public final String aiCore;
        public final Map<String, Float> skills;

        public OfficerData(String name, String portrait, int level, String personality, String aiCore,
                           Map<String, Float> skills) {
            this.name = name == null ? "" : name;
            this.portrait = portrait == null ? "" : portrait;
            this.level = Math.max(0, level);
            this.personality = personality == null ? "" : personality;
            this.aiCore = aiCore == null ? "" : aiCore;
            this.skills = skills == null ? new LinkedHashMap<String, Float>() : skills;
        }

        public boolean isPresent() {
            return level > 0 || !name.isEmpty() || !aiCore.isEmpty() || !skills.isEmpty();
        }
    }

    public static final class WeaponGroupData {
        public final boolean alternating;
        public final boolean autofire;
        public final List<String> slots;

        public WeaponGroupData(boolean alternating, boolean autofire, List<String> slots) {
            this.alternating = alternating;
            this.autofire = autofire;
            this.slots = slots == null ? new ArrayList<String>() : slots;
        }
    }

    public static final class ModuleStateData {
        public final String slotOrIdx;
        public final float hull;
        public final float armor;
        public final int flags;
        /** 1.1.0 child-module fidelity: flux fractions (-1 = not synced). */
        public float hardFlux = -1f;
        public float softFlux = -1f;
        /** Child turret angles encoded as weaponIndex:deg/weaponIndex:deg (world degrees). */
        public String weaponAngles = "";
        public String firingBits = "";
        public String disabledWeapons = "";
        public String disabledEngines = "";
        /** Exact directional armor grid of this child module. */
        public String armorGrid = "";

        public ModuleStateData(String slotOrIdx, float hull, float armor, int flags) {
            this.slotOrIdx = slotOrIdx == null ? "" : slotOrIdx;
            this.hull = hull;
            this.armor = armor;
            this.flags = flags;
        }
    }

    // ------------------------------------------------------------------ pure adapter interfaces (testable outside game)

    /** Target for applying RosterShip metadata to a FleetMemberAPI (or test stub). */
    public interface MemberAdapter {
        void setCR(float cr);
        void setHullFraction(float hullFraction);
        void setFlagship(boolean flagship);
        void applyOfficer(OfficerData officer);
        void applyWeaponGroups(List<WeaponGroupData> groups);
    }

    /** Target for applying spawn init and per-frame ShipState to a ShipAPI (or test stub). */
    public interface ShipAdapter {
        boolean isAlive();
        boolean isHulk();
        boolean isRetreating();
        float getX();
        float getY();
        float getFacing();
        float getMaxHitpoints();
        float getHitpoints();
        float getMaxFlux();
        void ensureMirrorAI();
        void setOwner(int side);
        void setCRAtDeployment(float cr);
        void setCurrentCR(float cr);
        void disableSpuriousMalfunctions();
        void applyOfficer(OfficerData officer);
        void setPosition(float x, float y);
        void setFacing(float facing);
        void setVelocity(float vx, float vy);
        void setAngularVelocity(float angVel);
        void setHitpoints(float hp);
        void applyArmorFraction(float armorFraction);
        /** 1.1.0: apply the exact directional armor grid; false when no grid was sent. */
        default boolean applyArmorGrid(String armorGrid) { return false; }
        default void applyWeaponFiringBits(String firingBits, int firingMask, int firingGroupsMask) {
            applyWeaponFiring(firingMask, firingGroupsMask);
        }
        default void applyDisabledWeapons(String disabledBits) {}
        default void applyDisabledEngines(String disabledBits) {}
        default void applySystemCharges(int ammo, float cooldownRemaining, float reloadProgress) {}
        /** 1.1.0: resolves and assigns the ship's combat target (R-target) before system activation. */
        default void setShipTarget(String targetKey) {}
        void setFlux(float hardFlux, float currFlux);
        void setRetreating(boolean retreating);
        void applyShield(boolean on, float shieldFacing);
        void applyPhaseCloak(boolean active);
        void applySystem(boolean active);
        void setAim(float aimX, float aimY);
        void applyOverload(boolean overloaded);
        /** 1.1.0 (M5.1): overload sync with exact remaining duration in seconds (-1 when unset). */
        default void applyOverload(boolean overloaded, float remainingDuration) { applyOverload(overloaded); }
        /** 1.1.0 (M5.1): weapon disablement distinguishing temporary EMP from permanent destruction. */
        default void applyDisabledWeapons(String disabledBits, String permDisabledBits) { applyDisabledWeapons(disabledBits); }
        /** 1.1.0 (M5.1): engine disablement distinguishing temporary EMP from permanent destruction. */
        default void applyDisabledEngines(String disabledBits, String permDisabledBits) { applyDisabledEngines(disabledBits); }
        /** 1.1.0 (M5.1): whole-ship engine flameout state. */
        default void applyFlamedOut(boolean flamedOut) {}
        void applyVenting(boolean venting);
        void applyThrusters(float fwdSpeed, float rightSpeed, float angVel);
        void setWeaponAmmo(int weaponIndex, int ammo);
        void setWeaponAngle(int weaponIndex, float angle);
        void applyWeaponFiring(int firingMask, int firingGroupsMask);
        void applyChildModuleState(ModuleStateData mod);
        void disableAsHulk();
        void destroyWithExplosion(float x, float y);
    }

    /** Spawner callback for dynamically spawning launched F_FIGHTER wings/drones on the receiver. */
    public interface FighterSpawner {
        ShipAdapter spawnFighter(ShipState st, int localSide);
    }

    /** Resolver callback mapping a canonical combat ship key to a local ShipAPI target. */
    public interface ShipTargetResolver {
        ShipAPI resolveTarget(String targetKey);
    }

    // ------------------------------------------------------------------ pure codecs (tested in LoopbackProtocolTest)

    public static float clamp01(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return 1f;
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }

    public static OfficerData extractOfficerData(RosterShip rs) {
        if (rs == null) return new OfficerData("", "", 0, "", "", null);
        return new OfficerData(rs.officerName, rs.officerPortrait, rs.officerLevel,
                rs.officerPersonality, rs.officerAiCore, parseSkills(rs.officerSkills));
    }

    public static Map<String, Float> parseSkills(String raw) {
        Map<String, Float> out = new LinkedHashMap<String, Float>();
        if (raw == null || raw.isEmpty()) return out;
        for (String entry : raw.split("~")) {
            int eq = entry.indexOf('=');
            if (eq <= 0) continue;
            String id = entry.substring(0, eq).trim();
            if (id.isEmpty()) continue;
            try {
                float lvl = com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(entry.substring(eq + 1).trim());
                if (!Float.isNaN(lvl) && !Float.isInfinite(lvl) && lvl > 0f) {
                    out.put(id, Float.valueOf(lvl));
                }
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    public static List<WeaponGroupData> parseWeaponGroups(String raw) {
        return MirrorShipWeaponsSync.parseWeaponGroups(raw);
    }

    public static Map<Integer, Integer> parseAmmo(String raw) {
        return MirrorShipWeaponsSync.parseAmmo(raw);
    }

    public static Map<Integer, Float> parseWeaponAngles(String raw) {
        return MirrorShipWeaponsSync.parseWeaponAngles(raw);
    }

    public static List<ModuleStateData> parseModules(String raw) {
        return MirrorShipWeaponsSync.parseModules(raw);
    }

    // ------------------------------------------------------------------ unified pure appliers

    /** Applies all RosterShip fields to a FleetMemberAPI (or test stub) before spawning. */
    public static void applyRosterToMember(RosterShip rs, MemberAdapter target) {
        if (rs == null || target == null) return;
        target.setCR(clamp01(rs.cr));
        target.setHullFraction(clamp01(rs.hullFraction));
        target.setFlagship(rs.flagship);
        OfficerData od = extractOfficerData(rs);
        if (od.isPresent()) target.applyOfficer(od);
        List<WeaponGroupData> groups = MirrorShipWeaponsSync.parseWeaponGroups(rs.weaponGroups);
        if (!groups.isEmpty()) target.applyWeaponGroups(groups);
    }

    /** Applies immediate post-spawn state to a newly spawned mirrored ShipAPI (or test stub). */
    public static void applySpawnedShipInit(RosterShip rs, ShipAdapter ship, int localSide) {
        if (rs == null || ship == null) return;
        ship.setOwner(localSide);
        ship.ensureMirrorAI();
        float cr = rs.cr >= 0.25f ? clamp01(rs.cr) : 0.7f;
        ship.setCRAtDeployment(cr);
        ship.setCurrentCR(cr);
        ship.disableSpuriousMalfunctions();
        float maxHp = ship.getMaxHitpoints();
        if (maxHp > 0f) {
            float wantHp = CombatProtocol.hullToSet(maxHp, rs.hullFraction);
            ship.setHitpoints(wantHp);
        }
        OfficerData od = extractOfficerData(rs);
        if (od.isPresent()) ship.applyOfficer(od);
    }

    /**
     * Unified per-frame ShipState applier: handles disabled hulks, destruction, position/velocity,
     * hull, armor grid, CR, flux/overload/venting, shields, phase cloak, ship system, aim,
     * thrusters, limited missile ammo, weapon firing, and multi-module child ships.
     */
    public static void applyShipState(ShipState st, ShipAdapter ship, int localSide) {
        if (st == null || ship == null) return;

        // Disabled hulk (F_DISABLED): trigger vanilla death explosion + breakingAnimation (splitShip)
        // before returning, without re-applying mirror AI, owner, or kinematics over the breaking wreck.
        if (st.has(CombatProtocol.F_DISABLED)) {
            if (ship.isAlive() && !ship.isHulk()) {
                log.info("Multiplayer: disabling mirrored ship as hulk: " + st.key);
                ship.disableAsHulk();
            }
            return;
        }

        // Destroyed / no longer alive (and not a disabled hulk).
        if (st.has(CombatProtocol.F_DESTROYED) || !st.has(CombatProtocol.F_ALIVE)) {
            if (ship.isAlive()) {
                log.info("Multiplayer: destroying mirrored ship from remote state: " + st.key);
                ship.destroyWithExplosion(st.x, st.y);
            }
            return;
        }

        ship.ensureMirrorAI();
        ship.disableSpuriousMalfunctions();
        if (localSide == 0 || localSide == 1) ship.setOwner(localSide);

        applyKinematics(st, ship);

        float maxHp = ship.getMaxHitpoints();
        if (maxHp > 0f) {
            float wantHp = CombatProtocol.hullToSet(maxHp, st.hull);
            if (Math.abs(ship.getHitpoints() - wantHp) > 1f) ship.setHitpoints(wantHp);
        }

        // 1.1.0: exact directional armor grid. Never smear a ship-wide average across cells: when no grid
        // was sent, leave the local armor grid untouched instead of overwriting directional damage.
        ship.applyArmorGrid(st.armorGrid);

        if (st.cr >= 0f) {
            ship.setCurrentCR(clamp01(st.cr));
        }

        float mf = ship.getMaxFlux();
        if (mf > 0f) {
            float hard = Math.max(0f, st.hardFlux) * mf;
            float cap = st.has(CombatProtocol.F_OVERLOADED) ? mf : (mf * 0.98f);
            float curr = Math.min(cap, Math.max(0f, st.hardFlux + st.softFlux) * mf);
            hard = Math.min(hard, curr);
            ship.setFlux(hard, curr);
        }

        if (st.has(CombatProtocol.F_RETREATED) && !ship.isRetreating()) {
            ship.setRetreating(true);
        }

        ship.applyShield(st.has(CombatProtocol.F_SHIELD), st.shieldFacing);
        ship.applyPhaseCloak(st.has(CombatProtocol.F_PHASE));
        // Apply shipTarget and system charges BEFORE applySystem so target-requiring and charge-based
        // systems (e.g. Entropy Amplifier, Target Feed, Interdictor Array) never fail activation.
        ship.setShipTarget(st.targetKey);
        ship.applySystemCharges(st.systemAmmo, st.systemCooldown, st.systemReload);
        ship.applySystem(st.has(CombatProtocol.F_SYSTEM));
        ship.setAim(st.aimX, st.aimY);
        ship.applyOverload(st.has(CombatProtocol.F_OVERLOADED), st.overloadRemaining);
        ship.applyVenting(st.has(CombatProtocol.F_VENTING));

        double rad = Math.toRadians(st.facing);
        float fx = (float) Math.cos(rad), fy = (float) Math.sin(rad);
        float rx = fy, ry = -fx;
        float fwdSpeed = st.vx * fx + st.vy * fy;
        float rightSpeed = st.vx * rx + st.vy * ry;
        ship.applyThrusters(fwdSpeed, rightSpeed, st.angVel);

        // Apply positive synced ammo BEFORE firing so reloaded weapons can fire, and clamp empty (0)
        // weapons AFTER firing so a final shot from 1->0 can still fire once without phantom refills.
        Map<Integer, Integer> parsedAmmo = (st.ammo != null && !st.ammo.isEmpty()) ? MirrorShipWeaponsSync.parseAmmo(st.ammo) : null;
        if (parsedAmmo != null) {
            for (Map.Entry<Integer, Integer> e : parsedAmmo.entrySet()) {
                if (e.getValue().intValue() > 0) {
                    ship.setWeaponAmmo(e.getKey().intValue(), e.getValue().intValue());
                }
            }
        }

        // Apply turret weapon angles BEFORE firing so mirrored shots fire along the exact synced aim line.
        if (st.weaponAngles != null && !st.weaponAngles.isEmpty()) {
            for (Map.Entry<Integer, Float> e : MirrorShipWeaponsSync.parseWeaponAngles(st.weaponAngles).entrySet()) {
                ship.setWeaponAngle(e.getKey().intValue(), e.getValue().floatValue());
            }
        }

        ship.applyWeaponFiringBits(st.firingBits, st.firing, st.firingGroups);
        if (parsedAmmo != null) {
            for (Map.Entry<Integer, Integer> e : parsedAmmo.entrySet()) {
                if (e.getValue().intValue() <= 0) {
                    ship.setWeaponAmmo(e.getKey().intValue(), 0);
                }
            }
        }
        ship.applyDisabledWeapons(st.disabledWeapons, st.permDisabledWeapons);
        ship.applyDisabledEngines(st.disabledEngines, st.permDisabledEngines);
        ship.applyFlamedOut(st.has(CombatProtocol.F_FLAMED_OUT));

        // Multi-module child ship states (stations, dreadnoughts, modded multi-module capitals).
        if (st.modules != null && !st.modules.isEmpty()) {
            for (ModuleStateData mod : MirrorShipWeaponsSync.parseModules(st.modules)) {
                ship.applyChildModuleState(mod);
            }
        }
    }

    /**
     * Resolves an existing ship or dynamically spawns a launched F_FIGHTER wing/drone, then applies state.
     */
    public static ShipAdapter applyShipStateOrSpawnFighter(ShipState st, ShipAdapter existing,
                                                           FighterSpawner spawner, int localSide) {
        if (st == null) return existing;
        ShipAdapter target = existing;
        if (target == null && st.has(CombatProtocol.F_FIGHTER) && st.has(CombatProtocol.F_ALIVE)
                && !st.has(CombatProtocol.F_DESTROYED) && !st.has(CombatProtocol.F_DISABLED)
                && spawner != null && st.hullOrWing != null && !st.hullOrWing.isEmpty()) {
            target = spawner.spawnFighter(st, localSide);
        }
        if (target != null) {
            applyShipState(st, target, localSide);
        }
        return target;
    }

    private static void applyKinematics(ShipState st, ShipAdapter ship) {
        float px = ship.getX(), py = ship.getY();
        float dx = st.x - px, dy = st.y - py;
        float distSq = dx * dx + dy * dy;
        boolean smooth = MirrorShipSpawner.isSmoothMotionEnabled();
        float snap = smooth ? MirrorShipSpawner.SMOOTH_SNAP_DISTANCE : 400f;
        if (distSq > snap * snap || distSq < 1f) ship.setPosition(st.x, st.y);
        else ship.setPosition(px + dx * (smooth ? 0.75f : 0.85f), py + dy * (smooth ? 0.75f : 0.85f));
        if (smooth) {
            float cur = ship.getFacing();
            float d = st.facing - cur;
            while (d > 180f) d -= 360f;
            while (d < -180f) d += 360f;
            ship.setFacing((Math.abs(d) > 45f || Math.abs(d) < 0.25f) ? st.facing : cur + d * 0.75f);
        } else {
            ship.setFacing(st.facing);
        }
        ship.setVelocity(st.vx, st.vy);
        ship.setAngularVelocity(st.angVel);
    }

    static String cleanToken(String s) {
        if (s == null) return "";
        return s.replace('~', '_').replace(':', '_').replace('+', '_').replace('=', '_')
                .replace(',', '_').replace(';', '_').replace('|', '_').trim();
    }

    /** Full finite float precision for child-module 0..1 ratios (hull, armor, hard/soft flux; already clamped), matching parent-ship ratios. */
    static String fullRatio(float v) {
        return com.makethefuture.multiplayer.net.WireCodec.clampedRatio(v);
    }
}

