package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;

import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SoundPlayerAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.listeners.GroundRaidObjectivesListener;
import com.fs.starfarer.api.campaign.listeners.ListenerManagerAPI;
import com.fs.starfarer.api.impl.campaign.terrain.HyperspaceTerrainPlugin;
import com.fs.starfarer.api.util.Misc;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.SpaceEntitiesProtocol;

/** Class A, visual-only synchronization of completed ground raids within one star system. */
final class GroundRaidVfxSync {
    private static final Logger log = Global.getLogger(GroundRaidVfxSync.class);

    static final int MAX_COUNT = 12;
    static final int MAX_ID_LENGTH = 128;
    static final float MAX_COORD = 1000000f;
    static final long WINDOW_MS = 10000L;
    static final int PER_SENDER_LIMIT = 3;
    static final int GLOBAL_LIMIT = 8;
    private static final int MAX_TRACKED_SENDERS = 32;

    private static final Set<String> REQUIRED = new HashSet<String>(Arrays.asList(
            "origin", "kind", "tid", "eid", "loc", "x", "y", "n", "seq"));

    /** Offset used only by deterministic tests; normal play uses the monotonic clock. */
    static long clockOffsetMs = 0L;
    private static long outgoingSeq = 0L;

    private static final class State {
        final Limiter relay = new Limiter();
        final Limiter receive = new Limiter();
        final Limiter local = new Limiter();
    }
    private static final Map<MultiplayerSession, State> STATES = new java.util.WeakHashMap<MultiplayerSession, State>();

    private static State state(MultiplayerSession session) {
        synchronized (STATES) {
            State st = STATES.get(session);
            if (st == null) {
                st = new State();
                st.relay.owner = session;
                st.receive.owner = session;
                st.local.owner = session;
                STATES.put(session, st);
            }
            return st;
        }
    }

    private static ListenerManagerAPI listenerManager;
    private static GroundRaidObjectivesListener listener;
    private static MultiplayerSession listenerSession;
    private static final List<RaidAnimation> active = new ArrayList<RaidAnimation>();

    private GroundRaidVfxSync() {}

    private static long now() {
        return System.nanoTime() / 1000000L + clockOffsetMs;
    }

    static boolean isRaid(MultiplayerMessage m) {
        return m != null && SpaceEntitiesProtocol.ENT_VFX.equals(m.type)
                && SpaceEntitiesProtocol.VFX_RAID.equals(m.get("kind"));
    }

    static synchronized void reset() {
        synchronized (STATES) { STATES.clear(); }
        removeListener();
        for (RaidAnimation a : active) {
            a.done = true;
            try {
                if (a.sector != null) a.sector.removeTransientScript(a);
            } catch (RuntimeException e) {
                    log.warn("Multiplayer: could not remove ground raid animation");
                }
        }
        active.clear();
    }

    private static void removeListener() {
        if (listenerManager != null && listener != null) {
            try { listenerManager.removeListener(listener); }
            catch (RuntimeException e) { log.warn("Multiplayer: could not remove ground raid VFX listener"); }
        }
        listenerManager = null;
        listener = null;
        listenerSession = null;
    }

    static synchronized void ensureListener(SectorAPI sector, final MultiplayerSession session) {
        if (sector == null || session == null) return;
        ListenerManagerAPI lm = sector.getListenerManager();
        if (lm == null) return;
        if (listener != null && listenerManager == lm && listenerSession == session && lm.hasListener(listener)) return;
        removeListener();
        GroundRaidObjectivesListener l = new GroundRaidObjectivesListener() {
            @Override
            public void modifyRaidObjectives(MarketAPI market, SectorEntityToken entity,
                    List<com.fs.starfarer.api.impl.campaign.graid.GroundRaidObjectivePlugin> objectives,
                    com.fs.starfarer.api.impl.campaign.rulecmd.salvage.MarketCMD.RaidType type,
                    int numTokens, int maxTokens) {}

            @Override
            public void reportRaidObjectivesAchieved(GroundRaidObjectivesListener.RaidResultData data,
                    com.fs.starfarer.api.campaign.InteractionDialogAPI dialog,
                    Map<String, com.fs.starfarer.api.campaign.rules.MemoryAPI> memoryMap) {
                if (data == null) return;
                int objectives = data.objectives == null ? 0 : data.objectives.size();
                int count = 4 + 2 * Math.min(4, objectives);
                broadcast(Global.getSector(), data.market, count, session);
            }
        };
        try {
            lm.addListener(l, true);
            listenerManager = lm;
            listener = l;
            listenerSession = session;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not register ground raid VFX listener");
        }
    }

