package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignClockAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.JumpPointAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.7.2: Synchronizes the campaign clock and planetary / jump-point / orbital-station angles
 * from the current world authority to all other connected players.
 *
 * Prevents planet phase drift (such as Planet Garnir ending up on the opposite side of an
 * asteroid belt when one player pauses in a dialog/menu or joins after a delay).
 */
public final class OrbitAndClockSyncController {
    private static final Logger log = Global.getLogger(OrbitAndClockSyncController.class);
    private static final OrbitAndClockSyncController INSTANCE = new OrbitAndClockSyncController();

    public static OrbitAndClockSyncController get() { return INSTANCE; }

    /** Broadcast cadence for campaign clock sync (~1s). */
    public static final long CLOCK_SYNC_INTERVAL_MS = 1000L;
    /** Broadcast cadence for planet & jump-point orbital angles (~1.5s). */
    public static final long ORBIT_SYNC_INTERVAL_MS = 1500L;
    /**
     * Calendar-millisecond drift threshold before snapping a client's campaign clock.
     * In Starsector, 1 in-game day = 86,400,000 ms (10 real seconds at 1x speed), so
     * 2,000,000 ms is ~0.23 real seconds (~33 in-game minutes).
     */
    public static final long CLOCK_DRIFT_THRESHOLD_MS = 2_000_000L;
    /** Prefix for colony orbital station fleet keys: "market_station:" + market id (station fleet entity ids are random per game). */
    public static final String STATION_KEY_PREFIX = "market_station:";
    /** 0.10.1: Prefix for any other orbiting entity that has an id: "entity:" + entity id. */
    public static final String ENTITY_KEY_PREFIX = "entity:";
    /** 0.10.1: Prefix for orbiting entities without an id, keyed by stable orbit traits. */
    public static final String DETERMINISTIC_KEY_PREFIX = "orbit:";
    /** Station orbit snap (degrees) above which an INFO line is logged. */
    public static final float STATION_LOG_THRESHOLD_DEG = 5f;
    /** Orbital angle difference (degrees) before snapping a planet or jump point. */
    public static final float ORBIT_ANGLE_THRESHOLD_DEG = 0.5f;

    private long lastClockSendMs = 0L;
    private long lastOrbitSendMs = 0L;
    private boolean wasLinked = false;
    private boolean forceNextClientClockSnap = false;
    private boolean wasLocalBlocked = false;
    private final com.makethefuture.multiplayer.net.RegionAuthorityModel.EpochTracker orbitEpochTracker = new com.makethefuture.multiplayer.net.RegionAuthorityModel.EpochTracker();

    private OrbitAndClockSyncController() {}

    /** Pure: returns true when the client's campaign clock should snap to the authority's timestamp. */
    public static boolean shouldSnapClock(long localTs, long remoteTs, boolean forceImmediate) {
        if (remoteTs <= 0L) return false;
        if (forceImmediate) return localTs != remoteTs;
        return Math.abs(remoteTs - localTs) > CLOCK_DRIFT_THRESHOLD_MS;
    }

    /** Pure: returns true when an orbiting entity's angle has drifted enough to snap. */
    public static boolean shouldSnapOrbitAngle(float localAngleDeg, float remoteAngleDeg) {
        if (Float.isNaN(localAngleDeg) || Float.isNaN(remoteAngleDeg)) return false;
        return Math.abs(MultiplayerProtocol.angleDiffDegrees(localAngleDeg, remoteAngleDeg)) > ORBIT_ANGLE_THRESHOLD_DEG;
    }

    public void triggerImmediateSync() {
        lastClockSendMs = 0L;
        lastOrbitSendMs = 0L;
    }

    public void reset() {
        lastClockSendMs = 0L;
        lastOrbitSendMs = 0L;
        wasLinked = false;
        forceNextClientClockSnap = false;
        wasLocalBlocked = false;
        orbitCorrections.clear();
    }

