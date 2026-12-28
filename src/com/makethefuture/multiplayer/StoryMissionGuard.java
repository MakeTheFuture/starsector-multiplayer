package com.makethefuture.multiplayer;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.rules.MemKeys;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.intel.bar.PortsideBarData;
import com.fs.starfarer.api.impl.campaign.missions.hub.BaseHubMission;
import com.fs.starfarer.api.impl.campaign.missions.hub.BaseMissionHub;
import com.fs.starfarer.api.impl.campaign.missions.hub.HubMission;
import com.fs.starfarer.api.impl.campaign.missions.hub.HubMissionBarEventWrapper;
import com.fs.starfarer.api.impl.campaign.rulecmd.BeginMission;
import com.fs.starfarer.api.impl.campaign.rulecmd.missions.BarCMD;
import com.fs.starfarer.api.loading.PersonMissionSpec;
import com.fs.starfarer.api.util.Misc;
import com.makethefuture.multiplayer.net.SharedMissionProtocol.MissionScope;

/** Prevents Own-Fleet guests from starting missions that only the Host can run. */
public final class StoryMissionGuard {
    private static final Logger log = Global.getLogger(StoryMissionGuard.class);
    static final String NOTICE = "The Host leads the storyline and Galatia Academy missions. You can follow their progress in Intel.";
    private static final String CMD = "com.fs.starfarer.api.impl.campaign.rulecmd.";
    private static final Pattern SOURCE_STORY = Pattern.compile("\\b(setStoryMission|setGlobalReference)\\s*\\(");
    private static final Map<Class<?>, Boolean> classCache = new HashMap<Class<?>, Boolean>();
    private static MultiplayerSession bound;

    private StoryMissionGuard() {}

    static void bind(MultiplayerSession session) {
        bound = session;
        StoryMissionCommands.sync(session);
    }

    static boolean active() {
        MultiplayerSession s = bound;
        if (s == null || !s.isLinked() || s.isHostSide()) return false;
        if (s == MultiplayerSession.get() && RiderFleetController.get().isLocalRider()) return false;
        return true;
    }

    /** Checks an entire dialogue rule before any of its commands or assignments run. */
    static boolean beforeRule(List<String> classes, List<List<Misc.Token>> params,
                              InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        if (!active() || classes == null || params == null) return true;
        int n = Math.min(classes.size(), params.size());
        for (int i = 0; i < n; i++) {
            String c = classes.get(i);
            List<Misc.Token> p = params.get(i);
            if (c == null || p == null) continue;
            boolean blocked = false;
            BaseMissionHub blockedHub = null;
            boolean bar = false;
            try {
                if ((CMD + "BeginMission").equals(c)) {
                    if (!p.isEmpty()) blocked = isHostOnlySpec(str(p.get(0), memoryMap));
                } else if ((CMD + "AcceptMission").equals(c)) {
                    SectorAPI sector = Global.getSector();
                    MemoryAPI sm = sector == null ? null : sector.getMemoryWithoutUpdate();
                    Object pending = sm == null ? null : sm.get(BeginMission.TEMP_MISSION_KEY);
                    blocked = isHostOnly(pending);
                } else if (isCall(c)) {
                    Object target = p.isEmpty() ? null : obj(p.get(0), memoryMap);
                    String action = p.size() > 1 ? str(p.get(1), memoryMap) : null;
                    if (target instanceof BaseMissionHub && "accept".equals(action) && p.size() > 2) {
                        BaseMissionHub hub = (BaseMissionHub) target;
                        String id = str(p.get(2), memoryMap);
                        if (hub.getOfferedMissions() != null) {
                            for (HubMission m : hub.getOfferedMissions()) {
                                if (m != null && id != null && id.equals(m.getMissionId()) && isHostOnly(m)) {
                                    blocked = true;
                                    blockedHub = hub;
                                    break;
                                }
                            }
                        }
                    } else if (target instanceof HubMission && "accept".equals(action)) {
                        blocked = isHostOnly(target);
                    }
                } else if ((CMD + "missions.BarCMD").equals(c)) {
                    if (p.size() > 1 && "accept".equals(str(p.get(0), memoryMap))) {
                        PortsideBarData data = PortsideBarData.getInstance();
                        if (data != null) {
                            HubMissionBarEventWrapper w = new BarCMD().getWrapperFor(str(p.get(1), memoryMap));
                            blocked = w != null && isHostOnly(w.getMission());
                            bar = blocked;
                        }
                    }
                }
            } catch (RuntimeException e) {
                // Fail closed for a guest when a mission-starting command cannot be inspected.
                log.warn("Multiplayer: story-guard could not inspect command=" + MissionScopeClassifier.clean(c)
                        + " error=" + e.getClass().getSimpleName());
                blocked = true;
            }
            if (blocked) {
                log.info("Multiplayer: story-guard blocked command=" + MissionScopeClassifier.clean(c));
                notifyBlocked(dialog);
                if (blockedHub != null && dialog != null && memoryMap != null) {
                    try {
                        filterHub(blockedHub);
                        blockedHub.listMissions(dialog, memoryMap, false);
                    } catch (RuntimeException e) {
                        log.warn("Multiplayer: story-guard could not return to mission list: " + e.getClass().getSimpleName());
                    }
                } else if (bar && dialog != null && memoryMap != null) {
                    try {
                        new BarCMD().execute(null, dialog, Arrays.asList(
                                new Misc.Token("returnFromEvent", Misc.TokenType.LITERAL),
                                new Misc.Token("false", Misc.TokenType.LITERAL)), memoryMap);
                    } catch (RuntimeException e) {
                        log.warn("Multiplayer: story-guard could not return to bar: " + e.getClass().getSimpleName());
                    }
                }
                return false;
            }
            // Filter before a hub displays its offers, including offers created earlier.
            if (isCall(c) && p.size() > 1) {
                try {
                    Object target = obj(p.get(0), memoryMap);
                    String action = str(p.get(1), memoryMap);
                    if (target instanceof BaseMissionHub
                            && ("listMissions".equals(action) || "returnToList".equals(action)
                                || "setMHOptionText".equals(action))) {
                        filterHub((BaseMissionHub) target);
                    }
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: story-guard could not filter mission offers: " + e.getClass().getSimpleName());
                }
            }
        }
        return true;
    }

