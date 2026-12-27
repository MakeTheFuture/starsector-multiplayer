package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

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

/** Weapon, ship-system, carrier, and child-module synchronization for mirrored ships. */
public final class MirrorShipWeaponsSync {
    private static final Logger log = Global.getLogger(MirrorShipWeaponsSync.class);
    private MirrorShipWeaponsSync() {}

    /** Pure snapshot of a carrier's launch bay state saved before mirror suppression so handoff restores it losslessly. */
    public static final class CarrierBaySnapshot {
        public final boolean pullBackFighters;
        public final float fighterTimeBeforeRefit;
        public final float[] bayRates;
        public final int[] bayFastReplacements;

        public CarrierBaySnapshot(boolean pullBackFighters, float fighterTimeBeforeRefit,
                                  float[] bayRates, int[] bayFastReplacements) {
            this.pullBackFighters = pullBackFighters;
            this.fighterTimeBeforeRefit = Math.max(0f, fighterTimeBeforeRefit);
            this.bayRates = bayRates == null ? new float[0] : bayRates.clone();
            this.bayFastReplacements = bayFastReplacements == null ? new int[0] : bayFastReplacements.clone();
        }
    }

    private static final Map<ShipAPI, CarrierBaySnapshot> SAVED_CARRIER_BAYS =
            Collections.synchronizedMap(new WeakHashMap<ShipAPI, CarrierBaySnapshot>());

    /** Pure: creates a snapshot of carrier launch bay state before mirror suppression. */
    public static CarrierBaySnapshot captureCarrierBaySnapshot(boolean pullBackFighters, float fighterTimeBeforeRefit,
                                                               float[] bayRates, int[] bayFastReplacements) {
        return new CarrierBaySnapshot(pullBackFighters, fighterTimeBeforeRefit, bayRates, bayFastReplacements);
    }

    static CarrierBaySnapshot savedCarrierBaySnapshot(ShipAPI s) {
        return s == null ? null : SAVED_CARRIER_BAYS.get(s);
    }


