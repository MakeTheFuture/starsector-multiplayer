package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.makethefuture.multiplayer.net.NpcMirrorProtocol;
import com.makethefuture.multiplayer.net.Phase2Protocol;
import com.makethefuture.multiplayer.net.RegionAuthorityModel;
import com.makethefuture.multiplayer.net.NpcMirrorProtocol.NpcRoster;
import com.makethefuture.multiplayer.net.NpcMirrorProtocol.NpcState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;

/**
 * Phase 1: read-only NPC fleet mirroring (0.1.5).
 *
 * Commander (authoritative): about 5 times per second, sends the NPC fleets in its own location
 * and in the Officer's location (when different) as NPC_SNAPSHOT, plus NPC_ROSTER when a fleet
 * appears or its ships change.
 *
 * Officer: while linked, hides and freezes its own local NPC fleets in the locations the Commander
 * is mirroring (never despawns or removes them, because that would break trade routes and quests),
 * and shows read-only copies ("mirrors") of the Commander's NPC fleets in its current location.
 * Mirrors cannot be fought yet: they are frozen and ignored by other fleets.
 *
 * Save hygiene: mirrors are removed and hidden local NPCs restored before every save, on load,
 * and when the link ends. Nothing co-op related is ever written into a save.
 */
public final class NpcMirrorController {
    private static final Logger log = Global.getLogger(NpcMirrorController.class);

    public static final String MIRROR_FLAG = "$multiplayerNpcMirror";
    /** 0.4.0: marks an Officer quest/mission fleet mirrored onto the Commander's map. */
    public static final String QUEST_MIRROR_FLAG = "$multiplayerQuestNpcMirror";
    public static final String HIDDEN_FLAG = "$multiplayerHiddenLocalNpc";
    /** Previous setHidden / setDoNotAdvanceAI values, restored exactly when unhiding. */
    public static final String PREV_HIDDEN = "$multiplayerHiddenLocalNpcPrevHidden";
    public static final String PREV_NO_AI = "$multiplayerHiddenLocalNpcPrevNoAI";

    public static final long SNAPSHOT_INTERVAL_MS = 200; // 5 Hz
    /** Mirrors are drawn this far behind real time so there are two snapshots to blend between. */
    private static final float INTERP_DELAY_MS = 250f;
    private static final float SNAP_DISTANCE = 3000f;
    /** Pause between retries when a mirror could not be created. */
    private static final long SPAWN_RETRY_MS = 5000;
    /** 0.9.0: NPC fleet IDs currently held in dialogue by any player (id -> expiry ms). */
    /** Per-fleet, per-peer hold expiry map (fleetId -> (peerId -> expiresAtMs)) so N players holding the same NPC never prematurely release each other. */
    private final Map<String, Map<String, Long>> dialogueHeldFleets = new HashMap<String, Map<String, Long>>();
    private String localHeldNpcId = "";
    private long lastHoldHeartbeatMs = 0L;

    // ---------------- Commander state
    private long lastSnapshotMs = 0;
    private long seq = 0;
    private int seenWorldAuthSerial = -1;
    /** Locations mirrored in the previous send (to send NPC_CLEAR when one stops). */
    private final Set<String> mirroredLocs = new HashSet<String>();
    /** Last roster signature sent, per location and fleet id. */
    private final Map<String, Map<String, String>> sentRosters = new HashMap<String, Map<String, String>>();
    private String lastCommanderSummary = null;
    /** Rosters are sent again this often, so an Officer that saved or reloaded gets the ships back. */
    public static final long ROSTER_REFRESH_MS = 3000;
    private long lastRosterRefreshMs = 0;

    // ---------------- Officer state
    private final Map<String, ReceivedLocation> received = new HashMap<String, ReceivedLocation>();
    private RegionAuthorityModel.EpochTracker npcEpochTracker =
            new RegionAuthorityModel.EpochTracker();
    private final Map<String, Mirror> mirrors = new LinkedHashMap<String, Mirror>();
    private final Map<String, Long> spawnFailedAt = new HashMap<String, Long>();
    private String lastOfficerSummary = null;
    private boolean officerActive = false;
    private final Set<String> activeEncounterSkipLoggedIds = new HashSet<String>();

    // ---------------- 0.4.0: Officer -> Commander quest fleet mirroring
    private long lastQuestSnapshotMs = 0;
    private long questSeq = 0;
    private long lastQuestRosterRefreshMs = 0;
    private String officerQuestLoc = null;
    private final Map<String, String> sentQuestRosters = new HashMap<String, String>();
    private final Map<String, ReceivedLocation> receivedQuests = new HashMap<String, ReceivedLocation>();
    private final Map<String, Mirror> questMirrors = new LinkedHashMap<String, Mirror>();
    private final Map<String, Long> questSpawnFailedAt = new HashMap<String, Long>();

    private boolean saving = false;
    /** Location id for which this client holds the current authoritative NPC set with real rosters ("" if not ready). */
    private volatile String npcReadyLocId = "";
    /** Latched continuity: once fully ready for (loc, epoch) while mirroring, stays true across transient acceptAnySeq/new-fleet flaps until loc/epoch changes or mirroring stops. */
    private String continuousLocId = "";
    private int continuousEpoch = -1;

    private static NpcMirrorController instance;

    /**
     * The single controller shared by the campaign loop and the combat plugin, so mirroring
     * keeps its state when a battle starts or ends.
     */
    public static synchronized NpcMirrorController get() {
        if (instance == null) instance = new NpcMirrorController();
        return instance;
    }

    /** Sender-timestamp timeline shared by all mirrored NPC samples. */
    private final CampaignMotionInterpolator timeline = new CampaignMotionInterpolator();
    /** Separate timeline for quest fleets mirrored from other players (their own sender clocks). */
    private final Map<String, CampaignMotionInterpolator> questTimelines = new HashMap<String, CampaignMotionInterpolator>();

    /** Timeline for quest fleets sent by one peer, so different senders' clocks never mix. */
    CampaignMotionInterpolator questTimelineFor(String peer) {
        String k = peer == null || peer.isEmpty() ? "_" : peer;
        CampaignMotionInterpolator t = questTimelines.get(k);
        if (t == null) { t = new CampaignMotionInterpolator(); questTimelines.put(k, t); }
        return t;
    }

    /** Paused broadcaster keepalive cadence (~1 Hz) to save bandwidth while keeping late-joiners synced. */
    public static final long PAUSED_SNAPSHOT_INTERVAL_MS = 1000L;
    private boolean lastBroadcastPaused = false;

    private static final class Sample {
        final long at;
        final float x, y, vx, vy, facing;
        final boolean paused;
        Sample(long at, float x, float y, float vx, float vy, float facing, boolean paused) {
            this.at = at; this.x = x; this.y = y; this.vx = vx; this.vy = vy; this.facing = facing;
            this.paused = paused;
        }
    }

    private static final class ReceivedLocation {
        long seq = -1;
        int epoch = 0;
        boolean acceptAnySeq = false;
        boolean paused = false;
        Map<String, NpcState> latest = new LinkedHashMap<String, NpcState>();
        final Map<String, List<Sample>> samples = new HashMap<String, List<Sample>>();
        final Map<String, NpcRoster> rosters = new HashMap<String, NpcRoster>();
        /** Quest fleets: peer that sent each fleet's latest snapshot. */
        final Map<String, String> senderByFleet = new HashMap<String, String>();
    }

    private static final class Mirror {
        final String id;
        final String loc;
        CampaignFleetAPI fleet;
        String appliedRoster = null;
        /** True only once a real non-placeholder roster has been applied to this mirror. */
        boolean hasRealRoster = false;
        Mirror(String id, String loc) { this.id = id; this.loc = loc; }
    }

    /** Location id for which this client holds the current authoritative NPC set with real rosters ("" if not ready). */
    public String getNpcReadyLocationId() {
        return npcReadyLocId;
    }

    /** True when this client holds the current authoritative NPC set with real rosters for {@code locId}. */
    public boolean isLocationNpcReady(String locId) {
        return locId != null && !locId.isEmpty() && locId.equals(npcReadyLocId);
    }

    /** True when continuity has been latched for {@code locId} during the preceding Officer mirroring session. */
    boolean isLocationContinuous(String locId) {
        return locId != null && !locId.isEmpty() && locId.equals(continuousLocId);
    }

    private void clearContinuityLatch() {
        continuousLocId = "";
        continuousEpoch = -1;
    }

    /**
     * Updates the latched continuity state for Officer mirroring of {@code locId} at {@code regionEpoch}.
     * Clears whenever location or region epoch changes; latches true once {@code nowReady} is true and
     * remains latched across transient acceptAnySeq or late single-fleet roster flaps for the same (loc, epoch).
     */
    void updateContinuityLatch(String locId, int regionEpoch, boolean nowReady) {
        if (locId == null || locId.isEmpty()) {
            clearContinuityLatch();
            return;
        }
        if (!locId.equals(continuousLocId) || (regionEpoch > 0 && continuousEpoch > 0 && regionEpoch != continuousEpoch)) {
            clearContinuityLatch();
        }
        if (nowReady) {
            continuousLocId = locId;
            continuousEpoch = regionEpoch;
        }
    }

    /** Pure: true iff a mirror has a live fleet and a real (non-placeholder) applied roster. */
    private static boolean isPromotableMirror(Mirror mi) {
        if (mi == null || mi.fleet == null || !mi.hasRealRoster || mi.appliedRoster == null) return false;
        CampaignFleetAPI f = mi.fleet;
        return f.isAlive() && !f.isDespawning() && f.getContainingLocation() != null;
    }

    /** Pure: true iff the received snapshot's region epoch is current for the active region authority. */
    public static boolean isSnapshotEpochCurrent(int snapshotEpoch, int expectedEpoch) {
        return expectedEpoch <= 0 || snapshotEpoch >= expectedEpoch;
    }

    /**
     * Pure: true iff this client has received a current snapshot from the region authority and
     * every fleet in that snapshot has its roster resolved (applied mirror, active local encounter,
     * in-battle mirror, or failed spawn).
     */
    public static boolean isNpcSetReady(boolean hasCurrentSnapshot, Set<String> snapshotFleetIds,
                                        Set<String> rosteredMirrorIds, Set<String> activeLocalIds) {
        if (!hasCurrentSnapshot) return false;
        if (snapshotFleetIds == null || snapshotFleetIds.isEmpty()) return true;
        for (String id : snapshotFleetIds) {
            if (id == null || id.isEmpty()) continue;
            if (activeLocalIds != null && activeLocalIds.contains(id)) continue;
            if (rosteredMirrorIds == null || !rosteredMirrorIds.contains(id)) return false;
        }
        return true;
    }

    // ====================================================================== main loop

    /** Called every frame on the game thread (campaign loop and combat plugin). */
    public void advance() {
        advance(null);
    }

