package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.BaseMissionIntel;
import com.fs.starfarer.api.impl.campaign.intel.PersonBountyIntel;
import com.fs.starfarer.api.impl.campaign.intel.SystemBountyIntel;
import com.fs.starfarer.api.impl.campaign.intel.bases.LuddicPathBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel;
import com.fs.starfarer.api.impl.campaign.intel.punitive.PunitiveExpeditionIntel;
import com.fs.starfarer.api.impl.campaign.missions.hub.BaseHubMission;
import com.makethefuture.multiplayer.net.SharedMissionProtocol.MissionScope;

/** Classifies missions from live Intel tags and recorded memory changes, including modded missions. */
public final class MissionScopeClassifier {
    private static final Logger log = Global.getLogger(MissionScopeClassifier.class);
    private static final int MAX_TRACKED = 4096;
    private static final Set<String> GATES = new LinkedHashSet<String>(java.util.Arrays.asList(
            "$canUseGates", "$gateHaulerDeployed", "$janusDeviceActive", "$gatesActive", "$playerCanUseGates", "$canScanGates",
            com.fs.starfarer.api.campaign.impl.items.WormholeScannerPlugin.PLAYER_CAN_USE_WORMHOLES));

    private static SectorAPI trackedSector;
    private static final Set<String> quarantined = new LinkedHashSet<String>();
    private static final Set<String> prefixes = new LinkedHashSet<String>();
    private static final Set<String> globalClasses = new LinkedHashSet<String>();
    private static final Set<String> unknownClasses = new LinkedHashSet<String>();
    private static final Set<String> storyMissionIds = new LinkedHashSet<String>();
    private static final Set<String> personalKeys = new LinkedHashSet<String>();
    private static final Set<String> observedStoryKeys = new LinkedHashSet<String>();
    private static final java.util.Map<String, String> sectorBaseline = new java.util.LinkedHashMap<String, String>();

    private MissionScopeClassifier() {}

    public static synchronized void reset() {
        trackedSector = null;
        clear();
    }

    private static void clear() {
        quarantined.clear();
        prefixes.clear();
        globalClasses.clear();
        unknownClasses.clear();
        storyMissionIds.clear();
        personalKeys.clear();
        observedStoryKeys.clear();
        sectorBaseline.clear();
    }

    private static void use(SectorAPI sector) {
        if (sector != null && sector != trackedSector) {
            clear();
            trackedSector = sector;
        }
    }

    private static void add(Set<String> set, String value) {
        if (value != null && !value.isEmpty() && set.size() < MAX_TRACKED) set.add(value);
    }