    public void advance(SectorAPI sector, MultiplayerSession session, boolean localBlocked) {
        if (sector == null || session == null) return;
        boolean linked = session.isLinked();
        if (!linked) {
            session.drainClockSyncUpdates();
            session.drainOrbitSyncUpdates();
            if (wasLinked) reset();
            return;
        }
        if (!wasLinked) {
            wasLinked = true;
            lastClockSendMs = 0L;
            lastOrbitSendMs = 0L;
            forceNextClientClockSnap = true;
        }
        // When returning from any blocking dialog/menu/combat, snap clock immediately on the next packet.
        if (wasLocalBlocked && !localBlocked) {
            forceNextClientClockSnap = true;
        }
        wasLocalBlocked = localBlocked;

        long now = System.currentTimeMillis();
        // 0.7.3: Global campaign clock leader is independent of per-region authority.
        if (session.isClockAuthority()) {
            session.drainClockSyncUpdates();
            broadcastClockIfDue(sector, session, now);
        } else {
            applyIncomingClock(sector, session);
        }

        easeOrbitCorrections(sector, now);

        // 0.7.3: Per-region orbit sync — each star system's region authority syncs every orbiting entity in its system.
        CampaignFleetAPI pf = sector.getPlayerFleet();
        String myLocId = (pf != null && pf.getContainingLocation() != null)
                ? LocalFleetState.locationId(pf.getContainingLocation()) : "";
        if (session.isRegionAuthorityForLocation(myLocId)) {
            session.drainOrbitSyncUpdates();
            broadcastOrbitsIfDue(sector, session, now);
        } else {
            applyIncomingOrbits(sector, session);
        }
    }

    private void broadcastClockIfDue(SectorAPI sector, MultiplayerSession session, long now) {
        if (now - lastClockSendMs < CLOCK_SYNC_INTERVAL_MS) return;
        lastClockSendMs = now;
        try {
            CampaignClockAPI clk = sector.getClock();
            if (clk == null) return;
            MultiplayerMessage cm = MultiplayerProtocol.clockSyncMessage(
                    clk.getTimestamp(), clk.getCycle(), clk.getMonth(), clk.getDay());
            cm.put("t", System.currentTimeMillis()).put("spd", clk.getSecondsPerDay());
            session.send(cm);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: clock sync send error", e);
        }
    }

    private void broadcastOrbitsIfDue(SectorAPI sector, MultiplayerSession session, long now) {
        if (now - lastOrbitSendMs < ORBIT_SYNC_INTERVAL_MS) return;
        lastOrbitSendMs = now;
        try {
            LinkedHashMap<String, StarSystemAPI> systems = collectOccupiedStarSystems(sector, session);
            for (Map.Entry<String, StarSystemAPI> entry : systems.entrySet()) {
                Map<String, Float> angles = captureSystemOrbitAngles(sector, entry.getValue());
                if (!angles.isEmpty()) {
                    String regId = session.getMyRegionId(entry.getKey());
                    int ep = session.getRegionEpoch(regId);
                    MultiplayerMessage om = MultiplayerProtocol.orbitSyncMessage(entry.getKey(), MultiplayerProtocol.encodeOrbitAngles(angles));
                    if (!regId.isEmpty()) om.put("reg", regId).put("ep", ep);
                    session.send(om);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: orbit sync send error", e);
        }
    }

    private void applyIncomingClock(SectorAPI sector, MultiplayerSession session) {
        List<MultiplayerMessage> msgs = session.drainClockSyncUpdates();
        if (msgs.isEmpty()) return;
        MultiplayerMessage latest = msgs.get(msgs.size() - 1);
        long remoteTs = latest.getLong("ts", -1L);
        int cy = latest.getInt("cy", -1);
        int mo = latest.getInt("mo", -1);
        int da = latest.getInt("da", -1);
        if (remoteTs <= 0L) return;
        try {
            CampaignClockAPI clk = sector.getClock();
            if (clk == null) return;
            // Half-RTT compensation: the packet spent about half a round trip in transit, so the authority's
            // clock has moved on since it stamped the message. Without this, network jitter shows up as jumps.
            int ping = clockAuthorityPingMs(session);
            float spd = latest.getFloat("spd", 0f);
            if (!(spd > 0f)) spd = clk.getSecondsPerDay();
            boolean paused = false;
            try { paused = sector.isPaused(); } catch (RuntimeException ignored) {}
            long target = paused ? remoteTs : compensateClockForHalfRtt(remoteTs, ping, spd);
            if (shouldSnapClock(clk.getTimestamp(), target, forceNextClientClockSnap)) {
                if (cy > 0 && mo > 0 && da > 0) {
                    clk.set(cy, mo, da);
                }
                if (clk.getCal() != null) {
                    clk.getCal().setTimeInMillis(target);
                }
            }
            forceNextClientClockSnap = false;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: clock sync apply error", e);
        }
    }

    /** Ping (ms) to the clock leader, or -1 when unknown. */
    static int clockAuthorityPingMs(MultiplayerSession session) {
        if (session == null) return -1;
        try {
            String clkAuth = null;
            {
                com.makethefuture.multiplayer.net.RegionAuthorityModel.Snapshot snap = session.getRegionSnapshot();
                if (snap != null) clkAuth = snap.clockAuthorityPeerId;
            }
            if (clkAuth == null || clkAuth.isEmpty()) clkAuth = session.getWorldAuthorityPeerId();
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp != null && clkAuth.equals(rp.id) && rp.pingMs >= 0) return rp.pingMs;
            }
            if (session.getQuality() != null && session.getQuality().getPingMs() >= 0) return session.getQuality().getPingMs();
        } catch (RuntimeException ignored) {}
        return -1;
    }

