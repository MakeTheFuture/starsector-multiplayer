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
import com.makethefuture.multiplayer.net.Phase2Protocol;
import com.makethefuture.multiplayer.net.RegionAuthorityModel;
import com.makethefuture.multiplayer.net.Phase2Protocol.EntityState;
import com.makethefuture.multiplayer.net.Phase2Protocol.Known;
import com.makethefuture.multiplayer.net.Phase2Protocol.LocalChanges;
import com.makethefuture.multiplayer.net.Phase2Protocol.ReconcilePlan;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignTerrainAPI;
import com.fs.starfarer.api.campaign.CustomCampaignEntityAPI;
import com.fs.starfarer.api.campaign.JumpPointAPI;
import com.fs.starfarer.api.campaign.CircularOrbitWithSpinAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.OrbitAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.DerelictShipEntityPlugin;
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.special.ShipRecoverySpecial;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin;

/**
 * 0.3.0: generic sync of custom campaign objects: derelict ships, caches, comm relays, nav buoys,
 * sensor arrays, beacons, debris fields and any other custom campaign entity (including modded ones).
 *
 * Commander (authoritative): every 1.5 s, and straight away when the set of objects changes, sends
 * ENTITY_SNAPSHOT for its own location and the Officer's location, listing every syncable object.
 *
 * Officer: compares its own objects with the Commander's list. Objects gone on the Commander are
 * removed; new ones are created; faction changes (captured relays and so on) are copied; positions
 * follow the Commander. Before applying, it checks whether the Officer removed or captured an object
 * locally since the last update, and reports that to the Commander with ENTITY_EVENT.
 *
 * Never touched: planets, stars, jump points, and any object that has a real market (stations,
 * colonies). Objects created on the Officer are tagged and removed before every save and on load,
 * so nothing co-op related is written into a save. Faction changes made to objects that exist in the
 * Officer's own save are put back before saving too.
 */
public final class CustomEntitySyncController {
    private static final Logger log = Global.getLogger(CustomEntitySyncController.class);

    /** Marks objects created on the Officer from the Commander's list. */
    public static final String SPAWNED_FLAG = "$multiplayerSyncedEntity";
    /** Faction an object had in the Officer's own save before co-op changed it. */
    public static final String PREV_FACTION = "$multiplayerSyncedEntityPrevFaction";
    public static final String PREV_MARKET_FACTION = "$multiplayerSyncedStationPrevMarketFaction";
    public static final String PREV_SCAVENGED = "$multiplayerSyncedEntityPrevScavenged";

    public static final long SNAPSHOT_INTERVAL_MS = 1500;
    private static final long SPAWN_RETRY_MS = 10000;
    private static final float MOVE_EPSILON = 2f;

    private static CustomEntitySyncController instance;

    public static synchronized CustomEntitySyncController get() {
        if (instance == null) instance = new CustomEntitySyncController();
        return instance;
    }

    // ---------------- Commander
    private long lastSnapshotMs = 0;
    private long seq = 0;
    private final Set<String> sharedLocs = new HashSet<String>();
    private final Map<String, String> lastIds = new HashMap<String, String>();
    private boolean commanderDirty = true;

    // ---------------- Officer
    private final Map<String, Received> received = new HashMap<String, Received>();
    private int seenWorldAuthSerial = -1;
    private final List<MultiplayerMessage> inbox = new ArrayList<MultiplayerMessage>();
    private final Map<String, Long> spawnFailedAt = new HashMap<String, Long>();
    private final Map<String, Set<String>> pendingRemoved = new HashMap<String, Set<String>>();
    private final Map<String, Map<String, String>> pendingFaction = new HashMap<String, Map<String, String>>();
    private boolean officerActive = false;
    private boolean saving = false;
    /**
     * Objects from the Officer's own save that co-op removed because the Commander no longer has them.
     * They are put back before every save, when the link ends, and on load, so the Officer's save is not changed.
     * Objects the Officer itself salvaged are not in this list and stay removed.
     */
    private final Map<String, Stashed> stashed = new LinkedHashMap<String, Stashed>();
    /**
     * Debris fields from the Officer's own save that the Officer salvaged or removed.
     * Their ids are kept so that, after a save and reload puts them back, they are removed again.
     */
    private final Set<String> officerRemovedOwn = new HashSet<String>();
    private String lastSummary = null;

    private static final class Stashed {
        final LocationAPI loc;
        final SectorEntityToken e;
        final MarketAPI market;
        final boolean wasInEconomy;
        Stashed(LocationAPI loc, SectorEntityToken e, MarketAPI market, boolean wasInEconomy) {
            this.loc = loc; this.e = e; this.market = market; this.wasInEconomy = wasInEconomy;
        }
    }

    /** World-drift mismatch: force the next object snapshot for locId to be re-applied in full. */
    public void requestResync(String locId) {
        commanderDirty = true;
        Received r = locId == null ? null : received.get(locId);
        if (r != null) r.appliedSeq = -2;
    }

    /** Marks Commander's entity snapshot dirty so the next frame sends an immediate update. */
    public void markCommanderDirty() {
        commanderDirty = true;
    }

    private static final class Received {
        long seq = -1;
        long appliedSeq = -2;
        int epoch = 0;
        boolean acceptAnySeq = false;
        Map<String, EntityState> list = new LinkedHashMap<String, EntityState>();
        /** Objects as they were right after the last apply. */
        Map<String, Known> known = new LinkedHashMap<String, Known>();
        boolean applied = false;
    }

    // ====================================================================== loop

    public void advance() {
        advance(null);
    }

    public void advance(String officerLoc) {
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        flushDeferredRemovals();
        flushDeferredEvents(sector);
        MultiplayerSession session = MultiplayerSession.get();
        List<MultiplayerMessage> msgs = session.drainEntityUpdates();
        if (!session.isLinked()) {
            if (officerActive) cleanupOfficer(sector, "link ended");
            else if (pendingCleanup && deferredRemovals.isEmpty()) finishPendingCleanup(sector);
            resetCommander();
            return;
        }
        if (pendingCleanup && deferredRemovals.isEmpty()) finishPendingCleanup(sector);
        if (saving) return;
        int authSerial = session.getWorldAuthSerial();
        if (authSerial != seenWorldAuthSerial) {
            seenWorldAuthSerial = authSerial;
            // The new authority may restart its snapshot numbering.
            for (Received r : received.values()) r.acceptAnySeq = true;
        }
        CampaignFleetAPI myPf = sector.getPlayerFleet();
        String myLocId = (myPf != null && myPf.getContainingLocation() != null)
                ? LocalFleetState.locationId(myPf.getContainingLocation()) : "";
        if (!session.isLocalSpectator() && session.isRegionAuthorityForLocation(myLocId)) {
            // Authority handoff: keep every live object exactly where it is and only take over sync ownership.
            // Deleting and respawning here would restore old save copies (e.g. a relay at its old orbit phase).
            if (officerActive) adoptLiveEntitiesOnHandoff(sector);
            for (MultiplayerMessage m : msgs) if (m.is(Phase2Protocol.ENTITY_EVENT)) applyOfficerEvent(sector, m);
            commanderAdvance(sector, officerLoc);
        } else {
            resetCommander();
            inbox.addAll(msgs);
            officerAdvance(sector);
        }
    }

    // ====================================================================== Commander

