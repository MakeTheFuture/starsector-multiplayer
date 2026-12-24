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
import com.makethefuture.multiplayer.net.HyperspaceProtocol;
import com.makethefuture.multiplayer.net.HyperspaceProtocol.JumpPointSpec;
import com.makethefuture.multiplayer.net.HyperspaceProtocol.SlipSegment;
import com.makethefuture.multiplayer.net.HyperspaceProtocol.SlipstreamSpec;
import com.makethefuture.multiplayer.net.HyperspaceProtocol.StormCell;
import com.makethefuture.multiplayer.net.HyperspaceProtocol.StormWindow;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignTerrainAPI;
import com.fs.starfarer.api.campaign.JumpPointAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.OrbitAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.impl.campaign.ids.Terrain;
import com.fs.starfarer.api.impl.campaign.terrain.HyperspaceTerrainPlugin;
import com.fs.starfarer.api.impl.campaign.terrain.HyperspaceTerrainPlugin.CellState;
import com.fs.starfarer.api.impl.campaign.terrain.HyperspaceTerrainPlugin.CellStateTracker;
import com.fs.starfarer.api.impl.campaign.velfield.SlipstreamTerrainPlugin2;
import com.fs.starfarer.api.impl.campaign.velfield.SlipstreamTerrainPlugin2.SlipstreamParams2;
import com.fs.starfarer.api.impl.campaign.velfield.SlipstreamTerrainPlugin2.SlipstreamSegment;

/**
 * Hyperspace 100% sync controller (0.5.0):
 *  1. Slipstreams (SlipstreamTerrainPlugin2) in hyperspace: Commander -> Officer with stash/restore save hygiene.
 *  2. Hyperspace storm cell states (HyperspaceTerrainPlugin.getActiveCells()) around active players.
 *  3. Jump points (JumpPointAPI) presence, location, and destination link parity in hyperspace and star systems.
 */
public final class HyperspaceSyncController {
    private static final Logger log = Global.getLogger(HyperspaceSyncController.class);
    private static final HyperspaceSyncController INSTANCE = new HyperspaceSyncController();

    public static final String SYNCED_SLIPSTREAM_TAG = "$coop_synced_slipstream";
    public static final String SYNCED_JUMP_TAG = "$coop_synced_jump";

    /** How often Commander sends storm cell snapshots while either player is in hyperspace. */
    private static final long STORM_SEND_MS = 400L;
    /** How often Commander refreshes slipstreams even if unchanged. */
    private static final long SLIP_REFRESH_MS = 5000L;
    /** How often Commander checks jump-point parity. */
    private static final long JUMP_CHECK_MS = 1000L;
    /** Tile radius around each player in hyperspace for storm cell synchronization. */
    private static final int STORM_TILE_RADIUS = 18;
    /** Minimum jump-point position delta before reconciling Officer's local jump point. */
    private static final float JUMP_DRIFT_THRESHOLD = 50f;

    // Commander state
    private long slipSeq = 0;
    private long stormSeq = 0;
    private long jumpSeq = 0;
    private long lastSlipSentMs = 0;
    private long lastStormSentMs = 0;
    private long lastJumpCheckMs = 0;
    private String lastSlipSig = null;
    private final Map<String, String> lastJumpSigByLoc = new HashMap<String, String>();

    // Officer state (slipstreams)
    private boolean slipstreamsStashed = false;
    private final List<CampaignTerrainAPI> stashedLocalSlipstreams = new ArrayList<CampaignTerrainAPI>();
    private final List<SectorEntityToken> spawnedSyncedSlipstreams = new ArrayList<SectorEntityToken>();
    private List<SlipstreamSpec> latestSlipstreams = null;
    private String appliedSlipSig = null;

    // Officer state (jump points)
    private static final class StashedJump {
        final LocationAPI loc;
        final JumpPointAPI jp;
        final float origX, origY;
        final OrbitAPI origOrbit;

        StashedJump(LocationAPI loc, JumpPointAPI jp, float origX, float origY, OrbitAPI origOrbit) {
            this.loc = loc;
            this.jp = jp;
            this.origX = origX;
            this.origY = origY;
            this.origOrbit = origOrbit;
        }
    }

    private final Map<String, StashedJump> stashedJumps = new LinkedHashMap<String, StashedJump>();
    private final Map<String, SectorEntityToken> spawnedSyncedJumps = new LinkedHashMap<String, SectorEntityToken>();
    private final Map<String, List<JumpPointSpec>> latestJumpsByLoc = new HashMap<String, List<JumpPointSpec>>();

