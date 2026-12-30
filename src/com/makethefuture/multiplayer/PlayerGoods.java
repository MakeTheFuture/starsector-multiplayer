package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.TradeProtocol;
import com.makethefuture.multiplayer.net.TradeProtocol.Bundle;
import com.makethefuture.multiplayer.net.TradeProtocol.Entry;
import com.makethefuture.multiplayer.net.TradeProtocol.ShipDesign;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoAPI.CargoItemType;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.loading.VariantSource;
import com.fs.starfarer.api.loading.WeaponGroupSpec;
import com.fs.starfarer.api.loading.WeaponGroupType;

/**
 * 0.5.0+: the local player's credits, cargo and ships, as used by partner trading and by the
 * Guest fleet setup. Ship entries carry full mod-agnostic ShipVariantAPI + hull/CR/mothball state.
 */
public final class PlayerGoods implements PartnerTradeController.FleetAccess {
    private static final Logger log = Global.getLogger(PlayerGoods.class);

    public static final PlayerGoods INSTANCE = new PlayerGoods();

    private static CampaignFleetAPI player() {
        try {
            return Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static CargoAPI cargo() {
        CampaignFleetAPI f = player();
        return f == null ? null : f.getCargo();
    }

    static Object dataFor(Entry e) {
        try {
            CargoItemType t = CargoItemType.valueOf(e.type);
            if (t == CargoItemType.SPECIAL) return new SpecialItemData(e.id, e.data == null || e.data.isEmpty() ? null : e.data);
            return e.id;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static List<FleetMemberAPI> ships() {
        List<FleetMemberAPI> raw = new ArrayList<FleetMemberAPI>();
        CampaignFleetAPI f = player();
        if (f == null || f.getFleetData() == null) return raw;
        for (FleetMemberAPI m : f.getFleetData().getMembersListCopy()) {
            if (m != null && !m.isFighterWing()) raw.add(m);
        }
        return distinctShips(raw);
    }

    /**
     * 0.6.0: each ship strictly once. A ship is the same ship if it is the same object or has the same
     * non-empty ship id, so a fleet list that repeats a ship never shows it twice.
     */
    static List<FleetMemberAPI> distinctShips(List<FleetMemberAPI> in) {
        List<FleetMemberAPI> out = new ArrayList<FleetMemberAPI>();
        java.util.Set<String> ids = new java.util.HashSet<String>();
        if (in == null) return out;
        for (FleetMemberAPI m : in) {
            if (m == null) continue;
            boolean dup = false;
            for (FleetMemberAPI o : out) if (o == m) { dup = true; break; }
            if (dup) continue;
            String id = null;
            try { id = m.getId(); } catch (RuntimeException e) { id = null; }
            if (id != null && !id.isEmpty() && !ids.add(id)) continue;
            out.add(m);
        }
        return out;
    }

    /**
     * 0.6.0: labels for the trade ship list. Ships with a name no other ship has are "Name (Hull)".
     * Ships that share a name get "#1", "#2" ... in fleet order, e.g. "Drover #2 (Drover)".
     */
    public static List<String> shipLabels(List<String> names, List<String> hulls) {
        List<String> out = new ArrayList<String>();
        int n = names == null ? 0 : names.size();
        java.util.Map<String, Integer> counts = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < n; i++) {
            String k = names.get(i) == null ? "" : names.get(i);
            Integer c = counts.get(k);
            counts.put(k, c == null ? 1 : c + 1);
        }
        java.util.Map<String, Integer> seen = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < n; i++) {
            String name = names.get(i) == null ? "" : names.get(i);
            String hull = hulls != null && i < hulls.size() && hulls.get(i) != null ? hulls.get(i) : "";
            Integer c = counts.get(name);
            String label = name;
            if (c != null && c > 1) {
                Integer k = seen.get(name);
                int idx = k == null ? 1 : k + 1;
                seen.put(name, idx);
                label = name + " #" + idx;
            }
            out.add(label + " (" + hull + ")");
        }
        return out;
    }

    static boolean sameShip(FleetMemberAPI m, Entry e) {
        try {
            String targetShipId = ShipDesign.extractShipId(e.type);
            if (!targetShipId.isEmpty() && targetShipId.equals(m.getId())) {
                return true;
            }
            String v = m.getVariant() == null ? "" : m.getVariant().getHullVariantId();
            if (e.type != null && !e.type.isEmpty() && !ShipDesign.isDesignField(e.type) && e.type.equals(v)) {
                return e.data == null || e.data.isEmpty() || e.data.equals(m.getShipName());
            }
            if (e.id != null && !e.id.isEmpty() && e.id.equals(m.getHullId())) {
                if (e.data != null && !e.data.isEmpty()) return e.data.equals(m.getShipName());
                return true;
            }
            return false;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** Finds a ship matching the entry that is not in 'used'. Matches exact shipId first, then hull+name, then variant/hull. */
    static FleetMemberAPI findShip(Entry e, List<FleetMemberAPI> used) {
        List<FleetMemberAPI> all = ships();
        String targetShipId = ShipDesign.extractShipId(e.type);
        if (!targetShipId.isEmpty()) {
            for (FleetMemberAPI m : all) {
                if (!used.contains(m) && targetShipId.equals(m.getId())) return m;
            }
        }
        for (FleetMemberAPI m : all) if (!used.contains(m) && sameShip(m, e)) return m;
        for (FleetMemberAPI m : all) {
            if (used.contains(m)) continue;
            try {
                if (e.id != null && !e.id.isEmpty() && e.id.equals(m.getHullId())) return m;
                String v = m.getVariant() == null ? "" : m.getVariant().getHullVariantId();
                if (e.type != null && e.type.equals(v)) return m;
            } catch (RuntimeException ex) { /* skip */ }
        }
        return null;
    }

    /**
     * Unassigns any officer back to the sender's officer pool and reassigns the flagship
     * if the traded ship is currently the flagship.
     */
    private static boolean isOfficerPoolEligibleSafe(PersonAPI p) {
        if (p == null) return false;
        String id = "";
        try {
            String raw = p.getId();
            if (raw != null) id = raw;
        } catch (RuntimeException ignored) {}
        boolean isPlayer = false;
        try { isPlayer = p.isPlayer(); } catch (RuntimeException ignored) {}
        return com.makethefuture.multiplayer.net.SharedFleetProtocol.isOfficerPoolEligible(
                id, isPlayer, RiderOfficerController.isRiderOfficer(p));
    }

    public static void prepareShipForRemoval(CampaignFleetAPI fleet, FleetMemberAPI ship) {
        if (fleet == null || ship == null || fleet.getFleetData() == null) return;
        FleetDataAPI fd = fleet.getFleetData();
        PersonAPI playerPerson = null;
        try {
            if (Global.getSector() != null) playerPerson = Global.getSector().getPlayerPerson();
        } catch (RuntimeException ignored) {}

        PersonAPI cap = null;
        try { cap = ship.getCaptain(); } catch (RuntimeException ignored) {}
        boolean isPlayerFlagship = false;
        try {
            isPlayerFlagship = ship.isFlagship()
                    || (cap != null && !cap.isDefault() && (cap.isPlayer() || (playerPerson != null && cap == playerPerson)));
        } catch (RuntimeException ignored) {}

        if (cap != null && !cap.isDefault() && !isPlayerFlagship) {
            // Unassign non-player officer back to the sender's officer pool.
            // A rider officer captain is cap-exempt and unpaid, so it is never returned to the pool.
            try {
                preserveOfficerInPool(fd, cap);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: ship removal stopped because its officer could not be returned to the officer pool | error=" + e);
                throw new IllegalStateException("Could not preserve ship officer", e);
            }
            try {
                ship.setCaptain(null);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not unassign officer from removed ship; officer preserved | error=" + e);
            }
        }

        if (isPlayerFlagship) {
            List<FleetMemberAPI> candidates = new ArrayList<FleetMemberAPI>();
            for (FleetMemberAPI candidate : fd.getMembersListCopy()) {
                if (candidate != null && candidate != ship && !candidate.isFighterWing()) {
                    candidates.add(candidate);
                }
            }
            if (!candidates.isEmpty()) {
                boolean restored = false;
                for (FleetMemberAPI replacement : candidates) {
                    PersonAPI repCap = null;
                    try {
                        repCap = replacement.getCaptain();
                        if (repCap != null && !repCap.isDefault() && !repCap.isPlayer()
                                && (playerPerson == null || repCap != playerPerson)) {
                            preserveOfficerInPool(fd, repCap);
                            replacement.setCaptain(null);
                        } else {
                            repCap = null;
                        }
                        if (playerPerson != null) replacement.setCaptain(playerPerson);
                        fd.setFlagship(replacement);
                        restored = true;
                        break;
                    } catch (RuntimeException e) {
                        log.warn("Multiplayer: flagship reassignment failed; trying to recover | error=" + e);
                        if (repCap != null) {
                            try {
                                replacement.setCaptain(repCap);
                            } catch (RuntimeException restoreError) {
                                log.warn("Multiplayer: could not restore replacement ship captain; officer remains in pool | error=" + restoreError);
                            }
                        }
                    }
                }
                if (!restored) {
                    try { fd.setFlagship(ship); } catch (RuntimeException e) {
                        log.warn("Multiplayer: could not restore original flagship | error=" + e);
                    }
                    try { ship.setCaptain(playerPerson != null ? playerPerson : cap); } catch (RuntimeException e) {
                        log.warn("Multiplayer: could not restore original flagship captain | error=" + e);
                    }
                    log.warn("Multiplayer: ship removal stopped because no replacement flagship could be assigned");
                    throw new IllegalStateException("Could not assign replacement flagship");
                }
            }
            try { ship.setFlagship(false); } catch (RuntimeException e) {
                log.warn("Multiplayer: could not clear flagship status on removed ship | error=" + e);
            }
            try { ship.setCaptain(null); } catch (RuntimeException e) {
                log.warn("Multiplayer: could not clear captain on removed flagship | error=" + e);
            }
        }
    }

    /** Places an officer in the fleet's pool before removing that officer from a ship. */
    private static void preserveOfficerInPool(FleetDataAPI fd, PersonAPI officer) {
        if (!isOfficerPoolEligibleSafe(officer)) return;
        try {
            if (fd.getOfficerData(officer) == null) fd.addOfficer(officer);
        } catch (RuntimeException first) {
            log.warn("Multiplayer: returning officer to pool failed; retrying | error=" + first);
            if (fd.getOfficerData(officer) == null) fd.addOfficer(officer);
        }
    }

    public boolean has(Bundle b) {
        CargoAPI c = cargo();
        if (c == null || b == null) return false;
        if (b.credits() > c.getCredits().get()) return false;
        List<FleetMemberAPI> used = new ArrayList<FleetMemberAPI>();
        int shipsGiven = 0;
        for (Entry e : b.entries) {
            if (e.kind == 'i') {
                Object d = dataFor(e);
                if (d == null) return false;
                try {
                    if (c.getQuantity(CargoItemType.valueOf(e.type), d) + 0.001f < e.count) return false;
                } catch (RuntimeException ex) {
                    return false;
                }
            } else if (e.kind == 's') {
                FleetMemberAPI m = findShip(e, used);
                if (m == null) return false;
                used.add(m);
                shipsGiven++;
            }
        }
        // Never give away the last ship.
        return TradeProtocol.canTradeOutShips(ships().size(), shipsGiven);
    }

    public boolean take(Bundle b) {
        if (!has(b)) return false;
        CargoAPI c = cargo();
        CampaignFleetAPI f = player();
        try {
            boolean removedShip = false;
            List<FleetMemberAPI> used = new ArrayList<FleetMemberAPI>();
            for (Entry e : b.entries) {
                if (e.kind == 'c') c.getCredits().subtract((float) e.count);
                else if (e.kind == 'i') c.removeItems(CargoItemType.valueOf(e.type), dataFor(e), (float) e.count);
                else if (e.kind == 's') {
                    FleetMemberAPI m = findShip(e, used);
                    if (m != null) {
                        used.add(m);
                        prepareShipForRemoval(f, m);
                        f.getFleetData().removeFleetMember(m);
                        removedShip = true;
                    }
                }
            }
            if (removedShip && f != null && f.getFleetData() != null) {
                try { f.getFleetData().ensureHasFlagship(); } catch (RuntimeException ignored) {}
                try { f.getFleetData().syncIfNeeded(); } catch (RuntimeException ignored) {}
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("Multiplayer: could not set aside trade goods", ex);
            return false;
        }
    }

    public void give(Bundle b) {
        if (b == null) return;
        CargoAPI c = cargo();
        CampaignFleetAPI f = player();
        if (c == null || f == null) return;
        boolean addedShip = false;
        for (Entry e : b.entries) {
            try {
                if (e.kind == 'c') c.getCredits().add((float) e.count);
                else if (e.kind == 'i') {
                    Object d = dataFor(e);
                    if (d != null) c.addItems(CargoItemType.valueOf(e.type), d, (float) e.count);
                } else if (e.kind == 's') {
                    FleetMemberAPI m = createShip(e.type, e.id, e.data);
                    if (m != null) {
                        f.getFleetData().addFleetMember(m);
                        addedShip = true;
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("Multiplayer: could not hand over trade goods", ex);
            }
        }
        if (addedShip && f.getFleetData() != null) {
            try { f.getFleetData().syncIfNeeded(); } catch (RuntimeException ignored) {}
        }
    }

    public void takeBack(Bundle b) {
        CargoAPI c = cargo();
        CampaignFleetAPI f = player();
        if (c == null || f == null || b == null) return;
        for (Entry e : b.entries) {
            try {
                if (e.kind == 'c') {
                    float have = c.getCredits().get();
                    c.getCredits().subtract(Math.min(have, (float) e.count));
                } else if (e.kind == 'i') {
                    Object d = dataFor(e);
                    if (d == null) continue;
                    float have = c.getQuantity(CargoItemType.valueOf(e.type), d);
                    if (have > 0) c.removeItems(CargoItemType.valueOf(e.type), d, Math.min(have, (float) e.count));
                } else if (e.kind == 's') {
                    if (ships().size() <= 1) continue;
                    FleetMemberAPI m = findShip(e, new ArrayList<FleetMemberAPI>());
                    if (m != null) {
                        prepareShipForRemoval(f, m);
                        f.getFleetData().removeFleetMember(m);
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("Multiplayer: could not take back trade goods", ex);
            }
        }
    }

    /** Builds a ship from a full fit2:/fit: design, a stock variant id, or from the hull if that variant is not installed. */
    public static FleetMemberAPI createShip(String variantId, String hullId, String name) {
        try {
            if (variantId != null && variantId.startsWith(TradeProtocol.DESIGN_V2_PREFIX)) {
                ShipDesign d = ShipDesign.decodeVariantField(variantId, hullId, name);
                return createShipFromDesign(d);
            }
            if (variantId != null && variantId.startsWith(DESIGN_PREFIX)) {
                List<String> parts = TradeProtocol.decodeLegacyDesignParts(variantId.substring(DESIGN_PREFIX.length()));
                return createShipWithDesign(hullId, "", false, name, parts.size() > 0 ? parts.get(0) : "",
                        parts.size() > 1 ? parts.get(1) : "", parts.size() > 2 ? parts.get(2) : "",
                        parts.size() > 3 ? parseIntSafe(parts.get(3)) : 0,
                        parts.size() > 4 ? parseIntSafe(parts.get(4)) : 0);
            }
            FleetMemberAPI m = null;
            if (variantId != null && !variantId.isEmpty() && Global.getSettings().doesVariantExist(variantId)) {
                m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, variantId);
            } else if (hullId != null && !hullId.isEmpty()) {
                com.fs.starfarer.api.combat.ShipHullSpecAPI spec = Global.getSettings().getHullSpec(hullId);
                if (spec != null) {
                    ShipVariantAPI v = Global.getSettings().createEmptyVariant(hullId + "_Hull", spec);
                    m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, v);
                }
            }
            if (m != null && name != null && !name.isEmpty()) m.setShipName(name);
            return m;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static boolean safeVariantToken(String s) {
        if (s == null || s.length() > 256) return false;
        if (s.contains("..") || s.indexOf('/') >= 0 || s.indexOf('\\') >= 0) return false;
        for (int i = 0; i < s.length(); i++) {
            if (Character.isISOControl(s.charAt(i))) return false;
        }
        return true;
    }

    private static boolean sameHull(com.fs.starfarer.api.combat.ShipHullSpecAPI a,
                                    com.fs.starfarer.api.combat.ShipHullSpecAPI b) {
        if (a == null || b == null) return false;
        if (nz(a.getHullId()).equals(nz(b.getHullId()))) return true;
        String ab = nz(a.getBaseHullId()).isEmpty() ? nz(a.getHullId()) : a.getBaseHullId();
        String bb = nz(b.getBaseHullId()).isEmpty() ? nz(b.getHullId()) : b.getBaseHullId();
        return ab.equals(bb);
    }

    /** Returns an empty string when a shared-fleet design is valid for the installed game. */
    public static String validateSharedShipDesign(String fit, String hullId) {
        return validateSharedShipDesign(fit, hullId, 0);
    }

    private static String validateSharedShipDesign(String fit, String hullId, int depth) {
        try {
            if (depth > 2) return "too many nested modules";
            if (fit == null || !ShipDesign.isDesignField(fit)) return "missing or unknown ship design";
            if (fit.length() > 524288) return "ship design too large";
            if (hullId == null || hullId.isEmpty() || !safeVariantToken(hullId)) return "invalid hull";
            com.fs.starfarer.api.SettingsAPI st = Global.getSettings();
            com.fs.starfarer.api.combat.ShipHullSpecAPI spec = st.getHullSpec(hullId);
            if (spec == null) return "unknown hull";
            ShipDesign d = ShipDesign.decodeVariantField(fit, hullId, "");
            if (d.malformedVariantMetadata) return "malformed variant metadata";
            if (d.weaponSlots.size() > 256 || d.wings.size() > 64 || d.weaponGroups.size() > 64
                    || d.sMods.size() + d.permaMods.size() + d.regularMods.size() > 256)
                return "ship design exceeds limits";
            if (d.fluxVents > 1000 || d.fluxCapacitors > 1000) return "invalid flux settings";

            String[] raw = fit.substring(fit.indexOf(':') + 1).split("/", -1);
            for (int i = 3; i <= 4 && i < raw.length; i++) {
                if (!raw[i].isEmpty()) {
                    int n = Integer.parseInt(raw[i].trim());
                    if (n < 0 || n > 1000) return "invalid flux settings";
                }
            }

            for (String id : new String[] {d.variantId, d.originalVariant}) {
                if (!safeVariantToken(id)) return "invalid variant id";
                if (!id.isEmpty() && st.doesVariantExist(id)) {
                    ShipVariantAPI known = st.getVariant(id);
                    if (known == null || !sameHull(spec, known.getHullSpec())) return "variant belongs to another hull";
                }
            }
            if (!d.variantSource.isEmpty()) VariantSource.valueOf(d.variantSource);

            java.util.Set<String> slots = new java.util.HashSet<String>();
            for (String pair : d.weaponSlots) {
                int eq = pair.indexOf('=');
                if (eq <= 0 || eq == pair.length() - 1) return "malformed weapon";
                String slot = pair.substring(0, eq).trim();
                String weapon = pair.substring(eq + 1).trim();
                if (!slots.add(slot)) return "duplicate weapon slot";
                if (spec.getWeaponSlot(slot) == null) return "unknown weapon slot";
                if (st.getWeaponSpec(weapon) == null) return "unknown weapon";
            }
            for (List<String> mods : java.util.Arrays.asList(d.sMods, d.permaMods, d.regularMods,
                    d.sModdedBuiltIns, d.suppressedMods)) {
                java.util.Set<String> seen = new java.util.HashSet<String>();
                for (String h : mods) {
                    if (h == null || h.isEmpty() || st.getHullModSpec(h) == null) return "unknown hullmod";
                    if (!seen.add(h)) return "duplicate hullmod";
                }
            }
            for (String h : d.sModdedBuiltIns) {
                if (!spec.isBuiltInMod(h)) return "S-mod is not built into this hull";
            }
            for (List<String> wings : java.util.Arrays.asList(d.wings, d.exactWings)) {
                for (String w : wings) {
                    if (w != null && !w.isEmpty() && st.getFighterWingSpec(w) == null) return "unknown fighter wing";
                }
            }
            for (String tag : d.variantTags) {
                if (tag == null || tag.length() > 256 || tag.startsWith(com.makethefuture.multiplayer.net.RiderProtocol.TAG_RIDER_OWNER_PREFIX))
                    return "invalid variant tag";
            }
            for (java.util.Map.Entry<String, String> module : d.modules.entrySet()) {
                String value = module.getValue();
                int split = value.indexOf('|');
                if (split <= 0 || spec.getWeaponSlot(module.getKey()) == null) return "invalid module slot";
                String err = validateSharedShipDesign(value.substring(split + 1), value.substring(0, split), depth + 1);
                if (!err.isEmpty()) return "invalid module: " + err;
            }
            return "";
        } catch (RuntimeException ex) {
            return "invalid ship design (" + ex.getClass().getSimpleName() + ")";
        }
    }

    private static void captureVariantMetadata(ShipVariantAPI v, ShipDesign d, int depth) {
        d.variantId = nz(v.getHullVariantId());
        try { d.originalVariant = nz(v.getOriginalVariant()); } catch (RuntimeException ex) { log.debug("Multiplayer: could not read original variant", ex); }
        try { d.variantSource = v.getSource() == null ? "" : v.getSource().name(); } catch (RuntimeException ex) { log.debug("Multiplayer: could not read variant source", ex); }
        try { d.variantDisplayName = nz(v.getDisplayName()); } catch (RuntimeException ex) { log.debug("Multiplayer: could not read variant name", ex); }
        try { d.mayAutoAssignWeapons = Boolean.valueOf(v.isMayAutoAssignWeapons()); } catch (RuntimeException ex) { log.debug("Multiplayer: could not read autofit setting", ex); }
        try {
            if (v.getSModdedBuiltIns() != null) d.sModdedBuiltIns.addAll(v.getSModdedBuiltIns());
        } catch (RuntimeException ex) { log.debug("Multiplayer: could not read built-in S-mods", ex); }
        try {
            if (v.getSuppressedMods() != null) d.suppressedMods.addAll(v.getSuppressedMods());
        } catch (RuntimeException ex) { log.debug("Multiplayer: could not read suppressed hullmods", ex); }
        try {
            if (v.getTags() != null) {
                for (String tag : v.getTags()) {
                    if (tag != null && !tag.startsWith(com.makethefuture.multiplayer.net.RiderProtocol.TAG_RIDER_OWNER_PREFIX))
                        d.variantTags.add(tag);
                }
            }
        } catch (RuntimeException ex) { log.debug("Multiplayer: could not read variant tags", ex); }
        try {
            List<String> wings = v.getWings();
            if (wings != null) for (String w : wings) d.exactWings.add(nz(w));
        } catch (RuntimeException ex) { log.debug("Multiplayer: could not read fighter bays", ex); }
        if (depth < 2) {
            try {
                java.util.Map<String, String> modules = v.getStationModules();
                if (modules != null) {
                    for (String slot : modules.keySet()) {
                        ShipVariantAPI mv = v.getModuleVariant(slot);
                        if (mv == null || mv.getHullSpec() == null) continue;
                        ShipDesign md = new ShipDesign();
                        md.hullId = nz(mv.getHullSpec().getHullId());
                        captureVariant(mv, md, depth + 1);
                        d.modules.put(slot, md.hullId + "|" + md.encodeVariantField());
                    }
                }
            } catch (RuntimeException ex) {
                log.debug("Multiplayer: could not read ship modules", ex);
            }
        }
    }

    private static void applyVariantMetadata(ShipVariantAPI v, ShipDesign d, int depth) {
        com.fs.starfarer.api.SettingsAPI st = Global.getSettings();
        if (!d.originalVariant.isEmpty()) v.setOriginalVariant(d.originalVariant);
        if (!d.variantDisplayName.isEmpty()) v.setVariantDisplayName(d.variantDisplayName);
        if (!d.variantSource.isEmpty()) v.setSource(VariantSource.valueOf(d.variantSource));
        if (d.mayAutoAssignWeapons != null) v.setMayAutoAssignWeapons(d.mayAutoAssignWeapons.booleanValue());
        for (String h : d.sModdedBuiltIns) {
            if (v.getSModdedBuiltIns() != null) v.getSModdedBuiltIns().add(h);
        }
        for (String h : d.suppressedMods) v.addSuppressedMod(h);
        for (String tag : d.variantTags) {
            if (!tag.startsWith(com.makethefuture.multiplayer.net.RiderProtocol.TAG_RIDER_OWNER_PREFIX)) v.addTag(tag);
        }
        if (!d.exactWings.isEmpty()) {
            for (int i = 0; i < d.exactWings.size(); i++) {
                String w = d.exactWings.get(i);
                if (w == null || w.isEmpty()) {
                    String current = v.getWingId(i);
                    if (current != null && !current.isEmpty()) v.setWingId(i, null);
                } else if (st.getFighterWingSpec(w) != null) {
                    v.setWingId(i, w);
                }
            }
        }
        if (depth < 2) {
            for (java.util.Map.Entry<String, String> module : d.modules.entrySet()) {
                String value = module.getValue();
                int split = value.indexOf('|');
                if (split <= 0) continue;
                ShipDesign md = ShipDesign.decodeVariantField(value.substring(split + 1), value.substring(0, split), "");
                FleetMemberAPI mm = createShipFromDesign(md, depth + 1);
                if (mm != null && mm.getVariant() != null) v.setModuleVariant(module.getKey(), mm.getVariant());
            }
        }
    }

    /** Reconstructs a FleetMemberAPI with full variant (weapons, wings, hullmods, S-mods, D-mods, vents, caps, weapon groups) and hull/CR state. */
    public static FleetMemberAPI createShipFromDesign(ShipDesign d) {
        return createShipFromDesign(d, 0);
    }

    private static FleetMemberAPI createShipFromDesign(ShipDesign d, int depth) {
        if (d == null || d.hullId == null || d.hullId.isEmpty() || d.malformedVariantMetadata) return null;
        try {
            com.fs.starfarer.api.SettingsAPI st = Global.getSettings();
            com.fs.starfarer.api.combat.ShipHullSpecAPI spec = st.getHullSpec(d.hullId);
            if (spec == null) return null;
            String variantId = nz(d.variantId).isEmpty() ? d.hullId + "_Hull" : d.variantId;
            if (!nz(d.variantId).isEmpty()) {
                if (!safeVariantToken(variantId)) return null;
                if (st.doesVariantExist(variantId)) {
                    ShipVariantAPI known = st.getVariant(variantId);
                    if (known == null || !sameHull(spec, known.getHullSpec())) {
                        log.warn("Multiplayer [SECURITY]: rejected ship variant for a different hull | hull=" + d.hullId);
                        return null;
                    }
                }
            }
            ShipVariantAPI v = st.createEmptyVariant(variantId, spec);
            if (v == null) return null;
            v.setSource(VariantSource.REFIT);

            // Weapons
            for (String pair : d.weaponSlots) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String slot = pair.substring(0, eq).trim();
                String w = pair.substring(eq + 1).trim();
                try {
                    if (v.getSlot(slot) != null && st.getWeaponSpec(w) != null) v.addWeapon(slot, w);
                } catch (RuntimeException ignored) {}
            }
            // Hullmods: S-mods, perma/D-mods, regular
            for (String h : d.sMods) {
                if (d.sModdedBuiltIns.contains(h)) continue;
                try {
                    if (st.getHullModSpec(h) != null && !v.getSMods().contains(h)) v.addPermaMod(h, true);
                } catch (RuntimeException ignored) {}
            }
            for (String h : d.permaMods) {
                try {
                    if (st.getHullModSpec(h) != null && !v.hasHullMod(h)) v.addPermaMod(h, false);
                } catch (RuntimeException ignored) {}
            }
            for (String h : d.regularMods) {
                try {
                    if (st.getHullModSpec(h) != null && !v.hasHullMod(h)) {
                        boolean isDMod = st.getHullModSpec(h).hasTag("dmod");
                        if (isDMod) v.addPermaMod(h, false);
                        else v.addMod(h);
                    }
                } catch (RuntimeException ignored) {}
            }
            // Fighter wings
            for (int i = 0; i < d.wings.size(); i++) {
                String w = d.wings.get(i);
                if (w == null || w.isEmpty()) continue;
                try {
                    if (st.getFighterWingSpec(w) != null) v.setWingId(i, w);
                } catch (RuntimeException ignored) {}
            }
            try { v.setNumFluxVents(Math.max(0, d.fluxVents)); } catch (RuntimeException ignored) {}
            try { v.setNumFluxCapacitors(Math.max(0, d.fluxCapacitors)); } catch (RuntimeException ignored) {}

            // Weapon groups
            if (!d.weaponGroups.isEmpty()) {
                try {
                    v.getWeaponGroups().clear();
                    for (String gSpec : d.weaponGroups) {
                        int colon = gSpec.indexOf(':');
                        if (colon < 1) continue;
                        String flags = gSpec.substring(0, colon);
                        String slotsStr = gSpec.substring(colon + 1);
                        WeaponGroupType type = flags.startsWith("A") ? WeaponGroupType.ALTERNATING : WeaponGroupType.LINKED;
                        WeaponGroupSpec wg = new WeaponGroupSpec(type);
                        wg.setAutofireOnByDefault(flags.length() > 1 && flags.charAt(1) == 'F');
                        for (String s : slotsStr.split("\\+")) {
                            String slot = s.trim();
                            if (!slot.isEmpty() && v.getSlot(slot) != null) wg.addSlot(slot);
                        }
                        v.addWeaponGroup(wg);
                    }
                } catch (RuntimeException e) {
                    try { v.autoGenerateWeaponGroups(); } catch (RuntimeException ignored) {}
                }
            } else {
                try { v.autoGenerateWeaponGroups(); } catch (RuntimeException ignored) {}
            }

            if (!nz(d.variantId).isEmpty()) applyVariantMetadata(v, d, depth);

            FleetMemberAPI m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, v);
            if (m == null) return null;
            if (d.customName != null && !d.customName.isEmpty()) m.setShipName(d.customName);
            try {
                if (m.getStatus() != null && d.hullFraction > 0f && d.hullFraction < 0.999f) {
                    m.getStatus().setHullFraction(Math.max(0.01f, Math.min(1.0f, d.hullFraction)));
                }
            } catch (RuntimeException ignored) {}
            try {
                if (m.getRepairTracker() != null) {
                    m.getRepairTracker().setMothballed(d.mothballed);
                    m.getRepairTracker().setSuspendRepairs(d.suspendRepairs);
                    m.getRepairTracker().setCrashMothballed(d.crashMothballed);
                    m.getRepairTracker().setCR(Math.max(0f, Math.min(1.0f, d.cr)));
                }
            } catch (RuntimeException ignored) {}
            try { m.updateStats(); } catch (RuntimeException ignored) {}
            return m;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Trade entry for one of the player's ships, preserving full ShipVariantAPI + hull % + CR % + custom name + shipId. */
    public static Entry shipEntry(FleetMemberAPI m) {
        if (m == null) return null;
        ShipDesign d = captureShipDesign(m);
        return d.toEntry();
    }

    /** Captures a FleetMemberAPI into a pure-Java ShipDesign for lossless trade serialization. */
    public static ShipDesign captureShipDesign(FleetMemberAPI m) {
        ShipDesign d = new ShipDesign();
        if (m == null) return d;
        d.hullId = m.getHullId() == null ? "" : m.getHullId();
        d.customName = m.getShipName() == null ? "" : m.getShipName();
        try { d.shipId = m.getId() == null ? "" : m.getId(); } catch (RuntimeException ignored) {}
        try {
            if (m.getStatus() != null) d.hullFraction = Math.max(0.01f, Math.min(1.0f, m.getStatus().getHullFraction()));
        } catch (RuntimeException ignored) {}
        try {
            if (m.getRepairTracker() != null) {
                d.cr = Math.max(0f, Math.min(1.0f, m.getRepairTracker().getBaseCR()));
                d.mothballed = m.getRepairTracker().isMothballed();
                d.suspendRepairs = m.getRepairTracker().isSuspendRepairs();
                d.crashMothballed = m.getRepairTracker().isCrashMothballed();
            }
        } catch (RuntimeException ignored) {}

        ShipVariantAPI v = null;
        try { v = m.getVariant(); } catch (RuntimeException ignored) {}
        if (v != null) captureVariant(v, d, 0);
        return d;
    }

    private static void captureVariant(ShipVariantAPI v, ShipDesign d, int depth) {
        captureVariantMetadata(v, d, depth);
            try {
                for (String slot : v.getFittedWeaponSlots()) {
                    String w = v.getWeaponId(slot);
                    if (w == null || w.isEmpty()) continue;
                    d.weaponSlots.add(clean(slot) + "=" + clean(w));
                }
            } catch (RuntimeException ignored) {}
            try {
                java.util.Set<String> sMods = new java.util.LinkedHashSet<String>();
                if (v.getSMods() != null) sMods.addAll(v.getSMods());
                if (v.getSModdedBuiltIns() != null) sMods.addAll(v.getSModdedBuiltIns());
                java.util.Set<String> permaMods = new java.util.LinkedHashSet<String>();
                if (v.getPermaMods() != null) permaMods.addAll(v.getPermaMods());
                java.util.Set<String> regular = new java.util.LinkedHashSet<String>();
                if (v.getNonBuiltInHullmods() != null) regular.addAll(v.getNonBuiltInHullmods());
                for (String h : sMods) {
                    if (h != null && !h.isEmpty()) d.sMods.add(clean(h));
                }
                for (String h : permaMods) {
                    if (h != null && !h.isEmpty() && !sMods.contains(h)) d.permaMods.add(clean(h));
                }
                for (String h : regular) {
                    if (h != null && !h.isEmpty() && !sMods.contains(h) && !permaMods.contains(h)) d.regularMods.add(clean(h));
                }
            } catch (RuntimeException ignored) {}
            try {
                List<String> nonBuiltIn = v.getNonBuiltInWings();
                if (nonBuiltIn != null) {
                    for (String w : nonBuiltIn) {
                        d.wings.add(w == null ? "" : clean(w));
                    }
                }
            } catch (RuntimeException ignored) {}
            try { d.fluxVents = Math.max(0, v.getNumFluxVents()); } catch (RuntimeException ignored) {}
            try { d.fluxCapacitors = Math.max(0, v.getNumFluxCapacitors()); } catch (RuntimeException ignored) {}
            try {
                List<WeaponGroupSpec> groups = v.getWeaponGroups();
                if (groups != null) {
                    for (WeaponGroupSpec wg : groups) {
                        if (wg == null || wg.getSlots() == null || wg.getSlots().isEmpty()) continue;
                        StringBuilder gs = new StringBuilder();
                        gs.append(wg.getType() == WeaponGroupType.ALTERNATING ? 'A' : 'L');
                        gs.append(wg.isAutofireOnByDefault() ? 'F' : 'M');
                        gs.append(':');
                        boolean first = true;
                        for (String s : wg.getSlots()) {
                            if (s == null || s.isEmpty()) continue;
                            if (!first) gs.append('+');
                            gs.append(clean(s));
                            first = false;
                        }
                        if (!first) d.weaponGroups.add(gs.toString());
                    }
                }
            } catch (RuntimeException ignored) {}
            }

    /** Full live inventory snapshot (credits, cargo excluding mp_trade_cash, and all fleet ships) for live player trading. */
    public static Bundle snapshotFullInventory() {
        Bundle b = new Bundle();
        CargoAPI c = cargo();
        if (c != null) {
            long creds = Math.max(0L, Math.round(c.getCredits().get()));
            if (creds > 0L) b.entries.add(Entry.credits(creds));
            for (CargoStackAPI s : c.getStacksCopy()) {
                try {
                    if (s == null || s.isNull() || s.getSize() <= 0) continue;
                    if (s.isCommodityStack() && PlayerTradeSubmarketPlugin.CASH_COMMODITY_ID.equals(s.getCommodityId())) continue;
                    CargoItemType t = s.getType();
                    if (t == CargoItemType.SPECIAL) {
                        SpecialItemData d = s.getSpecialDataIfSpecial();
                        if (d != null) b.entries.add(Entry.item("SPECIAL", d.getId(), d.getData(), s.getSize()));
                    } else if (t != CargoItemType.NULL) {
                        Object d = s.getData();
                        if (d instanceof String) b.entries.add(Entry.item(t.name(), (String) d, "", s.getSize()));
                    }
                } catch (RuntimeException ignored) {}
            }
        }
        for (FleetMemberAPI m : ships()) {
            try {
                Entry se = shipEntry(m);
                if (se != null) b.entries.add(se);
            } catch (RuntimeException ignored) {}
        }
        return b;
    }

    /** Snapshot of the player's cargo and credits as trade entries. */
    public static Bundle snapshotCargo() {
        Bundle b = new Bundle();
        CargoAPI c = cargo();
        if (c == null) return b;
        for (CargoStackAPI s : c.getStacksCopy()) {
            try {
                if (s == null || s.isNull() || s.getSize() <= 0) continue;
                if (s.isCommodityStack() && PlayerTradeSubmarketPlugin.CASH_COMMODITY_ID.equals(s.getCommodityId())) continue;
                CargoItemType t = s.getType();
                if (t == CargoItemType.SPECIAL) {
                    SpecialItemData d = s.getSpecialDataIfSpecial();
                    if (d != null) b.entries.add(Entry.item("SPECIAL", d.getId(), d.getData(), s.getSize()));
                } else if (t != CargoItemType.NULL) {
                    Object d = s.getData();
                    if (d instanceof String) b.entries.add(Entry.item(t.name(), (String) d, "", s.getSize()));
                }
            } catch (RuntimeException ex) {
                // skip
            }
        }
        return b;
    }

    /** Prefix of a ship design written into a trade entry's variant field. */
    public static final String DESIGN_PREFIX = TradeProtocol.DESIGN_V1_PREFIX;

    /** Writes a refitted ship's design: fit:<slot=weapon;...>/<hullmods>/<wings>/<vents>/<caps>. */
    public static String encodeDesign(ShipVariantAPI v) {
        StringBuilder slots = new StringBuilder();
        try {
            for (String slot : v.getFittedWeaponSlots()) {
                String w = v.getWeaponId(slot);
                if (w == null || w.isEmpty()) continue;
                if (slots.length() > 0) slots.append(';');
                slots.append(clean(slot)).append('=').append(clean(w));
            }
        } catch (RuntimeException e) { /* none */ }
        StringBuilder mods = new StringBuilder();
        try {
            java.util.Set<String> sMods = new java.util.LinkedHashSet<String>();
            if (v.getSMods() != null) sMods.addAll(v.getSMods());
            if (v.getSModdedBuiltIns() != null) sMods.addAll(v.getSModdedBuiltIns());
            java.util.Set<String> permaMods = new java.util.LinkedHashSet<String>();
            if (v.getPermaMods() != null) permaMods.addAll(v.getPermaMods());
            java.util.Set<String> regular = new java.util.LinkedHashSet<String>();
            if (v.getNonBuiltInHullmods() != null) regular.addAll(v.getNonBuiltInHullmods());
            for (String h : sMods) {
                if (h == null || h.isEmpty()) continue;
                if (mods.length() > 0) mods.append(',');
                mods.append("s:").append(clean(h));
            }
            for (String h : permaMods) {
                if (h == null || h.isEmpty() || sMods.contains(h)) continue;
                if (mods.length() > 0) mods.append(',');
                mods.append("p:").append(clean(h));
            }
            for (String h : regular) {
                if (h == null || h.isEmpty() || sMods.contains(h) || permaMods.contains(h)) continue;
                if (mods.length() > 0) mods.append(',');
                mods.append(clean(h));
            }
        } catch (RuntimeException e) { /* none */ }
        StringBuilder wings = new StringBuilder();
        try {
            for (String w : v.getNonBuiltInWings()) {
                if (w == null || w.isEmpty()) continue;
                if (wings.length() > 0) wings.append(',');
                wings.append(clean(w));
            }
        } catch (RuntimeException e) { /* none */ }
        int vents = 0, caps = 0;
        try { vents = Math.max(0, v.getNumFluxVents()); } catch (RuntimeException e) { vents = 0; }
        try { caps = Math.max(0, v.getNumFluxCapacitors()); } catch (RuntimeException e) { caps = 0; }
        return DESIGN_PREFIX + slots + "/" + mods + "/" + wings + "/" + vents + "/" + caps;
    }

    static String clean(String s) {
        return s == null ? "" : s.replace('|', ' ').replace(';', ' ').replace('/', ' ').replace(',', ' ').replace('~', ' ').trim();
    }

    static int parseIntSafe(String s) {
        if (s == null || s.trim().isEmpty()) return 0;
        try { return Math.max(0, Integer.parseInt(s.trim())); } catch (NumberFormatException e) { return 0; }
    }

    /**
     * Builds a ship for the Guest fleet setup or a trade: uses the stock variant when it exists,
     * otherwise rebuilds the design (weapons, hullmods, wings, flux vents & capacitors) on an empty hull.
     */
    public static FleetMemberAPI createShipWithDesign(String hullId, String variantId, boolean stock, String name,
                                                      String slots, String hullmods, String wings) {
        return createShipWithDesign(hullId, variantId, stock, name, slots, hullmods, wings, 0, 0);
    }

    public static FleetMemberAPI createShipWithDesign(String hullId, String variantId, boolean stock, String name,
                                                      String slots, String hullmods, String wings, int vents, int caps) {
        try {
            com.fs.starfarer.api.SettingsAPI st = Global.getSettings();
            if (stock && variantId != null && !variantId.isEmpty() && st.doesVariantExist(variantId)) {
                return createShip(variantId, hullId, name);
            }
            com.fs.starfarer.api.combat.ShipHullSpecAPI spec = null;
            if (hullId != null && !hullId.isEmpty()) {
                try { spec = st.getHullSpec(hullId); } catch (RuntimeException e) { spec = null; }
            }
            if (spec == null && variantId != null && st.doesVariantExist(variantId)) {
                return createShip(variantId, hullId, name);
            }
            if (spec == null) return null;
            ShipVariantAPI v = st.createEmptyVariant(hullId + "_Hull", spec);
            if (v == null) return null;
            v.setSource(VariantSource.REFIT);
            applyDesign(v, slots, hullmods, wings, vents, caps);
            FleetMemberAPI m = Global.getFactory().createFleetMember(FleetMemberType.SHIP, v);
            if (m != null && name != null && !name.isEmpty()) m.setShipName(name);
            return m;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static void applyDesign(ShipVariantAPI v, String slots, String hullmods, String wings) {
        applyDesign(v, slots, hullmods, wings, 0, 0);
    }

    public static void applyDesign(ShipVariantAPI v, String slots, String hullmods, String wings, int vents, int caps) {
        com.fs.starfarer.api.SettingsAPI st = null;
        try { st = Global.getSettings(); } catch (RuntimeException e) { st = null; }
        if (slots != null) {
            for (String pair : slots.split(";")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String slot = pair.substring(0, eq).trim();
                String w = pair.substring(eq + 1).trim();
                try {
                    if (v.getSlot(slot) != null && (st == null || st.getWeaponSpec(w) != null)) v.addWeapon(slot, w);
                } catch (RuntimeException e) { /* skip unknown slot or weapon */ }
            }
        }
        if (hullmods != null) {
            for (String raw : hullmods.split(",")) {
                String entry = raw.trim();
                if (entry.isEmpty()) continue;
                boolean isSMod = false;
                boolean isPerma = false;
                String h = entry;
                if (entry.startsWith("s:")) {
                    isSMod = true;
                    h = entry.substring(2).trim();
                } else if (entry.startsWith("p:")) {
                    isPerma = true;
                    h = entry.substring(2).trim();
                }
                if (h.isEmpty()) continue;
                try {
                    if (st != null && st.getHullModSpec(h) == null) continue;
                    if (isSMod) {
                        if (!v.getSMods().contains(h)) v.addPermaMod(h, true);
                    } else if (isPerma) {
                        if (!v.hasHullMod(h)) v.addPermaMod(h, false);
                    } else {
                        if (!v.hasHullMod(h)) {
                            boolean isDMod = st != null && st.getHullModSpec(h) != null && st.getHullModSpec(h).hasTag("dmod");
                            if (isDMod) v.addPermaMod(h, false);
                            else v.addMod(h);
                        }
                    }
                } catch (RuntimeException e) { /* skip */ }
            }
        }
        if (wings != null && !wings.trim().isEmpty()) {
            int i = 0;
            for (String w : wings.split(",")) {
                w = w.trim();
                if (w.isEmpty()) continue;
                try {
                    if (st == null || st.getFighterWingSpec(w) != null) v.setWingId(i, w);
                } catch (RuntimeException e) { /* skip */ }
                i++;
            }
        }
        try { v.setNumFluxVents(Math.max(0, vents)); } catch (RuntimeException e) { /* ignore */ }
        try { v.setNumFluxCapacitors(Math.max(0, caps)); } catch (RuntimeException e) { /* ignore */ }
        try { v.autoGenerateWeaponGroups(); } catch (RuntimeException e) { /* ignore */ }
    }
}