    public static List<MirrorShipFactory.WeaponGroupData> parseWeaponGroups(String raw) {
        List<MirrorShipFactory.WeaponGroupData> out = new ArrayList<MirrorShipFactory.WeaponGroupData>();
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
            if (!slots.isEmpty()) out.add(new MirrorShipFactory.WeaponGroupData(alt, auto, slots));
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
            } catch (NumberFormatException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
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
                float deg = com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(entry.substring(sep + 1).trim());
                if (idx >= 0 && !Float.isNaN(deg) && !Float.isInfinite(deg)) {
                    out.put(Integer.valueOf(idx), Float.valueOf(CombatProtocol.normalizeAngle(deg)));
                }
            } catch (NumberFormatException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
        }
        return out;
    }

    public static List<MirrorShipFactory.ModuleStateData> parseModules(String raw) {
        List<MirrorShipFactory.ModuleStateData> out = new ArrayList<MirrorShipFactory.ModuleStateData>();
        if (raw == null || raw.isEmpty()) return out;
        for (String entry : raw.split("~")) {
            if (entry.isEmpty()) continue;
            String[] p = entry.split(":", -1);
            if (p.length < 4) continue;
            String key = p[0].trim();
            if (key.isEmpty()) continue;
            try {
                float h = com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(p[1].trim());
                float a = com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(p[2].trim());
                int fl = Integer.parseInt(p[3].trim());
                MirrorShipFactory.ModuleStateData md = new MirrorShipFactory.ModuleStateData(key, MirrorShipFactory.clamp01(h), MirrorShipFactory.clamp01(a), fl);
                if (p.length >= 6) {
                    try {
                        md.hardFlux = com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(p[4].trim());
                        md.softFlux = com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(p[5].trim());
                    } catch (NumberFormatException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
                }
                if (p.length >= 7) md.weaponAngles = p[6].trim().replace('/', '~').replace('@', ':');
                if (p.length >= 8) md.firingBits = p[7].trim();
                if (p.length >= 9) md.disabledWeapons = p[8].trim();
                if (p.length >= 10) md.disabledEngines = p[9].trim();
                if (p.length >= 11) md.armorGrid = p[10].trim();
                out.add(md);
            } catch (NumberFormatException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
        }
        return out;
    }

    static String captureChildModules(ShipAPI parent) {
        try {
            List<ShipAPI> mods = parent.getChildModulesCopy();
            if (mods == null || mods.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < mods.size(); i++) {
                ShipAPI m = mods.get(i);
                if (m == null) continue;
                String id = (m.getStationSlot() != null && m.getStationSlot().getId() != null
                        && !m.getStationSlot().getId().isEmpty())
                        ? MirrorShipFactory.cleanToken(m.getStationSlot().getId())
                        : Integer.toString(i);
                float mh = m.getMaxHitpoints() > 0f ? MirrorShipFactory.clamp01(m.getHitpoints() / m.getMaxHitpoints()) : 0f;
                float ma = MirrorShipConditionSync.captureArmorFraction(m);
                int mf = 0;
                if (m.isAlive() && !m.isHulk()) mf |= CombatProtocol.F_ALIVE;
                if (m.isHulk()) mf |= CombatProtocol.F_DISABLED;
                if (!m.isAlive() && !m.isHulk()) mf |= CombatProtocol.F_DESTROYED;
                if (m.getShield() != null && m.getShield().isOn()) mf |= CombatProtocol.F_SHIELD;
                if (sb.length() > 0) sb.append('~');
                sb.append(id).append(':').append(MirrorShipFactory.fullRatio(mh)).append(':').append(MirrorShipFactory.fullRatio(ma)).append(':').append(mf);
                // 1.1.0: child flux, turret angles, firing, EMP-disabled weapons/engines, directional armor grid.
                float hard = -1f, soft = -1f;
                try {
                    float mfm = m.getFluxTracker().getMaxFlux();
                    if (mfm > 0f) {
                        hard = MirrorShipFactory.clamp01(m.getFluxTracker().getHardFlux() / mfm);
                        soft = MirrorShipFactory.clamp01((m.getFluxTracker().getCurrFlux() - m.getFluxTracker().getHardFlux()) / mfm);
                    } else {
                        hard = 0f; soft = 0f;
                    }
                } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
                String angles = captureWeaponAngles(m).replace('~', '/').replace(':', '@');
                sb.append(':').append(hard < 0f ? "-1" : MirrorShipFactory.fullRatio(hard)).append(':').append(soft < 0f ? "-1" : MirrorShipFactory.fullRatio(soft))
                  .append(':').append(angles)
                  .append(':').append(captureFiringBits(m))
                  .append(':').append(MirrorShipConditionSync.captureDisabledWeaponBits(m))
                  .append(':').append(MirrorShipConditionSync.captureDisabledEngineBits(m))
                  .append(':').append(MirrorShipConditionSync.captureArmorGrid(m));
            }
            return sb.toString();
        } catch (RuntimeException ignored) {
            return "";
        }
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
                    MirrorShipConditionSync.clearMirrorHullDeathGuard(ch);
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
                    try { if (ch.isAlive()) ch.setHitpoints(0f); } catch (RuntimeException ignored2) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
                }
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
    }

    /**
     * Suppresses autonomous local fighter/drone wing launching on a mirrored carrier so only the
     * authoritative peer spawns fighters and syncs them as F_FIGHTER mirrors (prevents 2x wings).
     */
    public static void suppressMirroredCarrierLaunchBays(ShipAPI s, CombatEngineAPI engine, Set<ShipAPI> protectedRemoteFighters) {
        if (s == null || s.isFighter()) return;
        try {
            if (!s.hasLaunchBays() && (s.getAllWings() == null || s.getAllWings().isEmpty())) return;
            List<FighterLaunchBayAPI> bays = s.getLaunchBaysCopy();
            synchronized (SAVED_CARRIER_BAYS) {
                if (!SAVED_CARRIER_BAYS.containsKey(s)) {
                    int n = bays == null ? 0 : bays.size();
                    float[] rates = new float[n];
                    int[] fast = new int[n];
                    for (int i = 0; i < n; i++) {
                        FighterLaunchBayAPI bay = bays.get(i);
                        rates[i] = bay == null ? 1f : bay.getCurrRate();
                        fast[i] = bay == null ? 0 : bay.getFastReplacements();
                    }
                    SAVED_CARRIER_BAYS.put(s, new CarrierBaySnapshot(
                            s.isPullBackFighters(), s.getFighterTimeBeforeRefit(), rates, fast));
                }
            }
            s.setPullBackFighters(true);
            s.setFighterTimeBeforeRefit(999999f);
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
    }

    static void suppressLocalWingMembers(FighterWingAPI wing, CombatEngineAPI engine, Set<ShipAPI> protectedRemoteFighters) {
        if (wing == null) return;
        try {
            List<ShipAPI> members = wing.getWingMembers();
            if (members != null && !members.isEmpty()) {
                for (ShipAPI fm : new ArrayList<ShipAPI>(members)) {
                    if (fm == null) continue;
                    if (protectedRemoteFighters != null && protectedRemoteFighters.contains(fm)) continue;
                    try { wing.removeMember(fm); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
                    if (engine != null) {
                        try { engine.removeEntity(fm); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
                    }
                }
            }
            if (wing.getReturning() != null && !wing.getReturning().isEmpty()) {
                try { wing.getReturning().clear(); } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
    }

    /** Restores saved launch bay state (pull-back, refit time, per-bay rate & fast replacements) across authority handoff. */
    public static void restoreCarrierLaunchBays(ShipAPI s) {
        if (s == null || s.isFighter()) return;
        try {
            if (!s.hasLaunchBays()) return;
            CarrierBaySnapshot snap = SAVED_CARRIER_BAYS.remove(s);
            List<FighterLaunchBayAPI> bays = s.getLaunchBaysCopy();
            if (snap != null) {
                s.setPullBackFighters(snap.pullBackFighters);
                s.setFighterTimeBeforeRefit(snap.fighterTimeBeforeRefit);
                if (bays != null) {
                    for (int i = 0; i < bays.size(); i++) {
                        FighterLaunchBayAPI bay = bays.get(i);
                        if (bay == null) continue;
                        if (i < snap.bayRates.length) bay.setCurrRate(snap.bayRates[i]);
                        else if (bay.getCurrRate() <= 0f) bay.setCurrRate(1f);
                        if (i < snap.bayFastReplacements.length) bay.setFastReplacements(snap.bayFastReplacements[i]);
                    }
                }
            } else {
                s.setPullBackFighters(false);
                s.setFighterTimeBeforeRefit(0f);
                if (bays != null) {
                    for (FighterLaunchBayAPI bay : bays) {
                        if (bay == null) continue;
                        if (bay.getCurrRate() <= 0f) bay.setCurrRate(1f);
                    }
                }
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
    }

    static String captureFiringBits(ShipAPI s) {
        try {
            List<WeaponAPI> ws = s.getAllWeapons();
            if (ws == null) return "";
            boolean[] b = new boolean[ws.size()];
            for (int i = 0; i < ws.size(); i++) b[i] = isWeaponActivelyFiring(ws.get(i));
            return MirrorShipConditionSync.encodeBits(b);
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
        return angleSb.toString();
    }

    static void captureSystemCharges(ShipAPI s, ShipState st) {
        try {
            ShipSystemAPI sys = s.getSystem();
            if (sys == null) return;
            st.systemAmmo = sys.getAmmo();
            st.systemCooldown = sys.getCooldownRemaining();
            st.systemReload = sys.getAmmoReloadProgress();
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
    }


    /** 1.1.0: child-module flux, turret angles, firing state, and EMP-disabled weapons/engines. */
    static void applyChildFidelity(ShipAPI target, MirrorShipFactory.ModuleStateData mod) {
        if (target == null || mod == null) return;
        try {
            if (mod.hardFlux >= 0f && mod.softFlux >= 0f && target.getFluxTracker() != null) {
                float mf = target.getFluxTracker().getMaxFlux();
                if (mf > 0f) {
                    float hard = MirrorShipFactory.clamp01(mod.hardFlux) * mf;
                    float curr = Math.min(mf, (MirrorShipFactory.clamp01(mod.hardFlux) + MirrorShipFactory.clamp01(mod.softFlux)) * mf);
                    if (Math.abs(target.getFluxTracker().getHardFlux() - hard) > 1f) target.getFluxTracker().setHardFlux(hard);
                    if (Math.abs(target.getFluxTracker().getCurrFlux() - curr) > 1f) target.getFluxTracker().setCurrFlux(curr);
                }
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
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
                    if (w != null && MirrorShipConditionSync.bitAt(mod.firingBits, i)) forceFireMirroredWeapon(target, w);
                }
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
        MirrorShipConditionSync.applyDisabledWeaponsToShip(target, mod.disabledWeapons);
        MirrorShipConditionSync.applyDisabledEnginesToShip(target, mod.disabledEngines);
    }

    static void applyWeaponFiringBits(final ShipAPI s, String firingBits, int firingMask, int firingGroupsMask) {
        if (firingBits != null && !firingBits.isEmpty()) {
            try {
                s.setHoldFire(false);
                s.setHoldFireOneFrame(false);
                List<WeaponAPI> ws = s.getAllWeapons();
                if (ws != null) {
                    for (int wi = 0; wi < ws.size(); wi++) {
                        if (MirrorShipConditionSync.bitAt(firingBits, wi)) {
                            MirrorShipWeaponsSync.forceFireMirroredWeapon(s, ws.get(wi));
                        }
                    }
                }
            } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
            return;
        }
        if (firingBits != null && firingMask == 0 && firingGroupsMask != 0) {
            applyLegacyWeaponFiring(s, 0, firingGroupsMask);
            return;
        }
        if (firingBits == null || firingBits.isEmpty()) {
            // Empty bitset means nothing is firing (or a legacy sender): fall back to the legacy masks.
            applyLegacyWeaponFiring(s, firingMask, firingGroupsMask);
        }
        }

    static void applySetWeaponAmmo(final ShipAPI s, int weaponIndex, int ammo) {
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
        }

    static void applySetWeaponAngle(final ShipAPI s, int weaponIndex, float angle) {
        try {
            List<WeaponAPI> ws = s.getAllWeapons();
            if (ws == null || weaponIndex < 0 || weaponIndex >= ws.size()) return;
            WeaponAPI w = ws.get(weaponIndex);
            if (w != null && !w.isDecorative()) {
                w.setSuspendAutomaticTurning(true);
                w.setCurrAngle(MirrorShipWeaponsSync.smoothMirroredWeaponAngle(w.getCurrAngle(), angle));
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
        }

    static void applyLegacyWeaponFiring(final ShipAPI s, int firingMask, int firingGroupsMask) {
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
                            MirrorShipWeaponsSync.forceFireMirroredWeapon(s, ws.get(wi));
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
                                    MirrorShipWeaponsSync.forceFireMirroredWeapon(s, w);
                                }
                            }
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
        }

    static void applyChildModuleState(final ShipAPI s, final CombatEngineAPI engine, MirrorShipFactory.ModuleStateData mod) {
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
            MirrorShipConditionSync.disableSpuriousMalfunctions(target);
            boolean disabled = (mod.flags & CombatProtocol.F_DISABLED) != 0;
            boolean destroyed = (mod.flags & CombatProtocol.F_DESTROYED) != 0;
            if (disabled || destroyed) {
                if (target.isAlive()) {
                    MirrorShipConditionSync.clearMirrorHullDeathGuard(target);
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
            MirrorShipConditionSync.applyArmorGridToShip(target, mod.armorGrid);
            MirrorShipWeaponsSync.applyChildFidelity(target, mod);
            if (target.getShield() != null) {
                boolean sh = (mod.flags & CombatProtocol.F_SHIELD) != 0;
                if (sh && target.getShield().isOff()) target.getShield().toggleOn();
                else if (!sh && target.getShield().isOn()) target.getShield().toggleOff();
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipWeaponsSync"); }
        }
}