    /**
     * Pure: authority campaign timestamp advanced by half the round trip.
     * One in-game day is 86,400,000 calendar ms and lasts secondsPerDay real seconds (10 s at 1x).
     */
    public static long compensateClockForHalfRtt(long remoteTs, int pingMs, float secondsPerDay) {
        if (remoteTs <= 0L || pingMs <= 0 || !(secondsPerDay > 0f)) return remoteTs;
        double calendarPerRealMs = 86_400_000.0 / ((double) secondsPerDay * 1000.0);
        double half = Math.min(pingMs, 2000) / 2.0;
        return remoteTs + Math.round(half * calendarPerRealMs);
    }

    private void applyIncomingOrbits(SectorAPI sector, MultiplayerSession session) {
        List<MultiplayerMessage> msgs = session.drainOrbitSyncUpdates();
        if (msgs.isEmpty()) return;
        // Keep only the latest orbit packet per location.
        Map<String, MultiplayerMessage> latestByLoc = new LinkedHashMap<String, MultiplayerMessage>();
        for (MultiplayerMessage m : msgs) {
            String locId = m.get("loc", "");
            if (locId.isEmpty()) continue;
            String reg = m.get("reg", "");
            int ep = m.getInt("ep", 0);
            if (!reg.isEmpty() && ep > 0 && !orbitEpochTracker.accept(reg, ep, -1L)) continue;
            latestByLoc.put(locId, m);
        }
        for (Map.Entry<String, MultiplayerMessage> e : latestByLoc.entrySet()) {
            LocationAPI loc = PartnerFleetController.resolveLocation(sector, e.getKey());
            if (!(loc instanceof StarSystemAPI)) continue;
            Map<String, Float> angles = MultiplayerProtocol.decodeOrbitAngles(e.getValue().get("o", ""));
            Map<String, SectorEntityToken> targets = discoverOrbitingEntities(sector, loc);
            for (Map.Entry<String, Float> ae : angles.entrySet()) {
                try {
                    String key = ae.getKey();
                    SectorEntityToken token = targets.get(key);
                    if (token == null && !isPrefixedOrbitKey(key)) {
                        // Plain entity-id keys (older format): look the entity up directly.
                        token = loc.getEntityById(key);
                    }
                    if (token == null || !hasSyncableOrbit(token)) continue;
                    float targetAngle = ae.getValue().floatValue();
                    float localAngle = token.getCircularOrbitAngle();
                    float diff = MultiplayerProtocol.angleDiffDegrees(localAngle, targetAngle);
                    String ck = e.getKey() + "/" + key;
                    if (Math.abs(diff) > ORBIT_HARD_SNAP_DEG) {
                        // Way off (join, reload, long pause): snap once rather than crawl across the orbit.
                        token.setCircularOrbitAngle(targetAngle);
                        token.getOrbit().updateLocation();
                        orbitCorrections.remove(ck);
                        if (isStationOrbitKey(key) && shouldLogStationSnap(localAngle, targetAngle)) {
                            log.info("Multiplayer: snapped orbital station " + key + " in " + e.getKey()
                                    + " by " + Math.round(Math.abs(diff))
                                    + " degrees (" + Math.round(localAngle) + " -> " + Math.round(targetAngle) + ")");
                        }
                    } else if (shouldSnapOrbitAngle(localAngle, targetAngle) || orbitCorrections.containsKey(ck)) {
                        // Small drift: ease the correction in smoothly over the next moments instead of snapping.
                        long clockTs = sector.getClock() != null ? sector.getClock().getTimestamp() : 0L;
                        orbitCorrections.put(ck, new OrbitCorrection(e.getKey(), key, targetAngle, System.currentTimeMillis(), clockTs));
                    }
                } catch (RuntimeException ignored) {}
            }
        }
    }

