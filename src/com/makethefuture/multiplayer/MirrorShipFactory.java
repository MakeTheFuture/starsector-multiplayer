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
        List<WeaponGroupData> out = new ArrayList<WeaponGroupData>();
        if (raw == null || raw.isEmpty()) return out;
        for (String entry : raw.split("~")) {
            if (entry.isEmpty()) continue;
            String[] parts = entry.split(":", -1);
            if (parts.length < 3) continue;
            boolean alt = "A".equalsIgnoreCase(parts[0]) || "ALTERNATING".equalsIgnoreCase(parts[0]);
            boolean auto = "1".equals(parts[1]);
            List<String> slots = new ArrayList<String>();
            if (!parts[2].isEmpty()) {
                for (String sl : parts[2].split("\\+")) {
                    String s = sl.trim();
                    if (!s.isEmpty()) slots.add(s);
                }
            }
            if (!slots.isEmpty()) out.add(new WeaponGroupData(alt, auto, slots));
        }
        return out;
    }

    public static Map<Integer, Integer> parseAmmo(String raw) {
        Map<Integer, Integer> out = new LinkedHashMap<Integer, Integer>();
        if (raw == null || raw.isEmpty()) return out;
        for (String entry : raw.split("~")) {
            int sep = entry.indexOf(':');
            if (sep <= 0) continue;
            try {
                int idx = Integer.parseInt(entry.substring(0, sep).trim());
                int cnt = Integer.parseInt(entry.substring(sep + 1).trim());
                if (idx >= 0 && cnt >= 0) out.put(Integer.valueOf(idx), Integer.valueOf(cnt));
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    public static Map<Integer, Float> parseWeaponAngles(String raw) {
        Map<Integer, Float> out = new LinkedHashMap<Integer, Float>();
        if (raw == null || raw.isEmpty()) return out;
        for (String entry : raw.split("~")) {
            int sep = entry.indexOf(':');
            if (sep <= 0) continue;
            try {
                int idx = Integer.parseInt(entry.substring(0, sep).trim());
                float deg = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(entry.substring(sep + 1).trim());
                if (idx >= 0 && !Float.isNaN(deg) && !Float.isInfinite(deg)) {
                    out.put(Integer.valueOf(idx), Float.valueOf(CombatProtocol.normalizeAngle(deg)));
                }
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    public static List<ModuleStateData> parseModules(String raw) {
        List<ModuleStateData> out = new ArrayList<ModuleStateData>();
        if (raw == null || raw.isEmpty()) return out;
        for (String entry : raw.split("~")) {
            if (entry.isEmpty()) continue;
            String[] p = entry.split(":", -1);
            if (p.length < 4) continue;
            String key = p[0].trim();
            if (key.isEmpty()) continue;
            try {
                float h = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(p[1].trim());
                float a = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(p[2].trim());
                int fl = Integer.parseInt(p[3].trim());
                ModuleStateData md = new ModuleStateData(key, clamp01(h), clamp01(a), fl);
                if (p.length >= 6) {
                    try {
                        md.hardFlux = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(p[4].trim());
                        md.softFlux = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(p[5].trim());
                    } catch (NumberFormatException ignored) {}
                }
                if (p.length >= 7) md.weaponAngles = p[6].trim().replace('/', '~').replace('@', ':');
                if (p.length >= 8) md.firingBits = p[7].trim();
                if (p.length >= 9) md.disabledWeapons = p[8].trim();
                if (p.length >= 10) md.disabledEngines = p[9].trim();
                if (p.length >= 11) md.armorGrid = p[10].trim();
                out.add(md);
            } catch (NumberFormatException ignored) {}
        }
        return out;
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
        List<WeaponGroupData> groups = parseWeaponGroups(rs.weaponGroups);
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
        Map<Integer, Integer> parsedAmmo = (st.ammo != null && !st.ammo.isEmpty()) ? parseAmmo(st.ammo) : null;
        if (parsedAmmo != null) {
            for (Map.Entry<Integer, Integer> e : parsedAmmo.entrySet()) {
                if (e.getValue().intValue() > 0) {
                    ship.setWeaponAmmo(e.getKey().intValue(), e.getValue().intValue());
                }
            }
        }

        // Apply turret weapon angles BEFORE firing so mirrored shots fire along the exact synced aim line.
        if (st.weaponAngles != null && !st.weaponAngles.isEmpty()) {
            for (Map.Entry<Integer, Float> e : parseWeaponAngles(st.weaponAngles).entrySet()) {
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
            for (ModuleStateData mod : parseModules(st.modules)) {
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
                r.officerPortrait = cap.getPortraitSprite() == null ? "" : cap.getPortraitSprite();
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
        st.armor = captureArmorFraction(s);
        st.armorGrid = captureArmorGrid(s);
        captureSystemCharges(s, st);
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
                    if (i < 30 && isWeaponActivelyFiring(w)) firing |= (1 << i);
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
        st.firingBits = captureFiringBits(s);
        st.disabledWeapons = captureDisabledWeaponBits(s);
        st.disabledEngines = captureDisabledEngineBits(s);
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
                        if (isWeaponActivelyFiring(gw)) { firingGroups |= (1 << gi); break; }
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
            st.modules = captureChildModules(s);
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

    private static String captureChildModules(ShipAPI parent) {
        try {
            List<ShipAPI> mods = parent.getChildModulesCopy();
            if (mods == null || mods.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < mods.size(); i++) {
                ShipAPI m = mods.get(i);
                if (m == null) continue;
                String id = (m.getStationSlot() != null && m.getStationSlot().getId() != null
                        && !m.getStationSlot().getId().isEmpty())
                        ? cleanToken(m.getStationSlot().getId())
                        : Integer.toString(i);
                float mh = m.getMaxHitpoints() > 0f ? clamp01(m.getHitpoints() / m.getMaxHitpoints()) : 0f;
                float ma = captureArmorFraction(m);
                int mf = 0;
                if (m.isAlive() && !m.isHulk()) mf |= CombatProtocol.F_ALIVE;
                if (m.isHulk()) mf |= CombatProtocol.F_DISABLED;
                if (!m.isAlive() && !m.isHulk()) mf |= CombatProtocol.F_DESTROYED;
                if (m.getShield() != null && m.getShield().isOn()) mf |= CombatProtocol.F_SHIELD;
                if (sb.length() > 0) sb.append('~');
                sb.append(id).append(':').append(fullRatio(mh)).append(':').append(fullRatio(ma)).append(':').append(mf);
                // 1.1.0: child flux, turret angles, firing, EMP-disabled weapons/engines, directional armor grid.
                float hard = -1f, soft = -1f;
                try {
                    float mfm = m.getFluxTracker().getMaxFlux();
                    if (mfm > 0f) {
                        hard = clamp01(m.getFluxTracker().getHardFlux() / mfm);
                        soft = clamp01((m.getFluxTracker().getCurrFlux() - m.getFluxTracker().getHardFlux()) / mfm);
                    } else {
                        hard = 0f; soft = 0f;
                    }
                } catch (RuntimeException ignored) {}
                String angles = captureWeaponAngles(m).replace('~', '/').replace(':', '@');
                sb.append(':').append(hard < 0f ? "-1" : fullRatio(hard)).append(':').append(soft < 0f ? "-1" : fullRatio(soft))
                  .append(':').append(angles)
                  .append(':').append(captureFiringBits(m))
                  .append(':').append(captureDisabledWeaponBits(m))
                  .append(':').append(captureDisabledEngineBits(m))
                  .append(':').append(captureArmorGrid(m));
            }
            return sb.toString();
        } catch (RuntimeException ignored) {
            return "";
        }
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
            suppressMirroredCarrierLaunchBays(s, engine, null);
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
                disableSpuriousMalfunctions(spawned);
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
            if (st != null && st.has(CombatProtocol.F_ALIVE) && !st.has(CombatProtocol.F_DESTROYED) && !st.has(CombatProtocol.F_DISABLED)) { enableMirrorHullDeathGuard(s); }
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
        if (st != null && st.has(CombatProtocol.F_ALIVE) && !st.has(CombatProtocol.F_DESTROYED) && !st.has(CombatProtocol.F_DISABLED)) { enableMirrorHullDeathGuard(s); }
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
        if (s == null) return;
        try {
            if (s.getMutableStats() != null) {
                s.getMutableStats().getHullDamageTakenMult().unmodify(MIRROR_HULL_GUARD_ID);
            }
            if (!s.hasListenerOfClass(MirrorHullDeathGuard.class)) {
                s.addListener(new MirrorHullDeathGuard());
            }
            List<ShipAPI> children = s.getChildModulesCopy();
            if (children != null) {
                for (ShipAPI ch : children) {
                    if (ch != null && ch.isAlive()) {
                        if (ch.getMutableStats() != null) {
                            ch.getMutableStats().getHullDamageTakenMult().unmodify(MIRROR_HULL_GUARD_ID);
                        }
                        if (!ch.hasListenerOfClass(MirrorHullDeathGuard.class)) {
                            ch.addListener(new MirrorHullDeathGuard());
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** Removes the local hull-death guard so authority-ordered destruction or native AI handoff can damage/kill the ship normally. */
    public static void clearMirrorHullDeathGuard(ShipAPI s) {
        if (s == null) return;
        try {
            s.removeListenerOfClass(MirrorHullDeathGuard.class);
            if (s.getMutableStats() != null) {
                s.getMutableStats().getHullDamageTakenMult().unmodify(MIRROR_HULL_GUARD_ID);
            }
            List<ShipAPI> children = s.getChildModulesCopy();
            if (children != null) {
                for (ShipAPI ch : children) {
                    if (ch != null) {
                        ch.removeListenerOfClass(MirrorHullDeathGuard.class);
                        if (ch.getMutableStats() != null) {
                            ch.getMutableStats().getHullDamageTakenMult().unmodify(MIRROR_HULL_GUARD_ID);
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {}
    }


    public static void disableSpuriousMalfunctions(ShipAPI s) {
        if (s == null) return;
        try {
            MutableShipStatsAPI st = s.getMutableStats();
            if (st == null) return;
            st.getWeaponMalfunctionChance().modifyMult(MALFUNCTION_MOD_ID, 0f);
            st.getEngineMalfunctionChance().modifyMult(MALFUNCTION_MOD_ID, 0f);
            st.getCriticalMalfunctionChance().modifyMult(MALFUNCTION_MOD_ID, 0f);
            st.getShieldMalfunctionChance().modifyMult(MALFUNCTION_MOD_ID, 0f);
        } catch (RuntimeException ignored) {}
    }

    public static void clearSpuriousMalfunctionSuppression(ShipAPI s) {
        if (s == null) return;
        try {
            MutableShipStatsAPI st = s.getMutableStats();
            if (st == null) return;
            st.getWeaponMalfunctionChance().unmodify(MALFUNCTION_MOD_ID);
            st.getEngineMalfunctionChance().unmodify(MALFUNCTION_MOD_ID);
            st.getCriticalMalfunctionChance().unmodify(MALFUNCTION_MOD_ID);
            st.getShieldMalfunctionChance().unmodify(MALFUNCTION_MOD_ID);
        } catch (RuntimeException ignored) {}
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
                return applyArmorGridToShip(s, armorGrid);
            }
            @Override public void applyWeaponFiringBits(String firingBits, int firingMask, int firingGroupsMask) {
                if (firingBits != null && !firingBits.isEmpty()) {
                    try {
                        s.setHoldFire(false);
                        s.setHoldFireOneFrame(false);
                        List<WeaponAPI> ws = s.getAllWeapons();
                        if (ws != null) {
                            for (int wi = 0; wi < ws.size(); wi++) {
                                if (bitAt(firingBits, wi)) {
                                    forceFireMirroredWeapon(s, ws.get(wi));
                                }
                            }
                        }
                    } catch (RuntimeException ignored) {}
                    return;
                }
                if (firingBits != null && firingMask == 0 && firingGroupsMask != 0) {
                    applyWeaponFiring(0, firingGroupsMask);
                    return;
                }
                if (firingBits == null || firingBits.isEmpty()) {
                    // Empty bitset means nothing is firing (or a legacy sender): fall back to the legacy masks.
                    applyWeaponFiring(firingMask, firingGroupsMask);
                }
            }
            @Override public void applyDisabledWeapons(String disabledBits) { applyDisabledWeaponsToShip(s, disabledBits); }
            @Override public void applyDisabledEngines(String disabledBits) { applyDisabledEnginesToShip(s, disabledBits); }
            @Override public void applySystemCharges(int ammo, float cooldownRemaining, float reloadProgress) {
                applySystemChargesToShip(s, ammo, cooldownRemaining, reloadProgress);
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
            @Override public void setFlux(float hardFlux, float currFlux) {
                try {
                    s.getFluxTracker().setHardFlux(hardFlux);
                    s.getFluxTracker().setCurrFlux(currFlux);
                } catch (RuntimeException ignored) {}
            }
            @Override public void setRetreating(boolean retreating) {
                try { s.setRetreating(retreating, false); } catch (RuntimeException ignored) {}
            }
            @Override public void applyShield(boolean on, float shieldFacing) {
                try {
                    if (s.getShield() == null) return;
                    if (on && s.getShield().isOff()) s.getShield().toggleOn();
                    if (!on && s.getShield().isOn()) s.getShield().toggleOff();
                    if (on) s.getShield().forceFacing(shieldFacing);
                } catch (RuntimeException ignored) {}
            }
            @Override public void applyPhaseCloak(boolean active) {
                try {
                    ShipSystemAPI cloak = s.getPhaseCloak();
                    if (cloak != null) {
                        if (active && !cloak.isActive()) {
                            cloak.forceState(ShipSystemAPI.SystemState.ACTIVE, 1f);
                        } else if (!active && cloak.isActive()) {
                            cloak.deactivate();
                        }
                    }
                    if (s.isPhased() != active) s.setPhased(active);
                } catch (RuntimeException ignored) {}
            }
            @Override public void applySystem(boolean active) {
                try {
                    if (s.getSystem() == null) return;
                    if (active && !s.getSystem().isActive() && !s.getSystem().isCoolingDown()) {
                        s.useSystem();
                    } else if (!active && s.getSystem().isActive()) {
                        s.getSystem().deactivate();
                    }
                } catch (RuntimeException ignored) {}
            }
            @Override public void setAim(float aimX, float aimY) {
                if (s.getMouseTarget() != null) s.getMouseTarget().set(aimX, aimY);
            }
            @Override public void applyOverload(boolean overloaded) {
                try {
                    if (overloaded && !s.getFluxTracker().isOverloaded()) {
                        s.getFluxTracker().beginOverloadWithTotalBaseDuration(2f);
                    } else if (!overloaded && s.getFluxTracker().isOverloaded()) {
                        s.getFluxTracker().stopOverload();
                    }
                } catch (RuntimeException ignored) {}
            }
            @Override public void applyVenting(boolean venting) {
                try {
                    if (venting && !s.getFluxTracker().isVenting()) {
                        s.giveCommand(ShipCommand.VENT_FLUX, null, 0);
                    } else if (!venting && s.getFluxTracker().isVenting()) {
                        s.getFluxTracker().stopVenting();
                    }
                } catch (RuntimeException ignored) {}
            }
            @Override public void applyThrusters(float fwdSpeed, float rightSpeed, float angVel) {
                if (fwdSpeed > 15f) s.giveCommand(ShipCommand.ACCELERATE, null, 0);
                else if (fwdSpeed < -15f) s.giveCommand(ShipCommand.ACCELERATE_BACKWARDS, null, 0);
                if (rightSpeed > 15f) s.giveCommand(ShipCommand.STRAFE_RIGHT, null, 0);
                else if (rightSpeed < -15f) s.giveCommand(ShipCommand.STRAFE_LEFT, null, 0);
                if (angVel > 5f) s.giveCommand(ShipCommand.TURN_LEFT, null, 0);
                else if (angVel < -5f) s.giveCommand(ShipCommand.TURN_RIGHT, null, 0);
            }
            @Override public void setWeaponAmmo(int weaponIndex, int ammo) {
                try {
                    List<WeaponAPI> ws = s.getAllWeapons();
                    if (ws == null || weaponIndex < 0 || weaponIndex >= ws.size()) return;
                    WeaponAPI w = ws.get(weaponIndex);
                    if (w != null && w.usesAmmo()) {
                        int clamped = Math.max(0, Math.min(w.getMaxAmmo(), ammo));
                        if (w.getAmmo() != clamped) w.setAmmo(clamped);
                        if (clamped == 0) {
                            AmmoTrackerAPI tracker = w.getAmmoTracker();
                            if (tracker != null && tracker.getReloadProgress() > 0f) {
                                tracker.setReloadProgress(0f);
                            }
                        }
                    }
                } catch (RuntimeException ignored) {}
            }
            @Override public void setWeaponAngle(int weaponIndex, float angle) {
                try {
                    List<WeaponAPI> ws = s.getAllWeapons();
                    if (ws == null || weaponIndex < 0 || weaponIndex >= ws.size()) return;
                    WeaponAPI w = ws.get(weaponIndex);
                    if (w != null && !w.isDecorative()) {
                        w.setSuspendAutomaticTurning(true);
                        w.setCurrAngle(smoothMirroredWeaponAngle(w.getCurrAngle(), angle));
                    }
                } catch (RuntimeException ignored) {}
            }
            @Override public void applyWeaponFiring(int firingMask, int firingGroupsMask) {
                try {
                    if (firingMask != 0 || firingGroupsMask != 0) {
                        s.setHoldFire(false);
                        s.setHoldFireOneFrame(false);
                    }
                    if (firingMask != 0) {
                        List<WeaponAPI> ws = s.getAllWeapons();
                        if (ws != null) {
                            for (int wi = 0; wi < ws.size() && wi < 30; wi++) {
                                if ((firingMask & (1 << wi)) != 0) {
                                    forceFireMirroredWeapon(s, ws.get(wi));
                                }
                            }
                        }
                    } else if (firingGroupsMask != 0) {
                        List<WeaponGroupAPI> groups = s.getWeaponGroupsCopy();
                        if (groups != null) {
                            for (int gi = 0; gi < groups.size() && gi < 7; gi++) {
                                if ((firingGroupsMask & (1 << gi)) != 0) {
                                    WeaponGroupAPI grp = groups.get(gi);
                                    if (grp != null) {
                                        for (WeaponAPI w : grp.getWeaponsCopy()) {
                                            forceFireMirroredWeapon(s, w);
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (RuntimeException ignored) {}
            }
            @Override public void applyChildModuleState(ModuleStateData mod) {
                try {
                    if (!s.isShipWithModules()) return;
                    List<ShipAPI> children = s.getChildModulesCopy();
                    if (children == null || children.isEmpty()) return;
                    ShipAPI target = null;
                    for (int i = 0; i < children.size(); i++) {
                        ShipAPI ch = children.get(i);
                        if (ch == null) continue;
                        String slotId = ch.getStationSlot() != null ? ch.getStationSlot().getId() : null;
                        if (mod.slotOrIdx.equals(slotId) || mod.slotOrIdx.equals(Integer.toString(i))) {
                            target = ch;
                            break;
                        }
                    }
                    if (target == null) return;
                    MirrorShipFactory.disableSpuriousMalfunctions(target);
                    boolean disabled = (mod.flags & CombatProtocol.F_DISABLED) != 0;
                    boolean destroyed = (mod.flags & CombatProtocol.F_DESTROYED) != 0;
                    if (disabled || destroyed) {
                        if (target.isAlive()) {
                            clearMirrorHullDeathGuard(target);
                            target.setHulkChanceOverride(disabled ? 1f : 0f);
                            if (target.getShield() != null && target.getShield().isOn()) target.getShield().toggleOff();
                            if (engine != null) {
                                Vector2f mloc = target.getLocation() != null ? target.getLocation() : new Vector2f(0f, 0f);
                                engine.applyDamage(target, mloc, Math.max(2000f, target.getMaxHitpoints() * 4f),
                                        DamageType.HIGH_EXPLOSIVE, 0f, true, false, target);
                            }
                            if (target.isAlive()) target.setHitpoints(0f);
                        }
                        return;
                    }
                    float maxH = target.getMaxHitpoints();
                    if (maxH > 0f) {
                        float want = CombatProtocol.hullToSet(maxH, mod.hull);
                        if (Math.abs(target.getHitpoints() - want) > 1f) target.setHitpoints(want);
                    }
                    applyArmorGridToShip(target, mod.armorGrid);
                    applyChildFidelity(target, mod);
                    if (target.getShield() != null) {
                        boolean sh = (mod.flags & CombatProtocol.F_SHIELD) != 0;
                        if (sh && target.getShield().isOff()) target.getShield().toggleOn();
                        else if (!sh && target.getShield().isOn()) target.getShield().toggleOff();
                    }
                } catch (RuntimeException ignored) {}
            }
            @Override public void disableAsHulk() {
                try {
                    clearMirrorHullDeathGuard(s);
                    terminateChildModules(engine, s, true);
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
                    clearMirrorHullDeathGuard(s);
                    terminateChildModules(engine, s, false);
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
        if (parent == null) return;
        try {
            List<ShipAPI> children = parent.getChildModulesCopy();
            if (children == null || children.isEmpty()) return;
            for (ShipAPI ch : children) {
                if (ch == null || !ch.isAlive()) continue;
                try {
                    clearMirrorHullDeathGuard(ch);
                    ch.setHulkChanceOverride(asHulk ? 1f : 0f);
                    if (ch.getShield() != null && ch.getShield().isOn()) ch.getShield().toggleOff();
                    if (engine != null) {
                        Vector2f cloc = ch.getLocation() != null ? ch.getLocation() : new Vector2f(0f, 0f);
                        ch.setHitpoints(1f);
                        engine.applyDamage(ch, cloc, Math.max(2000f, ch.getMaxHitpoints() * 2f),
                                DamageType.HIGH_EXPLOSIVE, 0f, true, false, ch);
                    }
                    if (ch.isAlive()) ch.setHitpoints(0f);
                } catch (RuntimeException ignored) {
                    try { if (ch.isAlive()) ch.setHitpoints(0f); } catch (RuntimeException ignored2) {}
                }
            }
        } catch (RuntimeException ignored) {}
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
            try { p.setPortraitSprite(od.portrait); } catch (RuntimeException ignored) {}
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

    private static float captureArmorFraction(ShipAPI s) {
        try {
            ArmorGridAPI ag = s.getArmorGrid();
            if (ag == null) return 1f;
            float[][] g = ag.getGrid();
            float maxCell = ag.getMaxArmorInCell();
            if (maxCell <= 0f) maxCell = ag.getArmorRating() / 15f;
            if (g == null || maxCell <= 0f) return 1f;
            float sum = 0f;
            int n = 0;
            for (int x = 0; x < g.length; x++) {
                float[] col = g[x];
                if (col == null) continue;
                for (int y = 0; y < col.length; y++) {
                    sum += Math.max(0f, Math.min(1f, col[y] / maxCell));
                    n++;
                }
            }
            return n == 0 ? 1f : clamp01(sum / n);
        } catch (RuntimeException e) {
            return 1f;
        }
    }

    private static void applyArmorFractionToShip(ShipAPI s, float targetFrac) {
        try {
            ArmorGridAPI ag = s.getArmorGrid();
            if (ag == null) return;
            float[][] g = ag.getGrid();
            float maxCell = ag.getMaxArmorInCell();
            if (maxCell <= 0f) maxCell = ag.getArmorRating() / 15f;
            if (g == null || maxCell <= 0f) return;
            float f = clamp01(targetFrac);
            float curAvg = captureArmorFraction(s);
            if (Math.abs(curAvg - f) <= 0.02f) return;
            float wantVal = maxCell * f;
            for (int x = 0; x < g.length; x++) {
                float[] col = g[x];
                if (col == null) continue;
                for (int y = 0; y < col.length; y++) {
                    ag.setArmorValue(x, y, wantVal);
                }
            }
            s.syncWithArmorGridState();
        } catch (RuntimeException ignored) {}
    }


    // ------------------------------------------------------------------ 1.1.0 combat fidelity codecs

    /** Max armor grid dimension accepted from the network (defensive bound against malicious sizes). */
    public static final int MAX_ARMOR_GRID_DIM = 128;

    /**
     * Lossless directional armor grid encoding: "WxH_" + runs "count_hexbits" joined by "_", where hexbits is
     * the exact IEEE-754 bit pattern of the cell armor value. Cell order is x-major (grid[x][y]).
     */
    public static String encodeArmorGrid(float[][] g) {
        if (g == null || g.length == 0 || g.length > MAX_ARMOR_GRID_DIM) return "";
        int w = g.length;
        int h = 0;
        for (float[] col : g) if (col != null) h = Math.max(h, col.length);
        if (h == 0 || h > MAX_ARMOR_GRID_DIM) return "";
        StringBuilder sb = new StringBuilder();
        sb.append(w).append('x').append(h);
        int runBits = 0;
        int runLen = 0;
        boolean have = false;
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                float v = (g[x] != null && y < g[x].length) ? g[x][y] : 0f;
                int bits = Float.floatToRawIntBits(v);
                if (have && bits == runBits) {
                    runLen++;
                } else {
                    if (have) sb.append('_').append(runLen).append('_').append(Integer.toHexString(runBits));
                    runBits = bits;
                    runLen = 1;
                    have = true;
                }
            }
        }
        if (have) sb.append('_').append(runLen).append('_').append(Integer.toHexString(runBits));
        return sb.toString();
    }

    /** Decodes {@link #encodeArmorGrid}. Returns null for empty/malformed input. */
    public static float[][] decodeArmorGrid(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            String[] parts = raw.split("_", -1);
            if (parts.length < 3) return null;
            int xi = parts[0].indexOf('x');
            if (xi <= 0) return null;
            int w = Integer.parseInt(parts[0].substring(0, xi));
            int h = Integer.parseInt(parts[0].substring(xi + 1));
            if (w <= 0 || h <= 0 || w > MAX_ARMOR_GRID_DIM || h > MAX_ARMOR_GRID_DIM) return null;
            float[][] g = new float[w][h];
            int idx = 0;
            int total = w * h;
            for (int i = 1; i + 1 < parts.length; i += 2) {
                int count = Integer.parseInt(parts[i]);
                int bits = (int) Long.parseLong(parts[i + 1], 16);
                if (count <= 0) return null;
                float v = Float.intBitsToFloat(bits);
                for (int k = 0; k < count; k++) {
                    if (idx >= total) return null;
                    g[idx / h][idx % h] = v;
                    idx++;
                }
            }
            if (idx != total) return null;
            return g;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Hex bitset: bit i set when bits[i] is true. Trailing zero nibbles are trimmed. */
    public static String encodeBits(boolean[] bits) {
        if (bits == null || bits.length == 0) return "";
        int nibbles = (bits.length + 3) / 4;
        char[] out = new char[nibbles];
        boolean any = false;
        for (int n = 0; n < nibbles; n++) {
            int v = 0;
            for (int b = 0; b < 4; b++) {
                int i = n * 4 + b;
                if (i < bits.length && bits[i]) v |= (1 << b);
            }
            if (v != 0) any = true;
            out[n] = Character.forDigit(v, 16);
        }
        if (!any) return "";
        int end = nibbles;
        while (end > 1 && out[end - 1] == '0') end--;
        return new String(out, 0, end);
    }

    public static boolean bitAt(String hex, int i) {
        if (hex == null || i < 0) return false;
        int n = i / 4;
        if (n >= hex.length()) return false;
        int v = Character.digit(hex.charAt(n), 16);
        if (v < 0) return false;
        return (v & (1 << (i % 4))) != 0;
    }

    public static String captureArmorGrid(ShipAPI s) {
        try {
            ArmorGridAPI ag = s == null ? null : s.getArmorGrid();
            if (ag == null) return "";
            return encodeArmorGrid(ag.getGrid());
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** Writes every synced cell exactly; returns true when a grid was applied. */
    public static boolean applyArmorGridToShip(ShipAPI s, String raw) {
        float[][] want = decodeArmorGrid(raw);
        if (want == null || s == null) return false;
        try {
            ArmorGridAPI ag = s.getArmorGrid();
            if (ag == null) return false;
            float[][] g = ag.getGrid();
            if (g == null) return false;
            boolean changed = false;
            for (int x = 0; x < g.length && x < want.length; x++) {
                if (g[x] == null || want[x] == null) continue;
                for (int y = 0; y < g[x].length && y < want[x].length; y++) {
                    float v = want[x][y];
                    if (Float.isNaN(v) || Float.isInfinite(v)) continue;
                    if (v < 0f) v = 0f;
                    if (g[x][y] != v) {
                        ag.setArmorValue(x, y, v);
                        changed = true;
                    }
                }
            }
            if (changed) s.syncWithArmorGridState();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** True when a weapon is firing, mid-burst, or charging up to fire on this frame. */
    public static boolean isWeaponActivelyFiring(WeaponAPI w) {
        if (w == null) return false;
        try {
            if (w.isFiring() || w.isInBurst()) return true;
            return w.getChargeLevel() > 0f && w.getCooldownRemaining() <= 0f;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Pure: ORs two hex firing bitsets so single-frame rapid-fire shots latched between ticks are preserved. */
    public static String mergeFiringBits(String a, String b) {
        if (a == null || a.isEmpty()) return b == null ? "" : b;
        if (b == null || b.isEmpty()) return a;
        int len = Math.max(a.length(), b.length());
        char[] out = new char[len];
        boolean any = false;
        for (int n = 0; n < len; n++) {
            int va = n < a.length() ? Math.max(0, Character.digit(a.charAt(n), 16)) : 0;
            int vb = n < b.length() ? Math.max(0, Character.digit(b.charAt(n), 16)) : 0;
            int v = (va | vb) & 0xf;
            if (v != 0) any = true;
            out[n] = Character.forDigit(v, 16);
        }
        if (!any) return "";
        int end = len;
        while (end > 1 && out[end - 1] == '0') end--;
        return new String(out, 0, end);
    }

    /**
     * Pure (Vanilla Combat Parity): mirrored weapons must NEVER have their remaining cooldown wiped.
     * Clearing up to 45% cooldown on 20 Hz ticks inflated Autocannon/Needler/Chaingun DPS by +22%..+82%.
     * Holding setForceFireOneFrame(true) lets Starsector's native 60 FPS cooldown advance identically to vanilla.
     */
    public static boolean shouldClearMirrorCooldown(float cooldownRemaining, float cooldownTotal) {
        return false;
    }

    /**
     * Pure (Vanilla Combat Parity): neither beam nor non-beam weapons ever clear cooldown on mirrored ships.
     * Beam weapons stay continuously lit via setForceFireOneFrame(true) without re-igniting from the barrel,
     * and non-beam weapons fire at their exact vanilla rate.
     */
    public static boolean shouldClearMirrorCooldownForWeapon(boolean isBeam, float cooldownRemaining, float cooldownTotal) {
        return false;
    }

    /** Pure (Vanilla Combat Parity): ammo-limited weapons at 0 ammo must never receive phantom refills or fire. */
    public static boolean shouldAllowMirroredWeaponFire(boolean usesAmmo, int currentAmmo) {
        return !usesAmmo || currentAmmo > 0;
    }

    /** Pure action for syncing EMP weapon/engine disabled state without permanently disabling components. */
    public enum DisabledAction { NONE, DISABLE_TEMP, REPAIR }

    /** Pure: maps authoritative disabled bit + local disabled state to a non-permanent EMP action. */
    public static DisabledAction resolveDisabledAction(boolean wantDisabled, boolean currentlyDisabled, boolean permanentlyDisabled) {
        if (wantDisabled && !currentlyDisabled) return DisabledAction.DISABLE_TEMP;
        if (!wantDisabled && currentlyDisabled && !permanentlyDisabled) return DisabledAction.REPAIR;
        return DisabledAction.NONE;
    }

    /**
     * Pure: smoothly slews a mirrored turret toward its latest 20 Hz synced angle across 60 Hz frames
     * using shortest-arc interpolation with tight convergence to minimize aim lag while keeping sweeping
     * laser beams smooth.
     */
    public static float smoothMirroredWeaponAngle(float currentAngle, float targetAngle) {
        if (!Float.isFinite(currentAngle) || !Float.isFinite(targetAngle)) return targetAngle;
        float diff = ((targetAngle - currentAngle) % 360f + 540f) % 360f - 180f;
        if (Math.abs(diff) <= 0.25f || Math.abs(diff) >= 45f) return targetAngle;
        return ((currentAngle + diff * 0.75f) % 360f + 360f) % 360f;
    }

    /**
     * Commands a mirrored weapon to fire this frame using Starsector's native cooldown and ammo rules:
     * never wipes remaining cooldown and never injects phantom ammo into empty launchers.
     */
    static void forceFireMirroredWeapon(ShipAPI s, WeaponAPI w) {
        if (s == null || w == null) return;
        try {
            if (!shouldAllowMirroredWeaponFire(w.usesAmmo(), w.getAmmo())) {
                return;
            }
            w.setForceNoFireOneFrame(false);
            if (s.getFluxTracker() != null && !s.getFluxTracker().isOverloaded() && !s.getFluxTracker().isVenting()) {
                float mf = s.getFluxTracker().getMaxFlux();
                float cost = w.getFluxCostToFire();
                if (mf > 0f && cost > 0f && s.getFluxTracker().getCurrFlux() + cost > mf) {
                    float targetCurr = Math.max(0f, mf - cost - 1f);
                    if (s.getFluxTracker().getHardFlux() > targetCurr) {
                        s.getFluxTracker().setHardFlux(targetCurr);
                    }
                    s.getFluxTracker().setCurrFlux(targetCurr);
                }
            }
            w.setForceFireOneFrame(true);
        } catch (RuntimeException ignored) {}
    }

    /**
     * Suppresses autonomous local fighter/drone wing launching on a mirrored carrier so only the
     * authoritative peer spawns fighters and syncs them as F_FIGHTER mirrors (prevents 2x wings).
     */
    public static void suppressMirroredCarrierLaunchBays(ShipAPI s, CombatEngineAPI engine, Set<ShipAPI> protectedRemoteFighters) {
        if (s == null || s.isFighter()) return;
        try {
            if (!s.hasLaunchBays() && (s.getAllWings() == null || s.getAllWings().isEmpty())) return;
            s.setPullBackFighters(true);
            s.setFighterTimeBeforeRefit(999999f);
            List<FighterLaunchBayAPI> bays = s.getLaunchBaysCopy();
            if (bays != null) {
                for (FighterLaunchBayAPI bay : bays) {
                    if (bay == null) continue;
                    bay.setCurrRate(0f);
                    bay.setFastReplacements(0);
                    bay.setExtraDeployments(0);
                    bay.setExtraDeploymentLimit(0);
                    bay.setExtraDuration(0f);
                    suppressLocalWingMembers(bay.getWing(), engine, protectedRemoteFighters);
                }
            }
            List<FighterWingAPI> wings = s.getAllWings();
            if (wings != null) {
                for (FighterWingAPI wing : wings) {
                    suppressLocalWingMembers(wing, engine, protectedRemoteFighters);
                }
            }
        } catch (RuntimeException ignored) {}
    }

    private static void suppressLocalWingMembers(FighterWingAPI wing, CombatEngineAPI engine, Set<ShipAPI> protectedRemoteFighters) {
        if (wing == null) return;
        try {
            List<ShipAPI> members = wing.getWingMembers();
            if (members != null && !members.isEmpty()) {
                for (ShipAPI fm : new ArrayList<ShipAPI>(members)) {
                    if (fm == null) continue;
                    if (protectedRemoteFighters != null && protectedRemoteFighters.contains(fm)) continue;
                    try { wing.removeMember(fm); } catch (RuntimeException ignored) {}
                    if (engine != null) {
                        try { engine.removeEntity(fm); } catch (RuntimeException ignored) {}
                    }
                }
            }
            if (wing.getReturning() != null && !wing.getReturning().isEmpty()) {
                try { wing.getReturning().clear(); } catch (RuntimeException ignored) {}
            }
        } catch (RuntimeException ignored) {}
    }

    /** Restores normal launch bay operation when a mirrored carrier is released back to local AI on peer disconnect. */
    public static void restoreCarrierLaunchBays(ShipAPI s) {
        if (s == null || s.isFighter()) return;
        try {
            if (!s.hasLaunchBays()) return;
            s.setPullBackFighters(false);
            s.setFighterTimeBeforeRefit(0f);
            List<FighterLaunchBayAPI> bays = s.getLaunchBaysCopy();
            if (bays != null) {
                for (FighterLaunchBayAPI bay : bays) {
                    if (bay == null) continue;
                    if (bay.getCurrRate() <= 0f) bay.setCurrRate(1f);
                }
            }
        } catch (RuntimeException ignored) {}
    }

    static String captureFiringBits(ShipAPI s) {
        try {
            List<WeaponAPI> ws = s.getAllWeapons();
            if (ws == null) return "";
            boolean[] b = new boolean[ws.size()];
            for (int i = 0; i < ws.size(); i++) b[i] = isWeaponActivelyFiring(ws.get(i));
            return encodeBits(b);
        } catch (RuntimeException e) {
            return "";
        }
    }

    static String captureDisabledWeaponBits(ShipAPI s) {
        try {
            List<WeaponAPI> ws = s.getAllWeapons();
            if (ws == null) return "";
            boolean[] b = new boolean[ws.size()];
            for (int i = 0; i < ws.size(); i++) {
                WeaponAPI w = ws.get(i);
                b[i] = w != null && (w.isDisabled() || w.isPermanentlyDisabled());
            }
            return encodeBits(b);
        } catch (RuntimeException e) {
            return "";
        }
    }

    static String captureDisabledEngineBits(ShipAPI s) {
        try {
            if (s.getEngineController() == null) return "";
            List<ShipEngineAPI> es = s.getEngineController().getShipEngines();
            if (es == null) return "";
            boolean[] b = new boolean[es.size()];
            for (int i = 0; i < es.size(); i++) {
                ShipEngineAPI e = es.get(i);
                b[i] = e != null && (e.isDisabled() || e.isPermanentlyDisabled());
            }
            return encodeBits(b);
        } catch (RuntimeException e) {
            return "";
        }
    }

    static String captureWeaponAngles(ShipAPI s) {
        StringBuilder angleSb = new StringBuilder();
        try {
            List<WeaponAPI> ws = s.getAllWeapons();
            if (ws == null) return "";
            for (int i = 0; i < ws.size(); i++) {
                WeaponAPI w = ws.get(i);
                if (w == null) continue;
                if (!w.isDecorative() && w.getArc() > 0f) {
                    int deg = Math.round(CombatProtocol.normalizeAngle(w.getCurrAngle())) % 360;
                    if (angleSb.length() > 0) angleSb.append('~');
                    angleSb.append(i).append(':').append(deg);
                }
            }
        } catch (RuntimeException ignored) {}
        return angleSb.toString();
    }

    static void captureSystemCharges(ShipAPI s, ShipState st) {
        try {
            ShipSystemAPI sys = s.getSystem();
            if (sys == null) return;
            st.systemAmmo = sys.getAmmo();
            st.systemCooldown = sys.getCooldownRemaining();
            st.systemReload = sys.getAmmoReloadProgress();
        } catch (RuntimeException ignored) {}
    }

    static void applyDisabledWeaponsToShip(ShipAPI s, String bits) {
        if (s == null || bits == null) return;
        try {
            List<WeaponAPI> ws = s.getAllWeapons();
            if (ws == null) return;
            for (int i = 0; i < ws.size(); i++) {
                WeaponAPI w = ws.get(i);
                if (w == null) continue;
                boolean want = bitAt(bits, i);
                DisabledAction act = resolveDisabledAction(want, w.isDisabled() || w.isPermanentlyDisabled(), w.isPermanentlyDisabled());
                if (act == DisabledAction.DISABLE_TEMP) w.disable(false);
                else if (act == DisabledAction.REPAIR) w.repair();
            }
        } catch (RuntimeException ignored) {}
    }

    static void applyDisabledEnginesToShip(ShipAPI s, String bits) {
        if (s == null || bits == null) return;
        try {
            if (s.getEngineController() == null) return;
            List<ShipEngineAPI> es = s.getEngineController().getShipEngines();
            if (es == null) return;
            for (int i = 0; i < es.size(); i++) {
                ShipEngineAPI e = es.get(i);
                if (e == null) continue;
                boolean want = bitAt(bits, i);
                DisabledAction act = resolveDisabledAction(want, e.isDisabled() || e.isPermanentlyDisabled(), e.isPermanentlyDisabled());
                if (act == DisabledAction.DISABLE_TEMP) e.disable(false);
                else if (act == DisabledAction.REPAIR) e.repair();
            }
        } catch (RuntimeException ignored) {}
    }

    static void applySystemChargesToShip(ShipAPI s, int ammo, float cooldown, float reload) {
        if (s == null) return;
        try {
            ShipSystemAPI sys = s.getSystem();
            if (sys == null) return;
            if (ammo >= 0 && sys.getAmmo() != ammo) sys.setAmmo(ammo);
            if (cooldown >= 0f && !Float.isNaN(cooldown) && Math.abs(sys.getCooldownRemaining() - cooldown) > 0.05f) {
                sys.setCooldownRemaining(cooldown);
            }
            if (reload >= 0f && !Float.isNaN(reload) && Math.abs(sys.getAmmoReloadProgress() - reload) > 0.01f) {
                sys.setAmmoReloadProgress(reload);
            }
        } catch (RuntimeException ignored) {}
    }


    /** 1.1.0: child-module flux, turret angles, firing state, and EMP-disabled weapons/engines. */
    static void applyChildFidelity(ShipAPI target, ModuleStateData mod) {
        if (target == null || mod == null) return;
        try {
            if (mod.hardFlux >= 0f && mod.softFlux >= 0f && target.getFluxTracker() != null) {
                float mf = target.getFluxTracker().getMaxFlux();
                if (mf > 0f) {
                    float hard = clamp01(mod.hardFlux) * mf;
                    float curr = Math.min(mf, (clamp01(mod.hardFlux) + clamp01(mod.softFlux)) * mf);
                    if (Math.abs(target.getFluxTracker().getHardFlux() - hard) > 1f) target.getFluxTracker().setHardFlux(hard);
                    if (Math.abs(target.getFluxTracker().getCurrFlux() - curr) > 1f) target.getFluxTracker().setCurrFlux(curr);
                }
            }
        } catch (RuntimeException ignored) {}
        try {
            List<WeaponAPI> ws = target.getAllWeapons();
            if (ws != null) {
                if (mod.weaponAngles != null && !mod.weaponAngles.isEmpty()) {
                    for (Map.Entry<Integer, Float> e : parseWeaponAngles(mod.weaponAngles).entrySet()) {
                        int idx = e.getKey().intValue();
                        if (idx < 0 || idx >= ws.size()) continue;
                        WeaponAPI w = ws.get(idx);
                        if (w != null && !w.isDecorative()) {
                            w.setSuspendAutomaticTurning(true);
                            w.setCurrAngle(smoothMirroredWeaponAngle(w.getCurrAngle(), e.getValue().floatValue()));
                        }
                    }
                }
                for (int i = 0; i < ws.size(); i++) {
                    WeaponAPI w = ws.get(i);
                    if (w != null && bitAt(mod.firingBits, i)) forceFireMirroredWeapon(target, w);
                }
            }
        } catch (RuntimeException ignored) {}
        applyDisabledWeaponsToShip(target, mod.disabledWeapons);
        applyDisabledEnginesToShip(target, mod.disabledEngines);
    }

    private static String cleanToken(String s) {
        if (s == null) return "";
        return s.replace('~', '_').replace(':', '_').replace('+', '_').replace('=', '_')
                .replace(',', '_').replace(';', '_').replace('|', '_').trim();
    }

    /** Full finite float precision for child-module 0..1 ratios (hull, armor, hard/soft flux; already clamped), matching parent-ship ratios. */
    private static String fullRatio(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return "0";
        float c = clamp01(v);
        if (c == Math.floor(c)) return Integer.toString((int) c);
        return Float.toString(c);
    }
}