    /** officerLoc: location id the Officer last reported, or null if unknown. */
    public void advance(String officerLoc) {
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        boolean linked = session.isLinked();
        String role = session.getActiveRole();

        if (!linked) {
            session.drainNpcUpdates();
            session.drainQuestNpcUpdates();
            if (officerActive || !mirrors.isEmpty()) cleanupOfficer(sector, "link ended");
            cleanupCommanderQuests("link ended");
            resetCommander();
            resetOfficerQuestSender();
            npcReadyLocId = "";
            clearContinuityLatch();
            return;
        }
        if (saving) return;

        int authSerial = session.getWorldAuthSerial();
        if (authSerial != seenWorldAuthSerial) {
            seenWorldAuthSerial = authSerial;
            // 0.10.1: keep the current mirrored fleets on screen. The new authority may restart its
            // snapshot numbering, so accept its first snapshot even if its number is lower.
            for (ReceivedLocation rl : received.values()) rl.acceptAnySeq = true;
            for (ReceivedLocation rl : receivedQuests.values()) rl.acceptAnySeq = true;
            log.info("Multiplayer: world authority changed; keeping " + mirrors.size()
                    + " mirrored NPC fleets until the new authority's first NPC update arrives");
        }

        CampaignFleetAPI myPf = sector.getPlayerFleet();
        String myLocId = (myPf != null && myPf.getContainingLocation() != null)
                ? LocalFleetState.locationId(myPf.getContainingLocation()) : "";
        boolean localRegionAuth = session.isRegionAuthorityForLocation(myLocId);

        updateLocalNpcDialogueHold(sector, session);
        if (localRegionAuth) {
            handleDialogueHoldMessages(session.drainNpcUpdates());
            if (officerActive || !mirrors.isEmpty()) promoteMirrorsForHandoff(sector, myLocId);
            npcReadyLocId = myLocId;
            resetOfficerQuestSender();
            commanderAdvance(sector, officerLoc);
            if (MultiplayerConfig.ROLE_COMMANDER.equals(role)) commanderQuestAdvance(sector, session);
        } else {
            session.drainQuestNpcUpdates();
            cleanupCommanderQuests("region authority changed");
            resetCommander();
            officerAdvance(sector, session);
        }
        applyNpcDialogueHolds(sector);
    }

    // ====================================================================== Commander