    /** Drift above which an orbit is snapped outright instead of eased (degrees). */
    public static final float ORBIT_HARD_SNAP_DEG = 30f;
    /** Time constant of the smooth orbit correction (ms). */
    public static final float ORBIT_EASE_TAU_MS = 400f;
    private static final long ORBIT_CORRECTION_MAX_AGE_MS = 4000L;

    private static final class OrbitCorrection {
        final String locId;
        final String key;
        final float targetAngle;
        final long receivedMs;
        final long receivedClockTs;
        long lastEaseMs;
        OrbitCorrection(String locId, String key, float targetAngle, long receivedMs, long receivedClockTs) {
            this.locId = locId; this.key = key; this.targetAngle = targetAngle; this.receivedMs = receivedMs;
            this.receivedClockTs = receivedClockTs;
            this.lastEaseMs = receivedMs;
        }
    }

    private final Map<String, OrbitCorrection> orbitCorrections = new LinkedHashMap<String, OrbitCorrection>();

    /**
     * Pure: fraction of the remaining angular error to apply this frame for an elapsed time dtMs
     * (exponential ease, frame-rate independent).
     */
    public static float orbitEaseFraction(float dtMs) {
        if (!(dtMs > 0f)) return 0f;
        return (float) (1.0 - Math.exp(-dtMs / ORBIT_EASE_TAU_MS));
    }

    /** Pure: new local angle after easing one step toward the (time-advanced) target angle. */
    public static float easedOrbitAngle(float localAngle, float targetAngle, float dtMs) {
        float diff = MultiplayerProtocol.angleDiffDegrees(localAngle, targetAngle);
        float next = localAngle + diff * orbitEaseFraction(dtMs);
        next %= 360f;
        if (next < 0f) next += 360f;
        return next;
    }

    private void easeOrbitCorrections(SectorAPI sector, long now) {
        if (orbitCorrections.isEmpty()) return;
        for (String ck : new ArrayList<String>(orbitCorrections.keySet())) {
            OrbitCorrection c = orbitCorrections.get(ck);
            if (c == null || now - c.receivedMs > ORBIT_CORRECTION_MAX_AGE_MS) { orbitCorrections.remove(ck); continue; }
            try {
                LocationAPI loc = PartnerFleetController.resolveLocation(sector, c.locId);
                if (!(loc instanceof StarSystemAPI)) { orbitCorrections.remove(ck); continue; }
                SectorEntityToken token = discoverOrbitingEntities(sector, loc).get(c.key);
                if (token == null && !isPrefixedOrbitKey(c.key)) token = loc.getEntityById(c.key);
                if (token == null || !hasSyncableOrbit(token)) { orbitCorrections.remove(ck); continue; }
                float dtMs = Math.max(0L, now - c.lastEaseMs);
                c.lastEaseMs = now;
                // Advance the received target by actual elapsed campaign clock days since capture,
                // automatically matching pause (0x), 1x, 2x fast-forward, and any modded speed multiplier.
                float period = token.getCircularOrbitPeriod();
                float days = elapsedCampaignDays(sector, c.receivedClockTs, now - c.receivedMs);
                float advanced = advanceOrbitTargetAngle(c.targetAngle, days, period);
                float local = token.getCircularOrbitAngle();
                float diff = MultiplayerProtocol.angleDiffDegrees(local, advanced);
                if (Math.abs(diff) < 0.05f) { orbitCorrections.remove(ck); continue; }
                token.setCircularOrbitAngle(easedOrbitAngle(local, advanced, dtMs));
                token.getOrbit().updateLocation();
            } catch (RuntimeException ex) {
                orbitCorrections.remove(ck);
            }
        }
    }