    private boolean saving = false;

    private HyperspaceSyncController() {}

    public static HyperspaceSyncController get() {
        return INSTANCE;
    }

    // ------------------------------------------------------------------ lifecycle & save hygiene

    /** Sweeps any leftover synced slipstreams or jump points from a loaded save. */
    public static void onLoad(SectorAPI sector) {
        if (sector == null) return;
        int removedSlip = 0;
        int removedJump = 0;
        LocationAPI hyper = sector.getHyperspace();
        if (hyper != null) {
            removedSlip += removeTaggedEntities(hyper, SYNCED_SLIPSTREAM_TAG);
            removedJump += removeTaggedEntities(hyper, SYNCED_JUMP_TAG);
        }
        List<StarSystemAPI> systems = sector.getStarSystems();
        if (systems != null) {
            for (StarSystemAPI sys : systems) {
                if (sys != null) {
                    removedJump += removeTaggedEntities(sys, SYNCED_JUMP_TAG);
                }
            }
        }
        if (removedSlip > 0 || removedJump > 0) {
            log.info("Multiplayer: cleaned up leftover hyperspace sync objects on load ("
                    + removedSlip + " slipstreams, " + removedJump + " jump points)");
        }
    }

    private static int removeTaggedEntities(LocationAPI loc, String tag) {
        int removed = 0;
        List<SectorEntityToken> all = new ArrayList<SectorEntityToken>(loc.getAllEntities());
        for (SectorEntityToken t : all) {
            if (t == null) continue;
            boolean match = t.hasTag(tag)
                    || (t.getMemoryWithoutUpdate() != null && t.getMemoryWithoutUpdate().contains(tag));
            if (match) {
                try {
                    loc.removeEntity(t);
                    removed++;
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: could not remove leftover tagged entity " + t.getId(), e);
                }
            }
        }
        return removed;
    }

    public void beforeSave() {
        saving = true;
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        restoreOfficerSlipstreams(sector);
        restoreOfficerJumps();
    }

    public void afterSave() {
        saving = false;
        MultiplayerSession session = MultiplayerSession.get();
        SectorAPI sector = Global.getSector();
        if (sector == null || !session.isLinked() || !MultiplayerConfig.ROLE_OFFICER.equals(session.getActiveRole())) return;
        if (latestSlipstreams != null) {
            appliedSlipSig = null;
            applyOfficerSlipstreams(sector, latestSlipstreams);
        }
        for (Map.Entry<String, List<JumpPointSpec>> e : latestJumpsByLoc.entrySet()) {
            applyOfficerJumps(sector, e.getKey(), e.getValue());
        }
    }

    public void resetAll() {
        SectorAPI sector = Global.getSector();
        if (sector != null) {
            restoreOfficerSlipstreams(sector);
        }
        restoreOfficerJumps();
        resetCommander();
        latestSlipstreams = null;
        appliedSlipSig = null;
        latestJumpsByLoc.clear();
        saving = false;
    }

    private void resetCommander() {
        lastSlipSig = null;
        lastSlipSentMs = 0;
        lastStormSentMs = 0;
        lastJumpCheckMs = 0;
        lastJumpSigByLoc.clear();
    }

    // ------------------------------------------------------------------ main loop

    public void advance() {
        if (saving) return;
        SectorAPI sector = Global.getSector();
        MultiplayerSession session = MultiplayerSession.get();
        if (sector == null) return;

        if (!session.isLinked()) {
            session.drainHyperspaceUpdates();
            if (slipstreamsStashed || !spawnedSyncedSlipstreams.isEmpty()
                    || !stashedJumps.isEmpty() || !spawnedSyncedJumps.isEmpty()
                    || lastSlipSig != null || !lastJumpSigByLoc.isEmpty()) {
                resetAll();
            }
            return;
        }

        if (session.isRegionAuthorityForLocation(LocalFleetState.HYPERSPACE)) {
            session.drainHyperspaceUpdates();
            if (slipstreamsStashed || !spawnedSyncedSlipstreams.isEmpty()
                    || !stashedJumps.isEmpty() || !spawnedSyncedJumps.isEmpty()) {
                restoreOfficerSlipstreams(sector);
                restoreOfficerJumps();
                latestSlipstreams = null;
                appliedSlipSig = null;
                latestJumpsByLoc.clear();
            }
            tickCommander(sector, session);
        } else {
            resetCommander();
            tickOfficer(sector, session);
        }
    }

