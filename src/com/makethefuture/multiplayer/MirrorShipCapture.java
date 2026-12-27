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

/** Starsector game-side capture of FleetMemberAPI rosters and live ShipAPI states. */
public final class MirrorShipCapture {
    private static final Logger log = Global.getLogger(MirrorShipCapture.class);
    private MirrorShipCapture() {}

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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
        r.name = m.getShipName() == null ? "" : m.getShipName();
        try { r.cr = MirrorShipFactory.clamp01(m.getRepairTracker().getCR()); } catch (RuntimeException ex) { r.cr = 0.7f; }
        try { r.flagship = m.isFlagship(); } catch (RuntimeException ex) { r.flagship = false; }
        try { r.hullFraction = m.getStatus() != null ? MirrorShipFactory.clamp01(m.getStatus().getHullFraction()) : 1f; }
        catch (RuntimeException ex) { r.hullFraction = 1f; }
        try {
            PersonAPI cap = m.getCaptain();
            if ((cap == null || cap.isDefault()) && m.isFlagship()) {
                try {
                    com.fs.starfarer.api.campaign.CampaignFleetAPI pf = Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
                    if (pf != null && pf.getFlagship() == m) {
                        cap = Global.getSector().getPlayerPerson();
                    }
                } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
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
                            sk.append(MirrorShipFactory.cleanToken(sl.getSkill().getId())).append('=').append(Math.round(sl.getLevel()));
                        }
                    }
                    r.officerSkills = sk.toString();
                }
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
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
                        wg.append(MirrorShipFactory.cleanToken(sl));
                        firstSlot = false;
                    }
                }
                r.weaponGroups = wg.toString();
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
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
        st.hull = max > 0f ? MirrorShipFactory.clamp01(s.getHitpoints() / max) : 0f;
        st.armor = MirrorShipConditionSync.captureArmorFraction(s);
        st.armorGrid = MirrorShipConditionSync.captureArmorGrid(s);
        MirrorShipWeaponsSync.captureSystemCharges(s, st);
        try { st.cr = MirrorShipFactory.clamp01(s.getCurrentCR()); } catch (RuntimeException ignored) { st.cr = -1f; }
        try {
            float mf = s.getFluxTracker().getMaxFlux();
            st.hardFlux = mf > 0f ? s.getFluxTracker().getHardFlux() / mf : 0f;
            st.softFlux = mf > 0f ? (s.getFluxTracker().getCurrFlux() - s.getFluxTracker().getHardFlux()) / mf : 0f;
            st.set(CombatProtocol.F_VENTING, s.getFluxTracker().isVenting());
            boolean overloaded = s.getFluxTracker().isOverloaded();
            st.set(CombatProtocol.F_OVERLOADED, overloaded);
            st.overloadRemaining = overloaded ? MirrorShipConditionSync.sanitizeOverloadRemaining(s.getFluxTracker().getOverloadTimeRemaining()) : -1f;
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
        try {
            st.set(CombatProtocol.F_SHIELD, s.getShield() != null && s.getShield().isOn());
            st.shieldFacing = s.getShield() != null ? s.getShield().getFacing() : s.getFacing();
        } catch (RuntimeException e) { st.shieldFacing = s.getFacing(); }
        try {
            boolean phased = s.isPhased() || (s.getPhaseCloak() != null && s.getPhaseCloak().isActive());
            st.set(CombatProtocol.F_PHASE, phased);
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
        try {
            st.set(CombatProtocol.F_SYSTEM, s.getSystem() != null && s.getSystem().isActive());
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
        st.firing = firing;
        st.firingBits = MirrorShipWeaponsSync.captureFiringBits(s);
        st.disabledWeapons = MirrorShipConditionSync.captureDisabledWeaponBits(s);
        st.permDisabledWeapons = MirrorShipConditionSync.capturePermDisabledWeaponBits(s);
        st.disabledEngines = MirrorShipConditionSync.captureDisabledEngineBits(s);
        st.permDisabledEngines = MirrorShipConditionSync.capturePermDisabledEngineBits(s);
        st.set(CombatProtocol.F_FLAMED_OUT, MirrorShipConditionSync.captureFlamedOut(s));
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
        st.firingGroups = firingGroups;
        boolean hulk = s.isHulk();
        boolean alive = s.isAlive() && !hulk;
        st.set(CombatProtocol.F_ALIVE, alive);
        st.set(CombatProtocol.F_DISABLED, hulk);
        st.set(CombatProtocol.F_DESTROYED, !s.isAlive() && !hulk);
        st.set(CombatProtocol.F_RETREATED, s.isRetreating());
        st.set(CombatProtocol.F_FIGHTER, s.isFighter());
        st.set(CombatProtocol.F_PLAYER, isPlayerShip);
        try { st.peakTime = s.getTimeDeployedForCRReduction(); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipCapture", ignored); }
        return "";
    }

}