    private static boolean isSectorEffectivelyPaused(SectorAPI sector) {
        if (sector == null) return false;
        if (sector.isPaused()) return true;
        try {
            com.fs.starfarer.api.campaign.CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null && (ui.isShowingMenu() || ui.isShowingDialog())) return true;
        } catch (RuntimeException e) {
            MpTestMode.onCaughtError("NpcMirrorController.isSectorEffectivelyPaused", e);
            log.warn("Multiplayer: pause state check failed", e);
        }
        return false;
    }

    /** True when the latest snapshot received for {@code locationId} was stamped paused by its region authority. */
    public boolean isLocationPaused(String locationId) {
        if (locationId == null || locationId.isEmpty()) return false;
        ReceivedLocation rl = received.get(locationId);
        return rl != null && rl.paused;
    }

    private void commanderAdvance(SectorAPI sector, String officerLoc) {
        long now = System.currentTimeMillis();
        boolean paused = isSectorEffectivelyPaused(sector);
        if (!NpcMirrorProtocol.shouldBroadcastSnapshot(lastSnapshotMs, now, paused, lastBroadcastPaused,
                SNAPSHOT_INTERVAL_MS, PAUSED_SNAPSHOT_INTERVAL_MS)) {
            return;
        }
        lastSnapshotMs = now;
        lastBroadcastPaused = paused;
        seq++;
        boolean refreshRosters = now - lastRosterRefreshMs >= ROSTER_REFRESH_MS;
        if (refreshRosters) lastRosterRefreshMs = now;

        // Locations to mirror: the Commander's own location, plus the Officer's location if different.
        LinkedHashMap<String, LocationAPI> locs = new LinkedHashMap<String, LocationAPI>();
        CampaignFleetAPI pf = sector.getPlayerFleet();
        LocationAPI own = pf == null ? null : pf.getContainingLocation();
        if (own != null) locs.put(LocalFleetState.locationId(own), own);
        if (officerLoc != null && !officerLoc.isEmpty() && !locs.containsKey(officerLoc)) {
            LocationAPI ol = PartnerFleetController.resolveLocation(sector, officerLoc);
            if (ol != null) locs.put(officerLoc, ol);
        }
        for (String peerLoc : MultiplayerSession.get().getRemotePeerLocationIds()) {
            if (peerLoc != null && !peerLoc.isEmpty() && !locs.containsKey(peerLoc)) {
                LocationAPI pl = PartnerFleetController.resolveLocation(sector, peerLoc);
                if (pl != null) locs.put(peerLoc, pl);
            }
        }

        MultiplayerSession sess = MultiplayerSession.get();
        for (String id : new ArrayList<String>(locs.keySet())) {
            if (!sess.isRegionAuthorityForLocation(id)) locs.remove(id);
        }

        // Locations no longer mirrored: tell the Officer to drop them.
        for (String old : new ArrayList<String>(mirroredLocs)) {
            if (!locs.containsKey(old)) {
                // Another authority now owns this location; its mirrors must remain.
                if (sess.isRegionAuthorityForLocation(old)) {
                    MultiplayerMessage clear = NpcMirrorProtocol.clearMessage(old);
                    String clearReg = CustomEntitySyncController.regionIdForSnapshot(old);
                    if (!clearReg.isEmpty()) clear.put("reg", clearReg).put("ep", sess.getRegionEpoch(clearReg));
                    sess.send(clear);
                }
                mirroredLocs.remove(old);
                sentRosters.remove(old);
            }
        }

        StringBuilder summary = new StringBuilder();
        for (Map.Entry<String, LocationAPI> e : locs.entrySet()) {
            String locId = e.getKey();
            LocationAPI loc = e.getValue();
            mirroredLocs.add(locId);
            Map<String, String> sent = sentRosters.get(locId);
            if (sent == null) {
                sent = new HashMap<String, String>();
                sentRosters.put(locId, sent);
            }
            List<NpcState> states = new ArrayList<NpcState>();
            Set<String> present = new HashSet<String>();
            int stations = 0;
            for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                if (isStation(f)) { stations++; continue; }
                if (!isMirrorCandidate(f)) continue;
                String id = f.getId();
                if (id == null || id.isEmpty()) continue;
                Vector2f p = f.getLocation();
                Vector2f v = f.getVelocity();
                float[] ev = NpcMirrorProtocol.effectiveVelocity(v == null ? 0f : v.x, v == null ? 0f : v.y, paused);
                states.add(new NpcState(id, p == null ? 0f : p.x, p == null ? 0f : p.y,
                        ev[0], ev[1], f.getFacing(), f.isTransponderOn(),
                        capturePosture(f, sector.getPlayerFleet())));
                present.add(id);
                NpcRoster r = captureRoster(f, locId);
                String sig = r.signature();
                if (refreshRosters || !sig.equals(sent.get(id))) {
                    sent.put(id, sig);
                    MultiplayerSession.get().send(NpcMirrorProtocol.rosterMessage(r));
                }
            }
            sent.keySet().retainAll(present);
            String regId = CustomEntitySyncController.regionIdForSnapshot(locId);
            int ep = sess.getRegionEpoch(regId);
            MultiplayerMessage snapMsg = NpcMirrorProtocol.snapshotMessage(locId, seq, states, paused);
            if (!regId.isEmpty()) snapMsg.put("reg", regId).put("ep", ep);
            sess.send(snapMsg);
            if (summary.length() > 0) summary.append("; ");
            summary.append(locationName(loc)).append(": ").append(states.size()).append(" NPC fleets shared, ")
                   .append(stations).append(" stations left alone");
        }
        String s = summary.toString();
        if (!s.equals(lastCommanderSummary)) {
            lastCommanderSummary = s;
            log.info("Multiplayer: NPC sharing (Commander) - " + s);
        }
    }

    private void resetCommander() {
        if (mirroredLocs.isEmpty() && sentRosters.isEmpty() && lastCommanderSummary == null) return;
        mirroredLocs.clear();
        sentRosters.clear();
        lastCommanderSummary = null;
    }

    static NpcRoster captureRoster(CampaignFleetAPI f, String locId) {
        NpcRoster r = new NpcRoster();
        r.id = f.getId();
        r.loc = locId;
        r.name = f.getName() == null ? "" : f.getName();
        try {
            if (f.getFaction() != null && f.getFaction().getId() != null) r.faction = f.getFaction().getId();
        } catch (RuntimeException e) {
            r.faction = "";
        }
        try {
            // Far-away fleets can be stubs without ships; fill them in so the Officer sees real hulls.
            if (!f.isInflated()) f.inflateIfNeeded();
        } catch (RuntimeException e) {
            // keep going with whatever ships are there
        }
        FleetDataAPI fd = f.getFleetData();
        if (fd == null) return r;
        List<FleetMemberAPI> members = fd.getMembersListCopy();
        if (members == null) return r;
        FleetMemberAPI flag = f.getFlagship();
        for (FleetMemberAPI m : members) {
            if (m == null || m.isFighterWing()) continue;
            if (r.hulls.size() >= NpcMirrorProtocol.MAX_NPC_SHIPS) break;
            if (m == flag) r.flagship = r.hulls.size();
            r.hulls.add(hullIdOf(m));
            r.variants.add(variantKeyOf(m));
        }
        return r;
    }

    static String hullIdOf(FleetMemberAPI m) {
        String hull = null;
        try {
            ShipHullSpecAPI spec = m.getHullSpec();
            if (spec != null) {
                hull = spec.getBaseHullId();
                if (hull == null || hull.trim().isEmpty()) hull = spec.getHullId();
            }
        } catch (RuntimeException e) {
            hull = null;
        }
        if (hull == null || hull.trim().isEmpty()) hull = m.getHullId();
        if (hull == null || hull.trim().isEmpty() || hull.indexOf(',') >= 0) return MultiplayerProtocol.PLACEHOLDER_HULL;
        return hull.trim();
    }

    /** 0.3.0: stock variant id of a ship, or "h:" + base hull if the variant is generated/custom. */
    static String variantKeyOf(FleetMemberAPI m) {
        String v = null;
        boolean stock = false;
        try {
            ShipVariantAPI var = m.getVariant();
            if (var != null) {
                v = var.getHullVariantId();
                stock = var.isStockVariant();
            }
        } catch (RuntimeException e) {
            stock = false;
        }
        if (stock && v != null && !variantExists(v)) stock = false;
        return com.makethefuture.multiplayer.net.Phase2Protocol.shipKey(v, stock, hullIdOf(m));
    }

    static boolean variantExists(String id) {
        try {
            return id != null && !id.isEmpty() && Global.getSettings().doesVariantExist(id);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ====================================================================== Officer

    /** Messages received from the Commander, in order. */
    public void receive(List<MultiplayerMessage> msgs) {
        long now = System.currentTimeMillis();
        for (MultiplayerMessage m : msgs) {
            String loc = m.get("loc", "");
            if (loc.isEmpty()) continue;
            if ((m.is(NpcMirrorProtocol.NPC_SNAPSHOT) || m.is(NpcMirrorProtocol.NPC_CLEAR))
                    && !CustomEntitySyncController.acceptEntitySnapshotRegion(loc, m.get("reg", ""), m.getInt("ep", 0),
                            npcEpochTracker, MultiplayerSession.get().getRegionSnapshot())) {
                continue;
            }
            if (m.is(NpcMirrorProtocol.NPC_SNAPSHOT)) {
                ReceivedLocation rl = received.get(loc);
                if (rl == null) {
                    rl = new ReceivedLocation();
                    received.put(loc, rl);
                }
                long s = m.getLong("seq", 0);
                if (s < rl.seq && !rl.acceptAnySeq) continue; // old snapshot
                rl.acceptAnySeq = false;
                rl.seq = s;
                rl.epoch = m.getInt("ep", 0);
                boolean snapPaused = NpcMirrorProtocol.isSnapshotPaused(m);
                rl.paused = snapPaused;
                rl.latest = NpcMirrorProtocol.statesById(NpcMirrorProtocol.decodeStates(m.get("f", "")));
                // Sender "t" timeline: bursty arrival times must not distort the blend.
                long snapAt = timeline.stamp(m.getLong("t", 0L), now);
                for (Map.Entry<String, NpcState> e : rl.latest.entrySet()) {
                    List<Sample> list = rl.samples.get(e.getKey());
                    if (list == null) {
                        list = new ArrayList<Sample>();
                        rl.samples.put(e.getKey(), list);
                    }
                    NpcState st = e.getValue();
                    long at = snapAt;
                    if (!list.isEmpty() && at <= list.get(list.size() - 1).at) {
                        if (at < list.get(list.size() - 1).at - 2000L) list.clear();
                        else continue;
                    }
                    list.add(new Sample(at, st.x, st.y, st.vx, st.vy, st.facing, snapPaused));
                    while (list.size() > 20) list.remove(0);
                }
                rl.samples.keySet().retainAll(rl.latest.keySet());
                rl.rosters.keySet().retainAll(rl.latest.keySet());
            } else if (m.is(NpcMirrorProtocol.NPC_ROSTER)) {
                ReceivedLocation rl = received.get(loc);
                if (rl == null) {
                    rl = new ReceivedLocation();
                    received.put(loc, rl);
                }
                NpcRoster r = NpcMirrorProtocol.rosterFromMessage(m);
                if (!r.id.isEmpty()) rl.rosters.put(r.id, r);
            } else if (m.is(NpcMirrorProtocol.NPC_CLEAR)) {
                received.remove(loc);
            }
        }
    }

    private void officerAdvance(SectorAPI sector, MultiplayerSession session) {
        List<MultiplayerMessage> npcMsgs = session.drainNpcUpdates();
        handleDialogueHoldMessages(npcMsgs);
        receive(npcMsgs);
        officerActive = true;

        CampaignFleetAPI pf = sector.getPlayerFleet();
        LocationAPI here = pf == null ? null : pf.getContainingLocation();
        String hereId = here == null ? "" : LocalFleetState.locationId(here);
        ReceivedLocation rl = received.get(hereId);
        // Covered only once a snapshot for this location has arrived (a roster alone is not enough).
        boolean covered = rl != null && rl.seq >= 0;

        // Hide local NPCs only where the Commander is sending its own NPCs; restore everywhere else.
        // Never hide a local NPC fleet that is actively in a battle or is the target of the open interaction dialog.
        int hidden = 0;
        int keptQuests = 0;
        int keptActive = 0;
        Set<String> keptActiveLocalIds = new HashSet<String>();
        for (LocationAPI loc : allLocations(sector)) {
            boolean hideHere = covered && loc == here;
            for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                MemoryAPI mem = f.getMemoryWithoutUpdate();
                boolean activeEncounter = hideHere && isHideCandidate(f) && isInActiveBattleOrEncounter(sector, f);
                if (mem.contains(HIDDEN_FLAG)) {
                    if (hideHere && isHideCandidate(f) && !activeEncounter) { hidden++; continue; }
                    unhide(f);
                    if (activeEncounter) {
                        keptActive++;
                        recordActiveEncounterSkip(f, keptActiveLocalIds);
                    }
                    continue;
                }
                if (!hideHere || !isHideCandidate(f)) continue;
                if (isMissionImportant(f)) { keptQuests++; continue; }
                if (activeEncounter) {
                    keptActive++;
                    recordActiveEncounterSkip(f, keptActiveLocalIds);
                    continue;
                }
                hide(f);
                hidden++;
            }
        }
        activeEncounterSkipLoggedIds.retainAll(keptActiveLocalIds);

        int shown = 0;
        if (covered && here != null) {
            // Remove mirrors that left this location, despawned on the Commander, belong elsewhere,
            // or duplicate a local fleet currently kept visible for an active battle/encounter.
            for (String key : new ArrayList<String>(mirrors.keySet())) {
                Mirror mi = mirrors.get(key);
                if (inBattle(mi)) continue; // being fought right now: leave it alone
                if (!hereId.equals(mi.loc) || !rl.latest.containsKey(mi.id) || keptActiveLocalIds.contains(mi.id)) {
                    removeMirror(mi);
                    mirrors.remove(key);
                }
            }
            float frameDt = nextFrameDt();
            for (Map.Entry<String, NpcState> e : rl.latest.entrySet()) {
                String id = e.getKey();
                String key = hereId + "/" + id;
                Mirror mi = mirrors.get(key);
                if (inBattle(mi)) { shown++; continue; } // being fought right now: leave it alone
                if (keptActiveLocalIds.contains(id)) continue; // avoid duplicating local fleet in active encounter
                if (mi != null && (mi.fleet == null || !mi.fleet.isAlive() || mi.fleet.isDespawning()
                        || mi.fleet.getContainingLocation() != here)) {
                    removeMirror(mi);
                    mirrors.remove(key);
                    mi = null;
                }
                if (mi == null) {
                    Long failed = spawnFailedAt.get(key);
                    if (failed != null && System.currentTimeMillis() - failed.longValue() < SPAWN_RETRY_MS) continue;
                    mi = spawnMirror(sector, here, hereId, id, e.getValue(), rl.rosters.get(id));
                    if (mi == null) {
                        spawnFailedAt.put(key, Long.valueOf(System.currentTimeMillis()));
                        continue;
                    }
                    spawnFailedAt.remove(key);
                    mirrors.put(key, mi);
                }
                applyRoster(mi, rl.rosters.get(id));
                NpcState st = e.getValue();
                if (mi.fleet.isTransponderOn() != st.transponder) mi.fleet.setTransponderOn(st.transponder);
                applyPosture(mi.fleet, sector.getPlayerFleet(), st.posture);
                interpolate(mi.fleet, rl.samples.get(id), st, frameDt, timeline, rl.paused, isSectorEffectivelyPaused(sector));
                shown++;
            }
        } else {
            removeAllMirrors();
        }

        String hereRegId = (hereId != null && !hereId.isEmpty())
                ? CustomEntitySyncController.regionIdForSnapshot(hereId) : "";
        int expectedEpoch = (hereRegId != null && !hereRegId.isEmpty()) ? session.getRegionEpoch(hereRegId) : 0;
        boolean readyNow = false;
        if (covered && here != null && !hereId.isEmpty() && !rl.acceptAnySeq
                && isSnapshotEpochCurrent(rl.epoch, expectedEpoch)) {
            Set<String> resolvedIds = new HashSet<String>();
            for (String id : rl.latest.keySet()) {
                String key = hereId + "/" + id;
                Mirror mi = mirrors.get(key);
                if ((mi != null && (mi.appliedRoster != null || inBattle(mi)))
                        || spawnFailedAt.containsKey(key)) {
                    resolvedIds.add(id);
                }
            }
            readyNow = isNpcSetReady(true, rl.latest.keySet(), resolvedIds, keptActiveLocalIds);
        }
        npcReadyLocId = readyNow ? hereId : "";
        updateContinuityLatch(hereId, expectedEpoch, readyNow);

        officerSendQuestFleets(session, here, hereId);

        String summary = (here == null ? "?" : locationName(here)) + ": " + hidden + " local NPC fleets hidden, "
                + keptQuests + " local quest fleets kept"
                + (keptActive > 0 ? ", " + keptActive + " active-encounter local fleets kept" : "")
                + ", " + shown + " Commander NPC fleets shown"
                + (covered ? "" : " (waiting for the Commander's NPC update for this location)");
        if (!summary.equals(lastOfficerSummary)) {
            lastOfficerSummary = summary;
            log.info("Multiplayer: NPC mirroring (Officer) - " + summary);
        }
    }

    /** True while the Officer is in a battle with this shown fleet. */
    static boolean inBattle(Mirror mi) {
        if (mi == null || mi.fleet == null) return false;
        try {
            return mi.fleet.getBattle() != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * True while a local NPC fleet is actively engaged in a battle or is the target of the
     * currently open interaction dialog (pre-battle/encounter screen). Uses public API only.
     */
    static boolean isInActiveBattleOrEncounter(SectorAPI sector, CampaignFleetAPI f) {
        if (f == null) return false;
        try {
            if (f.getBattle() != null) return true;
        } catch (RuntimeException ignored) {} // PARITY-SIGNED-OFF: 2026-12-30 battle probe is best-effort; a failure continues with the encounter check
        if (sector == null) return false;
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null) return false;
            InteractionDialogAPI dlg = ui.getCurrentInteractionDialog();
            if (dlg == null) return false;
            SectorEntityToken target = dlg.getInteractionTarget();
            if (target == f) return true;
            if (target instanceof CampaignFleetAPI) {
                String tid = target.getId();
                String fid = f.getId();
                if (tid != null && !tid.isEmpty() && tid.equals(fid)) return true;
            }
        } catch (RuntimeException ignored) {} // PARITY-SIGNED-OFF: 2026-12-30 encounter-target probe is best-effort; a failure returns false
        return false;
    }

    private void recordActiveEncounterSkip(CampaignFleetAPI f, Set<String> keptActiveLocalIds) {
        String fid = "";
        try {
            String raw = f.getId();
            if (raw != null) fid = raw;
        } catch (RuntimeException ignored) {} // PARITY-SIGNED-OFF: 2026-12-30 fleet id read is best-effort for a skip log key
        String key = !fid.isEmpty() ? fid : ("fleet@" + System.identityHashCode(f));
        if (!fid.isEmpty()) keptActiveLocalIds.add(fid);
        else keptActiveLocalIds.add(key);
        if (activeEncounterSkipLoggedIds.add(key)) {
            String name = "?";
            boolean inLocalBattle = false;
            try { if (f.getName() != null) name = f.getName(); } catch (RuntimeException ignored) {} // PARITY-SIGNED-OFF: 2026-12-30 fleet name read is best-effort for a skip log line
            try { inLocalBattle = f.getBattle() != null; } catch (RuntimeException ignored) {} // PARITY-SIGNED-OFF: 2026-12-30 battle probe is best-effort for a skip log line
            log.info("Multiplayer: NPC mirroring (Officer) - skipped hiding local fleet in active battle/encounter | fleet="
                    + name + " id=" + fid + " inBattle=" + inLocalBattle);
        }
    }

    /** Officer: the shown fleet for a Commander NPC id in the current location, or null. */
    public CampaignFleetAPI findMirror(String npcId) {
        for (Mirror mi : mirrors.values()) {
            if (mi.id.equals(npcId) && mi.fleet != null) return mi.fleet;
        }
        return null;
    }

    /** Officer: Commander NPC id of a shown fleet, or null. */
    public static String mirrorIdOf(SectorEntityToken t) {
        try {
            if (t == null || t.getMemoryWithoutUpdate() == null) return null;
            if (!t.getMemoryWithoutUpdate().contains(MIRROR_FLAG)) return null;
            String id = t.getMemoryWithoutUpdate().getString(MIRROR_FLAG);
            return id == null || id.isEmpty() ? null : id;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Mirror spawnMirror(SectorAPI sector, LocationAPI loc, String locId, String id, NpcState st, NpcRoster roster) {
        return spawnMirror(sector, loc, locId, id, st, roster, false);
    }

    private Mirror spawnMirror(SectorAPI sector, LocationAPI loc, String locId, String id, NpcState st, NpcRoster roster,
                               boolean questMirror) {
        try {
            String faction = roster == null || roster.faction.isEmpty() ? Factions.INDEPENDENT : roster.faction;
            if (!factionKnown(faction)) faction = Factions.INDEPENDENT;
            String name = roster == null || roster.name.isEmpty() ? "Fleet" : roster.name;
            CampaignFleetAPI m = Global.getFactory().createEmptyFleet(faction, name, true);
            List<String> hulls = roster == null ? new ArrayList<String>() : roster.hulls;
            boolean realRoster = addHulls(m, hulls, roster == null ? null : roster.variants, roster == null ? -1 : roster.flagship);

            SectorEntityToken anchor = pickAnchor(sector, loc);
            if (anchor != null) loc.spawnFleet(anchor, 0f, 0f, m);
            else loc.addEntity(m);
            m.setLocation(st.x, st.y);
            m.setFacing(st.facing);
            if (questMirror) configureQuestMirror(m, id);
            else configureMirror(m, id);

            Mirror mi = new Mirror(id, locId);
            mi.fleet = m;
            mi.appliedRoster = roster == null ? null : roster.signature();
            mi.hasRealRoster = roster != null && realRoster;
            return mi;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not show a " + (questMirror ? "partner mission" : "Commander") + " NPC fleet", e);
            return null;
        }
    }

    private static void configureMirror(CampaignFleetAPI m, String commanderId) {
        m.setDoNotAdvanceAI(Boolean.TRUE);
        m.setNoAutoDespawn(Boolean.TRUE);
        m.clearAssignments();
        // 0.3.0: the Officer can engage shown Commander NPC fleets, so the Phase 1 "ignored" flag is gone.
        // Shown fleets stay frozen (AI off), and the Officer's own local NPC fleets are hidden, so no
        // other fleet starts a battle with them.
        m.getMemoryWithoutUpdate().unset(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS);
        m.getMemoryWithoutUpdate().set(MIRROR_FLAG, commanderId);
    }

    private static void configureQuestMirror(CampaignFleetAPI m, String officerId) {
        m.setDoNotAdvanceAI(Boolean.TRUE);
        m.setNoAutoDespawn(Boolean.TRUE);
        m.clearAssignments();
        // Partner's mission fleet: keep Commander's local AI fleets from fighting it.
        m.getMemoryWithoutUpdate().set(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS, Boolean.TRUE);
        m.getMemoryWithoutUpdate().set(QUEST_MIRROR_FLAG, officerId);
    }

    // ====================================================================== 0.4.0 Officer -> Commander quest fleets

    private void officerSendQuestFleets(MultiplayerSession session, LocationAPI here, String hereId) {
        long now = System.currentTimeMillis();
        if (now - lastQuestSnapshotMs < SNAPSHOT_INTERVAL_MS) return;
        lastQuestSnapshotMs = now;
        questSeq++;
        boolean refreshRosters = now - lastQuestRosterRefreshMs >= ROSTER_REFRESH_MS;
        if (refreshRosters) lastQuestRosterRefreshMs = now;

        if (officerQuestLoc != null && !officerQuestLoc.equals(hereId)) {
            session.send(Phase2Protocol.questClearMessage(officerQuestLoc));
            sentQuestRosters.clear();
            officerQuestLoc = null;
        }
        if (here == null || hereId == null || hereId.isEmpty()) return;

        List<NpcState> states = new ArrayList<NpcState>();
        Set<String> present = new HashSet<String>();
        for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(here.getFleets())) {
            if (!isOfficerQuestCandidate(f)) continue;
            String id = f.getId();
            if (id == null || id.isEmpty()) continue;
            Vector2f p = f.getLocation();
            Vector2f v = f.getVelocity();
            states.add(new NpcState(id, p == null ? 0f : p.x, p == null ? 0f : p.y,
                    v == null ? 0f : v.x, v == null ? 0f : v.y, f.getFacing(), f.isTransponderOn(),
                    capturePosture(f, Global.getSector() != null ? Global.getSector().getPlayerFleet() : null)));
            present.add(id);
            NpcRoster r = captureRoster(f, hereId);
            String sig = r.signature();
            if (refreshRosters || !sig.equals(sentQuestRosters.get(id))) {
                sentQuestRosters.put(id, sig);
                session.send(Phase2Protocol.questRosterMessage(r));
            }
        }
        sentQuestRosters.keySet().retainAll(present);
        if (!states.isEmpty() || hereId.equals(officerQuestLoc)) {
            session.send(Phase2Protocol.questSnapshotMessage(hereId, questSeq, states));
            officerQuestLoc = states.isEmpty() ? null : hereId;
        }
    }

    private void resetOfficerQuestSender() {
        officerQuestLoc = null;
        sentQuestRosters.clear();
    }

    /** Messages received by Commander from Officer for Officer's mission/quest fleets. */
    public void receiveQuest(List<MultiplayerMessage> msgs) {
        long now = System.currentTimeMillis();
        for (MultiplayerMessage m : msgs) {
            String loc = m.get("loc", "");
            if (loc.isEmpty()) continue;
            if (m.is(Phase2Protocol.QUEST_NPC_SNAPSHOT)) {
                ReceivedLocation rl = receivedQuests.get(loc);
                if (rl == null) {
                    rl = new ReceivedLocation();
                    receivedQuests.put(loc, rl);
                }
                long s = m.getLong("seq", 0);
                if (s < rl.seq && !rl.acceptAnySeq) continue;
                rl.acceptAnySeq = false;
                rl.seq = s;
                boolean snapPaused = NpcMirrorProtocol.isSnapshotPaused(m);
                rl.paused = snapPaused;
                rl.latest = NpcMirrorProtocol.statesById(NpcMirrorProtocol.decodeStates(m.get("f", "")));
                // Sender "t" timeline: bursty arrival times must not distort the blend.
                String qpeer = m.get("peer", "");
                long snapAt = questTimelineFor(qpeer).stamp(m.getLong("t", 0L), now);
                for (Map.Entry<String, NpcState> e : rl.latest.entrySet()) {
                    List<Sample> list = rl.samples.get(e.getKey());
                    if (list == null) {
                        list = new ArrayList<Sample>();
                        rl.samples.put(e.getKey(), list);
                    }
                    NpcState st = e.getValue();
                    long at = snapAt;
                    String prevSender = rl.senderByFleet.put(e.getKey(), qpeer);
                    if (prevSender != null && !prevSender.equals(qpeer)) list.clear(); // different sender clock
                    if (!list.isEmpty() && at <= list.get(list.size() - 1).at) {
                        if (at < list.get(list.size() - 1).at - 2000L) list.clear();
                        else continue;
                    }
                    list.add(new Sample(at, st.x, st.y, st.vx, st.vy, st.facing, snapPaused));
                    while (list.size() > 20) list.remove(0);
                }
                rl.samples.keySet().retainAll(rl.latest.keySet());
                rl.rosters.keySet().retainAll(rl.latest.keySet());
            } else if (m.is(Phase2Protocol.QUEST_NPC_ROSTER)) {
                ReceivedLocation rl = receivedQuests.get(loc);
                if (rl == null) {
                    rl = new ReceivedLocation();
                    receivedQuests.put(loc, rl);
                }
                NpcRoster r = NpcMirrorProtocol.rosterFromMessage(m);
                if (!r.id.isEmpty()) rl.rosters.put(r.id, r);
            } else if (m.is(Phase2Protocol.QUEST_NPC_CLEAR)) {
                receivedQuests.remove(loc);
            }
        }
    }

    private void commanderQuestAdvance(SectorAPI sector, MultiplayerSession session) {
        receiveQuest(session.drainQuestNpcUpdates());
        if (receivedQuests.isEmpty() && questMirrors.isEmpty()) return;

        CampaignFleetAPI pf = sector.getPlayerFleet();
        LocationAPI here = pf == null ? null : pf.getContainingLocation();
        String hereId = here == null ? "" : LocalFleetState.locationId(here);
        ReceivedLocation rl = receivedQuests.get(hereId);
        boolean covered = rl != null && rl.seq >= 0 && !rl.latest.isEmpty();

        if (!covered || here == null) {
            removeAllQuestMirrors();
            return;
        }
        for (String key : new ArrayList<String>(questMirrors.keySet())) {
            Mirror mi = questMirrors.get(key);
            if (!hereId.equals(mi.loc) || !rl.latest.containsKey(mi.id)) {
                removeMirror(mi);
                questMirrors.remove(key);
            }
        }
        float frameDt = nextFrameDt();
            for (Map.Entry<String, NpcState> e : rl.latest.entrySet()) {
            String id = e.getKey();
            String key = hereId + "/" + id;
            Mirror mi = questMirrors.get(key);
            if (mi != null && (mi.fleet == null || !mi.fleet.isAlive() || mi.fleet.isDespawning()
                    || mi.fleet.getContainingLocation() != here)) {
                removeMirror(mi);
                questMirrors.remove(key);
                mi = null;
            }
            if (mi == null) {
                Long failed = questSpawnFailedAt.get(key);
                if (failed != null && System.currentTimeMillis() - failed.longValue() < SPAWN_RETRY_MS) continue;
                mi = spawnMirror(sector, here, hereId, id, e.getValue(), rl.rosters.get(id), true);
                if (mi == null) {
                    questSpawnFailedAt.put(key, Long.valueOf(System.currentTimeMillis()));
                    continue;
                }
                questSpawnFailedAt.remove(key);
                questMirrors.put(key, mi);
            }
            applyRoster(mi, rl.rosters.get(id));
            NpcState st = e.getValue();
            if (mi.fleet.isTransponderOn() != st.transponder) mi.fleet.setTransponderOn(st.transponder);
            interpolate(mi.fleet, rl.samples.get(id), st, frameDt, questTimelineFor(rl.senderByFleet.get(id)),
                    rl.paused, isSectorEffectivelyPaused(sector));
        }
    }

    private void removeAllQuestMirrors() {
        for (Mirror mi : questMirrors.values()) removeMirror(mi);
        questMirrors.clear();
    }

    private void cleanupCommanderQuests(String why) {
        if (questMirrors.isEmpty() && receivedQuests.isEmpty()) return;
        int n = questMirrors.size();
        removeAllQuestMirrors();
        receivedQuests.clear();
        questSpawnFailedAt.clear();
        if (n > 0) {
            log.info("Multiplayer: removed " + n + " shown partner mission fleet(s) (" + why + ")");
        }
    }

    private void applyRoster(Mirror mi, NpcRoster roster) {
        if (mi.fleet == null || roster == null) return;
        String sig = roster.signature();
        if (sig.equals(mi.appliedRoster)) {
            if (roster.name != null && !roster.name.isEmpty() && !roster.name.equals(mi.fleet.getName())) {
                mi.fleet.setName(roster.name);
            }
            return;
        }
        mi.appliedRoster = sig;
        mi.hasRealRoster = false;
        try {
            if (roster.faction != null && !roster.faction.isEmpty() && factionKnown(roster.faction)) {
                mi.fleet.setFaction(roster.faction, true);
            }
            if (roster.name != null && !roster.name.isEmpty()) mi.fleet.setName(roster.name);
            FleetDataAPI fd = mi.fleet.getFleetData();
            for (FleetMemberAPI old : new ArrayList<FleetMemberAPI>(fd.getMembersListCopy())) {
                fd.removeFleetMember(old);
            }
            boolean realRoster = addHulls(mi.fleet, roster.hulls, roster.variants, roster.flagship);
            configureMirror(mi.fleet, mi.id);
            mi.hasRealRoster = realRoster;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not update a Commander NPC fleet's ships", e);
        }
    }

    /** Returns true if at least one real ship from {@code hulls} was created, false if placeholder fallback was used. */
    private static boolean addHulls(CampaignFleetAPI f, List<String> hulls, List<String> variants, int flagship) {
        SettingsAPI settings = Global.getSettings();
        FleetDataAPI fd = f.getFleetData();
        List<FleetMemberAPI> created = new ArrayList<FleetMemberAPI>();
        int flagIndex = -1;
        for (int i = 0; i < hulls.size(); i++) {
            String key = variants != null && i < variants.size() ? variants.get(i) : null;
            FleetMemberAPI m = createMemberFromKey(settings, key);
            if (m == null) m = createMember(settings, hulls.get(i));
            if (m == null) continue;
            if (i == flagship) flagIndex = created.size();
            created.add(m);
        }
        boolean realShips = !created.isEmpty();
        if (!realShips) {
            FleetMemberAPI m = createMember(settings, MultiplayerProtocol.PLACEHOLDER_HULL);
            if (m != null) created.add(m);
        }
        for (FleetMemberAPI m : created) fd.addFleetMember(m);
        fd.setSyncNeeded();
        fd.syncIfNeeded();
        f.forceSync();
        if (flagIndex >= 0 && flagIndex < created.size()) {
            fd.setFlagship(created.get(flagIndex));
        }
        fd.ensureHasFlagship();
        fd.setSyncNeeded();
        fd.syncIfNeeded();
        f.forceSync();
        return realShips;
    }

    private static FleetMemberAPI createMember(SettingsAPI settings, String hullId) {
        try {
            ShipHullSpecAPI spec = null;
            try {
                spec = settings.getHullSpec(hullId);
            } catch (RuntimeException e) {
                spec = null;
            }
            if (spec == null) return null; // hull from a mod this game doesn't have
            ShipVariantAPI v = settings.createEmptyVariant(hullId + "_Hull", spec);
            if (v == null) return null;
            return Global.getFactory().createFleetMember(FleetMemberType.SHIP, v);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 0.3.0: builds a ship from its real (stock, fitted) variant when this game has it. */
    private static FleetMemberAPI createMemberFromKey(SettingsAPI settings, String key) {
        if (key == null || key.isEmpty() || key.startsWith("h:")) return null;
        try {
            if (!settings.doesVariantExist(key)) return null;
            return Global.getFactory().createFleetMember(FleetMemberType.SHIP, key);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean factionKnown(String id) {
        try {
            return id != null && !id.isEmpty() && Global.getSettings().getFactionSpec(id) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 0.6.0: smooth movement. Each shown fleet remembers where it was drawn last frame and moves a
     * small step toward the blended target every frame, so it glides instead of jumping, and never
     * waits still between updates while the partner's fleet keeps moving.
     */
    private final Map<CampaignFleetAPI, float[]> drawn = new java.util.IdentityHashMap<CampaignFleetAPI, float[]>();
    private long lastInterpMs = 0;

    /** Pure: blend factor for moving from the drawn position toward the target this frame. */
    public static float smoothingStep(float dtSeconds) {
        if (dtSeconds <= 0f) return 0f;
        float k = dtSeconds / 0.08f;
        return k > 1f ? 1f : k;
    }

    /** Pure: estimated velocity from two samples when the reported velocity is missing. */
    public static float[] sampleVelocity(long atA, float ax, float ay, float avx, float avy,
                                         long atB, float bx, float by, float bvx, float bvy) {
        float vx = bvx, vy = bvy;
        if (Math.abs(vx) + Math.abs(vy) < 0.01f && atB > atA) {
            float dt = (atB - atA) / 1000f;
            vx = (bx - ax) / dt;
            vy = (by - ay) / dt;
        }
        return new float[] {vx, vy};
    }

    /** 0.7.5: Frame time step computed ONCE per frame, so every mirrored fleet moves smoothly each frame. */
    private float nextFrameDt() {
        long nowMs = System.currentTimeMillis();
        float dt = frameDeltaSeconds(lastInterpMs, nowMs);
        lastInterpMs = nowMs;
        return dt;
    }

    /** Pure: seconds since the previous frame (0.016 s on the first frame, capped at 0.25 s). */
    public static float frameDeltaSeconds(long previousFrameMs, long nowMs) {
        if (previousFrameMs <= 0L) return 0.016f;
        long d = nowMs - previousFrameMs;
        if (d < 0L) d = 0L;
        return Math.min(0.25f, d / 1000f);
    }

    /**
     * Pure: moves a drawn position one frame toward its target. Returns the new {x, y}.
     * Used by the live interpolator and by tests that advance several fleets in one frame.
     */
    public static float[] advanceDrawn(float drawnX, float drawnY, float targetX, float targetY, float frameDt) {
        float k = smoothingStep(frameDt);
        return new float[] {drawnX + (targetX - drawnX) * k, drawnY + (targetY - drawnY) * k};
    }

    /**
     * Pure: computes one frame's drawn {x, y, vx, vy}. When either the region snapshot or the local
     * sector is paused, skips wall-clock extrapolation and holds the authoritative position rock-solid.
     */
    public static float[] resolveMotionStep(boolean snapshotPaused, boolean localPaused,
                                            float drawnX, float drawnY,
                                            float latestX, float latestY,
                                            float targetX, float targetY,
                                            float targetVx, float targetVy, float frameDt) {
        if (snapshotPaused || localPaused) {
            return new float[] { latestX, latestY, 0f, 0f };
        }
        if (Math.abs(targetX - drawnX) + Math.abs(targetY - drawnY) > SNAP_DISTANCE) {
            return new float[] { targetX, targetY, targetVx, targetVy };
        }
        float[] nd = advanceDrawn(drawnX, drawnY, targetX, targetY, frameDt);
        return new float[] { nd[0], nd[1], targetVx, targetVy };
    }

    private void interpolate(CampaignFleetAPI fleet, List<Sample> samples, NpcState latest, float dt,
                             CampaignMotionInterpolator tl, boolean locationPaused, boolean localPaused) {
        long nowMs = System.currentTimeMillis();
        boolean samplePaused = samples != null && !samples.isEmpty() && samples.get(samples.size() - 1).paused;
        if (locationPaused || localPaused || samplePaused) {
            drawn.put(fleet, new float[] { latest.x, latest.y });
            fleet.setLocation(latest.x, latest.y);
            fleet.setFacing(latest.facing);
            fleet.setVelocity(0f, 0f);
            return;
        }
        if (samples == null || samples.isEmpty()) {
            fleet.setLocation(latest.x, latest.y);
            fleet.setFacing(latest.facing);
            return;
        }
        double renderAt = tl.renderTime(nowMs);
        Sample a = null, b = null;
        for (int i = 0; i < samples.size(); i++) {
            if (samples.get(i).at <= renderAt) {
                a = samples.get(i);
                b = (i + 1 < samples.size()) ? samples.get(i + 1) : null;
            }
        }
        float x, y, facing, vx, vy;
        if (a != null && b != null && b.at > a.at) {
            float t = (float) Math.min(1.0, (renderAt - a.at) / (double) (b.at - a.at));
            if (Math.abs(b.x - a.x) + Math.abs(b.y - a.y) > SNAP_DISTANCE) t = 1f;
            float[] v = sampleVelocity(a.at, a.x, a.y, a.vx, a.vy, b.at, b.x, b.y, b.vx, b.vy);
            x = a.x + (b.x - a.x) * t;
            y = a.y + (b.y - a.y) * t;
            facing = PartnerFleetController.lerpAngle(a.facing, b.facing, t);
            vx = v[0];
            vy = v[1];
        } else if (a == null) {
            Sample first = samples.get(0);
            x = first.x; y = first.y; facing = first.facing; vx = first.vx; vy = first.vy;
        } else {
            Sample prev = samples.size() >= 2 ? samples.get(samples.size() - 2) : null;
            float[] v = prev == null ? new float[] {a.vx, a.vy}
                    : sampleVelocity(prev.at, prev.x, prev.y, prev.vx, prev.vy, a.at, a.x, a.y, a.vx, a.vy);
            // Keep gliding past the newest update for up to 0.6 s, then ease to a stop.
            float ahead = CampaignMotionInterpolator.extrapolationSeconds(renderAt, a.at);
            x = a.x + v[0] * ahead;
            y = a.y + v[1] * ahead;
            facing = a.facing;
            vx = v[0];
            vy = v[1];
        }
        float[] d = drawn.get(fleet);
        if (d == null || Math.abs(x - d[0]) + Math.abs(y - d[1]) > SNAP_DISTANCE) {
            d = new float[] {x, y};
            drawn.put(fleet, d);
        } else {
            float[] nd = advanceDrawn(d[0], d[1], x, y, dt);
            d[0] = nd[0];
            d[1] = nd[1];
        }
        fleet.setLocation(d[0], d[1]);
        fleet.setFacing(facing);
        fleet.setVelocity(vx, vy);
        if (drawn.size() > 400) drawn.clear();
    }

    private static SectorEntityToken pickAnchor(SectorAPI sector, LocationAPI target) {
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf != null && pf.getContainingLocation() == target) return pf;
        List<CampaignFleetAPI> fleets = target.getFleets();
        if (fleets != null && !fleets.isEmpty()) return fleets.get(0);
        List<?> planets = target.getPlanets();
        if (planets != null && !planets.isEmpty() && planets.get(0) instanceof SectorEntityToken) {
            return (SectorEntityToken) planets.get(0);
        }
        return null;
    }

    // ====================================================================== fleet filters

    static boolean isStation(CampaignFleetAPI f) {
        if (f == null) return false;
        if (f.isStationMode()) return true;
        MemoryAPI mem = f.getMemoryWithoutUpdate();
        return mem.contains(MemFlags.STATION_FLEET) || mem.contains(MemFlags.STATION_BASE_FLEET);
    }

    /** Commander side: an NPC fleet that should be shared with the Officer. */
    static boolean isMirrorCandidate(CampaignFleetAPI f) {
        if (f == null || f.isPlayerFleet()) return false;
        if (LiveCombatGame.isTempBattleFleet(f)) return false;
        MemoryAPI mem = f.getMemoryWithoutUpdate();
        if (mem.contains(PartnerFleetController.PARTNER_FLAG)) return false;
        if (mem.contains(MIRROR_FLAG)) return false;
        if (mem.contains(QUEST_MIRROR_FLAG)) return false;
        if (isStation(f)) return false;
        if (!f.isAlive() || f.isDespawning()) return false;
        return true;
    }

    /** Officer side: a local NPC fleet that should be hidden while the Commander's NPCs are shown. */
    static boolean isHideCandidate(CampaignFleetAPI f) {
        if (f == null || f.isPlayerFleet()) return false;
        if (LiveCombatGame.isTempBattleFleet(f)) return false;
        MemoryAPI mem = f.getMemoryWithoutUpdate();
        if (mem.contains(PartnerFleetController.PARTNER_FLAG)) return false;
        if (mem.contains(MIRROR_FLAG)) return false;
        if (mem.contains(QUEST_MIRROR_FLAG)) return false;
        if (isStation(f)) return false;
        return true;
    }

    /** Officer side: a local mission/quest fleet that stays active locally and is shared with the Commander. */
    static boolean isOfficerQuestCandidate(CampaignFleetAPI f) {
        if (!isHideCandidate(f)) return false;
        if (!f.isAlive() || f.isDespawning()) return false;
        return isMissionImportant(f);
    }

    /** Generic MemFlags detection of mission, bounty, or story-critical fleets (no hardcoded quest IDs). */
    static boolean isMissionImportant(CampaignFleetAPI f) {
        if (f == null) return false;
        MemoryAPI mem = f.getMemoryWithoutUpdate();
        if (mem == null) return false;
        if (mem.contains(MemFlags.MEMORY_KEY_MISSION_IMPORTANT)) return true;
        if (mem.contains(MemFlags.ENTITY_MISSION_IMPORTANT)) return true;
        if (mem.contains(MemFlags.STORY_CRITICAL)) return true;
        if (mem.contains(MemFlags.MEMORY_KEY_MAKE_HOSTILE)
                && (mem.contains(MemFlags.MEMORY_KEY_LOW_REP_IMPACT)
                    || mem.contains(MemFlags.MEMORY_KEY_NO_REP_IMPACT))) {
            return true;
        }
        return false;
    }

    // ====================================================================== hide / restore

    static void hide(CampaignFleetAPI f) {
        MemoryAPI mem = f.getMemoryWithoutUpdate();
        mem.set(PREV_HIDDEN, Boolean.valueOf(f.isHidden()));
        Boolean noAi = f.isDoNotAdvanceAI();
        mem.set(PREV_NO_AI, noAi == null ? Boolean.FALSE : noAi);
        mem.set(HIDDEN_FLAG, Boolean.TRUE);
        f.setHidden(Boolean.TRUE);
        f.setDoNotAdvanceAI(Boolean.TRUE);
    }

    static void unhide(CampaignFleetAPI f) {
        MemoryAPI mem = f.getMemoryWithoutUpdate();
        Object ph = mem.get(PREV_HIDDEN);
        Object pn = mem.get(PREV_NO_AI);
        f.setHidden(ph instanceof Boolean ? (Boolean) ph : Boolean.FALSE);
        f.setDoNotAdvanceAI(pn instanceof Boolean ? (Boolean) pn : Boolean.FALSE);
        mem.unset(HIDDEN_FLAG);
        mem.unset(PREV_HIDDEN);
        mem.unset(PREV_NO_AI);
    }

    private void removeMirror(Mirror mi) {
        if (mi == null || mi.fleet == null) return;
        LocationAPI loc = mi.fleet.getContainingLocation();
        if (loc != null) loc.removeEntity(mi.fleet);
        mi.fleet = null;
    }

    private void removeAllMirrors() {
        for (Mirror mi : mirrors.values()) removeMirror(mi);
        mirrors.clear();
    }

    /** Removes every mirror and restores every hidden local NPC, in every location. */
    public static int[] sweepAll(SectorAPI sector) {
        int removed = 0, restored = 0;
        if (sector == null) return new int[] {0, 0};
        for (LocationAPI loc : allLocations(sector)) {
            for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                if (f.isPlayerFleet()) continue;
                MemoryAPI mem = f.getMemoryWithoutUpdate();
                if (mem.contains(MIRROR_FLAG) || mem.contains(QUEST_MIRROR_FLAG)) {
                    loc.removeEntity(f);
                    removed++;
                } else if (mem.contains(HIDDEN_FLAG)) {
                    unhide(f);
                    restored++;
                }
            }
        }
        return new int[] {removed, restored};
    }

    static List<LocationAPI> allLocations(SectorAPI sector) {
        List<LocationAPI> locs = new ArrayList<LocationAPI>();
        List<LocationAPI> all = null;
        try {
            all = sector.getAllLocations();
        } catch (RuntimeException e) {
            all = null;
        }
        if (all != null && !all.isEmpty()) {
            for (LocationAPI l : all) if (l != null && !locs.contains(l)) locs.add(l);
        }
        LocationAPI hyper = sector.getHyperspace();
        if (hyper != null && !locs.contains(hyper)) locs.add(hyper);
        for (LocationAPI l : sector.getStarSystems()) if (l != null && !locs.contains(l)) locs.add(l);
        return locs;
    }

    private static String locationName(LocationAPI loc) {
        if (loc == null) return "?";
        try {
            String n = loc.getName();
            return n == null || n.isEmpty() ? LocalFleetState.locationId(loc) : n;
        } catch (RuntimeException e) {
            return LocalFleetState.locationId(loc);
        }
    }

    // ====================================================================== lifecycle


    /** Pure-Java continuity plan when taking over region authority from mirroring. */
    public static final class HandoffPromotionPlan {
        public final Set<String> promoteMirrors;
        public final Set<String> skippedPlaceholderMirrors;
        public final Set<String> retireHiddenLocals;
        public final Set<String> restoreHiddenLocals;

        public HandoffPromotionPlan(Set<String> promoteMirrors, Set<String> retireHiddenLocals) {
            this(promoteMirrors, new java.util.LinkedHashSet<String>(), retireHiddenLocals, new java.util.LinkedHashSet<String>());
        }

        public HandoffPromotionPlan(Set<String> promoteMirrors, Set<String> skippedPlaceholderMirrors,
                                    Set<String> retireHiddenLocals, Set<String> restoreHiddenLocals) {
            this.promoteMirrors = promoteMirrors;
            this.skippedPlaceholderMirrors = skippedPlaceholderMirrors;
            this.retireHiddenLocals = retireHiddenLocals;
            this.restoreHiddenLocals = restoreHiddenLocals;
        }
    }

    /** Pure (0.7.4 contract): continuous handoff promotes all live mirrors and retires stale hidden locals. */
    public static HandoffPromotionPlan planHandoffPromotion(Set<String> liveMirrorIds, Set<String> hiddenLocalIds) {
        return planHandoffPromotion(liveMirrorIds, liveMirrorIds, hiddenLocalIds, true);
    }

    /**
     * Pure: promotes only live mirrors with a real applied roster (never placeholders).
     * - When {@code continuous} is true (incoming set is the live continuation of this world), retires
     *   stale hidden local fleets in the handed-off location (if any mirror was promoted or the live set
     *   is empty with no skipped placeholders), EXCEPT any local whose matching mirror was a skipped placeholder.
     * - When {@code continuous} is false (fallback takeover without full sync), retires only hidden locals
     *   directly replaced by a promoted mirror and restores all unmatched locals.
     */
    public static HandoffPromotionPlan planHandoffPromotion(Set<String> liveMirrorIds,
                                                            Set<String> rosteredMirrorIds,
                                                            Set<String> hiddenLocalIds,
                                                            boolean continuous) {
        Set<String> promote = new java.util.LinkedHashSet<String>();
        Set<String> skippedPlaceholders = new java.util.LinkedHashSet<String>();
        Set<String> retire = new java.util.LinkedHashSet<String>();
        Set<String> restore = new java.util.LinkedHashSet<String>();
        boolean hadLiveMirrors = false;
        if (liveMirrorIds != null) {
            for (String id : liveMirrorIds) {
                if (id == null || id.isEmpty()) continue;
                hadLiveMirrors = true;
                if (rosteredMirrorIds != null && rosteredMirrorIds.contains(id)) {
                    promote.add(id);
                } else {
                    skippedPlaceholders.add(id);
                }
            }
        }
        boolean retireAllUnmatched = continuous && (!promote.isEmpty() || (!hadLiveMirrors && skippedPlaceholders.isEmpty()));
        if (hiddenLocalIds != null) {
            for (String id : hiddenLocalIds) {
                if (id == null || id.isEmpty()) continue;
                if (skippedPlaceholders.contains(id)) {
                    restore.add(id);
                } else if (promote.contains(id) || retireAllUnmatched) {
                    retire.add(id);
                } else {
                    restore.add(id);
                }
            }
        }
        return new HandoffPromotionPlan(promote, skippedPlaceholders, retire, restore);
    }

    /**
     * Continuity on region authority handoff — promotes only live mirrored NPC fleets with a real
     * applied roster (never placeholders). When this client already held the current authority's
     * complete NPC set (continuous handoff), stale/destroyed hidden local fleets in this location are
     * retired (except any local whose mirror was a skipped placeholder). On a non-continuous fallback
     * takeover, only directly replaced hidden locals are retired and unmatched locals are restored.
     */
    private void promoteMirrorsForHandoff(SectorAPI sector, String hereId) {
        boolean continuous = isLocationContinuous(hereId) || isLocationNpcReady(hereId);
        int promoted = 0;
        int skippedPlaceholders = 0;
        int retired = 0;
        int restoredHere = 0;
        List<Mirror> promotedMirrors = new ArrayList<Mirror>();
        Set<String> promotedIds = new HashSet<String>();
        Set<String> skippedPlaceholderIds = new HashSet<String>();
        try {
            for (Mirror mi : new ArrayList<Mirror>(mirrors.values())) {
                if (mi == null || mi.fleet == null) continue;
                CampaignFleetAPI f = mi.fleet;
                boolean inHere = hereId != null && !hereId.isEmpty() && hereId.equals(mi.loc);
                if (inHere && isPromotableMirror(mi)) {
                    f.getMemoryWithoutUpdate().unset(MIRROR_FLAG);
                    f.setDoNotAdvanceAI(Boolean.FALSE);
                    f.setNoAutoDespawn(Boolean.FALSE);
                    promotedMirrors.add(mi);
                    if (mi.id != null && !mi.id.isEmpty()) promotedIds.add(mi.id);
                    promoted++;
                } else {
                    if (inHere && f.isAlive() && !f.isDespawning() && (!mi.hasRealRoster || mi.appliedRoster == null)) {
                        skippedPlaceholders++;
                        if (mi.id != null && !mi.id.isEmpty()) skippedPlaceholderIds.add(mi.id);
                    }
                    removeMirror(mi);
                }
            }
            boolean retireAllUnmatched = continuous && (promoted > 0 || skippedPlaceholders == 0);
            if (sector != null) {
                for (LocationAPI loc : allLocations(sector)) {
                    if (loc == null) continue;
                    String lid = LocalFleetState.locationId(loc);
                    boolean isHere = hereId != null && hereId.equals(lid);
                    for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                        if (f == null) continue;
                        MemoryAPI mem = f.getMemoryWithoutUpdate();
                        if (mem == null) continue;
                        if (mem.contains(HIDDEN_FLAG)) {
                            String fid = f.getId();
                            boolean keepForSkippedPlaceholder = isHere && fid != null && skippedPlaceholderIds.contains(fid);
                            boolean directlyReplaced = isHere && fid != null && promotedIds.contains(fid);
                            if (isHere && !keepForSkippedPlaceholder && (directlyReplaced || retireAllUnmatched)) {
                                mem.unset(HIDDEN_FLAG);
                                mem.unset(PREV_HIDDEN);
                                mem.unset(PREV_NO_AI);
                                loc.removeEntity(f);
                                retired++;
                            } else {
                                unhide(f);
                                if (isHere) restoredHere++;
                            }
                        } else if (mem.contains(MIRROR_FLAG)) {
                            mem.unset(MIRROR_FLAG);
                            loc.removeEntity(f);
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: mirror promotion error during handoff", e);
        }
        // Restore canonical IDs after retiring replaced local copies, so dialogue holds and later
        // snapshots continue to identify the same NPC fleet across repeated handoffs.
        for (Mirror mi : promotedMirrors) {
            try {
                CampaignFleetAPI f = mi.fleet;
                if (f == null || mi.id == null || mi.id.isEmpty()) continue;
                String previousId = f.getId();
                if (!mi.id.equals(previousId)) {
                    f.setId(mi.id);
                    if (previousId != null && pinnedNowIds.remove(previousId)) {
                        pinnedNowIds.add(mi.id);
                    }
                    if (previousId != null && heldNpcWasBusy.remove(previousId)) {
                        heldNpcWasBusy.add(mi.id);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not preserve NPC fleet ID during handoff", e);
            }
        }
        mirrors.clear();
        received.clear();
        npcEpochTracker = new RegionAuthorityModel.EpochTracker();
        spawnFailedAt.clear();
        activeEncounterSkipLoggedIds.clear();
        officerActive = false;
        clearContinuityLatch();
        lastOfficerSummary = null;
        if (promoted > 0 || retired > 0 || skippedPlaceholders > 0 || restoredHere > 0) {
            log.info("Multiplayer: region handoff promotion (loc=" + (hereId == null ? "" : hereId)
                    + ", continuous=" + continuous
                    + "): promoted=" + promoted
                    + ", skippedPlaceholders=" + skippedPlaceholders
                    + ", retiredLocals=" + retired
                    + ", restoredLocals=" + restoredHere);
        }
    }

    private void cleanupOfficer(SectorAPI sector, String why) {
        int[] r = sweepAll(sector);
        mirrors.clear();
        received.clear();
        npcEpochTracker = new RegionAuthorityModel.EpochTracker();
        spawnFailedAt.clear();
        activeEncounterSkipLoggedIds.clear();
        officerActive = false;
        npcReadyLocId = "";
        clearContinuityLatch();
        if (r[0] > 0 || r[1] > 0 || lastOfficerSummary != null) {
            log.info("Multiplayer: NPC mirroring stopped (" + why + "): removed " + r[0]
                    + " shown Commander NPC fleets, restored " + r[1] + " local NPC fleets");
        }
        lastOfficerSummary = null;
    }

    /** Records or refreshes a peer's dialogue/battle hold on an NPC fleet. */
    public synchronized void recordPeerHold(String fleetId, String peerId, long nowMs, long ttlMs) {
        if (fleetId == null || fleetId.isEmpty()) return;
        String pid = (peerId == null || peerId.isEmpty()) ? "_anon" : peerId;
        Map<String, Long> holders = dialogueHeldFleets.get(fleetId);
        if (holders == null) {
            holders = new HashMap<String, Long>();
            dialogueHeldFleets.put(fleetId, holders);
        }
        holders.put(pid, nowMs + Math.max(1000L, ttlMs));
    }

    /** Releases only one peer's hold on an NPC fleet; other peers' holds remain intact. */
    public synchronized void releasePeerHold(String fleetId, String peerId) {
        if (fleetId == null || fleetId.isEmpty()) return;
        String pid = (peerId == null || peerId.isEmpty()) ? "_anon" : peerId;
        Map<String, Long> holders = dialogueHeldFleets.get(fleetId);
        if (holders == null) return;
        holders.remove(pid);
        if (holders.isEmpty()) {
            dialogueHeldFleets.remove(fleetId);
            heldNpcPinPos.remove(fleetId);
        }
    }

    /** Prunes expired peer holds and removes any fleet with zero active holders. */
    public synchronized void pruneExpiredHolds(long nowMs) {
        java.util.Iterator<Map.Entry<String, Map<String, Long>>> fit = dialogueHeldFleets.entrySet().iterator();
        while (fit.hasNext()) {
            Map.Entry<String, Map<String, Long>> fe = fit.next();
            Map<String, Long> holders = fe.getValue();
            if (holders != null) {
                java.util.Iterator<Map.Entry<String, Long>> pit = holders.entrySet().iterator();
                while (pit.hasNext()) {
                    if (pit.next().getValue() < nowMs) pit.remove();
                }
            }
            if (holders == null || holders.isEmpty()) {
                heldNpcPinPos.remove(fe.getKey());
                fit.remove();
            }
        }
    }

    /** Pure check: true if any peer currently holds this fleet (or an active co-op battle pins it). */
    public synchronized boolean isFleetHeldAt(String fleetId, long nowMs) {
        if (fleetId == null || fleetId.isEmpty()) return false;
        Map<String, Long> holders = dialogueHeldFleets.get(fleetId);
        if (holders != null) {
            for (Long exp : holders.values()) {
                if (exp != null && exp >= nowMs) return true;
            }
        }
        return false;
    }

    /** Before a save: nothing co-op related may be written into the save. */
    private void handleDialogueHoldMessages(List<MultiplayerMessage> msgs) {
        if (msgs == null || msgs.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (MultiplayerMessage m : msgs) {
            if (m != null && NpcMirrorProtocol.NPC_DIALOG_HOLD.equals(m.type)) {
                String fid = m.get("id", "");
                String pid = m.get("peer", m.get("from", ""));
                boolean held = m.getBool("held", false);
                if (!fid.isEmpty()) {
                    if (held) recordPeerHold(fid, pid, now, 10000L);
                    else releasePeerHold(fid, pid);
                }
            }
        }
    }

    private float[] localDialogPinPos = null;

    /**
     * Broadcasts when the local player opens/closes an InteractionDialog OR is in pre-battle / live co-op combat
     * with an NPC fleet, freezing BOTH the talking/fighting player's fleet and the target NPC fleet in place
     * across ALL clients (including region authority) until combat ends.
     */
    private void updateLocalNpcDialogueHold(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null || !session.isLinked()) return;
        if (session.isLocalSpectator()) {
            localDialogPinPos = null;
            localHeldNpcId = "";
            return;
        }
        String curId = "";
        boolean inFleetDialog = false;
        try {
            com.fs.starfarer.api.campaign.CampaignUIAPI ui = sector.getCampaignUI();
            com.fs.starfarer.api.campaign.InteractionDialogAPI dlg = ui == null ? null : ui.getCurrentInteractionDialog();
            if (dlg != null && !SpaceEntitiesSyncController.isMirroredDialog(dlg)
                    && dlg.getInteractionTarget() instanceof CampaignFleetAPI) {
                CampaignFleetAPI target = (CampaignFleetAPI) dlg.getInteractionTarget();
                CampaignFleetAPI me = sector.getPlayerFleet();
                if (target != me) {
                    inFleetDialog = true;
                    if (me != null && me.getLocation() != null) {
                        if (localDialogPinPos == null) {
                            localDialogPinPos = new float[] { me.getLocation().x, me.getLocation().y };
                        }
                        me.setLocation(localDialogPinPos[0], localDialogPinPos[1]);
                        me.setVelocity(0f, 0f);
                        me.setMoveDestination(localDialogPinPos[0], localDialogPinPos[1]);
                    }
                    if (target.getLocation() != null) {
                        target.setVelocity(0f, 0f);
                        target.setMoveDestination(target.getLocation().x, target.getLocation().y);
                    }
                    if (!PartnerInteractionDialogPlugin.isPartnerFleet(target)) {
                        String orig = target.getMemoryWithoutUpdate().getString(MIRROR_FLAG);
                        if (orig == null || orig.isEmpty()) orig = target.getMemoryWithoutUpdate().getString(QUEST_MIRROR_FLAG);
                        curId = (orig != null && !orig.isEmpty()) ? orig : (target.getId() == null ? "" : target.getId());
                    }
                }
            }
            // Keep holding the engaged NPC fleet through pre-battle deployment AND live co-op combat!
            if (curId.isEmpty()) {
                LiveCombatController lc = LiveCombatController.get();
                if (!lc.isPvp()) {
                    LiveCombatController.Phase ph = lc.getPhase();
                    boolean localEngaged = ph == LiveCombatController.Phase.HOSTING_COOP
                            || ph == LiveCombatController.Phase.JOIN_REQUESTED
                            || ph == LiveCombatController.Phase.IN_BATTLE;
                    if (localEngaged && lc.getEnemyFleetId() != null && !lc.getEnemyFleetId().isEmpty()) {
                        curId = lc.getEnemyFleetId();
                    }
                }
            }
            if (curId.isEmpty()) {
                CampaignFleetAPI me = sector.getPlayerFleet();
                com.fs.starfarer.api.campaign.BattleAPI b = me == null ? null : me.getBattle();
                if (b != null && b.isPlayerInvolved()) {
                    for (CampaignFleetAPI foe : b.getOtherSideFor(me)) {
                        if (foe == null || foe.isPlayerFleet() || PartnerInteractionDialogPlugin.isPartnerFleet(foe)
                                || LiveCombatGame.isTempBattleFleet(foe)) continue;
                        String orig = foe.getMemoryWithoutUpdate().getString(MIRROR_FLAG);
                        if (orig == null || orig.isEmpty()) orig = foe.getMemoryWithoutUpdate().getString(QUEST_MIRROR_FLAG);
                        curId = (orig != null && !orig.isEmpty()) ? orig : (foe.getId() == null ? "" : foe.getId());
                        if (!curId.isEmpty()) break;
                    }
                }
            }
        } catch (RuntimeException ignored) {}
        if (!inFleetDialog) {
            localDialogPinPos = null;
        }
        long now = System.currentTimeMillis();
        String myPeer = session.localPeerId();
        if (!curId.equals(localHeldNpcId)) {
            if (!localHeldNpcId.isEmpty()) {
                session.send(new MultiplayerMessage(NpcMirrorProtocol.NPC_DIALOG_HOLD)
                        .put("id", localHeldNpcId).put("peer", myPeer).put("held", false));
                releasePeerHold(localHeldNpcId, myPeer);
            }
            localHeldNpcId = curId;
            if (!localHeldNpcId.isEmpty()) {
                session.send(new MultiplayerMessage(NpcMirrorProtocol.NPC_DIALOG_HOLD)
                        .put("id", localHeldNpcId).put("peer", myPeer).put("held", true));
                recordPeerHold(localHeldNpcId, myPeer, now, 6000L);
                lastHoldHeartbeatMs = now;
            }
        } else if (!localHeldNpcId.isEmpty() && now - lastHoldHeartbeatMs >= 2000L) {
            session.send(new MultiplayerMessage(NpcMirrorProtocol.NPC_DIALOG_HOLD)
                    .put("id", localHeldNpcId).put("peer", myPeer).put("held", true));
            recordPeerHold(localHeldNpcId, myPeer, now, 6000L);
            lastHoldHeartbeatMs = now;
        }
    }

    /** True when the local player is actively holding an NPC fleet in dialogue (NPC_DIALOG_HOLD). */
    public boolean isLocalNpcDialogHoldActive() { return localHeldNpcId != null && !localHeldNpcId.isEmpty(); }

    private final Map<String, float[]> heldNpcPinPos = new HashMap<String, float[]>();
    private final Set<String> heldNpcWasBusy = new HashSet<String>();
    private final Set<String> pinnedNowIds = new HashSet<String>();

    /** Pure check: true if an active co-op battle phase requires pinning the engaged NPC fleet on non-combatants. */
    public static boolean shouldPinCoopBattleEnemy(LiveCombatController.Phase phase, boolean pvp, String enemyFleetId) {
        if (pvp || enemyFleetId == null || enemyFleetId.isEmpty()) return false;
        return phase == LiveCombatController.Phase.CAN_JOIN
                || phase == LiveCombatController.Phase.JOIN_REQUESTED
                || phase == LiveCombatController.Phase.HOSTING_COOP
                || phase == LiveCombatController.Phase.IN_BATTLE;
    }

    /** Freezes & pins any NPC fleet currently held in dialogue or engaged in live co-op combat across all locations. */
    private void applyNpcDialogueHolds(SectorAPI sector) {
        if (sector == null) return;
        long now = System.currentTimeMillis();
        pruneExpiredHolds(now);
        LiveCombatController lc = LiveCombatController.get();
        boolean coopBattlePin = shouldPinCoopBattleEnemy(lc.getPhase(), lc.isPvp(), lc.getEnemyFleetId());
        if (dialogueHeldFleets.isEmpty() && pinnedNowIds.isEmpty() && !coopBattlePin) return;
        try {
            CampaignFleetAPI me = sector.getPlayerFleet();
            List<LocationAPI> locs = new ArrayList<LocationAPI>();
            if (sector.getHyperspace() != null) locs.add(sector.getHyperspace());
            if (sector.getStarSystems() != null) locs.addAll(sector.getStarSystems());
            for (LocationAPI loc : locs) {
                if (loc == null) continue;
                for (CampaignFleetAPI f : loc.getFleets()) {
                    if (f == null || f == me || !f.isAlive()) continue;
                    if (PartnerInteractionDialogPlugin.isPartnerFleet(f)) continue;
                    String orig = f.getMemoryWithoutUpdate().getString(MIRROR_FLAG);
                    if (orig == null || orig.isEmpty()) orig = f.getMemoryWithoutUpdate().getString(QUEST_MIRROR_FLAG);
                    String fid = f.getId() == null ? "" : f.getId();
                    String key = (orig != null && !orig.isEmpty()) ? orig : fid;
                    boolean heldByPeer = (key != null && !key.isEmpty() && isFleetHeldAt(key, now))
                            || (!fid.isEmpty() && isFleetHeldAt(fid, now));
                    boolean heldByBattle = coopBattlePin && LiveCombatGame.matchesActiveCoopEnemy(f);
                    if (heldByPeer || heldByBattle) {
                        String holdKey = (key != null && !key.isEmpty()) ? key : fid;
                        float[] pin = heldNpcPinPos.get(holdKey);
                        if (pin == null && f.getLocation() != null) {
                            pin = new float[] { f.getLocation().x, f.getLocation().y };
                            heldNpcPinPos.put(holdKey, pin);
                        }
                        if (!pinnedNowIds.contains(fid)) {
                            pinnedNowIds.add(fid);
                            if (f.getMemoryWithoutUpdate() != null && f.getMemoryWithoutUpdate().getBoolean(MemFlags.FLEET_BUSY)) {
                                heldNpcWasBusy.add(fid);
                            }
                        }
                        if (pin != null) {
                            f.setLocation(pin[0], pin[1]);
                            f.setMoveDestination(pin[0], pin[1]);
                        }
                        f.setVelocity(0f, 0f);
                        f.setDoNotAdvanceAI(Boolean.TRUE);
                        if (f.getMemoryWithoutUpdate() != null) {
                            f.getMemoryWithoutUpdate().set(MemFlags.FLEET_BUSY, true);
                        }
                    } else if (pinnedNowIds.remove(fid)) {
                        heldNpcPinPos.remove(key);
                        heldNpcPinPos.remove(fid);
                        f.setDoNotAdvanceAI(Boolean.FALSE);
                        if (f.getMemoryWithoutUpdate() != null && !heldNpcWasBusy.remove(fid)) {
                            f.getMemoryWithoutUpdate().unset(MemFlags.FLEET_BUSY);
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** Headless test hook: programmatically hold/release an NPC fleet in dialogue. */
    public void setDialogueHoldForTest(String fleetId, boolean held, MultiplayerSession session) {
        if (fleetId == null || fleetId.isEmpty()) return;
        String myPeer = session != null ? session.localPeerId() : "local";
        if (held) recordPeerHold(fleetId, myPeer, System.currentTimeMillis(), 10000L);
        else releasePeerHold(fleetId, myPeer);
        if (session != null && session.isLinked()) {
            session.send(new MultiplayerMessage(NpcMirrorProtocol.NPC_DIALOG_HOLD)
                    .put("id", fleetId).put("peer", myPeer).put("held", held));
        }
    }

    public boolean isFleetDialogueHeld(String fleetId) {
        return isFleetHeldAt(fleetId, System.currentTimeMillis());
    }

    public void beforeSave() {
        saving = true;
        SectorAPI sector = Global.getSector();
        int[] r = sweepAll(sector);
        mirrors.clear();
        questMirrors.clear();
        if (r[0] > 0 || r[1] > 0) {
            log.info("Multiplayer: before saving: removed " + r[0] + " shown Commander NPC fleets, restored "
                    + r[1] + " local NPC fleets");
        }
    }

    /** After a save: local NPCs are hidden again on the next frame; mirrors reappear from the next update. */
    public void afterSave() {
        saving = false;
    }

    /** On load: remove leftovers from a crash or an older save. */
    public static void onLoad(SectorAPI sector) {
        int[] r = sweepAll(sector);
        if (r[0] > 0 || r[1] > 0) {
            log.info("Multiplayer: on load: removed " + r[0] + " leftover shown Commander NPC fleets, restored "
                    + r[1] + " leftover hidden local NPC fleets");
        }
    }

    /** Forgets everything (used when a campaign is loaded). */
    public void resetAll() {
        mirrors.clear();
        received.clear();
        npcEpochTracker = new RegionAuthorityModel.EpochTracker();
        spawnFailedAt.clear();
        activeEncounterSkipLoggedIds.clear();
        questMirrors.clear();
        receivedQuests.clear();
        questSpawnFailedAt.clear();
        resetOfficerQuestSender();
        officerActive = false;
        npcReadyLocId = "";
        clearContinuityLatch();
        saving = false;
        lastOfficerSummary = null;
        resetCommander();
    }

    /** 0.5.0: captures an NPC fleet's hostility and posture flags toward the local player fleet. */
    static int capturePosture(CampaignFleetAPI fleet, CampaignFleetAPI playerFleet) {
        if (fleet == null) return 0;
        int mask = 0;
        if (playerFleet != null) {
            try {
                if (fleet.isHostileTo(playerFleet)) mask |= NpcMirrorProtocol.POSTURE_HOSTILE_TO_PLAYER;
            } catch (RuntimeException e) {
                // ignore
            }
        }
        MemoryAPI mem = fleet.getMemoryWithoutUpdate();
        if (mem != null) {
            if (mem.getBoolean(MemFlags.MEMORY_KEY_MAKE_HOSTILE)) mask |= NpcMirrorProtocol.POSTURE_MAKE_HOSTILE;
            if (mem.getBoolean(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE)) mask |= NpcMirrorProtocol.POSTURE_MAKE_NON_HOSTILE;
            if (mem.getBoolean(MemFlags.MEMORY_KEY_MAKE_AGGRESSIVE)) mask |= NpcMirrorProtocol.POSTURE_MAKE_AGGRESSIVE;
            if (mem.getBoolean(MemFlags.MEMORY_KEY_MAKE_ALLOW_DISENGAGE)) mask |= NpcMirrorProtocol.POSTURE_MAKE_ALLOW_DISENGAGE;
            if (mem.getBoolean(MemFlags.MEMORY_KEY_MAKE_PREVENT_DISENGAGE)) mask |= NpcMirrorProtocol.POSTURE_MAKE_PREVENT_DISENGAGE;
            if (mem.getBoolean(MemFlags.MEMORY_KEY_MAKE_NON_AGGRESSIVE)) mask |= NpcMirrorProtocol.POSTURE_MAKE_NON_AGGRESSIVE;
            if (mem.getBoolean(MemFlags.MEMORY_KEY_MAKE_HOSTILE_WHILE_TOFF)) mask |= NpcMirrorProtocol.POSTURE_MAKE_HOSTILE_WHILE_TOFF;
        }
        return mask;
    }

    /** 0.5.0: applies the sender's hostility and posture bitmask to a shown mirror fleet. */
    static void applyPosture(CampaignFleetAPI mirror, CampaignFleetAPI localPlayer, int posture) {
        if (mirror == null) return;
        MemoryAPI mem = mirror.getMemoryWithoutUpdate();
        if (mem == null) return;

        boolean explicitHostile = (posture & NpcMirrorProtocol.POSTURE_MAKE_HOSTILE) != 0;
        boolean explicitNonHostile = (posture & NpcMirrorProtocol.POSTURE_MAKE_NON_HOSTILE) != 0;
        boolean hostileToSender = (posture & NpcMirrorProtocol.POSTURE_HOSTILE_TO_PLAYER) != 0;

        if (explicitHostile) {
            mem.set(MemFlags.MEMORY_KEY_MAKE_HOSTILE, Boolean.TRUE);
            mem.unset(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE);
        } else if (explicitNonHostile) {
            mem.set(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, Boolean.TRUE);
            mem.unset(MemFlags.MEMORY_KEY_MAKE_HOSTILE);
        } else if (hostileToSender) {
            mem.unset(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE);
            if (localPlayer != null && !mirror.isHostileTo(localPlayer)) {
                mem.set(MemFlags.MEMORY_KEY_MAKE_HOSTILE, Boolean.TRUE);
            }
        } else {
            mem.unset(MemFlags.MEMORY_KEY_MAKE_HOSTILE);
            if (localPlayer != null && mirror.isHostileTo(localPlayer)) {
                mem.set(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, Boolean.TRUE);
            } else {
                mem.unset(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE);
            }
        }

        setOrUnset(mem, MemFlags.MEMORY_KEY_MAKE_AGGRESSIVE, (posture & NpcMirrorProtocol.POSTURE_MAKE_AGGRESSIVE) != 0);
        setOrUnset(mem, MemFlags.MEMORY_KEY_MAKE_ALLOW_DISENGAGE, (posture & NpcMirrorProtocol.POSTURE_MAKE_ALLOW_DISENGAGE) != 0);
        setOrUnset(mem, MemFlags.MEMORY_KEY_MAKE_PREVENT_DISENGAGE, (posture & NpcMirrorProtocol.POSTURE_MAKE_PREVENT_DISENGAGE) != 0);
        setOrUnset(mem, MemFlags.MEMORY_KEY_MAKE_NON_AGGRESSIVE, (posture & NpcMirrorProtocol.POSTURE_MAKE_NON_AGGRESSIVE) != 0);
        setOrUnset(mem, MemFlags.MEMORY_KEY_MAKE_HOSTILE_WHILE_TOFF, (posture & NpcMirrorProtocol.POSTURE_MAKE_HOSTILE_WHILE_TOFF) != 0);
    }

    private static void setOrUnset(MemoryAPI mem, String key, boolean on) {
        if (on) mem.set(key, Boolean.TRUE);
        else mem.unset(key);
    }
}