    // ------------------------------------------------------------------ Commander

    private void tickCommander(SectorAPI sector, MultiplayerSession session) {
        long now = System.currentTimeMillis();
        LocationAPI hyper = sector.getHyperspace();
        CampaignFleetAPI pf = sector.getPlayerFleet();

        boolean cmdInHyper = pf != null && pf.getContainingLocation() == hyper;
        boolean offInHyper = session.getRemotePeerLocationIds().contains(LocalFleetState.HYPERSPACE);

        // 1. Slipstreams (sync whenever linked; refresh faster/periodically when either player is in hyperspace)
        if (hyper != null && (lastSlipSig == null || ((cmdInHyper || offInHyper) && now - lastSlipSentMs >= SLIP_REFRESH_MS))) {
            List<SlipstreamSpec> streams = captureSlipstreams(hyper);
            String sig = HyperspaceProtocol.slipstreamsSignature(streams);
            if (!sig.equals(lastSlipSig) || now - lastSlipSentMs >= SLIP_REFRESH_MS) {
                lastSlipSig = sig;
                lastSlipSentMs = now;
                slipSeq++;
                session.send(HyperspaceProtocol.slipstreamSnapshot(slipSeq, streams));
            }
        }

        // 2. Hyperspace storms (sync around active players in hyperspace)
        if (hyper != null && (cmdInHyper || offInHyper) && now - lastStormSentMs >= STORM_SEND_MS) {
            lastStormSentMs = now;
            sendStormSnapshot(hyper, pf, cmdInHyper, offInHyper, session);
        }

        // 3. Jump point parity (hyperspace + active star systems)
        if (now - lastJumpCheckMs >= JUMP_CHECK_MS) {
            lastJumpCheckMs = now;
            List<LocationAPI> targetLocs = new ArrayList<LocationAPI>();
            if (hyper != null) targetLocs.add(hyper);
            if (pf != null && pf.getContainingLocation() != null && pf.getContainingLocation() != hyper) {
                targetLocs.add(pf.getContainingLocation());
            }
            for (String peerLocId : session.getRemotePeerLocationIds()) {
                if (!peerLocId.isEmpty() && !LocalFleetState.HYPERSPACE.equals(peerLocId)) {
                    LocationAPI pLoc = findLocationById(sector, peerLocId);
                    if (pLoc != null && !targetLocs.contains(pLoc)) targetLocs.add(pLoc);
                }
            }
            for (LocationAPI loc : targetLocs) {
                String locId = LocalFleetState.locationId(loc);
                List<JumpPointSpec> jumps = captureJumpPoints(loc);
                String sig = HyperspaceProtocol.jumpPointsSignature(jumps);
                if (!sig.equals(lastJumpSigByLoc.get(locId))) {
                    lastJumpSigByLoc.put(locId, sig);
                    jumpSeq++;
                    session.send(HyperspaceProtocol.jumpPointSnapshot(locId, jumpSeq, jumps));
                }
            }
        }
    }

    private List<SlipstreamSpec> captureSlipstreams(LocationAPI hyper) {
        List<SlipstreamSpec> out = new ArrayList<SlipstreamSpec>();
        List<CampaignTerrainAPI> terrains = hyper.getTerrainCopy();
        if (terrains == null) return out;
        int idx = 0;
        for (CampaignTerrainAPI terrain : terrains) {
            if (terrain == null || !(terrain.getPlugin() instanceof SlipstreamTerrainPlugin2)) continue;
            SlipstreamTerrainPlugin2 plugin = (SlipstreamTerrainPlugin2) terrain.getPlugin();
            if (plugin.isDespawning()) continue;
            List<SlipstreamSegment> segs = plugin.getSegments();
            if (segs == null || segs.size() < 2) continue;

            SlipstreamSpec sp = new SlipstreamSpec();
            String id = terrain.getId();
            sp.id = (id == null || id.isEmpty()) ? ("slip_" + idx) : id;
            idx++;
            SlipstreamParams2 params = plugin.getParams();
            if (params != null) {
                sp.name = params.name == null ? "" : params.name;
                sp.burnLevel = params.burnLevel;
                sp.baseWidth = params.baseWidth;
                sp.widthForMaxSpeed = params.widthForMaxSpeed;
                sp.accelerationMult = params.accelerationMult;
                sp.slowDown = params.slowDownInWiderSections;
            }
            sp.despawning = plugin.isDespawning();
            List<SlipSegment> rawSegs = new ArrayList<SlipSegment>(segs.size());
            for (SlipstreamSegment seg : segs) {
                if (seg == null || seg.loc == null) continue;
                rawSegs.add(new SlipSegment(seg.loc.x, seg.loc.y, seg.width, seg.bMult));
            }
            sp.segments.addAll(HyperspaceProtocol.downsampleSegments(rawSegs, HyperspaceProtocol.MAX_SEGMENTS_PER_STREAM));
            if (sp.segments.size() >= 2) {
                out.add(sp);
            }
            if (out.size() >= HyperspaceProtocol.MAX_SLIPSTREAMS) break;
        }
        return out;
    }