    /** Pure: advances an orbital target angle by elapsed campaign days (handles any speed multiplier). */
    public static float advanceOrbitTargetAngle(float targetAngle, float elapsedDays, float periodDays) {
        if (!(Math.abs(periodDays) >= 0.001f) || !(elapsedDays > 0f)) return targetAngle;
        return targetAngle + 360f * elapsedDays / periodDays;
    }

    private static float elapsedCampaignDays(SectorAPI sector, long receivedClockTs, long realMs) {
        try {
            if (sector != null && sector.getClock() != null && receivedClockTs > 0L) {
                float d = sector.getClock().getElapsedDaysSince(receivedClockTs);
                if (d >= 0f) return d;
            }
            float spd = sector.getClock().getSecondsPerDay();
            if (!(spd > 0f) || sector.isPaused()) return 0f;
            float mult = sector.isFastForwardIteration() ? 2f : 1f;
            return ((realMs / 1000f) * mult) / spd;
        } catch (RuntimeException e) {
            return 0f;
        }
    }

    private static LinkedHashMap<String, StarSystemAPI> collectOccupiedStarSystems(SectorAPI sector, MultiplayerSession session) {
        LinkedHashMap<String, StarSystemAPI> systems = new LinkedHashMap<String, StarSystemAPI>();
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf != null && pf.getContainingLocation() instanceof StarSystemAPI) {
            StarSystemAPI sys = (StarSystemAPI) pf.getContainingLocation();
            systems.put(LocalFleetState.locationId(sys), sys);
        }
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp.locationId == null || rp.locationId.isEmpty() || systems.containsKey(rp.locationId)) continue;
            LocationAPI loc = PartnerFleetController.resolveLocation(sector, rp.locationId);
            if (loc instanceof StarSystemAPI) {
                systems.put(rp.locationId, (StarSystemAPI) loc);
            }
        }
        return systems;
    }

    /** Pure: deterministic key for a colony orbital station fleet, or "" when the market id is missing. */
    public static String stationOrbitKey(String marketId) {
        if (marketId == null || marketId.trim().isEmpty()) return "";
        return STATION_KEY_PREFIX + marketId.trim();
    }

    public static boolean isStationOrbitKey(String key) {
        return key != null && key.startsWith(STATION_KEY_PREFIX) && key.length() > STATION_KEY_PREFIX.length();
    }

    /** Pure: true for keys written in the 0.10.1 prefixed form. */
    public static boolean isPrefixedOrbitKey(String key) {
        if (key == null) return false;
        return key.startsWith(STATION_KEY_PREFIX) || key.startsWith(ENTITY_KEY_PREFIX) || key.startsWith(DETERMINISTIC_KEY_PREFIX);
    }

    /**
     * Pure: orbit key for one discovered entity.
     * market_station:<marketId> when the entity is a market's orbital station fleet, else entity:<entityId>
     * when it has an id, else orbit:<type>:<focus>:<radius>:<name> from stable orbit traits.
     */
    public static String orbitKey(String stationMarketId, String entityId, String type, String focusKey,
                                  float orbitRadius, String name) {
        String station = stationOrbitKey(stationMarketId);
        if (!station.isEmpty()) return station;
        if (entityId != null && !entityId.trim().isEmpty()) return ENTITY_KEY_PREFIX + entityId.trim();
        String r = (Float.isNaN(orbitRadius) || Float.isInfinite(orbitRadius)) ? "0" : String.valueOf(Math.round(orbitRadius));
        return DETERMINISTIC_KEY_PREFIX + keyPart(type) + ":" + keyPart(focusKey) + ":" + r + ":" + keyPart(name);
    }

    private static String keyPart(String s) {
        if (s == null) return "";
        return s.trim().replace(';', '_').replace('|', '_').replace(':', '_').replace('#', '_');
    }

    /** Pure: log only station snaps larger than 5 degrees. */
    public static boolean shouldLogStationSnap(float localAngleDeg, float remoteAngleDeg) {
        if (Float.isNaN(localAngleDeg) || Float.isNaN(remoteAngleDeg)) return false;
        return Math.abs(MultiplayerProtocol.angleDiffDegrees(localAngleDeg, remoteAngleDeg)) > STATION_LOG_THRESHOLD_DEG;
    }

    /**
     * Pure: should this entity take part in orbit sync? Mobile fleets (NPC fleets, the player fleet and
     * partner stand-in fleets) are synced by fleet state instead; only station fleets are orbit-synced.
     * Entities without a resolvable orbit, or with a zero orbital period, are skipped.
     */
    public static boolean includeInOrbitSync(boolean isFleet, boolean isStationFleet, boolean isPlayerOrPartnerFleet,
                                             boolean hasOrbit, boolean hasOrbitFocus, float orbitPeriod) {
        if (isPlayerOrPartnerFleet) return false;
        if (isFleet && !isStationFleet) return false;
        if (!hasOrbit || !hasOrbitFocus) return false;
        if (Float.isNaN(orbitPeriod) || Math.abs(orbitPeriod) < 0.001f) return false;
        return true;
    }

    /** Guard: entity has an orbit with a focus and a non-zero period, without throwing. */
    static boolean hasSyncableOrbit(SectorEntityToken e) {
        if (e == null) return false;
        try {
            if (e.getOrbit() == null || e.getOrbitFocus() == null) return false;
            if (!isCircularOrbit(e.getOrbit())) return false;
            float p = e.getCircularOrbitPeriod();
            return !Float.isNaN(p) && Math.abs(p) >= 0.001f;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /** True for circular orbits (CircularOrbit, CircularOrbitPointDown, CircularOrbitWithSpin, CircularFleetOrbit). */
    static boolean isCircularOrbit(com.fs.starfarer.api.campaign.OrbitAPI o) {
        if (o == null) return false;
        if (o instanceof com.fs.starfarer.api.campaign.CircularOrbitWithSpinAPI) return true;
        String n = o.getClass().getSimpleName();
        return n != null && n.startsWith("Circular");
    }

    /**
     * Drops any pending smooth orbit-angle correction aimed at this entity, so a re-anchored orbit
     * (CustomEntitySyncController) is not pulled back toward a stale angle.
     */
    void clearOrbitCorrection(SectorEntityToken e) {
        if (e == null || orbitCorrections.isEmpty()) return;
        try {
            SectorAPI sector = Global.getSector();
            String id = e.getId();
            for (String ck : new ArrayList<String>(orbitCorrections.keySet())) {
                OrbitCorrection c = orbitCorrections.get(ck);
                if (c == null) { orbitCorrections.remove(ck); continue; }
                boolean match = false;
                try {
                    LocationAPI loc = PartnerFleetController.resolveLocation(sector, c.locId);
                    if (loc != null) {
                        SectorEntityToken token = discoverOrbitingEntities(sector, loc).get(c.key);
                        if (token == null && !isPrefixedOrbitKey(c.key)) token = loc.getEntityById(c.key);
                        match = token == e;
                    }
                } catch (RuntimeException ignored) {}
                if (!match && id != null && !id.isEmpty()
                        && (c.key.equals(id) || c.key.equals(ENTITY_KEY_PREFIX + id))) {
                    match = true;
                }
                if (match) orbitCorrections.remove(ck);
            }
        } catch (RuntimeException ignored) {}
    }

    /** Colony / market orbital station fleets in this location, mapped to their market id. */
    private static Map<CampaignFleetAPI, String> stationFleetMarkets(SectorAPI sector, LocationAPI loc) {
        Map<CampaignFleetAPI, String> out = new java.util.IdentityHashMap<CampaignFleetAPI, String>();
        try {
            if (sector == null || loc == null || sector.getEconomy() == null) return out;
            java.util.Collection<com.fs.starfarer.api.campaign.econ.MarketAPI> markets = sector.getEconomy().getMarketsCopy();
            if (markets == null) return out;
            for (com.fs.starfarer.api.campaign.econ.MarketAPI mk : markets) {
                if (mk == null || mk.getId() == null || mk.getId().trim().isEmpty()) continue;
                CampaignFleetAPI sf = Misc.getStationFleet(mk);
                if (sf == null || sf.getContainingLocation() != loc) continue;
                out.put(sf, mk.getId().trim());
            }
        } catch (RuntimeException | LinkageError ignored) {}
        return out;
    }

    /** Market id of the orbital station fleet this fleet represents, or "" when it is not a market station. */
    private static String stationMarketId(CampaignFleetAPI f, Map<CampaignFleetAPI, String> stationMarkets) {
        String mk = stationMarkets.get(f);
        if (mk != null) return mk;
        try {
            com.fs.starfarer.api.campaign.econ.MarketAPI m = Misc.getStationMarket(f);
            if (m != null && m.getId() != null && Misc.getStationFleet(m) == f) return m.getId().trim();
        } catch (RuntimeException | LinkageError ignored) {}
        // Station-mode fleet carrying a market: use that market id (also covers Misc being unavailable).
        try {
            com.fs.starfarer.api.campaign.econ.MarketAPI fm = f.getMarket();
            if (f.isStationMode() && fm != null && fm.getId() != null && !fm.getId().trim().isEmpty()) return fm.getId().trim();
        } catch (RuntimeException ignored) {}
        return "";
    }

    private static String fmt(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return "0";
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    private static String orbitType(SectorEntityToken e) {
        try {
            if (e instanceof CampaignFleetAPI) return "station_fleet";
            if (e instanceof PlanetAPI) return "planet";
            if (e instanceof JumpPointAPI) return "jump_point";
            String t = e.getCustomEntityType();
            if (t != null && !t.isEmpty()) return t;
        } catch (RuntimeException ignored) {}
        return "entity";
    }

    private static String focusKey(SectorEntityToken e) {
        try {
            SectorEntityToken f = e.getOrbitFocus();
            if (f == null) return "";
            if (f.getId() != null && !f.getId().isEmpty()) return f.getId();
            return f.getName() == null ? "" : f.getName();
        } catch (RuntimeException ex) {
            return "";
        }
    }

    /**
     * 0.10.1: Dynamically discovers every orbiting entity in one star system: planets, jump points,
     * moons, orbital stations, derelict and modded stations, relays, caches, debris and any other
     * modded orbital body, plus colony orbital station fleets. Mobile fleets and player/partner
     * stand-in fleets are skipped. Only the given system's own entity and fleet lists are read
     * (no full-sector scan) and this runs only on the ~1.5 s orbit sync cadence.
     */
    static Map<String, SectorEntityToken> discoverOrbitingEntities(SectorAPI sector, LocationAPI loc) {
        Map<String, SectorEntityToken> out = new LinkedHashMap<String, SectorEntityToken>();
        if (loc == null) return out;
        Map<CampaignFleetAPI, String> stationMarkets = stationFleetMarkets(sector, loc);
        java.util.LinkedHashSet<SectorEntityToken> candidates = new java.util.LinkedHashSet<SectorEntityToken>();
        try {
            if (loc.getAllEntities() != null) candidates.addAll(loc.getAllEntities());
        } catch (RuntimeException ignored) {}
        try {
            if (loc.getFleets() != null) candidates.addAll(loc.getFleets());
        } catch (RuntimeException ignored) {}
        candidates.addAll(stationMarkets.keySet());
        CampaignFleetAPI player = null;
        try { player = sector == null ? null : sector.getPlayerFleet(); } catch (RuntimeException ignored) {}

        // Collect first, then assign keys, so duplicate ID-less entities can be ordered deterministically.
        List<SectorEntityToken> included = new java.util.ArrayList<SectorEntityToken>();
        Map<SectorEntityToken, String> baseKeys = new java.util.IdentityHashMap<SectorEntityToken, String>();
        Map<SectorEntityToken, String> sortKeys = new java.util.IdentityHashMap<SectorEntityToken, String>();
        for (SectorEntityToken e : candidates) {
            if (e == null) continue;
            try {
                if (e.isExpired()) continue;
                boolean isFleet = e instanceof CampaignFleetAPI;
                String marketId = "";
                boolean stationFleet = false;
                boolean own = false;
                if (isFleet) {
                    CampaignFleetAPI f = (CampaignFleetAPI) e;
                    marketId = stationMarketId(f, stationMarkets);
                    stationFleet = !marketId.isEmpty() || f.isStationMode();
                    own = f == player || f.isPlayerFleet();
                }
                boolean orbit = e.getOrbit() != null;
                boolean focus = orbit && e.getOrbitFocus() != null;
                float period = focus ? e.getCircularOrbitPeriod() : 0f;
                if (!includeInOrbitSync(isFleet, stationFleet, own, orbit, focus, period)) continue;
                // Station fleets without a market have per-game ids, so key them by stable orbit traits.
                // Non-fleet entities (including market-tied stations) keep their save-stable entity id.
                String eid = (isFleet && marketId.isEmpty()) ? null : e.getId();
                String type = orbitType(e);
                String fk = focusKey(e);
                float radius = e.getCircularOrbitRadius();
                String key = orbitKey(marketId, eid, type, fk, radius, e.getName());
                included.add(e);
                baseKeys.put(e, key);
                sortKeys.put(e, key + "|" + keyPart(type) + "|" + keyPart(e.getName()) + "|" + keyPart(fk) + "|"
                        + fmt(radius) + "|" + fmt(period));
            } catch (RuntimeException ignored) {}
        }
        Map<String, List<SectorEntityToken>> dups = new LinkedHashMap<String, List<SectorEntityToken>>();
        for (SectorEntityToken e : included) {
            String key = baseKeys.get(e);
            if (!key.startsWith(DETERMINISTIC_KEY_PREFIX)) {
                if (!out.containsKey(key)) out.put(key, e);
                continue;
            }
            List<SectorEntityToken> group = dups.get(key);
            if (group == null) { group = new java.util.ArrayList<SectorEntityToken>(); dups.put(key, group); }
            group.add(e);
        }
        for (Map.Entry<String, List<SectorEntityToken>> g : dups.entrySet()) {
            List<SectorEntityToken> group = g.getValue();
            // Deterministic order independent of entity list order on each game.
            java.util.Collections.sort(group, new java.util.Comparator<SectorEntityToken>() {
                @Override public int compare(SectorEntityToken a, SectorEntityToken b) {
                    return sortKeys.get(a).compareTo(sortKeys.get(b));
                }
            });
            for (int i = 0; i < group.size(); i++) {
                String key = i == 0 ? g.getKey() : g.getKey() + "#" + i;
                if (!out.containsKey(key)) out.put(key, group.get(i));
            }
        }
        return out;
    }

    private static Map<String, Float> captureSystemOrbitAngles(SectorAPI sector, StarSystemAPI sys) {
        Map<String, Float> angles = new LinkedHashMap<String, Float>();
        if (sys == null) return angles;
        for (Map.Entry<String, SectorEntityToken> en : discoverOrbitingEntities(sector, sys).entrySet()) {
            try {
                angles.put(en.getKey(), Float.valueOf(en.getValue().getCircularOrbitAngle()));
            } catch (RuntimeException ignored) {}
        }
        return angles;
    }
}
