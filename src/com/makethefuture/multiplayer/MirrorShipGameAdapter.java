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

/** Starsector API adapters bridging FleetMemberAPI / ShipAPI to MirrorShipFactory pure appliers. */
public final class MirrorShipGameAdapter {
    private static final Logger log = Global.getLogger(MirrorShipGameAdapter.class);
    private MirrorShipGameAdapter() {}

    static MemberAdapter wrapMember(final FleetMemberAPI m) {
        return new MemberAdapter() {
            @Override public void setCR(float cr) {
                try {
                    m.getRepairTracker().setMothballed(false);
                    m.getRepairTracker().setCrashMothballed(false);
                    m.getRepairTracker().setSuspendRepairs(false);
                    m.getRepairTracker().setCR(cr >= 0.25f ? cr : 0.7f);
                } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
            }
            @Override public void setHullFraction(float hullFraction) {
                try {
                    if (m.getStatus() != null) m.getStatus().setHullFraction(hullFraction);
                } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
            }
            @Override public void setFlagship(boolean flagship) {
                try { m.setFlagship(flagship); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
            }
            @Override public void applyOfficer(OfficerData officer) {
                try {
                    PersonAPI p = buildPerson(officer);
                    if (p != null) m.setCaptain(p);
                } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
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
                } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
            }
        };
    }

    static ShipAdapter wrapShip(final ShipAPI s, final CombatEngineAPI engine) {
        return wrapShip(s, engine, null);
    }

    static ShipAdapter wrapShip(final ShipAPI s, final CombatEngineAPI engine, final ShipTargetResolver targetResolver) {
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
                try { s.setCRAtDeployment(cr); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
            }
            @Override public void setCurrentCR(float cr) {
                try { s.setCurrentCR(cr); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
            }
            @Override public void disableSpuriousMalfunctions() {
                MirrorShipConditionSync.disableSpuriousMalfunctions(s);
            }
            @Override public void applyOfficer(OfficerData officer) {
                try {
                    if (s.getCaptain() == null || s.getCaptain().isDefault()) {
                        PersonAPI p = buildPerson(officer);
                        if (p != null) s.setCaptain(p);
                    }
                } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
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
            @Override public void applyDisabledWeapons(String disabledBits, String permDisabledBits) { MirrorShipConditionSync.applyDisabledWeaponsToShip(s, disabledBits, permDisabledBits); }
            @Override public void applyDisabledEngines(String disabledBits) { MirrorShipConditionSync.applyDisabledEnginesToShip(s, disabledBits); }
            @Override public void applyDisabledEngines(String disabledBits, String permDisabledBits) { MirrorShipConditionSync.applyDisabledEnginesToShip(s, disabledBits, permDisabledBits); }
            @Override public void applyFlamedOut(boolean flamedOut) { MirrorShipConditionSync.applyFlamedOutToShip(s, flamedOut); }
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
                } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
            }
            @Override public void setFlux(float hardFlux, float currFlux) { MirrorShipConditionSync.applySetFlux(s, hardFlux, currFlux); }
            @Override public void setRetreating(boolean retreating) {
                try { s.setRetreating(retreating, false); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
            }
            @Override public void applyShield(boolean on, float shieldFacing) { MirrorShipConditionSync.applyShield(s, on, shieldFacing); }
            @Override public void applyPhaseCloak(boolean active) { MirrorShipConditionSync.applyPhaseCloak(s, active); }
            @Override public void applySystem(boolean active) { MirrorShipConditionSync.applySystem(s, active); }
            @Override public void setAim(float aimX, float aimY) {
                if (s.getMouseTarget() != null) s.getMouseTarget().set(aimX, aimY);
            }
            @Override public void applyOverload(boolean overloaded) { MirrorShipConditionSync.applyOverload(s, overloaded); }
            @Override public void applyOverload(boolean overloaded, float remainingDuration) { MirrorShipConditionSync.applyOverload(s, overloaded, remainingDuration); }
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
                detachFighterOnTermination(engine, s);
                clearStaleTargetsFor(engine, s);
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
                } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
                if (s.isAlive()) s.setHitpoints(0f);
                detachFighterOnTermination(engine, s);
                clearStaleTargetsFor(engine, s);
            }
        };
    }

    /** Belt-and-suspenders: ensures a terminated mirrored fighter is never left in CombatFleetManager.getDeployed(). */
    static void detachFighterOnTermination(CombatEngineAPI engine, ShipAPI s) {
        if (engine == null || s == null || !s.isFighter()) return;
        try {
            int orig = s.getOriginalOwner();
            if (orig == 0 || orig == 1) MirrorShipSpawner.detachFighterFromFleetManager(engine.getFleetManager(orig), s);
            int cur = s.getOwner();
            if ((cur == 0 || cur == 1) && cur != orig) MirrorShipSpawner.detachFighterFromFleetManager(engine.getFleetManager(cur), s);
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored fighter detach error in MirrorShipGameAdapter", ignored); }
    }

    /** Clears shipTarget references pointing at a destroyed/expired ship so surviving ships never keep targeting a dead entity. */
    public static void clearStaleTargetsFor(CombatEngineAPI engine, ShipAPI deadShip) {
        if (engine == null || deadShip == null) return;
        try {
            List<ShipAPI> ships = engine.getShips();
            if (ships == null) return;
            for (ShipAPI other : ships) {
                if (other != null && other != deadShip && other.getShipTarget() == deadShip) {
                    other.setShipTarget(null);
                }
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored stale target clear error in MirrorShipGameAdapter", ignored); }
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
            try { p.setPortraitSprite(HumanPortraitBadgeController.unwrapOriginalPath(od.portrait)); } catch (RuntimeException e) { Global.getLogger(MirrorShipGameAdapter.class).debug("Multiplayer: could not set mirrored portrait", e); }
        }
        if (!od.personality.isEmpty()) {
            try { p.setPersonality(od.personality); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
        }
        if (!od.aiCore.isEmpty()) {
            try { p.setAICoreId(od.aiCore); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
        }
        if (p.getStats() != null) {
            if (od.level > 0) p.getStats().setLevel(od.level);
            for (Map.Entry<String, Float> e : od.skills.entrySet()) {
                try { p.getStats().setSkillLevel(e.getKey(), e.getValue().floatValue()); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship error in MirrorShipGameAdapter", ignored); }
            }
        }
        return p;
    }


}