    private void sendStormSnapshot(
            LocationAPI hyper,
            CampaignFleetAPI pf,
            boolean cmdInHyper,
            boolean offInHyper,
            MultiplayerSession session) {
        HyperspaceTerrainPlugin plugin = findHyperspaceTerrain(hyper);
        if (plugin == null) return;
        CellStateTracker[][] active = plugin.getActiveCells();
        if (active == null || active.length == 0) return;

        List<StormWindow> windows = new ArrayList<StormWindow>();
        if (cmdInHyper && pf != null && pf.getLocation() != null) {
            int[] tile = plugin.getTile(pf.getLocation());
            if (tile != null && tile.length >= 2) {
                windows.add(new StormWindow(tile[0], tile[1], STORM_TILE_RADIUS));
            }
        }
        if (offInHyper) {
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp == null || rp.lastState == null) continue;
                if (!LocalFleetState.HYPERSPACE.equals(rp.lastState.get("loc", ""))) continue;
                Vector2f pLoc = new Vector2f(rp.lastState.getFloat("x", 0f), rp.lastState.getFloat("y", 0f));
                int[] tile = plugin.getTile(pLoc);
                if (tile != null && tile.length >= 2) {
                    windows.add(new StormWindow(tile[0], tile[1], STORM_TILE_RADIUS));
                }
            }
        }
        if (windows.isEmpty()) return;

        List<StormCell> cells = new ArrayList<StormCell>();
        Set<Long> seen = new HashSet<Long>();
        for (StormWindow w : windows) {
            int minI = Math.max(0, w.ci - w.radius);
            int maxI = Math.min(active.length - 1, w.ci + w.radius);
            for (int i = minI; i <= maxI; i++) {
                CellStateTracker[] col = active[i];
                if (col == null) continue;
                int minJ = Math.max(0, w.cj - w.radius);
                int maxJ = Math.min(col.length - 1, w.cj + w.radius);
                for (int j = minJ; j <= maxJ; j++) {
                    long key = (((long) i) << 32) | (j & 0xffffffffL);
                    if (!seen.add(key)) continue;
                    CellStateTracker tracker = col[j];
                    if (tracker == null || tracker.state == null || tracker.state == CellState.OFF) continue;
                    cells.add(new StormCell(i, j, toStateInt(tracker.state), tracker.wait, tracker.signal, tracker.wane));
                    if (cells.size() >= HyperspaceProtocol.MAX_STORM_CELLS) break;
                }
                if (cells.size() >= HyperspaceProtocol.MAX_STORM_CELLS) break;
            }
            if (cells.size() >= HyperspaceProtocol.MAX_STORM_CELLS) break;
        }
        stormSeq++;
        session.send(HyperspaceProtocol.stormSnapshot(
                stormSeq,
                HyperspaceProtocol.encodeStormWindows(windows),
                cells));
    }

    private List<JumpPointSpec> captureJumpPoints(LocationAPI loc) {
        List<JumpPointSpec> out = new ArrayList<JumpPointSpec>();
        List<SectorEntityToken> jps = loc.getJumpPoints();
        if (jps == null) return out;
        for (SectorEntityToken tok : jps) {
            if (!(tok instanceof JumpPointAPI)) continue;
            JumpPointAPI jp = (JumpPointAPI) tok;
            String id = jp.getId();
            if (id == null || id.isEmpty()) continue;
            JumpPointSpec spec = new JumpPointSpec();
            spec.id = id;
            spec.name = jp.getName() == null ? "" : jp.getName();
            Vector2f p = jp.getLocation();
            spec.x = p == null ? 0f : p.x;
            spec.y = p == null ? 0f : p.y;
            spec.radius = jp.getRadius();
            spec.starAnchor = jp.isStarAnchor();
            spec.gasGiantAnchor = jp.isGasGiantAnchor();
            spec.orbiting = (jp.getOrbit() != null && jp.getOrbitFocus() != null);
            List<JumpPointAPI.JumpDestination> dests = jp.getDestinations();
            if (dests != null && !dests.isEmpty() && dests.get(0) != null) {
                JumpPointAPI.JumpDestination d = dests.get(0);
                SectorEntityToken destTok = d.getDestination();
                if (destTok != null) {
                    spec.destEntityId = destTok.getId() == null ? "" : destTok.getId();
                    spec.destLocId = LocalFleetState.locationId(destTok.getContainingLocation());
                }
                spec.destLabel = d.getLabelInInteractionDialog() == null ? "" : d.getLabelInInteractionDialog();
            }
            out.add(spec);
            if (out.size() >= HyperspaceProtocol.MAX_JUMP_POINTS) break;
        }
        return out;
    }

    // ------------------------------------------------------------------ Officer

    private void tickOfficer(SectorAPI sector, MultiplayerSession session) {
        List<MultiplayerMessage> msgs = session.drainHyperspaceUpdates();
        if (msgs.isEmpty()) return;

        for (MultiplayerMessage m : msgs) {
            if (m == null) continue;
            if (HyperspaceProtocol.HYPER_SLIP_SNAPSHOT.equals(m.type)) {
                List<SlipstreamSpec> streams = HyperspaceProtocol.decodeSlipstreams(m.get("s", ""));
                latestSlipstreams = streams;
                applyOfficerSlipstreams(sector, streams);
            } else if (HyperspaceProtocol.HYPER_STORM_SNAPSHOT.equals(m.type)) {
                List<StormWindow> windows = HyperspaceProtocol.decodeStormWindows(m.get("w", ""));
                List<StormCell> cells = HyperspaceProtocol.decodeStormCells(m.get("c", ""));
                applyOfficerStorms(sector, windows, cells);
            } else if (HyperspaceProtocol.HYPER_JUMP_SNAPSHOT.equals(m.type)) {
                String locId = m.get("loc", "");
                List<JumpPointSpec> jumps = HyperspaceProtocol.decodeJumpPoints(m.get("j", ""));
                if (!locId.isEmpty()) {
                    latestJumpsByLoc.put(locId, jumps);
                    applyOfficerJumps(sector, locId, jumps);
                }
            } else if (HyperspaceProtocol.HYPER_CLEAR.equals(m.type)) {
                restoreOfficerSlipstreams(sector);
                restoreOfficerJumps();
                latestSlipstreams = null;
                appliedSlipSig = null;
                latestJumpsByLoc.clear();
            }
        }
    }

    private void applyOfficerSlipstreams(SectorAPI sector, List<SlipstreamSpec> streams) {
        LocationAPI hyper = sector.getHyperspace();
        if (hyper == null) return;
        String sig = HyperspaceProtocol.slipstreamsSignature(streams);
        if (sig.equals(appliedSlipSig) && slipstreamsStashed) return;

        // First time: stash Officer's local hyperspace slipstreams cleanly.
        if (!slipstreamsStashed) {
            stashedLocalSlipstreams.clear();
            List<CampaignTerrainAPI> terrains = hyper.getTerrainCopy();
            if (terrains != null) {
                for (CampaignTerrainAPI t : new ArrayList<CampaignTerrainAPI>(terrains)) {
                    if (t == null || !(t.getPlugin() instanceof SlipstreamTerrainPlugin2)) continue;
                    if (t.hasTag(SYNCED_SLIPSTREAM_TAG)) continue;
                    try {
                        hyper.removeEntity(t);
                        stashedLocalSlipstreams.add(t);
                    } catch (RuntimeException e) {
                        log.warn("Multiplayer: could not stash local slipstream", e);
                    }
                }
            }
            slipstreamsStashed = true;
        }

        // Remove previous synced slipstreams before spawning the updated set.
        removeSpawnedSlipstreams(hyper);

        if (streams != null) {
            for (SlipstreamSpec sp : streams) {
                if (sp == null || sp.segments.size() < 2) continue;
                try {
                    SlipstreamParams2 params = new SlipstreamParams2();
                    if (sp.name != null && !sp.name.isEmpty()) params.name = sp.name;
                    params.burnLevel = sp.burnLevel;
                    params.baseWidth = sp.baseWidth;
                    params.widthForMaxSpeed = sp.widthForMaxSpeed;
                    params.accelerationMult = sp.accelerationMult;
                    params.slowDownInWiderSections = sp.slowDown;

                    SectorEntityToken tok = hyper.addTerrain(Terrain.SLIPSTREAM, params);
                    if (tok == null) continue;
                    tok.addTag(SYNCED_SLIPSTREAM_TAG);
                    if (tok.getMemoryWithoutUpdate() != null) {
                        tok.getMemoryWithoutUpdate().set(SYNCED_SLIPSTREAM_TAG, Boolean.TRUE);
                    }
                    if (tok instanceof CampaignTerrainAPI
                            && ((CampaignTerrainAPI) tok).getPlugin() instanceof SlipstreamTerrainPlugin2) {
                        SlipstreamTerrainPlugin2 plugin = (SlipstreamTerrainPlugin2) ((CampaignTerrainAPI) tok).getPlugin();
                        plugin.setDynamic(false);
                        for (SlipSegment seg : sp.segments) {
                            plugin.addSegment(new Vector2f(seg.x, seg.y), seg.width);
                            List<SlipstreamSegment> added = plugin.getSegments();
                            if (added != null && !added.isEmpty()) {
                                added.get(added.size() - 1).bMult = seg.bMult;
                            }
                        }
                        plugin.recompute();
                    }
                    spawnedSyncedSlipstreams.add(tok);
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: could not spawn synced slipstream " + sp.id, e);
                }
            }
        }
        appliedSlipSig = sig;
    }

    private void removeSpawnedSlipstreams(LocationAPI hyper) {
        for (SectorEntityToken tok : spawnedSyncedSlipstreams) {
            if (tok == null) continue;
            try {
                hyper.removeEntity(tok);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not remove synced slipstream", e);
            }
        }
        spawnedSyncedSlipstreams.clear();
    }

    private void restoreOfficerSlipstreams(SectorAPI sector) {
        LocationAPI hyper = sector.getHyperspace();
        if (hyper != null) {
            removeSpawnedSlipstreams(hyper);
            if (slipstreamsStashed) {
                for (CampaignTerrainAPI t : stashedLocalSlipstreams) {
                    if (t == null) continue;
                    try {
                        hyper.addEntity(t);
                    } catch (RuntimeException e) {
                        log.warn("Multiplayer: could not restore local slipstream", e);
                    }
                }
            }
        }
        stashedLocalSlipstreams.clear();
        slipstreamsStashed = false;
        appliedSlipSig = null;
    }

    private void applyOfficerStorms(SectorAPI sector, List<StormWindow> windows, List<StormCell> cells) {
        LocationAPI hyper = sector.getHyperspace();
        if (hyper == null) return;
        HyperspaceTerrainPlugin plugin = findHyperspaceTerrain(hyper);
        if (plugin == null) return;
        CellStateTracker[][] active = plugin.getActiveCells();
        if (active == null || active.length == 0) return;

        // Build lookup of Commander's active cells.
        Set<Long> activeKeys = new HashSet<Long>();
        if (cells != null) {
            for (StormCell c : cells) {
                if (c == null) continue;
                if (c.i < 0 || c.i >= active.length) continue;
                CellStateTracker[] col = active[c.i];
                if (col == null || c.j < 0 || c.j >= col.length) continue;
                long key = (((long) c.i) << 32) | (c.j & 0xffffffffL);
                activeKeys.add(key);

                CellStateTracker tracker = col[c.j];
                if (tracker == null) {
                    tracker = new CellStateTracker(c.i, c.j, c.wait, c.signal);
                    col[c.j] = tracker;
                }
                tracker.state = fromStateInt(c.state);
                tracker.wait = c.wait;
                tracker.signal = c.signal;
                tracker.wane = c.wane;
            }
        }

        // Clear any Officer-only phantom storm cells inside Commander's synced windows.
        if (windows != null) {
            for (StormWindow w : windows) {
                int minI = Math.max(0, w.ci - w.radius);
                int maxI = Math.min(active.length - 1, w.ci + w.radius);
                for (int i = minI; i <= maxI; i++) {
                    CellStateTracker[] col = active[i];
                    if (col == null) continue;
                    int minJ = Math.max(0, w.cj - w.radius);
                    int maxJ = Math.min(col.length - 1, w.cj + w.radius);
                    for (int j = minJ; j <= maxJ; j++) {
                        long key = (((long) i) << 32) | (j & 0xffffffffL);
                        if (activeKeys.contains(key)) continue;
                        CellStateTracker tracker = col[j];
                        if (tracker != null && tracker.state != CellState.OFF) {
                            tracker.state = CellState.OFF;
                            tracker.wait = 0f;
                            tracker.signal = 0f;
                            tracker.wane = 0f;
                        }
                    }
                }
            }
        }
    }

    /**
     * Pure: existing orbiting jump points are synced smoothly by OrbitAndClockSyncController;
     * never strip their orbit or hard-snap (x, y) on HYPER_JUMP_SNAPSHOT.
     */
    public static boolean shouldSnapExistingJumpPoint(boolean hasOrbit, float dx, float dy) {
        if (hasOrbit) return false;
        return dx * dx + dy * dy > JUMP_DRIFT_THRESHOLD * JUMP_DRIFT_THRESHOLD;
    }

    private void applyOfficerJumps(SectorAPI sector, String locId, List<JumpPointSpec> specs) {
        LocationAPI loc = findLocationById(sector, locId);
        if (loc == null || specs == null) return;

        // Index local jump points by id and by name+destLocId for fallback matching.
        Map<String, JumpPointAPI> localById = new HashMap<String, JumpPointAPI>();
        Map<String, JumpPointAPI> localByNameDest = new HashMap<String, JumpPointAPI>();
        List<SectorEntityToken> jps = loc.getJumpPoints();
        if (jps != null) {
            for (SectorEntityToken tok : jps) {
                if (!(tok instanceof JumpPointAPI)) continue;
                JumpPointAPI jp = (JumpPointAPI) tok;
                if (jp.getId() != null) localById.put(jp.getId(), jp);
                String destLoc = "";
                if (jp.getDestinations() != null && !jp.getDestinations().isEmpty()
                        && jp.getDestinations().get(0) != null
                        && jp.getDestinations().get(0).getDestination() != null) {
                    destLoc = LocalFleetState.locationId(jp.getDestinations().get(0).getDestination().getContainingLocation());
                }
                String ndKey = (jp.getName() == null ? "" : jp.getName()) + "|" + destLoc;
                if (!localByNameDest.containsKey(ndKey)) localByNameDest.put(ndKey, jp);
            }
        }

        Set<String> activeSyncedKeys = new HashSet<String>();
        for (JumpPointSpec sp : specs) {
            if (sp == null || sp.id == null || sp.id.isEmpty()) continue;
            JumpPointAPI local = localById.get(sp.id);
            if (local == null) {
                local = localByNameDest.get((sp.name == null ? "" : sp.name) + "|" + (sp.destLocId == null ? "" : sp.destLocId));
            }
            if (local != null) {
                Vector2f p = local.getLocation();
                float dx = (p == null ? 0f : p.x) - sp.x;
                float dy = (p == null ? 0f : p.y) - sp.y;
                boolean hasOrbit = local.getOrbit() != null && local.getOrbitFocus() != null;
                if (shouldSnapExistingJumpPoint(hasOrbit, dx, dy)) {
                    String stashKey = locId + "::" + local.getId();
                    if (!stashedJumps.containsKey(stashKey)) {
                        stashedJumps.put(stashKey, new StashedJump(
                                loc, local, p == null ? 0f : p.x, p == null ? 0f : p.y, local.getOrbit()));
                    }
                    local.setOrbit(null);
                    local.setLocation(sp.x, sp.y);
                }
            } else {
                // Missing on Officer: create a synced jump point linked to the matching destination.
                String syncKey = locId + "::" + sp.id;
                activeSyncedKeys.add(syncKey);
                SectorEntityToken existing = spawnedSyncedJumps.get(syncKey);
                if (existing != null && existing.isAlive()) {
                    existing.setLocation(sp.x, sp.y);
                    continue;
                }
                try {
                    JumpPointAPI created = Global.getFactory().createJumpPoint(sp.id, sp.name);
                    if (created == null) continue;
                    created.setLocation(sp.x, sp.y);
                    if (sp.radius > 0f) created.setRadius(sp.radius);
                    created.setAutoCreateEntranceFromHyperspace(false);
                    SectorEntityToken destEntity = resolveDestinationEntity(sector, sp);
                    if (destEntity != null) {
                        String label = (sp.destLabel == null || sp.destLabel.isEmpty()) ? sp.name : sp.destLabel;
                        created.addDestination(new JumpPointAPI.JumpDestination(destEntity, label));
                    }
                    if (LocalFleetState.HYPERSPACE.equals(sp.destLocId)) {
                        created.setStandardWormholeToHyperspaceVisual();
                    } else {
                        created.setStandardWormholeToStarfieldVisual();
                    }
                    created.addTag(SYNCED_JUMP_TAG);
                    if (created.getMemoryWithoutUpdate() != null) {
                        created.getMemoryWithoutUpdate().set(SYNCED_JUMP_TAG, Boolean.TRUE);
                    }
                    loc.addEntity(created);
                    spawnedSyncedJumps.put(syncKey, created);
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: could not create synced jump point " + sp.id, e);
                }
            }
        }

        // Remove any previously spawned synced jump points in this location that Commander no longer has.
        List<String> toRemove = new ArrayList<String>();
        String prefix = locId + "::";
        for (String key : spawnedSyncedJumps.keySet()) {
            if (key.startsWith(prefix) && !activeSyncedKeys.contains(key)) {
                toRemove.add(key);
            }
        }
        for (String key : toRemove) {
            SectorEntityToken tok = spawnedSyncedJumps.remove(key);
            if (tok != null) {
                try {
                    loc.removeEntity(tok);
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: could not remove stale synced jump point", e);
                }
            }
        }
    }

    private void restoreOfficerJumps() {
        for (SectorEntityToken tok : spawnedSyncedJumps.values()) {
            if (tok == null) continue;
            LocationAPI loc = tok.getContainingLocation();
            if (loc != null) {
                try {
                    loc.removeEntity(tok);
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: could not remove synced jump point", e);
                }
            }
        }
        spawnedSyncedJumps.clear();

        for (StashedJump sj : stashedJumps.values()) {
            if (sj == null || sj.jp == null) continue;
            try {
                sj.jp.setLocation(sj.origX, sj.origY);
                if (sj.origOrbit != null) sj.jp.setOrbit(sj.origOrbit);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not restore jump point position", e);
            }
        }
        stashedJumps.clear();
    }

    // ------------------------------------------------------------------ helpers

    private static HyperspaceTerrainPlugin findHyperspaceTerrain(LocationAPI hyper) {
        if (hyper == null) return null;
        List<CampaignTerrainAPI> terrains = hyper.getTerrainCopy();
        if (terrains == null) return null;
        for (CampaignTerrainAPI t : terrains) {
            if (t != null && t.getPlugin() instanceof HyperspaceTerrainPlugin) {
                return (HyperspaceTerrainPlugin) t.getPlugin();
            }
        }
        return null;
    }

    private static LocationAPI findLocationById(SectorAPI sector, String locId) {
        if (sector == null || locId == null || locId.isEmpty()) return null;
        if (LocalFleetState.HYPERSPACE.equals(locId)) return sector.getHyperspace();
        List<StarSystemAPI> systems = sector.getStarSystems();
        if (systems != null) {
            for (StarSystemAPI sys : systems) {
                if (sys != null && locId.equals(sys.getId())) return sys;
            }
        }
        return null;
    }

    private static SectorEntityToken resolveDestinationEntity(SectorAPI sector, JumpPointSpec sp) {
        if (sector == null || sp == null) return null;
        if (sp.destEntityId != null && !sp.destEntityId.isEmpty()) {
            SectorEntityToken byId = sector.getEntityById(sp.destEntityId);
            if (byId != null) return byId;
        }
        LocationAPI destLoc = findLocationById(sector, sp.destLocId);
        if (destLoc instanceof StarSystemAPI) {
            StarSystemAPI sys = (StarSystemAPI) destLoc;
            if (sys.getCenter() != null) return sys.getCenter();
            if (sys.getStar() != null) return sys.getStar();
        }
        if (destLoc != null) {
            List<SectorEntityToken> jps = destLoc.getJumpPoints();
            if (jps != null && !jps.isEmpty()) return jps.get(0);
        }
        return null;
    }

    public static int toStateInt(CellState state) {
        if (state == null) return HyperspaceProtocol.CELL_OFF;
        switch (state) {
            case WAIT: return HyperspaceProtocol.CELL_WAIT;
            case SIGNAL: return HyperspaceProtocol.CELL_SIGNAL;
            case STORM: return HyperspaceProtocol.CELL_STORM;
            case STORM_WANE: return HyperspaceProtocol.CELL_STORM_WANE;
            default: return HyperspaceProtocol.CELL_OFF;
        }
    }

    public static CellState fromStateInt(int s) {
        switch (s) {
            case HyperspaceProtocol.CELL_WAIT: return CellState.WAIT;
            case HyperspaceProtocol.CELL_SIGNAL: return CellState.SIGNAL;
            case HyperspaceProtocol.CELL_STORM: return CellState.STORM;
            case HyperspaceProtocol.CELL_STORM_WANE: return CellState.STORM_WANE;
            default: return CellState.OFF;
        }
    }
}