    private void commanderAdvance(SectorAPI sector, String officerLoc) {
        long now = System.currentTimeMillis();
        LinkedHashMap<String, LocationAPI> locs = sharedLocations(sector, officerLoc);
        MultiplayerSession sess = MultiplayerSession.get();
        for (String id : new ArrayList<String>(locs.keySet())) {
            if (!sess.isRegionAuthorityForLocation(id)) locs.remove(id);
        }
        for (String old : new ArrayList<String>(sharedLocs)) {
            if (!locs.containsKey(old)) {
                // Another authority now owns this location; its objects must remain.
                if (sess.isRegionAuthorityForLocation(old)) {
                    sess.send(Phase2Protocol.entityClearMessage(old));
                }
                sharedLocs.remove(old);
                lastIds.remove(old);
            }
        }
        boolean due = now - lastSnapshotMs >= SNAPSHOT_INTERVAL_MS;
        if (!due && !commanderDirty) return;
        // Check for changes cheaply between interval ticks.
        Map<String, List<EntityState>> captured = new LinkedHashMap<String, List<EntityState>>();
        boolean changed = false;
        for (Map.Entry<String, LocationAPI> e : locs.entrySet()) {
            List<EntityState> list = capture(e.getValue());
            captured.put(e.getKey(), list);
            String ids = idSignature(list);
            if (!ids.equals(lastIds.get(e.getKey()))) changed = true;
        }
        if (!due && !changed) { commanderDirty = false; return; }
        lastSnapshotMs = now;
        commanderDirty = false;
        seq++;
        for (Map.Entry<String, List<EntityState>> e : captured.entrySet()) {
            sharedLocs.add(e.getKey());
            lastIds.put(e.getKey(), idSignature(e.getValue()));
            MultiplayerMessage sm = Phase2Protocol.entitySnapshotMessage(e.getKey(), seq, e.getValue());
            String regId = regionIdForSnapshot(e.getKey());
            if (!regId.isEmpty()) sm.put("reg", regId).put("ep", MultiplayerSession.get().getRegionEpoch(regId));
            MultiplayerSession.get().send(sm);
        }
    }

    private static String idSignature(List<EntityState> list) {
        StringBuilder sb = new StringBuilder();
        for (EntityState s : list) sb.append(s.id).append('|').append(s.faction).append('|').append(s.flag ? 1 : 0).append(';');
        return sb.toString();
    }

    static LinkedHashMap<String, LocationAPI> sharedLocations(SectorAPI sector, String officerLoc) {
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
        return locs;
    }

    private void resetCommander() {
        sharedLocs.clear();
        lastIds.clear();
        commanderDirty = true;
    }

