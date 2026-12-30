package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CharacterDataAPI;
import com.fs.starfarer.api.campaign.PersistentUIDataAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.GateEntityPlugin;
import com.fs.starfarer.api.impl.campaign.ids.Items;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.loading.AbilitySpecAPI;
import com.fs.starfarer.api.util.Misc;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.SharedMissionProtocol;

/**
 * Synchronization of permanently unlocked campaign abilities and scanned Gate destinations.
 *
 * Vanilla Starsector separates permanent unlocks (CharacterDataAPI.getAbilities()) from
 * personal skill-granted abilities (CharacterStats.getGrantedAbilityIds() applied only to
 * CampaignFleetAPI). Reading CharacterDataAPI.getAbilities() shares permanent/storyline
 * unlocks dynamically across vanilla and modded abilities without leaking personal skills.
 */
public final class StoryUnlockSync {
    private static final Logger log = Global.getLogger(StoryUnlockSync.class);
    static final int MAX_GATES = 512;
    private static final int MAX_ABILITIES = 64;
    private static final String WORMHOLE_SCANNER_ID = "wormhole_scanner";
    // Fallback used only when SettingsAPI.getSortedAbilityIds() is unavailable (e.g. minimal headless stubs).
    private static final List<String> FALLBACK_UNLOCKABLE = Collections.unmodifiableList(Arrays.asList(
            "gravitic_scan", "fracture_jump", "remote_survey", "reverse_polarity", "generate_slipsurge"));
    private static final Set<String> discovered = new LinkedHashSet<String>();

    private String lastSent = null;

    void reset() { lastSent = null; }
    void requestSnapshot() { lastSent = null; }

    static void discoverAbility(String id) {
        if (id != null && validAbilityId(id) && discovered.size() < 256) discovered.add(id);
    }

    static boolean hasJanus(SectorAPI sector) {
        CampaignFleetAPI fleet = sector == null ? null : sector.getPlayerFleet();
        CargoAPI cargo = fleet == null ? null : fleet.getCargo();
        return cargo != null && cargo.getQuantity(CargoAPI.CargoItemType.SPECIAL,
                new SpecialItemData(Items.JANUS, null)) > 0f;
    }

    static boolean hasWormholeScanner(SectorAPI sector) {
        CampaignFleetAPI fleet = sector == null ? null : sector.getPlayerFleet();
        CargoAPI cargo = fleet == null ? null : fleet.getCargo();
        return cargo != null && cargo.getQuantity(CargoAPI.CargoItemType.SPECIAL,
                new SpecialItemData(WORMHOLE_SCANNER_ID, null)) > 0f;
    }