    static synchronized void broadcast(SectorAPI sector, MarketAPI market, int count, MultiplayerSession session) {
        if (sector == null || market == null || session == null || !session.isLinked()) return;
        try {
            SectorEntityToken target = market.getPrimaryEntity();
            if (target == null) return;
            LocationAPI loc = target.getContainingLocation();
            Vector2f pos = target.getLocation();
            if (loc == null || loc.isHyperspace() || pos == null) return;
            outgoingSeq = Math.max(outgoingSeq + 1L, System.currentTimeMillis());
            long seq = outgoingSeq;
            MultiplayerMessage m = new MultiplayerMessage(SpaceEntitiesProtocol.ENT_VFX)
                    .put("origin", session.getLocalPeerId())
                    .put("kind", SpaceEntitiesProtocol.VFX_RAID)
                    .put("tid", market.getId())
                    .put("eid", target.getId())
                    .put("loc", LocalFleetState.locationId(loc))
                    .put("x", Float.toString(pos.x))
                    .put("y", Float.toString(pos.y))
                    .put("n", count)
                    .put("seq", seq);
            Parsed p = parse(m);
            if (p == null || resolve(sector, p) != target) {
                log.warn("Multiplayer: ground raid VFX not sent; target is not a synchronized colony");
                return;
            }
            if (!LocalFleetState.locationId(sector.getCurrentLocation()).equals(p.loc)) return;
            if (!session.isHostSide() && session.isLocalSpectator()) return;
            Limiter local = state(session).local;
            synchronized (local) {
                if (!local.admit(p, now())) return;
            }
            synchronized (session) {
                if (session.isHostSide()) {
                    for (MultiplayerSession.PeerConn peer : session.peers.values()) {
                        if (connected(peer) && peerInLocation(session, peer.id, p.loc)) {
                            peer.transport.send(m);
                        }
                    }
                } else {
                    session.send(m);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not send ground raid VFX");
        }
    }

    private static boolean connected(MultiplayerSession.PeerConn p) {
        return p != null && p.greeted && p.transport != null && p.transport.isOpen();
    }

    /** Host-side routing. The connection, not the payload, determines who sent the message. */
    static void routeFromGuest(MultiplayerSession session, MultiplayerSession.PeerConn from, MultiplayerMessage m) {
        try {
            if (session == null || from == null || !connected(from) || session.peers.get(from.id) != from) {
                reject("unauthorized sender");
                return;
            }
            Parsed p = parse(m);
            if (p == null) { reject("malformed payload"); return; }
            if (!from.id.equals(p.origin)) { reject("spoofed sender"); return; }
            SectorAPI sector = Global.getSector();
            if (resolve(sector, p) == null) { reject("invalid target or system"); return; }
            if (!peerInLocation(session, from.id, p.loc)) { reject("sender in another system"); return; }
            Limiter relay = state(session).relay;
            synchronized (relay) {
                if (!relay.admit(p, now())) { reject("duplicate or rate limit"); return; }
            }
            m.put("peer", from.id);
            if (LocalFleetState.locationId(sector.getCurrentLocation()).equals(p.loc)) {
                MultiplayerSession.enqueueBounded(session.spaceEntityQueue, m, 400);
            }
            for (MultiplayerSession.PeerConn peer : session.peers.values()) {
                if (peer == from || !connected(peer)) continue;
                if (peerInLocation(session, peer.id, p.loc)) peer.transport.send(m);
            }
        } catch (RuntimeException e) {
            reject("unreadable payload");
        }
    }

    /** Applies a queued raid on the receiving game. Both Host and guest payloads are untrusted. */
    static synchronized boolean receive(SectorAPI sector, MultiplayerSession session, MultiplayerMessage m) {
        try {
            if (sector == null || session == null || !session.isLinked()) return false;
            Parsed p = parse(m);
            if (p == null) return reject("malformed payload");
            if (p.origin.equals(session.getLocalPeerId())) return reject("unauthorized sender");
            if (!peerKnown(session, p.origin)) return reject("unauthorized sender");
            if (!session.isHostSide() && !MultiplayerSession.HOST_PEER_ID.equals(p.origin)
                    && !p.origin.equals(m.get("peer"))) return reject("missing authenticated peer");
            SectorEntityToken target = resolve(sector, p);
            if (target == null) return reject("invalid target or system");
            if (!peerInLocation(session, p.origin, p.loc)) return reject("sender in another system");

            LocationAPI current = sector.getCurrentLocation();
            if (current == null || current != target.getContainingLocation()) return false;

            Limiter receive = state(session).receive;
            synchronized (receive) {
                if (!receive.admit(p, now())) return reject("duplicate or rate limit");
            }
            Iterator<RaidAnimation> it = active.iterator();
            while (it.hasNext()) if (it.next().isDone()) it.remove();
            RaidAnimation animation = new RaidAnimation(sector, current, target, p.count);
            sector.addTransientScript(animation);
            active.add(animation);
            log.info("Multiplayer: ground raid VFX | origin=" + p.origin + " market=" + p.marketId
                    + " count=" + p.count);
            return true;
        } catch (RuntimeException e) {
            return reject("unreadable payload");
        }
    }

    private static long lastRejectLogMs = 0L;
    private static boolean rejectedBefore = false;

    private static final Object LOG_LOCK = new Object();

    private static boolean reject(String reason) {
        synchronized (LOG_LOCK) {
            return rejectLocked(reason);
        }
    }

    private static boolean rejectLocked(String reason) {
        long t = now();
        if (!rejectedBefore || t - lastRejectLogMs >= 5000L) {
            rejectedBefore = true;
            lastRejectLogMs = t;
            log.warn("Multiplayer: dropped ground raid VFX | reason=" + reason);
        }
        return false;
    }

    private static boolean peerKnown(MultiplayerSession session, String id) {
        if (id == null || id.isEmpty()) return false;
        synchronized (session) {
            if (session.isHostSide()) {
                MultiplayerSession.PeerConn p = session.peers.get(id);
                return connected(p) && id.equals(p.id);
            }
            if (session.hostLink == null || !session.hostLink.isOpen()) return false;
            for (MultiplayerSession.RemotePeer p : session.getRemotePeers()) {
                if (p != null && id.equals(p.id)) return true;
            }
            return false;
        }
    }

    private static String peerLocation(MultiplayerSession session, String id) {
        synchronized (session) {
            if (MultiplayerSession.HOST_PEER_ID.equals(id) && session.isHostSide()) {
                SectorAPI s = Global.getSector();
                return s == null ? "" : LocalFleetState.locationId(s.getCurrentLocation());
            }
            if (session.isHostSide()) {
                MultiplayerSession.PeerConn p = session.peers.get(id);
                return connected(p) && p.loc != null ? p.loc : "";
            }
            if (id.equals(session.getLocalPeerId())) {
                SectorAPI s = Global.getSector();
                return s == null ? "" : LocalFleetState.locationId(s.getCurrentLocation());
            }
            for (MultiplayerSession.RemotePeer p : session.getRemotePeers()) {
                if (p != null && id.equals(p.id)) return p.locationId == null ? "" : p.locationId;
            }
            return "";
        }
    }

    private static boolean peerInLocation(MultiplayerSession session, String id, String loc) {
        if (loc == null || loc.isEmpty()) return false;
        if (loc.equals(peerLocation(session, id))) return true;
        // A rider shares the location of the player whose fleet carries them.
        String carrier = session.getPeerRiderOf(id);
        return carrier != null && !carrier.isEmpty() && !carrier.equals(id)
                && peerKnown(session, id)
                && loc.equals(peerLocation(session, carrier));
    }

    private static final class Parsed {
        String origin, marketId, entityId, loc;
        float x, y;
        int count;
        long seq;
    }

    static boolean validId(String id) {
        if (id == null || id.isEmpty() || id.length() > MAX_ID_LENGTH) return false;
        if (!id.equals(id.trim())) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                   ) return false;
        }
        return true;
    }

