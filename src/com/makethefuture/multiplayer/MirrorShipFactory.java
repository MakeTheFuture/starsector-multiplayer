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
                float lvl = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(entry.substring(eq + 1).trim());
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
        ship.applyOverload(st.has(CombatProtocol.F_OVERLOADED));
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
        ship.applyDisabledWeapons(st.disabledWeapons);
        ship.applyDisabledEngines(st.disabledEngines);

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
        boolean smooth = Boolean.TRUE.equals(smoothMotionFlag.get());
        float snap = smooth ? SMOOTH_SNAP_DISTANCE : 400f;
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

    // ------------------------------------------------------------------ Starsector game-side capture

    /** Pure: stations and ships-with-modules must keep their stock variant ID when available so child modules survive. */
    public static boolean shouldPreserveStockVariantId(boolean isStation, boolean hasModuleSlots, boolean stockVariantExists) {
        return (isStation || hasModuleSlots) && stockVariantExists;
    }

    /** Captures a full RosterShip from a FleetMemberAPI (variant/design, CR, hull, flagship, officer, weapon groups). */
    public static RosterShip captureRosterShip(FleetMemberAPI m, String key) {
        com.makethefuture.multiplayer.net.TradeProtocol.Entry e = PlayerGoods.shipEntry(m);
        RosterShip r = new RosterShip();
        r.key = key == null ? "" : key;
        r.hull = e.id == null ? "" : e.id;
        r.variant = e.type == null ? "" : e.type;
        try {
            ShipVariantAPI v = m.getVariant();
            boolean isStation = m.isStation();
            boolean hasMods = v != null && v.getModuleSlots() != null && !v.getModuleSlots().isEmpty();
            String vid = v != null ? v.getHullVariantId() : null;
            boolean stockExists = vid != null && !vid.isEmpty() && Global.getSettings() != null
                    && Global.getSettings().doesVariantExist(vid);
            if (shouldPreserveStockVariantId(isStation, hasMods, stockExists)) {
                r.variant = vid;
            }
        } catch (RuntimeException ignored) {}
        r.name = m.getShipName() == null ? "" : m.getShipName();
        try { r.cr = clamp01(m.getRepairTracker().getCR()); } catch (RuntimeException ex) { r.cr = 0.7f; }
        try { r.flagship = m.isFlagship(); } catch (RuntimeException ex) { r.flagship = false; }
        try { r.hullFraction = m.getStatus() != null ? clamp01(m.getStatus().getHullFraction()) : 1f; }
        catch (RuntimeException ex) { r.hullFraction = 1f; }
        try {
            PersonAPI cap = m.getCaptain();
            if ((cap == null || cap.isDefault()) && m.isFlagship()) {
                try {
                    com.fs.starfarer.api.campaign.CampaignFleetAPI pf = Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
                    if (pf != null && pf.getFlagship() == m) {
                        cap = Global.getSector().getPlayerPerson();
                    }
                } catch (RuntimeException ignored) {}
            }
            if (cap != null && !cap.isDefault()) {
                r.officerName = cap.getNameString() == null ? "" : cap.getNameString();
                r.officerPortrait = HumanPortraitBadgeController.originalPath(cap) == null ? "" : HumanPortraitBadgeController.originalPath(cap);
                r.officerAiCore = cap.getAICoreId() == null ? "" : cap.getAICoreId();
                if (cap.getPersonalityAPI() != null && cap.getPersonalityAPI().getId() != null) {
                    r.officerPersonality = cap.getPersonalityAPI().getId();
                }
                MutableCharacterStatsAPI stats = cap.getStats();
                if (stats != null) {
                    r.officerLevel = Math.max(0, stats.getLevel());
                    StringBuilder sk = new StringBuilder();
                    List<MutableCharacterStatsAPI.SkillLevelAPI> skills = stats.getSkillsCopy();
                    if (skills != null) {
                        for (MutableCharacterStatsAPI.SkillLevelAPI sl : skills) {
                            if (sl == null || sl.getSkill() == null || sl.getLevel() <= 0f) continue;
                            if (sk.length() > 0) sk.append('~');
                            sk.append(cleanToken(sl.getSkill().getId())).append('=').append(Math.round(sl.getLevel()));
                        }
                    }
                    r.officerSkills = sk.toString();
                }
            }
        } catch (RuntimeException ignored) {}
        try {
            ShipVariantAPI v = m.getVariant();
            if (v != null && v.getWeaponGroups() != null && !v.getWeaponGroups().isEmpty()) {
                StringBuilder wg = new StringBuilder();
                for (WeaponGroupSpec grp : v.getWeaponGroups()) {
                    if (grp == null || grp.getSlots() == null || grp.getSlots().isEmpty()) continue;
                    if (wg.length() > 0) wg.append('~');
                    wg.append(grp.getType() == WeaponGroupType.ALTERNATING ? "A" : "L")
                      .append(':').append(grp.isAutofireOnByDefault() ? '1' : '0').append(':');
                    boolean firstSlot = true;
                    for (String sl : grp.getSlots()) {
                        if (sl == null || sl.isEmpty()) continue;
                        if (!firstSlot) wg.append('+');
                        wg.append(cleanToken(sl));
                        firstSlot = false;
                    }
                }
                r.weaponGroups = wg.toString();
            }
        } catch (RuntimeException ignored) {}
        return r;
    }

    /** Captures a full ShipState from a live ShipAPI. */
    public static ShipState captureShipState(ShipAPI s, String key, int authoritySide, boolean isPlayerShip) {
        ShipState st = new ShipState();
        st.key = key == null ? "" : key;
        st.side = authoritySide;
        Vector2f p = s.getLocation();
        Vector2f v = s.getVelocity();
        st.x = p == null ? 0f : p.x;
        st.y = p == null ? 0f : p.y;
        st.facing = s.getFacing();
        st.vx = v == null ? 0f : v.x;
        st.vy = v == null ? 0f : v.y;
        st.angVel = s.getAngularVelocity();
        float max = s.getMaxHitpoints();
        st.hull = max > 0f ? clamp01(s.getHitpoints() / max) : 0f;
        st.armor = MirrorShipConditionSync.captureArmorFraction(s);
        st.armorGrid = MirrorShipConditionSync.captureArmorGrid(s);
        MirrorShipWeaponsSync.captureSystemCharges(s, st);
        try { st.cr = clamp01(s.getCurrentCR()); } catch (RuntimeException ignored) { st.cr = -1f; }
        try {
            float mf = s.getFluxTracker().getMaxFlux();
            st.hardFlux = mf > 0f ? s.getFluxTracker().getHardFlux() / mf : 0f;
            st.softFlux = mf > 0f ? (s.getFluxTracker().getCurrFlux() - s.getFluxTracker().getHardFlux()) / mf : 0f;
            st.set(CombatProtocol.F_VENTING, s.getFluxTracker().isVenting());
            st.set(CombatProtocol.F_OVERLOADED, s.getFluxTracker().isOverloaded());
        } catch (RuntimeException ignored) {}
        try {
            st.set(CombatProtocol.F_SHIELD, s.getShield() != null && s.getShield().isOn());
            st.shieldFacing = s.getShield() != null ? s.getShield().getFacing() : s.getFacing();
        } catch (RuntimeException e) { st.shieldFacing = s.getFacing(); }
        try {
            boolean phased = s.isPhased() || (s.getPhaseCloak() != null && s.getPhaseCloak().isActive());
            st.set(CombatProtocol.F_PHASE, phased);
        } catch (RuntimeException ignored) {}
        try {
            st.set(CombatProtocol.F_SYSTEM, s.getSystem() != null && s.getSystem().isActive());
        } catch (RuntimeException ignored) {}
        int firing = 0;
        StringBuilder ammoSb = new StringBuilder();
        StringBuilder angleSb = new StringBuilder();
        try {
            List<WeaponAPI> ws = s.getAllWeapons();
            if (ws != null) {
                for (int i = 0; i < ws.size(); i++) {
                    WeaponAPI w = ws.get(i);
                    if (w == null) continue;
                    if (i < 30 && MirrorShipWeaponsSync.isWeaponActivelyFiring(w)) firing |= (1 << i);
                    if (w.usesAmmo()) {
                        if (ammoSb.length() > 0) ammoSb.append('~');
                        ammoSb.append(i).append(':').append(Math.max(0, w.getAmmo()));
                    }
                    if (!w.isDecorative() && w.getArc() > 0f) {
                        int deg = Math.round(CombatProtocol.normalizeAngle(w.getCurrAngle())) % 360;
                        if (angleSb.length() > 0) angleSb.append('~');
                        angleSb.append(i).append(':').append(deg);
                    }
                }
            }
            Vector2f aim = s.getMouseTarget();
            if (aim != null) { st.aimX = aim.x; st.aimY = aim.y; }
        } catch (RuntimeException ignored) {}
        st.firing = firing;
        st.firingBits = MirrorShipWeaponsSync.captureFiringBits(s);
        st.disabledWeapons = MirrorShipConditionSync.captureDisabledWeaponBits(s);
        st.disabledEngines = MirrorShipConditionSync.captureDisabledEngineBits(s);
        st.ammo = ammoSb.toString();
        st.weaponAngles = angleSb.toString();
        int firingGroups = 0;
        try {
            List<WeaponGroupAPI> groups = s.getWeaponGroupsCopy();
            if (groups != null) {
                for (int gi = 0; gi < groups.size() && gi < 7; gi++) {
                    WeaponGroupAPI grp = groups.get(gi);
                    if (grp == null) continue;
                    for (WeaponAPI gw : grp.getWeaponsCopy()) {
                        if (MirrorShipWeaponsSync.isWeaponActivelyFiring(gw)) { firingGroups |= (1 << gi); break; }
                    }
                }
            }
        } catch (RuntimeException ignored) {}
        st.firingGroups = firingGroups;
        boolean hulk = s.isHulk();
        boolean alive = s.isAlive() && !hulk;
        st.set(CombatProtocol.F_ALIVE, alive);
        st.set(CombatProtocol.F_DISABLED, hulk);
        st.set(CombatProtocol.F_DESTROYED, !s.isAlive() && !hulk);
        st.set(CombatProtocol.F_RETREATED, s.isRetreating());
        st.set(CombatProtocol.F_FIGHTER, s.isFighter());
        st.set(CombatProtocol.F_PLAYER, isPlayerShip);
        try { st.peakTime = s.getTimeDeployedForCRReduction(); } catch (RuntimeException ignored) {}
        if (s.isFighter() || s.getFleetMember() == null) {
            st.hullOrWing = resolveFighterVariantId(s);
        }
        if (s.isShipWithModules()) {
            st.modules = MirrorShipWeaponsSync.captureChildModules(s);
        }
        return st;
    }

    public static String resolveFighterVariantId(ShipAPI s) {
        try {
            if (s.getVariant() != null && s.getVariant().getHullVariantId() != null
                    && !s.getVariant().getHullVariantId().isEmpty()) {
                return s.getVariant().getHullVariantId();
            }
            if (s.getHullSpec() != null && s.getHullSpec().getHullId() != null) {
                return s.getHullSpec().getHullId();
            }
        } catch (RuntimeException ignored) {}
        return "";
    }

    // ------------------------------------------------------------------ Starsector game-side build & spawn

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
            applyRosterToMember(rs, wrapMember(m));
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
            } catch (RuntimeException ignored) {}
            return m;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: MirrorShipFactory.buildFleetMember failed for " + rs.key, e);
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
                float cr = requestedCr >= 0.25f ? clamp01(requestedCr) : 0.7f;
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
        } catch (RuntimeException ignored) {}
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
            applySpawnedShipInit(rs, wrapShip(s, engine), localSide);
            MirrorShipWeaponsSync.suppressMirroredCarrierLaunchBays(s, engine, null);
            try {
                s.setControlsLocked(false);
                if (s.getFluxTracker() != null && s.getFluxTracker().isOverloaded()) {
                    s.getFluxTracker().stopOverload();
                }
                if (s.getLocation() != null && at != null) s.getLocation().set(at.x, at.y);
                s.setFacing(facing);
            } catch (RuntimeException ignored) {}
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
                try { spec = settings.getHullSpec(st.hullOrWing); } catch (RuntimeException ignored) {}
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
                spawned.setOwner(localSide);
                try {
                    spawned.setCRAtDeployment(0.7f);
                    spawned.setCurrentCR(0.7f);
                    spawned.setControlsLocked(false);
                } catch (RuntimeException ignored) {}
                if (!(spawned.getShipAI() instanceof LiveCombatPlugin.RemoteMirrorShipAI)) {
                    spawned.setShipAI(new LiveCombatPlugin.RemoteMirrorShipAI());
                }
                MirrorShipConditionSync.disableSpuriousMalfunctions(spawned);
                applyShipState(st, wrapShip(spawned, engine), localSide);
            }
            return spawned;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not spawn mirrored fighter " + st.hullOrWing, e);
            return null;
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
        } catch (RuntimeException ignored) {}
        smoothMotionFlag.set(Boolean.valueOf(smoothMotion));
        try {
            if (st != null && st.has(CombatProtocol.F_ALIVE) && !st.has(CombatProtocol.F_DESTROYED) && !st.has(CombatProtocol.F_DISABLED)) { MirrorShipConditionSync.enableMirrorHullDeathGuard(s); }
            applyShipState(st, wrapShip(s, engine, targetResolver), localSide);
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
        } catch (RuntimeException ignored) {}
        if (st != null && st.has(CombatProtocol.F_ALIVE) && !st.has(CombatProtocol.F_DESTROYED) && !st.has(CombatProtocol.F_DISABLED)) { MirrorShipConditionSync.enableMirrorHullDeathGuard(s); }
        applyShipState(st, wrapShip(s, engine), localSide);
    }

    public static final String MIRROR_HULL_GUARD_ID = "mp_mirror_no_local_death";

    /** Pure: returns true when local hull damage would kill a mirrored ship before battle authority kills it. */
    public static boolean shouldBlockLocalHullDeath(float currentHp, float incomingDamage) {
        return incomingDamage > 0f && (currentHp - incomingDamage) < 1f;
    }

    /**
     * Blocks only lethal local hull damage on mirrored ships/station modules without modifying
     * {@code getHullDamageTakenMult()}. Modifying that stat to 0 makes {@code Ship.isHullDamageable()}
     * and {@code Ship.isTargetable()} return false in Starsector, breaking R-targeting and AI engagement.
     */
    public static final class MirrorHullDeathGuard implements HullDamageAboutToBeTakenListener {
        @Override
        public boolean notifyAboutToTakeHullDamage(Object param, ShipAPI ship, Vector2f point, float damageAmount) {
            if (ship == null) return false;
            return shouldBlockLocalHullDeath(ship.getHitpoints(), damageAmount);
        }
    }

    /** Prevents mirrored ships/station modules from dying prematurely from local weapon damage before authority sends F_DESTROYED/F_DISABLED. */
    public static void enableMirrorHullDeathGuard(ShipAPI s) {
        MirrorShipConditionSync.enableMirrorHullDeathGuard(s);
    }

    /** Removes the local hull-death guard so authority-ordered destruction or native AI handoff can damage/kill the ship normally. */
    public static void clearMirrorHullDeathGuard(ShipAPI s) {
        MirrorShipConditionSync.clearMirrorHullDeathGuard(s);
    }


    public static void disableSpuriousMalfunctions(ShipAPI s) {
        MirrorShipConditionSync.disableSpuriousMalfunctions(s);
    }

    public static void clearSpuriousMalfunctionSuppression(ShipAPI s) {
        MirrorShipConditionSync.clearSpuriousMalfunctionSuppression(s);
    }

    // ------------------------------------------------------------------ Starsector adapters

    private static MemberAdapter wrapMember(final FleetMemberAPI m) {
        return new MemberAdapter() {
            @Override public void setCR(float cr) {
                try {
                    m.getRepairTracker().setMothballed(false);
                    m.getRepairTracker().setCrashMothballed(false);
                    m.getRepairTracker().setSuspendRepairs(false);
                    m.getRepairTracker().setCR(cr >= 0.25f ? cr : 0.7f);
                } catch (RuntimeException ignored) {}
            }
            @Override public void setHullFraction(float hullFraction) {
                try {
                    if (m.getStatus() != null) m.getStatus().setHullFraction(hullFraction);
                } catch (RuntimeException ignored) {}
            }
            @Override public void setFlagship(boolean flagship) {
                try { m.setFlagship(flagship); } catch (RuntimeException ignored) {}
            }
            @Override public void applyOfficer(OfficerData officer) {
                try {
                    PersonAPI p = buildPerson(officer);
                    if (p != null) m.setCaptain(p);
                } catch (RuntimeException ignored) {}
            }
            @Override public void applyWeaponGroups(List<WeaponGroupData> groups) {
                try {
                    ShipVariantAPI v = m.getVariant();
                    if (v == null || groups == null || groups.isEmpty()) return;
                    if (v.isStockVariant()) {
                        v = v.clone();
                        m.setVariant(v, false, false);
                    }
                    List<WeaponGroupSpec> existing = v.getWeaponGroups();
                    if (existing != null) existing.clear();
                    for (WeaponGroupData gd : groups) {
                        WeaponGroupSpec spec = new WeaponGroupSpec(
                                gd.alternating ? WeaponGroupType.ALTERNATING : WeaponGroupType.LINKED);
                        spec.setAutofireOnByDefault(gd.autofire);
                        boolean any = false;
                        for (String sl : gd.slots) {
                            if (v.getSlot(sl) != null) {
                                spec.addSlot(sl);
                                any = true;
                            }
                        }
                        if (any) v.addWeaponGroup(spec);
                    }
                } catch (RuntimeException ignored) {}
            }
        };
    }

    private static ShipAdapter wrapShip(final ShipAPI s, final CombatEngineAPI engine) {
        return wrapShip(s, engine, null);
    }

    private static ShipAdapter wrapShip(final ShipAPI s, final CombatEngineAPI engine, final ShipTargetResolver targetResolver) {
        return new ShipAdapter() {
            @Override public boolean isAlive() { return s.isAlive(); }
            @Override public boolean isHulk() { return s.isHulk(); }
            @Override public boolean isRetreating() { return s.isRetreating(); }
            @Override public float getX() { return s.getLocation() == null ? 0f : s.getLocation().x; }
            @Override public float getY() { return s.getLocation() == null ? 0f : s.getLocation().y; }
            @Override public float getMaxHitpoints() { return s.getMaxHitpoints(); }
            @Override public float getHitpoints() { return s.getHitpoints(); }
            @Override public float getMaxFlux() { return s.getFluxTracker() == null ? 0f : s.getFluxTracker().getMaxFlux(); }
            @Override public void ensureMirrorAI() {
                if (!(s.getShipAI() instanceof LiveCombatPlugin.RemoteMirrorShipAI)) {
                    s.setShipAI(new LiveCombatPlugin.RemoteMirrorShipAI());
                }
            }
            @Override public void setOwner(int side) { s.setOwner(side); }
            @Override public void setCRAtDeployment(float cr) {
                try { s.setCRAtDeployment(cr); } catch (RuntimeException ignored) {}
            }
            @Override public void setCurrentCR(float cr) {
                try { s.setCurrentCR(cr); } catch (RuntimeException ignored) {}
            }
            @Override public void disableSpuriousMalfunctions() {
                MirrorShipFactory.disableSpuriousMalfunctions(s);
            }
            @Override public void applyOfficer(OfficerData officer) {
                try {
                    if (s.getCaptain() == null || s.getCaptain().isDefault()) {
                        PersonAPI p = buildPerson(officer);
                        if (p != null) s.setCaptain(p);
                    }
                } catch (RuntimeException ignored) {}
            }
            @Override public void setPosition(float x, float y) {
                if (s.getLocation() != null) s.getLocation().set(x, y);
            }
            @Override public float getFacing() { return s.getFacing(); }
            @Override public void setFacing(float facing) { s.setFacing(facing); }
            @Override public void setVelocity(float vx, float vy) {
                if (s.getVelocity() != null) s.getVelocity().set(vx, vy);
            }
            @Override public void setAngularVelocity(float angVel) { s.setAngularVelocity(angVel); }
            @Override public void setHitpoints(float hp) { s.setHitpoints(hp); }
            @Override public void applyArmorFraction(float armorFraction) {
                // 1.1.0: intentionally does not smear an average across the grid (Vanilla Combat Parity Rule).
            }
            @Override public boolean applyArmorGrid(String armorGrid) {
                return MirrorShipConditionSync.applyArmorGridToShip(s, armorGrid);
            }
            @Override public void applyWeaponFiringBits(String firingBits, int firingMask, int firingGroupsMask) { MirrorShipWeaponsSync.applyWeaponFiringBits(s, firingBits, firingMask, firingGroupsMask); }
            @Override public void applyDisabledWeapons(String disabledBits) { MirrorShipConditionSync.applyDisabledWeaponsToShip(s, disabledBits); }
            @Override public void applyDisabledEngines(String disabledBits) { MirrorShipConditionSync.applyDisabledEnginesToShip(s, disabledBits); }
            @Override public void applySystemCharges(int ammo, float cooldownRemaining, float reloadProgress) {
                MirrorShipWeaponsSync.applySystemChargesToShip(s, ammo, cooldownRemaining, reloadProgress);
            }
            @Override public void setShipTarget(String targetKey) {
                if (targetResolver == null) return;
                try {
                    ShipAPI resolved = (targetKey == null || targetKey.isEmpty()) ? null : targetResolver.resolveTarget(targetKey);
                    if (s.getShipTarget() != resolved) {
                        s.setShipTarget(resolved);
                    }
                } catch (RuntimeException ignored) {}
            }
            @Override public void setFlux(float hardFlux, float currFlux) { MirrorShipConditionSync.applySetFlux(s, hardFlux, currFlux); }
            @Override public void setRetreating(boolean retreating) {
                try { s.setRetreating(retreating, false); } catch (RuntimeException ignored) {}
            }
            @Override public void applyShield(boolean on, float shieldFacing) { MirrorShipConditionSync.applyShield(s, on, shieldFacing); }
            @Override public void applyPhaseCloak(boolean active) { MirrorShipConditionSync.applyPhaseCloak(s, active); }
            @Override public void applySystem(boolean active) { MirrorShipConditionSync.applySystem(s, active); }
            @Override public void setAim(float aimX, float aimY) {
                if (s.getMouseTarget() != null) s.getMouseTarget().set(aimX, aimY);
            }
            @Override public void applyOverload(boolean overloaded) { MirrorShipConditionSync.applyOverload(s, overloaded); }
            @Override public void applyVenting(boolean venting) { MirrorShipConditionSync.applyVenting(s, venting); }
            @Override public void applyThrusters(float fwdSpeed, float rightSpeed, float angVel) {
                if (fwdSpeed > 15f) s.giveCommand(ShipCommand.ACCELERATE, null, 0);
                else if (fwdSpeed < -15f) s.giveCommand(ShipCommand.ACCELERATE_BACKWARDS, null, 0);
                if (rightSpeed > 15f) s.giveCommand(ShipCommand.STRAFE_RIGHT, null, 0);
                else if (rightSpeed < -15f) s.giveCommand(ShipCommand.STRAFE_LEFT, null, 0);
                if (angVel > 5f) s.giveCommand(ShipCommand.TURN_LEFT, null, 0);
                else if (angVel < -5f) s.giveCommand(ShipCommand.TURN_RIGHT, null, 0);
            }
            @Override public void setWeaponAmmo(int weaponIndex, int ammo) { MirrorShipWeaponsSync.applySetWeaponAmmo(s, weaponIndex, ammo); }
            @Override public void setWeaponAngle(int weaponIndex, float angle) { MirrorShipWeaponsSync.applySetWeaponAngle(s, weaponIndex, angle); }
            @Override public void applyWeaponFiring(int firingMask, int firingGroupsMask) { MirrorShipWeaponsSync.applyLegacyWeaponFiring(s, firingMask, firingGroupsMask); }
            @Override public void applyChildModuleState(ModuleStateData mod) { MirrorShipWeaponsSync.applyChildModuleState(s, engine, mod); }
            @Override public void disableAsHulk() {
                try {
                    MirrorShipConditionSync.clearMirrorHullDeathGuard(s);
                    MirrorShipWeaponsSync.terminateChildModules(engine, s, true);
                    // Never call s.makeLookDisabled() before applyDamage(): it sets isHulk=true early,
                    // causing Ship.applyDamageInner() to skip the vanilla death explosion and breakingAnimation
                    // (which calls splitShip() to shatter the hull into drifting fragment pieces).
                    s.setHulkChanceOverride(1f);
                    if (s.getShield() != null && s.getShield().isOn()) s.getShield().toggleOff();
                    if (engine != null && s.isAlive()) {
                        Vector2f loc = s.getLocation() != null ? s.getLocation() : new Vector2f(0f, 0f);
                        s.setHitpoints(1f);
                        engine.applyDamage(s, loc, Math.max(1000f, s.getMaxHitpoints() * 2f),
                                DamageType.HIGH_EXPLOSIVE, 0f, true, false, s);
                    }
                    if (s.isAlive()) {
                        s.makeLookDisabled();
                        s.setHitpoints(0f);
                    }
                } catch (RuntimeException ignored) {
                    if (s.isAlive()) s.setHitpoints(0f);
                }
            }
            @Override public void destroyWithExplosion(float x, float y) {
                try {
                    MirrorShipConditionSync.clearMirrorHullDeathGuard(s);
                    MirrorShipWeaponsSync.terminateChildModules(engine, s, false);
                    // Non-fighter ships in vanilla Starsector always pass through the hulk+breakingAnimation
                    // path (hulkChance=1f) so they explode and shatter into fragment pieces; fighters use 0f
                    // so destroyed fighters vanish cleanly with an explosion.
                    s.setHulkChanceOverride(s.isFighter() ? 0f : 1f);
                    if (s.getShield() != null && s.getShield().isOn()) s.getShield().toggleOff();
                    if (engine != null && s.isAlive()) {
                        Vector2f loc = s.getLocation() != null ? s.getLocation() : new Vector2f(x, y);
                        s.setHitpoints(1f);
                        engine.applyDamage(s, loc, Math.max(1000f, s.getMaxHitpoints() * 2f),
                                DamageType.HIGH_EXPLOSIVE, 0f, true, false, s);
                    }
                } catch (RuntimeException ignored) {}
                if (s.isAlive()) s.setHitpoints(0f);
            }
        };
    }

    /** Kills or disables all alive child modules of a multi-module station so core destruction finishes in lockstep. */
    static void terminateChildModules(CombatEngineAPI engine, ShipAPI parent, boolean asHulk) {
        MirrorShipWeaponsSync.terminateChildModules(engine, parent, asHulk);
    }

    /** Builds a commander PersonAPI (name + portrait) for mirroring a human pilot's portrait onto their ship in combat. */
    public static PersonAPI buildCommanderPerson(String name, String portrait) {
        if ((name == null || name.isEmpty()) && (portrait == null || portrait.isEmpty())) return null;
        return buildPerson(new OfficerData(name, portrait, 0, "", "", null));
    }

    private static PersonAPI buildPerson(OfficerData od) {
        if (od == null || !od.isPresent()) return null;
        PersonAPI p = Global.getFactory().createPerson();
        if (!od.name.isEmpty()) {
            int sp = od.name.lastIndexOf(' ');
            String first = sp > 0 ? od.name.substring(0, sp).trim() : od.name;
            String last = sp > 0 ? od.name.substring(sp + 1).trim() : "";
            p.setName(new FullName(first, last, FullName.Gender.ANY));
        }
        if (!od.portrait.isEmpty()) {
            try { p.setPortraitSprite(HumanPortraitBadgeController.unwrapOriginalPath(od.portrait)); } catch (RuntimeException e) { Global.getLogger(MirrorShipFactory.class).debug("Multiplayer: could not set mirrored portrait", e); }
        }
        if (!od.personality.isEmpty()) {
            try { p.setPersonality(od.personality); } catch (RuntimeException ignored) {}
        }
        if (!od.aiCore.isEmpty()) {
            try { p.setAICoreId(od.aiCore); } catch (RuntimeException ignored) {}
        }
        if (p.getStats() != null) {
            if (od.level > 0) p.getStats().setLevel(od.level);
            for (Map.Entry<String, Float> e : od.skills.entrySet()) {
                try { p.getStats().setSkillLevel(e.getKey(), e.getValue().floatValue()); } catch (RuntimeException ignored) {}
            }
        }
        return p;
    }


    // ------------------------------------------------------------------ 1.1.0 combat fidelity codecs

    /** Max armor grid dimension accepted from the network (defensive bound against malicious sizes). */
    public static final int MAX_ARMOR_GRID_DIM = MirrorShipConditionSync.MAX_ARMOR_GRID_DIM;

    /**
     * Lossless directional armor grid encoding: "WxH_" + runs "count_hexbits" joined by "_", where hexbits is
     * the exact IEEE-754 bit pattern of the cell armor value. Cell order is x-major (grid[x][y]).
     */
    public static String encodeArmorGrid(float[][] g) {
        return MirrorShipConditionSync.encodeArmorGrid(g);
    }

    /** Decodes {@link #encodeArmorGrid}. Returns null for empty/malformed input. */
    public static float[][] decodeArmorGrid(String raw) {
        return MirrorShipConditionSync.decodeArmorGrid(raw);
    }

    /** Hex bitset: bit i set when bits[i] is true. Trailing zero nibbles are trimmed. */
    public static String encodeBits(boolean[] bits) {
        return MirrorShipConditionSync.encodeBits(bits);
    }

    public static boolean bitAt(String hex, int i) {
        return MirrorShipConditionSync.bitAt(hex, i);
    }

    public static String captureArmorGrid(ShipAPI s) {
        return MirrorShipConditionSync.captureArmorGrid(s);
    }

    /** Writes every synced cell exactly; returns true when a grid was applied. */
    public static boolean applyArmorGridToShip(ShipAPI s, String raw) {
        return MirrorShipConditionSync.applyArmorGridToShip(s, raw);
    }

    /** True when a weapon is firing, mid-burst, or charging up to fire on this frame. */
    public static boolean isWeaponActivelyFiring(WeaponAPI w) {
        return MirrorShipWeaponsSync.isWeaponActivelyFiring(w);
    }

    /** Pure: ORs two hex firing bitsets so single-frame rapid-fire shots latched between ticks are preserved. */
    public static String mergeFiringBits(String a, String b) {
        return MirrorShipWeaponsSync.mergeFiringBits(a, b);
    }

    /**
     * Pure (Vanilla Combat Parity): mirrored weapons must NEVER have their remaining cooldown wiped.
     * Clearing up to 45% cooldown on 20 Hz ticks inflated Autocannon/Needler/Chaingun DPS by +22%..+82%.
     * Holding setForceFireOneFrame(true) lets Starsector's native 60 FPS cooldown advance identically to vanilla.
     */
    public static boolean shouldClearMirrorCooldown(float cooldownRemaining, float cooldownTotal) {
        return MirrorShipWeaponsSync.shouldClearMirrorCooldown(cooldownRemaining, cooldownTotal);
    }

    /**
     * Pure (Vanilla Combat Parity): neither beam nor non-beam weapons ever clear cooldown on mirrored ships.
     * Beam weapons stay continuously lit via setForceFireOneFrame(true) without re-igniting from the barrel,
     * and non-beam weapons fire at their exact vanilla rate.
     */
    public static boolean shouldClearMirrorCooldownForWeapon(boolean isBeam, float cooldownRemaining, float cooldownTotal) {
        return MirrorShipWeaponsSync.shouldClearMirrorCooldownForWeapon(isBeam, cooldownRemaining, cooldownTotal);
    }

    /** Pure (Vanilla Combat Parity): ammo-limited weapons at 0 ammo must never receive phantom refills or fire. */
    public static boolean shouldAllowMirroredWeaponFire(boolean usesAmmo, int currentAmmo) {
        return MirrorShipWeaponsSync.shouldAllowMirroredWeaponFire(usesAmmo, currentAmmo);
    }

    /** Pure action for syncing EMP weapon/engine disabled state without permanently disabling components. */
    public enum DisabledAction { NONE, DISABLE_TEMP, REPAIR }

    /** Pure: maps authoritative disabled bit + local disabled state to a non-permanent EMP action. */
    public static DisabledAction resolveDisabledAction(boolean wantDisabled, boolean currentlyDisabled, boolean permanentlyDisabled) {
        return MirrorShipConditionSync.resolveDisabledAction(wantDisabled, currentlyDisabled, permanentlyDisabled);
    }

    /**
     * Pure: smoothly slews a mirrored turret toward its latest 20 Hz synced angle across 60 Hz frames
     * using shortest-arc interpolation with tight convergence to minimize aim lag while keeping sweeping
     * laser beams smooth.
     */
    public static float smoothMirroredWeaponAngle(float currentAngle, float targetAngle) {
        return MirrorShipWeaponsSync.smoothMirroredWeaponAngle(currentAngle, targetAngle);
    }

    /**
     * Commands a mirrored weapon to fire this frame using Starsector's native cooldown and ammo rules:
     * never wipes remaining cooldown and never injects phantom ammo into empty launchers.
     */
    static void forceFireMirroredWeapon(ShipAPI s, WeaponAPI w) {
        MirrorShipWeaponsSync.forceFireMirroredWeapon(s, w);
    }

    /**
     * Suppresses autonomous local fighter/drone wing launching on a mirrored carrier so only the
     * authoritative peer spawns fighters and syncs them as F_FIGHTER mirrors (prevents 2x wings).
     */
    public static void suppressMirroredCarrierLaunchBays(ShipAPI s, CombatEngineAPI engine, Set<ShipAPI> protectedRemoteFighters) {
        MirrorShipWeaponsSync.suppressMirroredCarrierLaunchBays(s, engine, protectedRemoteFighters);
    }

    /** Restores normal launch bay operation when a mirrored carrier is released back to local AI on peer disconnect. */
    public static void restoreCarrierLaunchBays(ShipAPI s) {
        MirrorShipWeaponsSync.restoreCarrierLaunchBays(s);
    }

    static String captureFiringBits(ShipAPI s) {
        return MirrorShipWeaponsSync.captureFiringBits(s);
    }

    static String captureDisabledWeaponBits(ShipAPI s) {
        return MirrorShipConditionSync.captureDisabledWeaponBits(s);
    }

    static String captureDisabledEngineBits(ShipAPI s) {
        return MirrorShipConditionSync.captureDisabledEngineBits(s);
    }

    static String captureWeaponAngles(ShipAPI s) {
        return MirrorShipWeaponsSync.captureWeaponAngles(s);
    }

    static void captureSystemCharges(ShipAPI s, ShipState st) {
        MirrorShipWeaponsSync.captureSystemCharges(s, st);
    }

    static void applyDisabledWeaponsToShip(ShipAPI s, String bits) {
        MirrorShipConditionSync.applyDisabledWeaponsToShip(s, bits);
    }

    static void applyDisabledEnginesToShip(ShipAPI s, String bits) {
        MirrorShipConditionSync.applyDisabledEnginesToShip(s, bits);
    }

    static void applySystemChargesToShip(ShipAPI s, int ammo, float cooldown, float reload) {
        MirrorShipWeaponsSync.applySystemChargesToShip(s, ammo, cooldown, reload);
    }


    /** 1.1.0: child-module flux, turret angles, firing state, and EMP-disabled weapons/engines. */
    static void applyChildFidelity(ShipAPI target, ModuleStateData mod) {
        MirrorShipWeaponsSync.applyChildFidelity(target, mod);
    }

    static String cleanToken(String s) {
        if (s == null) return "";
        return s.replace('~', '_').replace(':', '_').replace('+', '_').replace('=', '_')
                .replace(',', '_').replace(';', '_').replace('|', '_').trim();
    }

    /** Full finite float precision for child-module 0..1 ratios (hull, armor, hard/soft flux; already clamped), matching parent-ship ratios. */
    static String fullRatio(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return "0";
        float c = clamp01(v);
        if (c == Math.floor(c)) return Integer.toString((int) c);
        return Float.toString(c);
    }
}
