package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.SharedRadarProtocol;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SectorEntityToken.VisibilityLevel;
import com.fs.starfarer.api.impl.campaign.ids.Tags;

/**
 * Shared Radar: teammates share the sensor contacts and discoveries they make.
 *
 * About twice per second, each player sends the fleets and entities they can currently detect
 * in their own location, plus anomalies and derelicts they have discovered. Other players in
 * the same location show those contacts (sensor contact blip or full view) and mark those
 * discoveries as found. Mirrored brightness is re-applied every frame, because the game fades
 * out anything the local fleet cannot detect by itself.
 *
 * Only applied when the Host allows Shared Radar for the session and this player has not turned
 * their own Shared Radar off. Uses only public Starsector API calls and no fixed entity ids.
 */
public final class SharedRadarController {
    private static final Logger log = Global.getLogger(SharedRadarController.class);
    private static final SharedRadarController INSTANCE = new SharedRadarController();

    public static SharedRadarController get() { return INSTANCE; }

    private SharedRadarController() {}

    /** Remote sightings per sending player. */
    private static final class Remote {
        String loc = "";
        Map<String, Integer> contacts = new LinkedHashMap<String, Integer>();
        Set<String> discovered = new HashSet<String>();
        long receivedMs = 0L;
    }

    private final Map<String, Remote> remotes = new LinkedHashMap<String, Remote>();
    /** Entities whose brightness we are currently forcing, with the level we force. */
    private final Map<SectorEntityToken, Integer> forced = new HashMap<SectorEntityToken, Integer>();
    private long lastSentMs = 0L;
    private String lastSentPayload = "";
    private boolean wasActive = false;
    private int sentCount = 0;
    private int appliedDiscoveries = 0;

    /** True when Shared Radar is active for this player right now. */
    public static boolean isEffective(MultiplayerSession session) {
        if (session == null || !session.isLinked()) return false;
        return session.isSessionSharedRadar();
    }

    public int getSentCount() { return sentCount; }
    public int getAppliedDiscoveries() { return appliedDiscoveries; }

    /** 1.1.0 lifecycle (HIGH #9): Clears all sector-bound references and counters on game load. */
    public synchronized void reset() {
        remotes.clear();
        forced.clear();
        lastSentMs = 0L;
        lastSentPayload = "";
        wasActive = false;
        sentCount = 0;
        appliedDiscoveries = 0;
    }

    /** Canonical id used to match the same fleet/entity across players. */
    public static String canonicalId(SectorEntityToken e) {
        if (e == null) return "";
        String mirror = NpcMirrorController.mirrorIdOf(e);
        if (mirror != null && !mirror.isEmpty()) return mirror;
        String id = e.getId();
        return id == null ? "" : id;
    }

    public static int levelOf(VisibilityLevel v) {
        if (v == null) return SharedRadarProtocol.LEVEL_NONE;
        if (v == VisibilityLevel.SENSOR_CONTACT) return SharedRadarProtocol.LEVEL_CONTACT;
        if (v == VisibilityLevel.COMPOSITION_DETAILS) return SharedRadarProtocol.LEVEL_COMPOSITION;
        if (v == VisibilityLevel.COMPOSITION_AND_FACTION_DETAILS) return SharedRadarProtocol.LEVEL_FULL;
        return SharedRadarProtocol.LEVEL_NONE;
    }