    private void applyOfficerEvent(SectorAPI sector, MultiplayerMessage m) {
        String locId = m.get("loc", "");
        String id = m.get("id", "");
        String ev = m.get("ev", "");
        if (id.isEmpty()) return;
        LocationAPI loc = PartnerFleetController.resolveLocation(sector, locId);
        if (loc == null) return;
        SectorEntityToken e = find(loc, id);
        if (e == null) return;
        if (Phase2Protocol.EVENT_REMOVED.equals(ev) && (isInUse(e) || isDeferredRemoval(e))) {
            // 0.5.0: the player is using this object; apply the partner's removal after the dialog closes.
            deferredEvents.add(m);
            return;
        }
        commanderDirty = true;
        try {
            if (Phase2Protocol.EVENT_REMOVED.equals(ev)) {
                if (isDebris(e)) {
                    DebrisFieldTerrainPlugin p = debrisPlugin(e);
                    if (p != null) p.setScavenged(Boolean.TRUE);
                }
                if (isSyncableStation(e)) {
                    MarketAPI mk = e.getMarket();
                    if (isStandaloneStationMarket(e, mk) && mk.isInEconomy() && sector.getEconomy() != null) {
                        sector.getEconomy().removeMarket(mk);
                    }
                }
                removeCleanly(loc, e);
                log.info("Multiplayer: partner removed " + safeName(e) + " in " + locId);
            } else if (Phase2Protocol.EVENT_FACTION.equals(ev)) {
                String fac = m.get("fac", "");
                if (isDebris(e)) {
                    DebrisFieldTerrainPlugin p = debrisPlugin(e);
                    if (p != null && "scavenged".equals(fac)) {
                        p.setScavenged(Boolean.TRUE);
                        return;
                    }
                }
                if (!fac.isEmpty() && factionKnown(fac)) {
                    e.setFaction(fac);
                    if (isSyncableStation(e)) {
                        MarketAPI mk = e.getMarket();
                        if (isStandaloneStationMarket(e, mk)) mk.setFactionId(fac);
                    }
                    log.info("Multiplayer: partner changed the owner of " + safeName(e) + " to " + fac);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("Multiplayer: could not apply a partner change to " + id, ex);
        }
    }

    // ====================================================================== capture

    /** All syncable objects in a location. */
    static List<EntityState> capture(LocationAPI loc) {
        List<EntityState> out = new ArrayList<EntityState>();
        if (loc == null) return out;
        Set<String> seen = new HashSet<String>();
        List<CustomCampaignEntityAPI> custom;
        try {
            custom = loc.getCustomEntities();
        } catch (RuntimeException e) {
            custom = null;
        }
        if (custom != null) {
            for (CustomCampaignEntityAPI e : new ArrayList<CustomCampaignEntityAPI>(custom)) {
                String kind = null;
                if (isSyncableCustom(e)) kind = Phase2Protocol.KIND_CUSTOM;
                else if (isSyncableStation(e)) kind = Phase2Protocol.KIND_STATION;
                if (kind == null) continue;
                EntityState s = captureOne(e, kind);
                if (s != null && seen.add(s.id)) out.add(s);
            }
        }
        List<CampaignTerrainAPI> terrain;
        try {
            terrain = loc.getTerrainCopy();
        } catch (RuntimeException e) {
            terrain = null;
        }
        if (terrain != null) {
            for (CampaignTerrainAPI t : new ArrayList<CampaignTerrainAPI>(terrain)) {
                if (!isDebris(t)) continue;
                EntityState s = captureOne(t, Phase2Protocol.KIND_TERRAIN);
                if (s != null && seen.add(s.id)) out.add(s);
            }
        }
        return out;
    }

    /** Pure-ish filter: custom entities that are safe to sync. */
    static boolean isSyncableCustom(SectorEntityToken e) {
        if (e == null) return false;
        if (e instanceof PlanetAPI || e instanceof JumpPointAPI || e instanceof CampaignFleetAPI) return false;
        if (e instanceof CampaignTerrainAPI) return false;
        try {
            if (e.isExpired()) return false;
            String type = e.getCustomEntityType();
            if (type == null || type.trim().isEmpty()) return false;
            if ("orbital_junk".equals(type)) return false;
            // Dropped cargo pods are owned by SpaceEntitiesSyncController (which syncs their cargo stacks);
            // never let the Officer custom-entity sweep delete a pod dropped locally by a Rider or Officer.
            if (SpaceEntitiesSyncController.isCargoPods(e)) return false;
            if (e.getId() == null || e.getId().isEmpty()) return false;
            MarketAPI mk = e.getMarket();
            if (mk != null && !mk.isPlanetConditionMarketOnly()) return false;
        } catch (RuntimeException ex) {
            return false;
        }
        return true;
    }

    /** 0.10.0: Pure helper — true ONLY when mk is a standalone station market owned directly by entity e, never a planet-backed colony market. */
    public static boolean isStandaloneStationMarket(boolean hasMarket, boolean planetConditionOnly,
                                                    boolean primaryIsEntity, boolean hasPlanetEntity,
                                                    boolean planetIsEntity) {
        return hasMarket && !planetConditionOnly && primaryIsEntity && (!hasPlanetEntity || planetIsEntity);
    }

    static boolean isStandaloneStationMarket(SectorEntityToken e, MarketAPI mk) {
        if (e == null || mk == null) return false;
        return isStandaloneStationMarket(true, mk.isPlanetConditionMarketOnly(),
                mk.getPrimaryEntity() == e, mk.getPlanetEntity() != null, mk.getPlanetEntity() == e);
    }

    /** 0.4.0/0.10.0: standalone orbital/market stations ONLY (never a planet's orbital station). */
    static boolean isSyncableStation(SectorEntityToken e) {
        if (e == null) return false;
        if (e instanceof PlanetAPI || e instanceof JumpPointAPI || e instanceof CampaignFleetAPI) return false;
        if (e instanceof CampaignTerrainAPI) return false;
        try {
            if (e.isExpired()) return false;
            String type = e.getCustomEntityType();
            if (type == null || type.trim().isEmpty()) return false;
            if ("orbital_junk".equals(type)) return false;
            if (e.getId() == null || e.getId().isEmpty()) return false;
            MarketAPI mk = e.getMarket();
            return isStandaloneStationMarket(e, mk);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    static String kindOf(SectorEntityToken e) {
        if (isDebris(e)) return Phase2Protocol.KIND_TERRAIN;
        if (isSyncableStation(e)) return Phase2Protocol.KIND_STATION;
        return Phase2Protocol.KIND_CUSTOM;
    }

    static boolean isDebris(SectorEntityToken e) {
        if (!(e instanceof CampaignTerrainAPI)) return false;
        try {
            return ((CampaignTerrainAPI) e).getPlugin() instanceof DebrisFieldTerrainPlugin;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    static DebrisFieldTerrainPlugin debrisPlugin(SectorEntityToken e) {
        if (!(e instanceof CampaignTerrainAPI)) return null;
        try {
            Object p = ((CampaignTerrainAPI) e).getPlugin();
            return p instanceof DebrisFieldTerrainPlugin ? (DebrisFieldTerrainPlugin) p : null;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static EntityState captureOne(SectorEntityToken e, String kind) {
        try {
            EntityState s = new EntityState();
            s.id = e.getId();
            s.kind = kind;
            s.type = Phase2Protocol.KIND_TERRAIN.equals(kind) ? ((CampaignTerrainAPI) e).getType() : e.getCustomEntityType();
            if (s.type == null) s.type = "";
            s.name = e.getName() == null ? "" : e.getName();
            s.faction = e.getFaction() == null || e.getFaction().getId() == null ? "" : e.getFaction().getId();
            if (Phase2Protocol.KIND_STATION.equals(kind)) {
                MarketAPI mk = e.getMarket();
                if (mk != null && mk.getFactionId() != null && !mk.getFactionId().isEmpty()) {
                    s.faction = mk.getFactionId();
                }
            }
            Vector2f p = e.getLocation();
            s.x = p == null ? 0f : p.x;
            s.y = p == null ? 0f : p.y;
            s.facing = e.getFacing();
            s.radius = e.getRadius();
            if (Phase2Protocol.KIND_TERRAIN.equals(kind)) {
                DebrisFieldTerrainPlugin dp = debrisPlugin(e);
                if (dp != null) {
                    DebrisFieldTerrainPlugin.DebrisFieldParams dp2 = dp.getParams();
                    if (dp2 != null) {
                        s.extra = encodeDebris(dp2.bandWidthInEngine, dp2.density, dp2.middleRadius, dp2.minSize,
                                dp2.maxSize, dp2.source == null ? "" : dp2.source.name(), e.getRadius(), orbitOf(e));
                    }
                    s.flag = Boolean.TRUE.equals(dp.isScavenged());
                }
            } else {
                Object plugin = e.getCustomPlugin();
                if (plugin instanceof DerelictShipEntityPlugin) {
                    DerelictShipEntityPlugin.DerelictShipData d = ((DerelictShipEntityPlugin) plugin).getData();
                    if (d != null && d.ship != null) {
                        String v = d.ship.variantId;
                        if ((v == null || v.isEmpty()) && d.ship.variant != null) v = d.ship.variant.getHullVariantId();
                        String c = d.ship.condition == null ? "" : d.ship.condition.name();
                        if (v != null && !v.isEmpty() && v.indexOf('/') < 0) s.extra = v + "/" + c;
                    }
                }
                String orb = encodeOrbit(e);
                if (!orb.isEmpty()) s.extra = (s.extra == null ? "" : s.extra) + "|" + orb;
            }
            return s;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String trim(float f) {
        return com.makethefuture.multiplayer.net.WireCodec.roundedInt(f);
    }

    private static String trimDec(float f) {
        return com.makethefuture.multiplayer.net.WireCodec.fixed2(f, "0.50");
    }

    static SectorEntityToken find(LocationAPI loc, String id) {
        for (CustomCampaignEntityAPI e : loc.getCustomEntities()) {
            if (id.equals(e.getId()) && (isSyncableCustom(e) || isSyncableStation(e))) return e;
        }
        try {
            for (CampaignTerrainAPI t : loc.getTerrainCopy()) {
                if (id.equals(t.getId()) && isDebris(t)) return t;
            }
        } catch (RuntimeException ex) {
            // no terrain
        }
        return null;
    }

    static Map<String, SectorEntityToken> localObjects(LocationAPI loc) {
        Map<String, SectorEntityToken> out = new LinkedHashMap<String, SectorEntityToken>();
        for (EntityState s : capture(loc)) {
            SectorEntityToken e = find(loc, s.id);
            if (e != null) out.put(s.id, e);
        }
        return out;
    }

    // ====================================================================== Officer

    private void officerAdvance(SectorAPI sector) {
        officerActive = true;
        for (MultiplayerMessage m : inbox) {
            String loc = m.get("loc", "");
            if (loc.isEmpty()) continue;
            if (m.is(Phase2Protocol.ENTITY_SNAPSHOT)) {
                if (!acceptEntitySnapshotRegion(loc, m.get("reg", ""), m.getInt("ep", 0), entityEpochTracker,
                        MultiplayerSession.get().getRegionSnapshot())) {
                    staleEntitySnapshotsDropped++;
                    continue;
                }
                Received r = received.get(loc);
                if (r == null) { r = new Received(); received.put(loc, r); }
                int ep = m.getInt("ep", 0);
                if (ep > r.epoch) {
                    if (r.seq >= 0) r.acceptAnySeq = true;
                    r.epoch = ep;
                }
                long s = m.getLong("seq", 0);
                if (s < r.seq && !r.acceptAnySeq) continue;
                if (r.acceptAnySeq) r.appliedSeq = -2; // Apply the new authority's state even if its sequence matches.
                r.acceptAnySeq = false;
                r.seq = s;
                r.list = Phase2Protocol.entitiesById(Phase2Protocol.decodeEntities(m.get("e", "")));
            } else if (m.is(Phase2Protocol.ENTITY_CLEAR)) {
                if (received.remove(loc) != null) restoreStashed(loc, false);
            }
        }
        inbox.clear();

        int removed = 0, spawned = 0, changed = 0, reported = 0;
        for (Map.Entry<String, Received> en : received.entrySet()) {
            String locId = en.getKey();
            Received r = en.getValue();
            LocationAPI loc = PartnerFleetController.resolveLocation(sector, locId);
            if (loc == null || r.seq < 0) continue;

            Map<String, SectorEntityToken> objs = localObjects(loc);
            Map<String, EntityState> local = new LinkedHashMap<String, EntityState>();
            for (Map.Entry<String, SectorEntityToken> o : objs.entrySet()) {
                EntityState s = captureOne(o.getValue(), kindOf(o.getValue()));
                if (s != null) local.put(o.getKey(), s);
            }

            Set<String> pendRm = pendingRemoved.get(locId);
            if (pendRm == null) { pendRm = new HashSet<String>(); pendingRemoved.put(locId, pendRm); }
            Map<String, String> pendFac = pendingFaction.get(locId);
            if (pendFac == null) { pendFac = new HashMap<String, String>(); pendingFaction.put(locId, pendFac); }

            // 1. What did the Officer change locally since we last applied the Commander's list?
            // Spectators are strictly read-only mirrors and never report local ENTITY_EVENT mutations.
            // Ride-Along Riders mirror the Host's world; their local debris expiry or mismatches are never reported back.
            if (r.applied && !MultiplayerSession.get().isLocalSpectator() && !RiderFleetController.get().isLocalRider()) {
                LocalChanges c = Phase2Protocol.detectLocalChanges(r.known, local);
                for (String id : c.removed) {
                    if (pendRm.add(id)) {
                        MultiplayerSession.get().send(Phase2Protocol.entityEventMessage(locId, id, Phase2Protocol.EVENT_REMOVED, ""));
                        officerRemovedOwn.add(locId + "/" + id);
                        reported++;
                    }
                }
                for (Map.Entry<String, String> f : c.factionChanged.entrySet()) {
                    pendFac.put(f.getKey(), f.getValue());
                    MultiplayerSession.get().send(Phase2Protocol.entityEventMessage(locId, f.getKey(), Phase2Protocol.EVENT_FACTION, f.getValue()));
                    reported++;
                }
                for (String id : c.flagSet) {
                    SectorEntityToken de = objs.get(id);
                    if (de != null && !isSpawned(de) && !de.getMemoryWithoutUpdate().contains(PREV_SCAVENGED)) {
                        de.getMemoryWithoutUpdate().set(PREV_SCAVENGED, Boolean.FALSE);
                    }
                    MultiplayerSession.get().send(Phase2Protocol.entityEventMessage(locId, id, Phase2Protocol.EVENT_FACTION, "scavenged"));
                    reported++;
                }
            }

            if (r.appliedSeq == r.seq && reported == 0) {
                followPositions(objs, r.list);
                continue;
            }
            boolean firstApplyForLoc = !r.applied;
            r.appliedSeq = r.seq;
            if (firstApplyForLoc) {
                WorldDriftChecksumController.get().noteGraceWindow("custom-entity-sync");
            }

            // Pending reports are done once the Commander agrees.
            for (String id : new ArrayList<String>(pendRm)) if (!r.list.containsKey(id)) pendRm.remove(id);
            for (String id : r.list.keySet()) {
                if (officerRemovedOwn.contains(locId + "/" + id)) pendRm.add(id);
            }
            for (String id : new ArrayList<String>(pendFac.keySet())) {
                EntityState c = r.list.get(id);
                if (c == null || pendFac.get(id).equals(c.faction)) pendFac.remove(id);
            }

            // 2. Apply the Commander's list.
            ReconcilePlan plan = Phase2Protocol.planReconcile(r.list, local, pendRm, pendFac);
            for (String id : plan.remove) {
                SectorEntityToken e = objs.get(id);
                if (e == null) continue;
                // 0.5.0: leave an object alone while the player is using it; it is removed after the dialog closes.
                if (isInUse(e) || isDeferredRemoval(e)) continue;
                try {
                    String key = locId + "/" + id;
                    boolean ownRemoval = pendRm.contains(id) || officerRemovedOwn.contains(key);
                    MarketAPI stMarket = null;
                    boolean stInEcon = false;
                    if (isSyncableStation(e)) {
                        stMarket = e.getMarket();
                        stInEcon = isStandaloneStationMarket(e, stMarket) && stMarket.isInEconomy();
                        if (stInEcon && sector.getEconomy() != null) {
                            sector.getEconomy().removeMarket(stMarket);
                        }
                    }
                    if (!isSpawned(e) && !ownRemoval) {
                        // From the Officer's own save and not salvaged by the Officer: keep it for restoring later.
                        stashed.put(key, new Stashed(loc, e, stMarket, stInEcon));
                    }
                    removeCleanly(loc, e);
                    objs.remove(id);
                    removed++;
                } catch (RuntimeException ex) {
                    log.warn("Multiplayer: could not remove a synced object " + id, ex);
                }
            }
            for (EntityState s : plan.spawn) {
                String key = locId + "/" + s.id;
                Stashed own = stashed.get(key);
                if (own != null) {
                    // The Officer's own object was set aside earlier and the Commander has it again: put it back.
                    restoreStashed(null, false, key);
                    SectorEntityToken back = find(loc, s.id);
                    if (back != null) { objs.put(s.id, back); spawned++; continue; }
                }
                Long failed = spawnFailedAt.get(key);
                if (failed != null && System.currentTimeMillis() - failed.longValue() < SPAWN_RETRY_MS) continue;
                SectorEntityToken e = spawn(loc, s);
                if (e == null) { spawnFailedAt.put(key, Long.valueOf(System.currentTimeMillis())); continue; }
                spawnFailedAt.remove(key);
                objs.put(s.id, e);
                spawned++;
            }
            for (Map.Entry<String, String> f : plan.setFaction.entrySet()) {
                SectorEntityToken e = objs.get(f.getKey());
                if (e == null || !factionKnown(f.getValue())) continue;
                try {
                    rememberFaction(e);
                    e.setFaction(f.getValue());
                    WorldProgressSyncController.get().noteExternalRelayFaction(e, f.getValue());
                    if (isSyncableStation(e) && !isSpawned(e)) {
                        MarketAPI mk = e.getMarket();
                        if (isStandaloneStationMarket(e, mk)) mk.setFactionId(f.getValue());
                    }
                    changed++;
                } catch (RuntimeException ex) {
                    log.warn("Multiplayer: could not change the owner of a synced object " + f.getKey(), ex);
                }
            }
            for (String id : plan.setFlag) {
                DebrisFieldTerrainPlugin p = debrisPlugin(objs.get(id));
                if (p != null) {
                    try {
                        SectorEntityToken de = objs.get(id);
                        if (de != null && !isSpawned(de) && !de.getMemoryWithoutUpdate().contains(PREV_SCAVENGED)) {
                            de.getMemoryWithoutUpdate().set(PREV_SCAVENGED, Boolean.valueOf(p.isScavenged()));
                        }
                        p.setScavenged(Boolean.TRUE);
                        changed++;
                    } catch (RuntimeException ex) { /* ignore */ }
                }
            }
            for (EntityState s : plan.update) {
                SectorEntityToken e = objs.get(s.id);
                if (e == null) continue;
                if (s.name != null && !s.name.isEmpty() && !s.name.equals(e.getName())) {
                    try { e.setName(s.name); } catch (RuntimeException ex) { /* ignore */ }
                }
                if (Phase2Protocol.KIND_TERRAIN.equals(s.kind) && isDebris(e) && s.extra != null && s.extra.startsWith("d2;")) {
                    syncExistingDebris(loc, e, decodeDebris(s.extra, s.radius));
                }
            }
            followPositions(objs, r.list);

            // 3. Remember what the Officer sees now, to detect the Officer's own changes next time.
            r.known.clear();
            Map<String, SectorEntityToken> after = localObjects(loc);
            for (String id : r.list.keySet()) {
                SectorEntityToken e = after.get(id);
                if (e == null) continue;
                EntityState s = captureOne(e, kindOf(e));
                if (s != null) r.known.put(id, new Known(s.faction, s.flag));
            }
            r.applied = true;
        }

        if (removed + spawned + changed + reported > 0) {
            String summary = "removed " + removed + ", added " + spawned + ", updated " + changed
                    + ", reported " + reported + " own changes";
            if (!summary.equals(lastSummary)) {
                lastSummary = summary;
                log.info("Multiplayer: synced objects (Officer) - " + summary);
            }
        }
    }

    private static void followPositions(Map<String, SectorEntityToken> objs, Map<String, EntityState> list) {
        for (EntityState s : list.values()) {
            SectorEntityToken e = objs.get(s.id);
            if (e == null) continue;
            try {
                Vector2f p = e.getLocation();
                if (p == null) continue;
                if (Math.abs(p.x - s.x) + Math.abs(p.y - s.y) <= MOVE_EPSILON) continue;
                if (isDebris(e) && s.extra != null && s.extra.startsWith("d2;")) {
                    DebrisInfo di = decodeDebris(s.extra, s.radius);
                    if (!di.focus.isEmpty()) {
                        boolean orbiting = e.getOrbit() != null && e.getOrbitFocus() != null;
                        if (!orbiting) {
                            applyDebrisOrbit(e.getContainingLocation(), e, di);
                        } else {
                            String curFocus = e.getOrbitFocus().getId() == null ? "" : e.getOrbitFocus().getId();
                            boolean sameTrack = sameOrbitTrack(curFocus, e.getCircularOrbitRadius(), e.getCircularOrbitPeriod(),
                                    di.focus, di.orbitRadius, di.orbitDays);
                            float dx = p.x - s.x, dy = p.y - s.y;
                            if (shouldReanchorOrbitingEntity(true, sameTrack, (float) Math.sqrt(dx * dx + dy * dy))) {
                                applyDebrisOrbit(e.getContainingLocation(), e, di);
                            }
                        }
                        continue;
                    }
                }
                OrbitInfo oi = decodeOrbit(s.extra);
                if (oi != null) {
                    // Orbit details known: if already on the same orbit track, OrbitAndClockSyncController eases
                    // its angle smoothly — never hard-snap or teleport it on periodic object snapshots.
                    boolean orbiting = e.getOrbit() != null && e.getOrbitFocus() != null;
                    String curFocus = orbiting && e.getOrbitFocus().getId() != null ? e.getOrbitFocus().getId() : "";
                    boolean sameTrack = orbiting && sameOrbitTrack(curFocus, e.getCircularOrbitRadius(),
                            e.getCircularOrbitPeriod(), oi.focus, oi.radius, oi.days);
                    float dx = p.x - s.x, dy = p.y - s.y;
                    if (shouldReanchorOrbitingEntity(orbiting, sameTrack, (float) Math.sqrt(dx * dx + dy * dy))) {
                        applyOrbit(e.getContainingLocation(), e, oi);
                    }
                    continue;
                }
                if (e.getOrbit() != null) {
                    // Any orbiting entity: never hard-snap its location; OrbitAndClockSyncController owns its orbit.
                    continue;
                }
                e.setLocation(s.x, s.y);
                if (f0(e.getFacing()) != f0(s.facing) && e.getOrbit() == null) e.setFacing(s.facing);
            } catch (RuntimeException ex) {
                // leave it where it is
            }
        }
    }

    private static float f0(float f) { return Math.round(f); }

    private static void rememberFaction(SectorEntityToken e) {
        if (e.getMemoryWithoutUpdate().contains(SPAWNED_FLAG)) return;
        if (!e.getMemoryWithoutUpdate().contains(PREV_FACTION)) {
            String f = e.getFaction() == null ? "" : e.getFaction().getId();
            e.getMemoryWithoutUpdate().set(PREV_FACTION, f == null ? "" : f);
        }
        if (isSyncableStation(e) && !e.getMemoryWithoutUpdate().contains(PREV_MARKET_FACTION)) {
            MarketAPI mk = e.getMarket();
            if (mk != null && mk.getFactionId() != null) {
                e.getMemoryWithoutUpdate().set(PREV_MARKET_FACTION, mk.getFactionId());
            }
        }
    }

    /** Creates one object on the Officer from the Commander's description. Null if it cannot be created. */
    static SectorEntityToken spawn(LocationAPI loc, EntityState s) {
        try {
            if (s.type == null || s.type.isEmpty()) return null;
            String fac = s.faction == null || s.faction.isEmpty() || !factionKnown(s.faction) ? null : s.faction;
            SectorEntityToken e;
            if (Phase2Protocol.KIND_TERRAIN.equals(s.kind)) {
                DebrisInfo di = decodeDebris(s.extra, s.radius);
                DebrisFieldTerrainPlugin.DebrisFieldParams params =
                        new DebrisFieldTerrainPlugin.DebrisFieldParams(di.band, di.density, 1000000f, 0f);
                if (di.middle > 0f) params.middleRadius = di.middle;
                if (di.minSize > 0f) params.minSize = di.minSize;
                if (di.maxSize > 0f) params.maxSize = di.maxSize;
                if (!di.source.isEmpty()) {
                    try {
                        params.source = DebrisFieldTerrainPlugin.DebrisFieldSource.valueOf(di.source);
                    } catch (IllegalArgumentException ex) {
                        // keep the default
                    }
                }
                e = loc.addTerrain(s.type, params);
            } else {
                Object pluginParams = null;
                String[] parts = stripOrbit(s.extra).split("/");
                if (parts.length >= 1 && !parts[0].isEmpty() && variantExists(parts[0])) {
                    ShipRecoverySpecial.ShipCondition cond = ShipRecoverySpecial.ShipCondition.WRECKED;
                    try {
                        if (parts.length >= 2 && !parts[1].isEmpty()) cond = ShipRecoverySpecial.ShipCondition.valueOf(parts[1]);
                    } catch (IllegalArgumentException ex) {
                        cond = ShipRecoverySpecial.ShipCondition.WRECKED;
                    }
                    pluginParams = new DerelictShipEntityPlugin.DerelictShipData(
                            new ShipRecoverySpecial.PerShipData(parts[0], cond), false);
                }
                // 0.5.0: a derelict ship without its ship details crashes when salvaged
                // ("Undersized survivor count/list"). If the ship or its design is missing or unknown on
                // this game, do not show that derelict at all.
                if (pluginParams == null && isDerelictType(s.type)) return null;
                if (isOrbitalJunk(s)) {
                    e = addCustomWithSize(loc, s, fac, pluginParams, s.radius > 0 ? s.radius : 0f,
                            ORBITAL_JUNK_SIZE, ORBITAL_JUNK_SIZE);
                } else if (pluginParams != null) {
                    e = loc.addCustomEntity(s.id, emptyToNull(s.name), s.type, fac, pluginParams);
                } else {
                    e = loc.addCustomEntity(s.id, emptyToNull(s.name), s.type, fac);
                }
            }
            if (e == null) return null;
            if (Phase2Protocol.KIND_TERRAIN.equals(s.kind) && s.id != null && !s.id.isEmpty()) e.setId(s.id);
            if (Phase2Protocol.KIND_TERRAIN.equals(s.kind) && isDebris(e)) {
                DebrisInfo di = decodeDebris(s.extra, s.radius);
                float r = di.entityRadius > 0f ? di.entityRadius : di.band;
                if (r > 0f && e instanceof com.fs.starfarer.api.campaign.CampaignTerrainAPI) {
                    ((com.fs.starfarer.api.campaign.CampaignTerrainAPI) e).setRadius(r);
                }
                try {
                    e.setSensorProfile(1f);
                    e.getDetectedRangeMod().modifyFlat("gen", DebrisFieldTerrainPlugin.computeDetectionRange(di.band));
                } catch (RuntimeException ex) { /* ignore */ }
                if (!applyDebrisOrbit(loc, e, di)) e.setFixedLocation(s.x, s.y);
            } else {
                OrbitInfo oi = decodeOrbit(s.extra);
                if (oi == null || !applyOrbit(loc, e, oi)) e.setFixedLocation(s.x, s.y);
            }
            e.setFacing(s.facing);
            if (s.radius > 0 && e instanceof CustomCampaignEntityAPI) ((CustomCampaignEntityAPI) e).setRadius(s.radius);
            if (s.flag) {
                DebrisFieldTerrainPlugin p = debrisPlugin(e);
                if (p != null) p.setScavenged(Boolean.TRUE);
            }
            e.getMemoryWithoutUpdate().set(SPAWNED_FLAG, Boolean.TRUE);
            return e;
        } catch (RuntimeException ex) {
            log.warn("Multiplayer: could not add synced object " + s.id + " (" + s.type + ")", ex);
            return null;
        } catch (Error ex) {
            return null;
        }
    }

    private static String emptyToNull(String s) { return s == null || s.isEmpty() ? null : s; }

    /** True for derelict ship object types ("wreck" and variants such as "wreck_<faction>"). */
    static boolean isDerelictType(String type) {
        if (type == null) return false;
        String t = type.trim().toLowerCase(java.util.Locale.ROOT);
        return t.equals("wreck") || t.startsWith("wreck_");
    }

    // ------------------------------------------------------------------ 0.5.0: never remove an object being used

    private static final class DeferredRemoval {
        final LocationAPI loc;
        final SectorEntityToken e;
        DeferredRemoval(LocationAPI loc, SectorEntityToken e) { this.loc = loc; this.e = e; }
    }

    /** Objects whose removal waits until the player closes the dialog that is using them. */
    private static final List<DeferredRemoval> deferredRemovals = new ArrayList<DeferredRemoval>();
    /** Partner removal reports waiting for the same reason. */
    private final List<MultiplayerMessage> deferredEvents = new ArrayList<MultiplayerMessage>();
    /** Link ended or role changed while an object was in use: finish cleaning up once it is free. */
    private boolean pendingCleanup = false;
    private String pendingCleanupWhy = null;

    /** The object the player is currently interacting with (dialog open on it), or null. */
    static SectorEntityToken currentInteractionTarget() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null || sector.getCampaignUI() == null) return null;
            com.fs.starfarer.api.campaign.InteractionDialogAPI d = sector.getCampaignUI().getCurrentInteractionDialog();
            if (d == null || d.isBeingDismissed2()) return null;
            return d.getInteractionTarget();
        } catch (RuntimeException e) {
            return null;
        } catch (Error e) {
            return null;
        }
    }

    /** True if the player has a dialog open on this object right now. */
    static boolean isInUse(SectorEntityToken e) {
        if (e == null) return false;
        SectorEntityToken t = currentInteractionTarget();
        return t != null && t == e;
    }

    static boolean isDeferredRemoval(SectorEntityToken e) {
        for (DeferredRemoval d : deferredRemovals) if (d.e == e) return true;
        return false;
    }

    /** Removes waiting objects once the player is no longer using them. */
    static void flushDeferredRemovals() {
        if (deferredRemovals.isEmpty()) return;
        SectorEntityToken target = currentInteractionTarget();
        for (DeferredRemoval d : new ArrayList<DeferredRemoval>(deferredRemovals)) {
            if (target != null && d.e == target) continue;
            deferredRemovals.remove(d);
            try {
                removeNow(d.loc, d.e);
            } catch (RuntimeException ex) {
                // already gone
            }
        }
    }

    static int deferredRemovalCount() { return deferredRemovals.size(); }

    private static boolean variantExists(String id) {
        try {
            return Global.getSettings().doesVariantExist(id);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean factionKnown(String id) {
        try {
            return id != null && !id.isEmpty() && Global.getSettings().getFactionSpec(id) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String safeName(SectorEntityToken e) {
        try { return e.getName(); } catch (RuntimeException ex) { return "object"; }
    }

    static boolean isSpawned(SectorEntityToken e) {
        try {
            return e != null && e.getMemoryWithoutUpdate().contains(SPAWNED_FLAG);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * Removes an object from its location. Debris fields that are removed are also marked salvaged and
     * expired, so nothing of them keeps acting on fleets.
     */
    /**
     * Removes an object from its location, unless the player has a dialog open on it right now;
     * then the removal waits until that dialog closes. Returns true if the object was removed now.
     */
    static boolean removeCleanly(LocationAPI loc, SectorEntityToken e) {
        if (e == null || loc == null) return false;
        if (isDeferredRemoval(e)) return false;
        if (isInUse(e)) {
            deferredRemovals.add(new DeferredRemoval(loc, e));
            return false;
        }
        removeNow(loc, e);
        return true;
    }

    private static void removeNow(LocationAPI loc, SectorEntityToken e) {
        DebrisFieldTerrainPlugin p = debrisPlugin(e);
        if (p != null) {
            try { p.setScavenged(Boolean.TRUE); } catch (RuntimeException ex) { /* ignore */ }
            try { e.setExpired(true); } catch (RuntimeException ex) { /* ignore */ }
        }
        loc.removeEntity(e);
    }

    /** Puts back stashed objects from the Officer's own save. locId null = every location. */
    private int restoreStashed(String locId, boolean all) {
        return restoreStashed(locId, all, null);
    }

    private int restoreStashed(String locId, boolean all, String onlyKey) {
        int n = 0;
        for (String key : new ArrayList<String>(stashed.keySet())) {
            if (onlyKey != null) {
                if (!onlyKey.equals(key)) continue;
            } else if (!all && (locId == null || !key.startsWith(locId + "/"))) continue;
            Stashed st = stashed.remove(key);
            try {
                DebrisFieldTerrainPlugin p = debrisPlugin(st.e);
                if (p != null) {
                    st.e.setExpired(false);
                    if (st.e.getMemoryWithoutUpdate().contains(PREV_SCAVENGED)) {
                        p.setScavenged(Boolean.valueOf(st.e.getMemoryWithoutUpdate().getBoolean(PREV_SCAVENGED)));
                        st.e.getMemoryWithoutUpdate().unset(PREV_SCAVENGED);
                    } else {
                        p.setScavenged(Boolean.FALSE);
                    }
                }
                boolean present = false;
                for (SectorEntityToken e : st.loc.getAllEntities()) if (e == st.e) { present = true; break; }
                if (!present) st.loc.addEntity(st.e);
                if (st.market != null) {
                    st.e.setMarket(st.market);
                    SectorAPI sec = Global.getSector();
                    if (st.wasInEconomy && sec != null && sec.getEconomy() != null
                            && sec.getEconomy().getMarket(st.market.getId()) == null) {
                        sec.getEconomy().addMarket(st.market, false);
                    }
                }
                n++;
            } catch (RuntimeException ex) {
                // keep going
            }
        }
        return n;
    }

    // ====================================================================== save hygiene

    /** Removes objects created by co-op and undoes co-op faction changes on the Officer's own objects. */
    public static int[] sweepAll(SectorAPI sector) {
        int removed = 0, restored = 0;
        if (sector == null) return new int[] {0, 0};
        for (LocationAPI loc : NpcMirrorController.allLocations(sector)) {
            List<SectorEntityToken> all = new ArrayList<SectorEntityToken>();
            try { all.addAll(loc.getCustomEntities()); } catch (RuntimeException e) { /* none */ }
            try { all.addAll(loc.getTerrainCopy()); } catch (RuntimeException e) { /* none */ }
            for (SectorEntityToken e : all) {
                try {
                    if (e.getMemoryWithoutUpdate().contains(SPAWNED_FLAG)) {
                        removeCleanly(loc, e);
                        removed++;
                        continue;
                    }
                    if (e.getMemoryWithoutUpdate().contains(PREV_SCAVENGED)) {
                        DebrisFieldTerrainPlugin p = debrisPlugin(e);
                        if (p != null) {
                            p.setScavenged(Boolean.valueOf(e.getMemoryWithoutUpdate().getBoolean(PREV_SCAVENGED)));
                        }
                        e.getMemoryWithoutUpdate().unset(PREV_SCAVENGED);
                        restored++;
                    }
                    if (e.getMemoryWithoutUpdate().contains(PREV_FACTION)) {
                        String prev = e.getMemoryWithoutUpdate().getString(PREV_FACTION);
                        if (prev != null && !prev.isEmpty()) e.setFaction(prev);
                        e.getMemoryWithoutUpdate().unset(PREV_FACTION);
                        restored++;
                    }
                    if (e.getMemoryWithoutUpdate().contains(PREV_MARKET_FACTION)) {
                        String prevM = e.getMemoryWithoutUpdate().getString(PREV_MARKET_FACTION);
                        MarketAPI mk = e.getMarket();
                        if (isStandaloneStationMarket(e, mk) && prevM != null && !prevM.isEmpty()) mk.setFactionId(prevM);
                        e.getMemoryWithoutUpdate().unset(PREV_MARKET_FACTION);
                        restored++;
                    }
                } catch (RuntimeException ex) {
                    // keep going
                }
            }
        }
        return new int[] {removed, restored};
    }

    private void flushDeferredEvents(SectorAPI sector) {
        if (deferredEvents.isEmpty()) return;
        SectorEntityToken target = currentInteractionTarget();
        for (MultiplayerMessage m : new ArrayList<MultiplayerMessage>(deferredEvents)) {
            LocationAPI loc = PartnerFleetController.resolveLocation(sector, m.get("loc", ""));
            SectorEntityToken e = loc == null ? null : find(loc, m.get("id", ""));
            if (e != null && target != null && e == target) continue;
            deferredEvents.remove(m);
            if (e != null) applyOfficerEvent(sector, m);
        }
    }

    private void finishPendingCleanup(SectorAPI sector) {
        pendingCleanup = false;
        String why = pendingCleanupWhy;
        pendingCleanupWhy = null;
        cleanupOfficer(sector, why == null ? "link ended" : why);
    }

    private void cleanupOfficer(SectorAPI sector, String why) {
        restoreStashed(null, true);
        int[] r = sweepAll(sector);
        received.clear();
        inbox.clear();
        pendingRemoved.clear();
        pendingFaction.clear();
        spawnFailedAt.clear();
        officerActive = false;
        lastSummary = null;
        if (!deferredRemovals.isEmpty()) {
            // An object still in use could not be removed yet; clean up again once its dialog closes.
            pendingCleanup = true;
            pendingCleanupWhy = why;
        }
        if (r[0] > 0 || r[1] > 0) {
            log.info("Multiplayer: object sync stopped (" + why + "): removed " + r[0]
                    + " objects shown from the partner's world, restored " + r[1] + " changed objects");
        }
    }

    /**
     * Authority handoff: this player now owns object sync for its region. Live objects (including ones
     * previously shown from the old authority's snapshots) stay in place untouched. Only the sync bookkeeping
     * changes: objects shown from snapshots become ordinary live objects, and own-save copies that were set
     * aside stay set aside (they are still put back before saving, when the link ends, and on load).
     */
    private void adoptLiveEntitiesOnHandoff(SectorAPI sector) {
        int adopted = 0;
        for (LocationAPI loc : NpcMirrorController.allLocations(sector)) {
            List<SectorEntityToken> all = new ArrayList<SectorEntityToken>();
            try { all.addAll(loc.getCustomEntities()); } catch (RuntimeException e) { /* none */ }
            try { all.addAll(loc.getTerrainCopy()); } catch (RuntimeException e) { /* none */ }
            for (SectorEntityToken e : all) {
                try {
                    if (e.getMemoryWithoutUpdate().contains(SPAWNED_FLAG)) {
                        e.getMemoryWithoutUpdate().unset(SPAWNED_FLAG);
                        adopted++;
                    }
                } catch (RuntimeException ex) {
                    // keep going
                }
            }
        }
        // Own-save copies set aside earlier: if the live world still shows that object (same id), the set-aside
        // copy is superseded; drop it so a later save does not put it back next to the live one (duplicate).
        for (String key : new ArrayList<String>(stashed.keySet())) {
            Stashed st = stashed.get(key);
            String id = key.substring(key.indexOf('/') + 1);
            if (st != null && st.loc != null && find(st.loc, id) != null) stashed.remove(key);
        }
        received.clear();
        inbox.clear();
        pendingRemoved.clear();
        pendingFaction.clear();
        spawnFailedAt.clear();
        entityEpochTracker = new RegionAuthorityModel.EpochTracker();
        officerActive = false;
        lastSummary = null;
        markCommanderDirty();
        WorldDriftChecksumController.get().noteGraceWindow("object-sync-handoff");
        log.info("Multiplayer: authority handoff | loc=all reg=objects ep="
                + MultiplayerSession.get().getWorldAuthSerial()
                + " auth=remote->" + MultiplayerSession.get().getLocalPeerId()
                + " keptObjects=" + adopted);
    }

    private RegionAuthorityModel.EpochTracker entityEpochTracker = new RegionAuthorityModel.EpochTracker();
    private int staleEntitySnapshotsDropped = 0;

    public int getStaleEntitySnapshotsDropped() { return staleEntitySnapshotsDropped; }

    /** Pure: region id that owns object sync for a snapshot location (star system, or the sender's hyperspace cluster). */
    static String regionIdForSnapshot(String locId) {
        if (locId == null || locId.isEmpty()) return "";
        if (RegionAuthorityModel.HYPERSPACE_LOC.equals(locId)) {
            String mine = MultiplayerSession.get().getMyRegionId(locId);
            return mine != null && mine.startsWith(RegionAuthorityModel.HYP_PREFIX) ? mine : "";
        }
        return RegionAuthorityModel.SYS_PREFIX + locId;
    }

    /**
     * Pure: should an ENTITY_SNAPSHOT for loc be applied? Snapshots without reg/ep (older format) are accepted.
     * Rejected: a reg that does not belong to loc (star system snapshots must carry "sys:<loc>"), an epoch
     * older than the newest epoch already accepted for that region (stale pre-handoff authority), and an epoch
     * older than the region's current epoch in the region table.
     */
    public static boolean acceptEntitySnapshotRegion(String loc, String reg, int ep,
                                                     RegionAuthorityModel.EpochTracker tracker,
                                                     RegionAuthorityModel.Snapshot snap) {
        if (reg == null || reg.isEmpty()) return true;
        if (loc == null || loc.isEmpty()) return false;
        if (RegionAuthorityModel.HYPERSPACE_LOC.equals(loc)) {
            if (!reg.startsWith(RegionAuthorityModel.HYP_PREFIX)) return false;
        } else if (!reg.equals(RegionAuthorityModel.SYS_PREFIX + loc)) {
            return false;
        }
        if (ep > 0 && snap != null) {
            RegionAuthorityModel.RegionState rs = snap.regions.get(reg);
            if (rs != null && ep < rs.epoch) return false;
        }
        if (tracker != null && ep > 0 && !tracker.accept(reg, ep, -1L)) return false;
        return true;
    }

    public void beforeSave() {
        saving = true;
        restoreStashed(null, true);
        int[] r = sweepAll(Global.getSector());
        for (Received r2 : received.values()) { r2.applied = false; r2.appliedSeq = -2; r2.known.clear(); }
        if (r[0] > 0 || r[1] > 0) {
            log.info("Multiplayer: before saving: removed " + r[0] + " synced objects, restored " + r[1]);
        }
    }

    public void afterSave() { saving = false; }

    public static void onLoad(SectorAPI sector) {
        int[] r = sweepAll(sector);
        if (r[0] > 0 || r[1] > 0) {
            log.info("Multiplayer: on load: removed " + r[0] + " leftover synced objects, restored " + r[1]);
        }
    }

    public void resetAll() {
        stashed.clear();
        officerRemovedOwn.clear();
        received.clear();
        inbox.clear();
        pendingRemoved.clear();
        pendingFaction.clear();
        spawnFailedAt.clear();
        officerActive = false;
        saving = false;
        lastSummary = null;
        resetCommander();
    }

    // ------------------------------------------------------------------ 0.6.0: debris size and orbit

    /** Debris details sent in the "extra" field. */
    public static final class DebrisInfo {
        public float band = 200f, density = 0.5f, middle = 0f, minSize = 0f, maxSize = 0f, entityRadius = 0f;
        public String source = "";
        public String focus = "";
        public float orbitRadius = 0f, orbitAngle = 0f, orbitDays = 0f;
    }

    /** Orbit of an object: focus id (or name), radius, angle, period in days. Empty focus = not orbiting. */
    static String[] orbitOf(SectorEntityToken e) {
        String[] out = {"", "0", "0", "0"};
        try {
            if (e.getOrbit() == null || e.getOrbitFocus() == null) return out;
            SectorEntityToken f = e.getOrbitFocus();
            String id = f.getId();
            if (id == null || id.isEmpty()) id = f.getName();
            if (id == null || id.isEmpty()) return out;
            out[0] = id.replace('/', '_').replace(';', '_');
            out[1] = trimDec(e.getCircularOrbitRadius());
            out[2] = trimDec(e.getCircularOrbitAngle());
            out[3] = trimDec(e.getCircularOrbitPeriod());
        } catch (RuntimeException ex) {
            out[0] = "";
        }
        return out;
    }

    /** "d2;band;density;middle;minSize;maxSize;source;radius;focus;orbitRadius;orbitAngle;orbitDays" */
    public static String encodeDebris(float band, float density, float middle, float minSize, float maxSize, String source,
                               float entityRadius, String[] orbit) {
        return Phase2Protocol.encodeDebris(band, density, middle, minSize, maxSize, source, entityRadius, orbit);
    }

    static float pf(String s, float def) {
        return com.makethefuture.multiplayer.net.WireCodec.parseFloat(s, def);
    }

    /** Reads debris details, including the older "band/density" form from 0.4 and 0.5. */
    public static DebrisInfo decodeDebris(String extra, float fallbackRadius) {
        DebrisInfo d = new DebrisInfo();
        if (fallbackRadius > 0f) d.band = fallbackRadius;
        if (extra != null && extra.startsWith("d2;")) {
            List<String> p = Phase2Protocol.splitExtraFields(extra, ';');
            if (p.size() > 1) d.band = pf(p.get(1), d.band);
            if (p.size() > 2) d.density = pf(p.get(2), d.density);
            if (p.size() > 3) d.middle = pf(p.get(3), 0f);
            if (p.size() > 4) d.minSize = pf(p.get(4), 0f);
            if (p.size() > 5) d.maxSize = pf(p.get(5), 0f);
            if (p.size() > 6) d.source = p.get(6);
            if (p.size() > 7) d.entityRadius = pf(p.get(7), 0f);
            if (p.size() > 8) d.focus = p.get(8);
            if (p.size() > 9) d.orbitRadius = pf(p.get(9), 0f);
            if (p.size() > 10) d.orbitAngle = pf(p.get(10), 0f);
            if (p.size() > 11) d.orbitDays = pf(p.get(11), 0f);
        } else if (extra != null && !extra.isEmpty()) {
            List<String> p = Phase2Protocol.splitExtraFields(extra, '/');
            if (p.size() > 0) d.band = pf(p.get(0), d.band);
            if (p.size() > 1) d.density = pf(p.get(1), d.density);
        }
        // 0.6.0: keep the Commander's exact size; only guard against broken values.
        if (d.band <= 0f) d.band = 200f;
        if (d.band > 20000f) d.band = 20000f;
        if (d.density <= 0f) d.density = 0.5f;
        if (d.density > 10f) d.density = 10f;
        return d;
    }

    static SectorEntityToken findFocus(LocationAPI loc, String key) {
        if (loc == null || key == null || key.isEmpty()) return null;
        try {
            SectorEntityToken f = loc.getEntityById(key);
            if (f != null) return f;
            for (SectorEntityToken e : loc.getAllEntities()) {
                if (e != null && key.equals(e.getName())) return e;
            }
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }


    /** Ensures an already-present debris field on the Officer matches the Commander's exact scale and orbit. */
    static void syncExistingDebris(LocationAPI loc, SectorEntityToken e, DebrisInfo di) {
        if (e == null || di == null) return;
        try {
            DebrisFieldTerrainPlugin dp = debrisPlugin(e);
            if (dp != null && dp.getParams() != null) {
                DebrisFieldTerrainPlugin.DebrisFieldParams p = dp.getParams();
                if (di.band > 0f && Math.abs(p.bandWidthInEngine - di.band) > 1f) p.bandWidthInEngine = di.band;
                if (di.middle > 0f && Math.abs(p.middleRadius - di.middle) > 1f) p.middleRadius = di.middle;
                if (di.density > 0f) p.density = di.density;
                if (di.minSize > 0f) p.minSize = di.minSize;
                if (di.maxSize > 0f) p.maxSize = di.maxSize;
            }
            float r = di.entityRadius > 0f ? di.entityRadius : di.band;
            if (r > 0f && e instanceof CampaignTerrainAPI && Math.abs(e.getRadius() - r) > 1f) {
                ((CampaignTerrainAPI) e).setRadius(r);
            }
            if (!di.focus.isEmpty() && (e.getOrbit() == null || e.getOrbitFocus() == null
                    || Math.abs(e.getCircularOrbitRadius() - di.orbitRadius) > 5f)) {
                applyDebrisOrbit(loc, e, di);
            }
        } catch (RuntimeException ex) {
            // keep existing debris
        }
    }

    /** Puts a debris field on the same orbit as on the Commander. False if it has no orbit or the focus is missing. */
    static boolean applyDebrisOrbit(LocationAPI loc, SectorEntityToken e, DebrisInfo di) {
        if (e == null || di == null || di.focus.isEmpty() || di.orbitDays == 0f) return false;
        SectorEntityToken focus = findFocus(loc, di.focus);
        if (focus == null) return false;
        try {
            e.setCircularOrbit(focus, di.orbitAngle, di.orbitRadius, di.orbitDays);
            clearPendingOrbitCorrection(e);
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 0.6.0: smooth orbits for custom objects

    /** Drift (units) before an orbiting object is put back on the Commander's orbit. */
    public static final float ORBIT_REANCHOR = 150f;
    /** Typical orbital junk piece size (the game picks 12-20). */
    public static final float ORBITAL_JUNK_SIZE = 16f;

    /** Orbit details of a custom object, appended to "extra" as "|o;focus;radius;angle;days;mode;spin". */
    public static final class OrbitInfo {
        public String focus = "";
        public float radius, angle, days, spin;
        /** c = circular, p = pointing down, s = with spin. */
        public String mode = "c";
    }

    static String stripOrbit(String extra) {
        if (extra == null) return "";
        int i = extra.indexOf("|o;");
        return i < 0 ? extra : extra.substring(0, i);
    }

    static String encodeOrbit(SectorEntityToken e) {
        try {
            String[] o = orbitOf(e);
            if (o[0].isEmpty()) return "";
            String mode = "c";
            float spin = 0f;
            OrbitAPI orb = e.getOrbit();
            if (orb instanceof CircularOrbitWithSpinAPI) {
                mode = "s";
                spin = ((CircularOrbitWithSpinAPI) orb).getSpinVel();
            } else if (orb != null && "CircularOrbitPointDown".equals(orb.getClass().getSimpleName())) {
                mode = "p";
            }
            return Phase2Protocol.encodeOrbitFields(o[0], o[1], o[2], o[3], mode, spin);
        } catch (RuntimeException ex) {
            return "";
        }
    }

    public static OrbitInfo decodeOrbit(String extra) {
        if (extra == null) return null;
        int i = extra.indexOf("|o;");
        if (i < 0) return null;
        List<String> p = Phase2Protocol.splitExtraFields(extra.substring(i + 1), ';');
        if (p.size() < 5 || p.get(1).isEmpty()) return null;
        OrbitInfo o = new OrbitInfo();
        o.focus = p.get(1);
        o.radius = pf(p.get(2), 0f);
        o.angle = pf(p.get(3), 0f);
        o.days = pf(p.get(4), 0f);
        if (p.size() > 5 && !p.get(5).isEmpty()) o.mode = p.get(5);
        if (p.size() > 6) o.spin = pf(p.get(6), 0f);
        if (o.days == 0f) return null;
        return o;
    }

    /** Pure: an orbiting object is only put back on the Commander's orbit when it drifted more than 150 units. */
    public static boolean orbitNeedsReanchor(boolean orbiting, float drift) {
        return !orbiting || drift > ORBIT_REANCHOR;
    }

    /** Pure: true when the local entity already orbits the same focus with matching radius and period. */
    public static boolean sameOrbitTrack(String localFocusId, float localRadius, float localPeriod,
                                         String targetFocusId, float targetRadius, float targetPeriod) {
        if (localFocusId == null || targetFocusId == null || localFocusId.isEmpty() || !localFocusId.equals(targetFocusId)) {
            return false;
        }
        return Math.abs(localRadius - targetRadius) <= 5f && Math.abs(localPeriod - targetPeriod) <= 0.15f;
    }

    /**
     * Pure: orbiting custom entities (comm relays, sensor arrays, nav buoys, debris fields) on the same
     * orbit track are eased smoothly by OrbitAndClockSyncController and must never be hard-snapped here.
     */
    public static boolean shouldReanchorOrbitingEntity(boolean orbiting, boolean sameTrack, float drift) {
        if (!orbiting) return true;
        if (sameTrack) return false;
        return drift > ORBIT_REANCHOR;
    }

    static boolean applyOrbit(LocationAPI loc, SectorEntityToken e, OrbitInfo o) {
        if (e == null || o == null || o.focus.isEmpty()) return false;
        SectorEntityToken focus = findFocus(loc, o.focus);
        if (focus == null) return false;
        try {
            if ("s".equals(o.mode)) {
                float sp = Math.abs(o.spin);
                e.setCircularOrbitWithSpin(focus, o.angle, o.radius, o.days, sp, sp);
                if (e.getOrbit() instanceof CircularOrbitWithSpinAPI) {
                    ((CircularOrbitWithSpinAPI) e.getOrbit()).setSpinVel(o.spin);
                }
            } else if ("p".equals(o.mode)) {
                e.setCircularOrbitPointingDown(focus, o.angle, o.radius, o.days);
            } else {
                e.setCircularOrbit(focus, o.angle, o.radius, o.days);
            }
            clearPendingOrbitCorrection(e);
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** Clears stale orbit-angle corrections after re-anchoring so the two orbit sync paths never fight. */
    private static void clearPendingOrbitCorrection(SectorEntityToken e) {
        try {
            OrbitAndClockSyncController.get().clearOrbitCorrection(e);
        } catch (RuntimeException ignored) {}
    }

    /** True for decorative orbital junk pieces around planets. */
    public static boolean isOrbitalJunk(EntityState s) {
        return s != null && "orbital_junk".equals(s.type);
    }

    /**
     * Creates a custom object with an explicit drawn size. Used for orbital junk, whose pieces are
     * 12-20 units wide but would otherwise appear at the 64-unit default size.
     */
    static SectorEntityToken addCustomWithSize(LocationAPI loc, EntityState s, String fac, Object pluginParams,
                                               float radius, float w, float h) {
        if (pluginParams != null) {
            return loc.addCustomEntity(s.id, emptyToNull(s.name), s.type, fac, radius, w, h, pluginParams);
        }
        return loc.addCustomEntity(s.id, emptyToNull(s.name), s.type, fac, radius, w, h);
    }
}