    static void afterCommand(String command, List<Misc.Token> params,
                             InteractionDialogAPI dialog, Map<String, MemoryAPI> memoryMap) {
        if (!active() || !isCall(command) || params == null || params.size() < 2) return;
        try {
            Object target = obj(params.get(0), memoryMap);
            if (!(target instanceof BaseMissionHub)) return;
            BaseMissionHub hub = (BaseMissionHub) target;
            int removed = filterHub(hub);
            if (removed > 0 && dialog != null && dialog.getInteractionTarget() != null
                    && dialog.getInteractionTarget().getActivePerson() != null) {
                MemoryAPI pm = dialog.getInteractionTarget().getActivePerson().getMemoryWithoutUpdate();
                if (pm != null) {
                    List<HubMission> offered = hub.getOfferedMissions();
                    pm.set("$mh_count", Float.valueOf(offered == null ? 0 : offered.size()));
                    String blurb = offered == null || offered.isEmpty() || !(offered.get(0) instanceof BaseHubMission)
                            ? null : ((BaseHubMission) offered.get(0)).getBlurbText();
                    if (blurb == null) pm.unset("$mh_firstInlineBlurb");
                    else pm.set("$mh_firstInlineBlurb", blurb);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: story-guard could not filter mission offers: " + e.getClass().getSimpleName());
        }
    }

    static boolean isCall(String c) {
        return (CMD + "Call").equals(c) || (CMD + "CallEvent").equals(c);
    }

    static boolean isRelevant(String c) {
        return (CMD + "BeginMission").equals(c) || (CMD + "AcceptMission").equals(c)
                || isCall(c) || (CMD + "missions.BarCMD").equals(c);
    }

    private static int filterHub(BaseMissionHub hub) {
        List<HubMission> offered = hub.getOfferedMissions();
        if (offered == null) return 0;
        int removed = 0;
        for (HubMission m : new ArrayList<HubMission>(offered)) {
            if (m != null && isHostOnly(m)) {
                offered.remove(m);
                removed++;
                if (m instanceof BaseHubMission) {
                    try {
                        ((BaseHubMission) m).abort();
                    } catch (RuntimeException e) {
                        log.warn("Multiplayer: story-guard could not clean up hidden mission: " + e.getClass().getSimpleName());
                    }
                }
            }
        }
        return removed;
    }

    private static void notifyBlocked(InteractionDialogAPI dialog) {
        if (dialog != null && dialog.getTextPanel() != null) dialog.getTextPanel().addPara(NOTICE);
        SectorAPI sector = Global.getSector();
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        if (ui != null) ui.addMessage(NOTICE, Misc.getGrayColor());
    }

    private static boolean isHostOnly(Object mission) {
        if (!(mission instanceof IntelInfoPlugin)) return false;
        if (MissionScopeClassifier.classify(Global.getSector(), (IntelInfoPlugin) mission) == MissionScope.STORYLINE_GLOBAL) {
            return true;
        }
        return mission instanceof BaseHubMission && classIsHostOnly(mission.getClass());
    }

    private static boolean isHostOnlySpec(String id) {
        if (id == null || id.isEmpty()) return false;
        if (MissionScopeClassifier.isKnownStoryMission(id)) return true;
        SettingsAPI settings = Global.getSettings();
        if (settings == null) return false;
        PersonMissionSpec spec = settings.getMissionSpec(id);
        if (spec == null) return false;
        if (spec.getTags() != null && (spec.getTags().contains("Story") || spec.getTags().contains("story"))) return true;
        String name = spec.getPluginClass();
        if (name == null || name.isEmpty()) return false;
        ClassLoader loader = settings.getScriptClassLoader();
        if (loader == null) loader = StoryMissionGuard.class.getClassLoader();
        try {
            return classIsHostOnly(Class.forName(name, false, loader));
        } catch (ClassNotFoundException | LinkageError e) {
            log.warn("Multiplayer: story-guard mission class unavailable mission=" + MissionScopeClassifier.clean(id));
            return true;
        }
    }

    /** Reads the mission class hierarchy without creating a mission or changing campaign state. */
    private static boolean classIsHostOnly(Class<?> type) {
        Boolean cached = classCache.get(type);
        if (cached != null) return cached.booleanValue();
        boolean result = false;
        for (Class<?> c = type; c != null && c != BaseHubMission.class && BaseHubMission.class.isAssignableFrom(c);
                c = c.getSuperclass()) {
            if (declaresStory(c)) {
                result = true;
                break;
            }
        }
        if (classCache.size() >= 2048) classCache.clear();
        classCache.put(type, Boolean.valueOf(result));
        return result;
    }

    private static boolean declaresStory(Class<?> c) {
        String path = c.getName().replace('.', '/') + ".class";
        ClassLoader loader = c.getClassLoader();
        InputStream in = loader == null ? ClassLoader.getSystemResourceAsStream(path) : loader.getResourceAsStream(path);
        if (in != null) {
            try (DataInputStream d = new DataInputStream(in)) {
                if (d.readInt() != 0xCAFEBABE) return false;
                d.readUnsignedShort();
                d.readUnsignedShort();
                int count = d.readUnsignedShort();
                for (int i = 1; i < count; i++) {
                    int tag = d.readUnsignedByte();
                    switch (tag) {
                        case 1: {
                            String s = d.readUTF();
                            if ("setStoryMission".equals(s) || "setGlobalReference".equals(s)) return true;
                            break;
                        }
                        case 3: case 4: d.readInt(); break;
                        case 5: case 6: d.readLong(); i++; break;
                        case 7: case 8: case 16: case 19: case 20: d.readUnsignedShort(); break;
                        case 9: case 10: case 11: case 12: case 17: case 18: d.readInt(); break;
                        case 15: d.readUnsignedByte(); d.readUnsignedShort(); break;
                        default: return false;
                    }
                }
                return false;
            } catch (IOException e) {
                log.warn("Multiplayer: story-guard could not read mission class=" + c.getName());
                return true;
            }
        }
        // Scripts compiled by the game at runtime may only be available as source.
        SettingsAPI settings = Global.getSettings();
        if (settings != null) {
            String outer = c.getName();
            int dollar = outer.indexOf('$');
            if (dollar > 0) outer = outer.substring(0, dollar);
            try {
                String source = settings.loadText(outer.replace('.', '/') + ".java");
                return source != null && SOURCE_STORY.matcher(source).find();
            } catch (IOException | RuntimeException e) {
                log.debug("Multiplayer: story-guard no source for mission class=" + c.getName());
            }
        }
        return false;
    }

    private static String str(Misc.Token t, Map<String, MemoryAPI> mm) {
        if (t == null) return null;
        if (!t.isVariable()) return t.string;
        Object o = obj(t, mm);
        return o == null ? null : String.valueOf(o);
    }

    private static Object obj(Misc.Token t, Map<String, MemoryAPI> mm) {
        if (t == null || mm == null || !t.isVariable()) return null;
        String key = t.string;
        MemoryAPI mem = null;
        if (t.varMemoryKey != null) {
            mem = mm.get(t.varMemoryKey);
            key = t.varNameWithoutMemoryKeyIfKeyIsValid;
        }
        if (mem == null) {
            mem = mm.get(MemKeys.LOCAL);
            key = t.string;
        }
        Object value = mem == null ? null : mem.get(key);
        if (value == null && t.varMemoryKey == null) {
            MemoryAPI global = mm.get(MemKeys.GLOBAL);
            if (global != null && global != mem) value = global.get(t.string);
        }
        return value;
    }
}