    private static boolean validAbilityId(String id) {
        if (id == null || id.isEmpty() || id.length() > 64) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.')) return false;
        }
        return true;
    }

    /**
     * Dynamically determines whether an ability ID is a shareable non-starting unlock.
     * Queries SettingsAPI.getSortedAbilityIds() at runtime so all vanilla and modded unlockable
     * abilities are supported while starting abilities and unregistered/forged IDs are rejected.
     */
    public static boolean isShareableAbility(String id) {
        if (!validAbilityId(id)) return false;
        try {
            SettingsAPI settings = Global.getSettings();
            List<String> allIds = settings == null ? null : settings.getSortedAbilityIds();
            if (allIds != null && !allIds.isEmpty()) {
                if (!allIds.contains(id) && !discovered.contains(id)) return false;
                AbilitySpecAPI spec = settings.getAbilitySpec(id);
                if (spec != null && spec.isUnlockedAtStart()) return false;
                return true;
            }
        } catch (RuntimeException ex) {
            DiagnosticLog.warn(StoryUnlockSync.class, "reading ability settings; using known unlocks", ex);
        }
        return FALLBACK_UNLOCKABLE.contains(id) || discovered.contains(id);
    }

    /**
     * Collects permanently unlocked shareable abilities from CharacterDataAPI.getAbilities().
     * Personal skill-only unlocks live on CampaignFleetAPI (via CharacterStats.getGrantedAbilityIds())
     * and are never present in CharacterDataAPI.getAbilities(), so they do not leak.
     */
    public static List<String> collectShareableAbilities(SectorAPI sector) {
        List<String> abilities = new ArrayList<String>();
        CharacterDataAPI ch = sector == null ? null : sector.getCharacterData();
        Set<String> owned = ch == null ? null : ch.getAbilities();
        if (owned != null) {
            for (String id : owned) {
                if (id != null && isShareableAbility(id) && abilities.size() < MAX_ABILITIES) {
                    abilities.add(id);
                }
            }
        }
        return abilities;
    }

    /** Applies a validated ability unlock to local CharacterDataAPI, ability bar, and memory. */
    public static boolean applyAbilityUnlock(SectorAPI sector, String id, String source) {
        if (sector == null || !isShareableAbility(id)) return false;
        CharacterDataAPI ch = sector.getCharacterData();
        if (ch == null) return false;
        Set<String> owned = ch.getAbilities();
        if (owned != null && owned.contains(id)) return false;
        ch.addAbility(id);
        assignSlot(sector, id);
        MemoryAPI cm = ch.getMemoryWithoutUpdate();
        if (cm != null) cm.set("$ability:" + id, true, 0);
        String name = id;
        try {
            AbilitySpecAPI spec = Global.getSettings() == null ? null : Global.getSettings().getAbilitySpec(id);
            if (spec != null && spec.getName() != null) name = spec.getName();
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not read ability name for " + id);
        }
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui != null) ui.addMessage("Gained ability: \"" + name + "\"", Misc.getPositiveHighlightColor());
        log.info("Multiplayer: story-unlock ability=" + id + " from=" + (source == null ? "peer" : source));
        return true;
    }

    static boolean isGate(SectorEntityToken e) {
        if (e == null) return false;
        return e.hasTag(Tags.GATE) || e.getCustomPlugin() instanceof GateEntityPlugin;
    }

    /**
     * Registers a scanned Gate in BOTH vanilla stores: the Gate's entity memory ($gateScanned)
     * and the Sector's persistent GateEntityPlugin.GateData.scanned transit list (+ $numGatesScanned).
     * Returns true if newly added to GateData.scanned.
     */
    public static boolean registerScannedGate(SectorAPI sector, SectorEntityToken gate) {
        if (sector == null || !isGate(gate)) return false;
        MemoryAPI gm = gate.getMemoryWithoutUpdate();
        if (gm != null && !gm.getBoolean(GateEntityPlugin.GATE_SCANNED)) {
            gm.set(GateEntityPlugin.GATE_SCANNED, true);
        }
        Map<String, Object> persistent = sector.getPersistentData();
        if (persistent == null) return false;
        Object data = persistent.get(GateEntityPlugin.GATE_DATA);
        GateEntityPlugin.GateData gd;
        if (data instanceof GateEntityPlugin.GateData) {
            gd = (GateEntityPlugin.GateData) data;
        } else {
            gd = new GateEntityPlugin.GateData();
            persistent.put(GateEntityPlugin.GATE_DATA, gd);
        }
        if (gd.scanned == null) gd.scanned = new LinkedHashSet<SectorEntityToken>();
        boolean added = gd.scanned.add(gate);
        if (added) {
            MemoryAPI sm = sector.getMemoryWithoutUpdate();
            if (sm != null) {
                int current = sm.getInt(GateEntityPlugin.NUM_GATES_SCANNED);
                int updated = Math.max(current + 1, gd.scanned.size());
                sm.set(GateEntityPlugin.NUM_GATES_SCANNED, Integer.valueOf(updated));
            }
        }
        return added;
    }

    private static boolean validGateId(String id) {
        return SharedMissionProtocol.isValidId(id) && id.indexOf(',') < 0;
    }

    void poll(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null || !session.isHostSide()) return;
        CharacterDataAPI ch = sector.getCharacterData();
        if (ch == null) return;
        List<String> abilities = collectShareableAbilities(sector);
        List<String> gates = new ArrayList<String>();
        Map<String, Object> persistent = sector.getPersistentData();
        Object data = persistent == null ? null : persistent.get(GateEntityPlugin.GATE_DATA);
        if (data instanceof GateEntityPlugin.GateData && ((GateEntityPlugin.GateData) data).scanned != null) {
            for (SectorEntityToken gate : ((GateEntityPlugin.GateData) data).scanned) {
                if (gate == null || !validGateId(gate.getId())) continue;
                if (gates.size() >= MAX_GATES) break;
                if (!gates.contains(gate.getId())) gates.add(gate.getId());
            }
        }
        String a = String.join(",", abilities);
        String g = String.join(",", gates);
        // Keep the message within the mission protocol's total size limit.
        while (a.length() + g.length() > 60000 && !gates.isEmpty()) {
            gates.remove(gates.size() - 1);
            g = String.join(",", gates);
        }
        String sig = a + "|" + g;
        if (sig.equals(lastSent)) return;
        lastSent = sig;
        session.send(new MultiplayerMessage(SharedMissionProtocol.MISSION_UNLOCKS)
                .put("abilities", a).put("gates", g));
    }

    static void receive(SectorAPI sector, MultiplayerSession session, MultiplayerMessage m, boolean senderIsHost) {
        if (sector == null || session == null || !senderIsHost || session.isHostSide()) {
            log.warn("Multiplayer: rejected MISSION_UNLOCKS from non-Host sender");
            return;
        }
        String invalid = SharedMissionProtocol.validateMessage(m);
        if (invalid != null) {
            log.warn("Multiplayer: rejected MISSION_UNLOCKS reason=" + invalid);
            return;
        }
        List<String> abilities = split(m.get("abilities", ""));
        List<String> gates = split(m.get("gates", ""));
        for (String id : abilities) {
            if (!isShareableAbility(id)) {
                log.warn("Multiplayer: rejected MISSION_UNLOCKS ability=" + MissionScopeClassifier.clean(id));
                return;
            }
        }
        List<SectorEntityToken> resolved = new ArrayList<SectorEntityToken>();
        for (String id : gates) {
            SectorEntityToken e = sector.getEntityById(id);
            if (e == null) continue; // destination may not exist in this copy of the Sector
            if (!isGate(e)) {
                log.warn("Multiplayer: rejected MISSION_UNLOCKS non-Gate entity=" + MissionScopeClassifier.clean(id));
                return;
            }
            resolved.add(e);
        }

        for (String id : abilities) {
            applyAbilityUnlock(sector, id, "host");
        }
        if (!resolved.isEmpty()) {
            int added = 0;
            for (SectorEntityToken gate : resolved) {
                if (registerScannedGate(sector, gate)) added++;
            }
            if (added > 0) log.info("Multiplayer: story-unlock scanned-gates added=" + added + " from=host");
        }
    }

    private static List<String> split(String raw) {
        if (raw == null || raw.isEmpty()) return new ArrayList<String>();
        return new ArrayList<String>(new LinkedHashSet<String>(Arrays.asList(raw.split(",", -1))));
    }

    private static void assignSlot(SectorAPI sector, String id) {
        PersistentUIDataAPI ui = sector.getUIData();
        PersistentUIDataAPI.AbilitySlotsAPI slots = ui == null ? null : ui.getAbilitySlotsAPI();
        if (slots == null) return;
        int current = slots.getCurrBarIndex();
        try {
            for (int i = 0; i < 5; i++) {
                slots.setCurrBarIndex(i);
                for (PersistentUIDataAPI.AbilitySlotAPI slot : slots.getCurrSlotsCopy()) {
                    if (slot != null && id.equals(slot.getAbilityId())) return;
                }
            }
            for (int i = 0; i < 5; i++) {
                slots.setCurrBarIndex(i);
                List<PersistentUIDataAPI.AbilitySlotAPI> row = slots.getCurrSlotsCopy();
                for (int j = 0; j < row.size() && j < 10; j++) {
                    PersistentUIDataAPI.AbilitySlotAPI slot = row.get(j);
                    if (slot != null && slot.getAbilityId() == null) {
                        slot.setAbilityId(id);
                        return;
                    }
                }
            }
        } finally {
            slots.setCurrBarIndex(current);
        }
    }

    public static String validate(MultiplayerMessage m) {
        String a = m.get("abilities");
        String g = m.get("gates");
        if (a == null || g == null) return "missing_unlock_fields";
        if (a.length() > MAX_ABILITIES * 65 || g.length() > 60000) return "oversized_unlocks";
        if (!a.isEmpty()) {
            String[] parts = a.split(",", -1);
            if (parts.length > MAX_ABILITIES) return "too_many_abilities";
            for (String id : parts) if (!validAbilityId(id)) return "invalid_ability";
        }
        if (!g.isEmpty()) {
            String[] parts = g.split(",", -1);
            if (parts.length > MAX_GATES) return "too_many_gates";
            for (String id : parts) if (!validGateId(id)) return "invalid_gate";
        }
        return null;
    }
}
