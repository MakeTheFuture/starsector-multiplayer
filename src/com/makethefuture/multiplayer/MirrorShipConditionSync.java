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

/** Exact hull, armor, bitset, and EMP state synchronization for mirrored ships. */
public final class MirrorShipConditionSync {
    public static final String MALFUNCTION_MOD_ID = "mp_mirror_sync";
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

    /** Pure action for syncing temporary EMP and permanent weapon/engine disabled states. */
    public enum DisabledAction { NONE, DISABLE_TEMP, DISABLE_PERM, REPAIR }
    private static final Logger log = Global.getLogger(MirrorShipConditionSync.class);
    private MirrorShipConditionSync() {}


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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
    }

    static float captureArmorFraction(ShipAPI s) {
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
            return n == 0 ? 1f : MirrorShipFactory.clamp01(sum / n);
        } catch (RuntimeException e) {
            return 1f;
        }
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

    /** Pure: maps authoritative disabled bit + local disabled state to a non-permanent EMP action. */
    public static DisabledAction resolveDisabledAction(boolean wantDisabled, boolean currentlyDisabled, boolean permanentlyDisabled) {
        return resolveDisabledAction(wantDisabled, false, currentlyDisabled, permanentlyDisabled);
    }

    /** Pure: maps authoritative disabled + permanent-disabled bits to temp disable, permanent disable, or repair. */
    public static DisabledAction resolveDisabledAction(boolean wantDisabled, boolean wantPermanent,
                                                       boolean currentlyDisabled, boolean permanentlyDisabled) {
        if (wantPermanent) {
            return permanentlyDisabled ? DisabledAction.NONE : DisabledAction.DISABLE_PERM;
        }
        if (wantDisabled && !currentlyDisabled) return DisabledAction.DISABLE_TEMP;
        if (!wantDisabled && currentlyDisabled && !permanentlyDisabled) return DisabledAction.REPAIR;
        return DisabledAction.NONE;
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

    static String capturePermDisabledWeaponBits(ShipAPI s) {
        try {
            List<WeaponAPI> ws = s.getAllWeapons();
            if (ws == null) return "";
            boolean[] b = new boolean[ws.size()];
            for (int i = 0; i < ws.size(); i++) {
                WeaponAPI w = ws.get(i);
                b[i] = w != null && w.isPermanentlyDisabled();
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

    static String capturePermDisabledEngineBits(ShipAPI s) {
        try {
            if (s.getEngineController() == null) return "";
            List<ShipEngineAPI> es = s.getEngineController().getShipEngines();
            if (es == null) return "";
            boolean[] b = new boolean[es.size()];
            for (int i = 0; i < es.size(); i++) {
                ShipEngineAPI e = es.get(i);
                b[i] = e != null && e.isPermanentlyDisabled();
            }
            return encodeBits(b);
        } catch (RuntimeException e) {
            return "";
        }
    }

    static boolean captureFlamedOut(ShipAPI s) {
        try {
            return s != null && s.getEngineController() != null && s.getEngineController().isFlamedOut();
        } catch (RuntimeException e) {
            return false;
        }
    }

    static void applyFlamedOutToShip(ShipAPI s, boolean flamedOut) {
        if (s == null || !flamedOut) return;
        try {
            if (s.getEngineController() != null && !s.getEngineController().isFlamedOut()) {
                s.getEngineController().forceFlameout(true);
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
    }

    static void applyDisabledWeaponsToShip(ShipAPI s, String bits) {
        applyDisabledWeaponsToShip(s, bits, "");
    }

    static void applyDisabledWeaponsToShip(ShipAPI s, String bits, String permBits) {
        if (s == null || bits == null) return;
        try {
            List<WeaponAPI> ws = s.getAllWeapons();
            if (ws == null) return;
            for (int i = 0; i < ws.size(); i++) {
                WeaponAPI w = ws.get(i);
                if (w == null) continue;
                boolean want = bitAt(bits, i);
                boolean wantPerm = bitAt(permBits, i);
                DisabledAction act = resolveDisabledAction(want, wantPerm, w.isDisabled() || w.isPermanentlyDisabled(), w.isPermanentlyDisabled());
                if (act == DisabledAction.DISABLE_PERM) w.disable(true);
                else if (act == DisabledAction.DISABLE_TEMP) w.disable(false);
                else if (act == DisabledAction.REPAIR) w.repair();
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
    }

    static void applyDisabledEnginesToShip(ShipAPI s, String bits) {
        applyDisabledEnginesToShip(s, bits, "");
    }

    static void applyDisabledEnginesToShip(ShipAPI s, String bits, String permBits) {
        if (s == null || bits == null) return;
        try {
            if (s.getEngineController() == null) return;
            List<ShipEngineAPI> es = s.getEngineController().getShipEngines();
            if (es == null) return;
            for (int i = 0; i < es.size(); i++) {
                ShipEngineAPI e = es.get(i);
                if (e == null) continue;
                boolean want = bitAt(bits, i);
                boolean wantPerm = bitAt(permBits, i);
                DisabledAction act = resolveDisabledAction(want, wantPerm, e.isDisabled() || e.isPermanentlyDisabled(), e.isPermanentlyDisabled());
                if (act == DisabledAction.DISABLE_PERM) e.disable(true);
                else if (act == DisabledAction.DISABLE_TEMP) e.disable(false);
                else if (act == DisabledAction.REPAIR) e.repair();
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
    }

    static void applySetFlux(final ShipAPI s, float hardFlux, float currFlux) {
        try {
            s.getFluxTracker().setHardFlux(hardFlux);
            s.getFluxTracker().setCurrFlux(currFlux);
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
        }

    static void applyShield(final ShipAPI s, boolean on, float shieldFacing) {
        try {
            if (s.getShield() == null) return;
            if (on && s.getShield().isOff()) s.getShield().toggleOn();
            if (!on && s.getShield().isOn()) s.getShield().toggleOff();
            if (on) s.getShield().forceFacing(shieldFacing);
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
        }

    static void applyPhaseCloak(final ShipAPI s, boolean active) {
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
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
        }

    static void applySystem(final ShipAPI s, boolean active) {
        try {
            if (s.getSystem() == null) return;
            if (active && !s.getSystem().isActive() && !s.getSystem().isCoolingDown()) {
                s.useSystem();
            } else if (!active && s.getSystem().isActive()) {
                s.getSystem().deactivate();
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
        }

    /** Pure: clamps synced remaining overload duration; returns -1 when unset or non-finite. */
    public static float sanitizeOverloadRemaining(float remainingDuration) {
        if (Float.isNaN(remainingDuration) || Float.isInfinite(remainingDuration) || remainingDuration < 0f) return -1f;
        return Math.min(60f, remainingDuration);
    }

    static void applyOverload(final ShipAPI s, boolean overloaded) {
        applyOverload(s, overloaded, -1f);
    }

    static void applyOverload(final ShipAPI s, boolean overloaded, float remainingDuration) {
        try {
            float dur = sanitizeOverloadRemaining(remainingDuration);
            if (overloaded) {
                if (!s.getFluxTracker().isOverloaded()) {
                    s.getFluxTracker().beginOverloadWithTotalBaseDuration(dur > 0.05f ? dur : 2f);
                    if (dur > 0.05f) {
                        s.getFluxTracker().setOverloadDuration(dur);
                        s.getFluxTracker().setOverloadProgress(0f);
                    }
                } else if (dur > 0.05f && Math.abs(s.getFluxTracker().getOverloadTimeRemaining() - dur) > 0.35f) {
                    s.getFluxTracker().setOverloadDuration(dur);
                    s.getFluxTracker().setOverloadProgress(0f);
                }
            } else if (s.getFluxTracker().isOverloaded()) {
                s.getFluxTracker().stopOverload();
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
    }

    static void applyVenting(final ShipAPI s, boolean venting) {
        try {
            if (venting && !s.getFluxTracker().isVenting()) {
                s.giveCommand(ShipCommand.VENT_FLUX, null, 0);
            } else if (!venting && s.getFluxTracker().isVenting()) {
                s.getFluxTracker().stopVenting();
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: ignored mirrored ship synchronization error in MirrorShipConditionSync"); }
        }
}