    private static boolean canonicalPositive(String s, int maxLen) {
        if (s == null || s.isEmpty() || s.length() > maxLen || s.charAt(0) == '0') return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /** Star-system coordinates may be negative; they must be finite decimal numbers within bounds. */
    private static Float coordinate(String s) {
        if (s == null || s.isEmpty() || s.length() > 32) return null;
        int i = 0;
        if (s.charAt(i) == '-') i++;
        int digits = 0;
        while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') { i++; digits++; }
        if (i < s.length() && s.charAt(i) == '.') {
            i++;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') { i++; digits++; }
        }
        if (digits == 0) return null;
        if (i < s.length() && (s.charAt(i) == 'E' || s.charAt(i) == 'e')) {
            i++;
            if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
            int exp = 0;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') { i++; exp++; }
            if (exp == 0) return null;
        }
        if (i != s.length()) return null;
        try {
            float f = com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(s);
            if (!finite(f) || Math.abs(f) > MAX_COORD) return null;
            return Float.valueOf(f);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean finite(float f) {
        return !Float.isNaN(f) && !Float.isInfinite(f);
    }

    private static Parsed parse(MultiplayerMessage m) {
        if (!isRaid(m)) return null;
        Set<String> keys = m.keys();
        if (keys.size() > REQUIRED.size() + 1) return null;
        for (String k : keys) {
            if (!REQUIRED.contains(k) && !"peer".equals(k)) return null;
        }
        for (String k : REQUIRED) if (m.get(k) == null) return null;

        Parsed p = new Parsed();
        p.origin = m.get("origin");
        p.marketId = m.get("tid");
        p.entityId = m.get("eid");
        p.loc = m.get("loc");
        if (!validId(p.origin) || !validId(p.marketId) || !validId(p.entityId) || !validId(p.loc)) return null;
        if (keys.contains("peer") && !p.origin.equals(m.get("peer"))) return null;
        if (LocalFleetState.HYPERSPACE.equals(p.loc)) return null;

        String n = m.get("n");
        if (!canonicalPositive(n, 2)) return null;
        p.count = Integer.parseInt(n);
        if (p.count < 1 || p.count > MAX_COUNT) return null;

        String seq = m.get("seq");
        if (!canonicalPositive(seq, 19)) return null;
        try {
            p.seq = Long.parseLong(seq);
        } catch (NumberFormatException e) {
            return null;
        }
        if (p.seq <= 0L) return null;

        Float x = coordinate(m.get("x"));
        Float y = coordinate(m.get("y"));
        if (x == null || y == null) return null;
        p.x = x.floatValue();
        p.y = y.floatValue();
        return p;
    }

    private static SectorEntityToken resolve(SectorAPI sector, Parsed p) {
        if (sector == null || sector.getEconomy() == null) return null;
        MarketAPI market = sector.getEconomy().getMarket(p.marketId);
        if (market == null || !p.marketId.equals(market.getId())) return null;
        SectorEntityToken target = market.getPrimaryEntity();
        if (target == null || !p.entityId.equals(target.getId()) || target.isExpired()) return null;
        LocationAPI loc = target.getContainingLocation();
        if (loc == null || loc.isHyperspace() || !p.loc.equals(LocalFleetState.locationId(loc))) return null;
        if (loc.getEntityById(p.entityId) != target) return null;
        Vector2f pos = target.getLocation();
        float radius = target.getRadius();
        if (pos == null || !finite(pos.x) || !finite(pos.y) || !finite(radius)
                || radius < 0f || radius > 10000f) return null;
        // Allow for orbital movement and delayed campaign updates between players.
        double dx = (double) pos.x - p.x;
        double dy = (double) pos.y - p.y;
        double tolerance = 1000.0 + 2.0 * radius;
        if (dx * dx + dy * dy > tolerance * tolerance) return null;
        return target;
    }

    private static final class SenderState {
        long lastSeq;
        final List<Long> times = new ArrayList<Long>();
    }

    private static final class Limiter {
        private MultiplayerSession owner;
        private final Map<String, SenderState> senders = new LinkedHashMap<String, SenderState>();
        private final List<Long> global = new ArrayList<Long>();

        private static void prune(List<Long> times, long t) {
            Iterator<Long> it = times.iterator();
            while (it.hasNext()) if (t - it.next().longValue() >= WINDOW_MS) it.remove();
        }

        boolean admit(Parsed p, long t) {
            SenderState s = senders.get(p.origin);
            if (s == null) {
                if (senders.size() >= MAX_TRACKED_SENDERS) {
                    Iterator<Map.Entry<String, SenderState>> it = senders.entrySet().iterator();
                    while (it.hasNext()) {
                        String id = it.next().getKey();
                        if (owner == null || !peerKnown(owner, id)) it.remove();
                    }
                    if (senders.size() >= MAX_TRACKED_SENDERS) return false;
                }
                s = new SenderState();
                senders.put(p.origin, s);
            }
            if (p.seq <= s.lastSeq) return false;
            prune(s.times, t);
            prune(global, t);
            if (s.times.size() >= PER_SENDER_LIMIT || global.size() >= GLOBAL_LIMIT) return false;
            s.lastSeq = p.seq;
            s.times.add(Long.valueOf(t));
            global.add(Long.valueOf(t));
            return true;
        }
    }

    /** Short, small flashes using the same native particles and sound as orbital bombardment. */
    static final class RaidAnimation implements EveryFrameScript {
        private static final Color COLOR = new Color(255, 190, 120, 255);
        private static final float INTERVAL = 0.12f;

        private final SectorAPI sector;
        private final LocationAPI location;
        private final SectorEntityToken target;
        private final int count;
        private int added;
        private float elapsed = INTERVAL;
        private boolean done;

        RaidAnimation(SectorAPI sector, LocationAPI location, SectorEntityToken target, int count) {
            this.sector = sector;
            this.location = location;
            this.target = target;
            this.count = count;
        }

        @Override public boolean runWhilePaused() { return false; }
        @Override public boolean isDone() { return done || added >= count; }

        @Override
        public void advance(float amount) {
            if (isDone()) return;
            try {
                if (Global.getSector() != sector || sector.getCurrentLocation() != location
                        || target.getContainingLocation() != location || target.isExpired()) {
                    done = true;
                    return;
                }
                if (!finite(amount) || amount < 0f) return;
                elapsed += amount;
                if (elapsed < INTERVAL) return;
                elapsed = 0f;

                Vector2f center = target.getLocation();
                float radius = target.getRadius();
                if (center == null || !finite(center.x) || !finite(center.y)
                        || !finite(radius) || radius < 0f) {
                    done = true;
                    return;
                }
                Vector2f vel = new Vector2f();
                SectorEntityToken focus = target.getOrbitFocus();
                if (target.getOrbit() != null && target.getCircularOrbitRadius() > 0f
                        && target.getCircularOrbitPeriod() > 0f && focus != null
                        && focus.getLocation() != null && sector.getClock() != null) {
                    float seconds = sector.getClock().getSecondsPerDay();
                    if (seconds > 0f) {
                        float speed = 2f * (float) Math.PI * target.getCircularOrbitRadius()
                                / target.getCircularOrbitPeriod();
                        float dir = Misc.getAngleInDegrees(center, focus.getLocation()) + 90f;
                        vel = Misc.getUnitVectorAtDegreeAngle(dir);
                        vel.scale(speed / seconds);
                    }
                }
                double angle = Math.random() * Math.PI * 2.0;
                float dist = (float) Math.sqrt(Math.random()) * radius;
                Vector2f pos = new Vector2f(center.x + (float) Math.cos(angle) * dist,
                        center.y + (float) Math.sin(angle) * dist);
                float size = 20f + 15f * (float) Math.random();
                Misc.addHitGlow(location, pos, vel, size, COLOR);
                added++;

                if ((added - 1) % 3 == 0) {
                    CampaignFleetAPI fleet = sector.getPlayerFleet();
                    SoundPlayerAPI sound = Global.getSoundPlayer();
                    if (fleet != null && fleet.getLocation() != null && sound != null) {
                        float d = Misc.getDistance(pos, fleet.getLocation());
                        float range = HyperspaceTerrainPlugin.STORM_STRIKE_SOUND_RANGE;
                        if (range > 0f && d < range) {
                            float volume = 0.05f * (float) Math.sqrt(1f - d / range);
                            if (volume > 0f) sound.playSound("mine_explosion", 1.15f, volume, pos, Misc.ZERO);
                        }
                    }
                }
            } catch (RuntimeException e) {
                done = true;
                log.warn("Multiplayer: stopped ground raid VFX after a rendering error");
            }
        }
    }
}