    static String clean(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && i < 96; i++) {
            char c = s.charAt(i);
            b.append(c < 0x20 || c == 0x7F ? '?' : c);
        }
        return b.toString();
    }

    static void reject(String key, String from) {
        log.warn("Multiplayer: mission-quarantine reject key=" + clean(key) + " from=" + clean(from));
    }

    private static boolean globalPattern(String key) {
        if (key == null || !key.startsWith("$")) return false;
        String low = key.toLowerCase(Locale.ROOT);
        return low.endsWith("_ref") || low.endsWith("_inprogress");
    }

    private static boolean isWorldEvent(IntelInfoPlugin info) {
        return info instanceof PersonBountyIntel || info instanceof SystemBountyIntel
                || info instanceof PirateBaseIntel || info instanceof LuddicPathBaseIntel
                || info instanceof HostileActivityEventIntel || info instanceof PunitiveExpeditionIntel;
    }

    public static synchronized MissionScope classify(SectorAPI sector, IntelInfoPlugin info) {
        use(sector);
        if (info == null) return MissionScope.INDEPENDENT_PERSONAL;
        MemoryAPI sm = sector == null ? null : sector.getMemoryWithoutUpdate();
        Set<String> tags = info.getIntelTags(null);
        boolean story = tags != null && (tags.contains(Tags.INTEL_STORY) || tags.contains("Story"));
        String cls = info.getClass().getName();
        boolean global = globalClasses.contains(cls);
        boolean writesGlobalPattern = false;
        List<String> sectorKeys = new ArrayList<String>();

        if (info instanceof BaseHubMission) {
            BaseHubMission hm = (BaseHubMission) info;
            List<BaseHubMission.Abortable> changes = hm.getChanges();
            if (changes != null) {
                for (BaseHubMission.Abortable change : changes) {
                    if (!(change instanceof BaseHubMission.VariableSet)) continue;
                    BaseHubMission.VariableSet v = (BaseHubMission.VariableSet) change;
                    if (v.key == null || sm == null || v.memory != sm) continue;
                    sectorKeys.add(v.key);
                    if (sm.get(v.key) == info) global = true;
                    if (globalPattern(v.key)) writesGlobalPattern = true;
                }
            }
        }
        if (sm != null && !global && sm.getKeys() != null) {
            for (String key : sm.getKeys()) {
                if (key != null && sm.get(key) == info) {
                    global = true;
                    if (!sectorKeys.contains(key)) sectorKeys.add(key);
                }
            }
        }

        MissionScope scope;
        if (story || global) {
            scope = MissionScope.STORYLINE_GLOBAL;
        } else if (isWorldEvent(info)) {
            scope = MissionScope.SHARED_WORLD_EVENT;
        } else if (writesGlobalPattern) {
            scope = MissionScope.STORYLINE_GLOBAL;
        } else {
            scope = MissionScope.INDEPENDENT_PERSONAL;
            if (!(info instanceof BaseHubMission) && !(info instanceof BaseMissionIntel)
                    && !unknownClasses.contains(cls)) {
                add(unknownClasses, cls);
                log.info("Multiplayer: mission-classifier unknown class=" + clean(cls) + " scope=" + scope);
            }
        }

        if (scope == MissionScope.STORYLINE_GLOBAL) {
            if (global) add(globalClasses, cls);
            for (String key : sectorKeys) protect(key);
            if (info instanceof BaseHubMission) {
                String id = ((BaseHubMission) info).getMissionId();
                add(storyMissionIds, id);
            }
        }
        return scope;
    }

    private static void protect(String key) {
        if (key == null || key.isEmpty()) return;
        add(quarantined, key);
        String low = key.toLowerCase(Locale.ROOT);
        String prefix = null;
        if (low.endsWith("_inprogress")) prefix = key.substring(0, key.length() - "inprogress".length());
        else if (low.endsWith("_ref")) prefix = key.substring(0, key.length() - "ref".length());
        if (prefix != null && prefix.length() >= 4) add(prefixes, prefix);
    }

    /** Refreshes quarantine and personal-contract protection from the current sector. */
    public static synchronized void refresh(SectorAPI sector) {
        if (sector == null) return;
        use(sector);
        personalKeys.clear();
        if (sector.getIntelManager() == null || sector.getIntelManager().getIntel() == null) return;
        MemoryAPI sm = sector.getMemoryWithoutUpdate();
        boolean storyActive = false;
        for (IntelInfoPlugin info : new ArrayList<IntelInfoPlugin>(sector.getIntelManager().getIntel())) {
            if (info == null || info instanceof SharedMissionIntelPlugin || info instanceof PartnerIntelPlugin) continue;
            if (!(info instanceof BaseHubMission) && !(info instanceof BaseMissionIntel)) {
                Set<String> tags = info.getIntelTags(null);
                if (tags == null || !tags.contains(Tags.INTEL_STORY)) continue;
            }
            MissionScope scope = classify(sector, info);
            if (scope == MissionScope.STORYLINE_GLOBAL && !info.isEnded()) storyActive = true;
            if (scope == MissionScope.INDEPENDENT_PERSONAL && info instanceof BaseHubMission && sm != null) {
                List<BaseHubMission.Abortable> changes = ((BaseHubMission) info).getChanges();
                if (changes != null) {
                    for (BaseHubMission.Abortable change : changes) {
                        if (change instanceof BaseHubMission.VariableSet) {
                            BaseHubMission.VariableSet v = (BaseHubMission.VariableSet) change;
                            if (v.memory == sm && v.key != null) add(personalKeys, v.key);
                        }
                    }
                }
            }
        }

        // Story dialogue can write sector flags directly. Attribute changes that share a story mission's prefix.
        if (sm != null && sm.getKeys() != null) {
            Collection<String> keys = sm.getKeys();
            java.util.Map<String, String> now = new java.util.LinkedHashMap<String, String>();
            for (String key : keys) {
                if (key == null || !key.startsWith("$")) continue;
                Object v = sm.get(key);
                if (v instanceof Boolean || v instanceof Number || v instanceof String) {
                    if (now.size() < MAX_TRACKED) now.put(key, String.valueOf(v));
                }
            }
            if (storyActive && !sectorBaseline.isEmpty()) {
                for (java.util.Map.Entry<String, String> e : now.entrySet()) {
                    if (!e.getValue().equals(sectorBaseline.get(e.getKey())) && matchesStoryId(e.getKey())) {
                        add(observedStoryKeys, e.getKey());
                    }
                }
            }
            sectorBaseline.clear();
            sectorBaseline.putAll(now);
        }
    }

    private static boolean matchesStoryId(String key) {
        String low = key.toLowerCase(Locale.ROOT);
        for (String id : storyMissionIds) {
            if (id.length() >= 3 && low.startsWith("$" + id.toLowerCase(Locale.ROOT) + "_")) return true;
        }
        return false;
    }

    public static synchronized boolean isQuarantined(SectorAPI sector, String key) {
        use(sector);
        if (key == null) return false;
        if (GATES.contains(key) || quarantined.contains(key) || observedStoryKeys.contains(key) || globalPattern(key)) {
            return true;
        }
        for (String p : prefixes) if (key.startsWith(p)) return true;
        return false;
    }

    public static synchronized boolean isPersonalKey(SectorAPI sector, String key) {
        use(sector);
        if (key == null) return false;
        if (personalKeys.contains(key) && !isQuarantined(sector, key)) return true;
        MemoryAPI sm = sector == null ? null : sector.getMemoryWithoutUpdate();
        Object v = sm == null ? null : sm.get(key);
        return v instanceof IntelInfoPlugin && !isQuarantined(sector, key);
    }

    static boolean isGateUnlock(String key) {
        return "$gatesActive".equals(key) || "$playerCanUseGates".equals(key) || "$canScanGates".equals(key)
                || com.fs.starfarer.api.campaign.impl.items.WormholeScannerPlugin.PLAYER_CAN_USE_WORMHOLES.equals(key);
    }

    public static synchronized boolean isKnownStoryMission(String vanillaId) {
        return vanillaId != null && !vanillaId.isEmpty() && storyMissionIds.contains(vanillaId);
    }
}