    private static boolean isPartnerStandIn(SectorEntityToken e) {
        try {
            return e.getMemoryWithoutUpdate() != null
                    && e.getMemoryWithoutUpdate().contains(PartnerFleetController.PARTNER_FLAG);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private static boolean isHiddenLocalNpc(SectorEntityToken e) {
        try {
            return e.getMemoryWithoutUpdate() != null
                    && e.getMemoryWithoutUpdate().contains(NpcMirrorController.HIDDEN_FLAG);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** True for anomalies, derelicts and other entities that can be discovered. */
    static boolean isDiscoverableKind(SectorEntityToken e) {
        try {
            if (e instanceof CampaignFleetAPI) return false;
            if (e.isDiscoverable()) return true;
            if (e.hasDiscoveryXP()) return true;
            return e.hasTag(Tags.SALVAGEABLE) && !e.hasSensorProfile();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** Called every frame on the game thread. */
    public void advance(float amount, MultiplayerSession session) {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getPlayerFleet() == null) return;
        boolean linked = session != null && session.isLinked();
        if (!linked) {
            if (wasActive || !forced.isEmpty() || !remotes.isEmpty()) clearAll();
            wasActive = false;
            lastSentMs = 0L;
            lastSentPayload = "";
            return;
        }

        long now = System.currentTimeMillis();
        // Incoming sightings are always stored (cheap), applied only while effective.
        List<MultiplayerMessage> in = session.drainRadarUpdates();
        for (MultiplayerMessage m : in) {
            SharedRadarProtocol.Sightings s = SharedRadarProtocol.parse(m);
            String peer = s.peer.isEmpty() ? MultiplayerSession.HOST_PEER_ID : s.peer;
            Remote r = remotes.get(peer);
            if (r == null) {
                r = new Remote();
                remotes.put(peer, r);
            }
            r.loc = s.loc;
            r.contacts = s.contacts;
            r.discovered.addAll(s.discovered);
            r.receivedMs = now;
        }
        Iterator<Remote> it = remotes.values().iterator();
        while (it.hasNext()) {
            if (now - it.next().receivedMs > SharedRadarProtocol.REMOTE_EXPIRY_MS) it.remove();
        }

        // Share what we see regardless of our own opt-out, so teammates still benefit.
        try {
            sendLocalSightings(sector, session, now);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not share sensor contacts", e);
        }

        boolean active = isEffective(session);
        if (!active) {
            if (wasActive || !forced.isEmpty()) releaseForced();
            wasActive = false;
            return;
        }
        wasActive = true;
        try {
            applyRemote(sector, now);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not show shared sensor contacts", e);
        }
    }

    /** Pure: read-only Spectators receive shared radar but never send RADAR_CONTACTS to Host. */
    public static boolean shouldSendLocalSightings(MultiplayerSession session) {
        return session != null && session.isLinked()
                && SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator());
    }

    private void sendLocalSightings(SectorAPI sector, MultiplayerSession session, long now) {
        if (!shouldSendLocalSightings(session)) return;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        LocationAPI loc = pf.getContainingLocation();
        if (loc == null) return;
        String locId = LocalFleetState.locationId(loc);
        Map<String, Integer> contacts = new LinkedHashMap<String, Integer>();
        List<String> discovered = new ArrayList<String>();
        for (SectorEntityToken e : loc.getAllEntities()) {
            if (e == null || e == pf || !e.isAlive() || e.isExpired()) continue;
            if (isPartnerStandIn(e) || isHiddenLocalNpc(e)) continue;
            String id = canonicalId(e);
            if (id.isEmpty()) continue;
            // Skip anything we only show because a teammate sees it, so contacts do not echo forever.
            Integer own = forced.get(e);
            int lvl;
            try {
                lvl = levelOf(e.getVisibilityLevelToPlayerFleet());
            } catch (RuntimeException ex) {
                lvl = SharedRadarProtocol.LEVEL_NONE;
            }
            if (lvl > SharedRadarProtocol.LEVEL_NONE && own == null) {
                Integer prev = contacts.get(id);
                if (prev == null || lvl > prev.intValue()) contacts.put(id, Integer.valueOf(lvl));
            }
            if (isDiscoverableKind(e) && !e.isDiscoverable() && !e.hasSensorProfile()) discovered.add(id);
        }
        MultiplayerMessage m = SharedRadarProtocol.build(locId, contacts, discovered);
        String payload = m.get("loc", "") + "|" + m.get("c", "") + "|" + m.get("d", "");
        boolean changed = !payload.equals(lastSentPayload);
        if (!SharedRadarProtocol.shouldSend(now, lastSentMs, changed)) return;
        session.send(m);
        lastSentMs = now;
        lastSentPayload = payload;
        sentCount++;
    }

    private void applyRemote(SectorAPI sector, long now) {
        CampaignFleetAPI pf = sector.getPlayerFleet();
        LocationAPI loc = pf.getContainingLocation();
        if (loc == null) return;
        String locId = LocalFleetState.locationId(loc);

        Map<String, Integer> want = new HashMap<String, Integer>();
        Set<String> found = new HashSet<String>();
        for (Remote r : remotes.values()) {
            found.addAll(r.discovered);
            if (!locId.equals(r.loc)) continue;
            for (Map.Entry<String, Integer> c : r.contacts.entrySet()) {
                Integer prev = want.get(c.getKey());
                if (prev == null || c.getValue().intValue() > prev.intValue()) want.put(c.getKey(), c.getValue());
            }
        }

        Map<SectorEntityToken, Integer> next = new HashMap<SectorEntityToken, Integer>();
        for (SectorEntityToken e : loc.getAllEntities()) {
            if (e == null || e == pf || !e.isAlive()) continue;
            if (isPartnerStandIn(e)) continue;
            String id = canonicalId(e);
            if (id.isEmpty()) continue;
            // Discoveries: mark found anomalies/derelicts as discovered (same as the game does on discovery).
            if (found.contains(id) && !(e instanceof CampaignFleetAPI)) {
                try {
                    if (e.isDiscoverable() || e.hasSensorProfile()) {
                        e.setDiscoverable(null);
                        e.setSensorProfile(null);
                        appliedDiscoveries++;
                    }
                } catch (RuntimeException ignored) {}
            }
            Integer lvl = want.get(id);
            if (lvl == null) continue;
            int local;
            try {
                local = levelOf(e.getVisibilityLevelToPlayerFleet());
            } catch (RuntimeException ex) {
                local = SharedRadarProtocol.LEVEL_NONE;
            }
            // Only raise what the local player cannot already see at least as well.
            // A contact we already force stays forced while any teammate still sees it: our own
            // detected-range boost makes the game report it as fully visible locally on the next tick.
            if (!shouldKeepShared(lvl.intValue(), local, forced.containsKey(e))) continue;
            next.put(e, lvl);
        }

        // Release entities no longer shared.
        for (SectorEntityToken e : new ArrayList<SectorEntityToken>(forced.keySet())) {
            if (!next.containsKey(e)) {
                forced.remove(e);
                fadeBackIfUnseen(e);
                log.info("Multiplayer: shared radar stopped showing " + canonicalId(e) + " (no teammate sees it now)");
            }
        }
        for (SectorEntityToken e : next.keySet()) {
            if (!forced.containsKey(e)) {
                log.info("Multiplayer: shared radar showing " + canonicalId(e) + " from a teammate's sensors");
            }
        }
        for (Map.Entry<SectorEntityToken, Integer> en : next.entrySet()) {
            forceBrightness(en.getKey(), en.getValue().intValue());
        }
        forced.clear();
        forced.putAll(next);
    }

    /**
     * Pure: keep/raise a shared contact? Start only if the teammate sees it better than we do locally;
     * once forced, keep it while any teammate still reports it (remoteLevel is only passed when wanted).
     */
    public static boolean shouldKeepShared(int remoteLevel, int localLevel, boolean alreadyForced) {
        if (remoteLevel <= SharedRadarProtocol.LEVEL_NONE) return false;
        if (alreadyForced) return true;
        return remoteLevel > localLevel;
    }

    private static final String SHARED_VIS_MOD = "mp_shared_radar_vis";

    /** Re-applies forced brightness & promotes full VisibilityLevel (called every frame). */
    static void forceBrightness(SectorEntityToken e, int level) {
        try {
            if (level >= SharedRadarProtocol.LEVEL_COMPOSITION) {
                e.forceSensorFaderBrightness(1f);
                e.forceSensorContactFaderBrightness(1f);
                if (e instanceof CampaignFleetAPI) {
                    ((CampaignFleetAPI) e).getStats().getDetectedRangeMod().modifyFlat(SHARED_VIS_MOD, 100000f);
                }
            } else if (level == SharedRadarProtocol.LEVEL_CONTACT) {
                // Sensor contact: show the contact blip, keep the ship itself hidden.
                e.forceSensorFaderBrightness(0f);
                e.forceSensorContactFaderBrightness(1f);
                if (e instanceof CampaignFleetAPI) {
                    ((CampaignFleetAPI) e).getStats().getDetectedRangeMod().unmodify(SHARED_VIS_MOD);
                }
            }
        } catch (RuntimeException ignored) {}
    }

    private static void fadeBackIfUnseen(SectorEntityToken e) {
        try {
            if (e instanceof CampaignFleetAPI) {
                ((CampaignFleetAPI) e).getStats().getDetectedRangeMod().unmodify(SHARED_VIS_MOD);
            }
            int local = levelOf(e.getVisibilityLevelToPlayerFleet());
            if (local < SharedRadarProtocol.LEVEL_COMPOSITION) e.forceSensorFaderBrightness(0f);
            if (local == SharedRadarProtocol.LEVEL_NONE) e.forceSensorContactFaderBrightness(0f);
        } catch (RuntimeException ignored) {}
    }

    private void releaseForced() {
        for (SectorEntityToken e : new ArrayList<SectorEntityToken>(forced.keySet())) fadeBackIfUnseen(e);
        forced.clear();
    }

    private void clearAll() {
        releaseForced();
        remotes.clear();
    }

    /** Number of entities currently shown thanks to teammates (diagnostics / tests). */
    public int getMirroredContactCount() { return forced.size(); }

    /** Diagnostics for tests: brightness of the entity with this canonical id in the player's location. */
    public static float[] brightnessOf(String canonical) {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getPlayerFleet() == null) return null;
        LocationAPI loc = sector.getPlayerFleet().getContainingLocation();
        if (loc == null) return null;
        for (SectorEntityToken e : loc.getAllEntities()) {
            if (canonical.equals(canonicalId(e))) {
                return new float[] {e.getSensorFaderBrightness(), e.getSensorContactFaderBrightness()};
            }
        }
        return null;
    }
}
