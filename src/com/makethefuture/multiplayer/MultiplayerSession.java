package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.ConnectionQuality;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerNetworkClient;
import com.makethefuture.multiplayer.net.MultiplayerNetworkServer;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.makethefuture.multiplayer.net.MultiplayerTransport;
import com.makethefuture.multiplayer.net.FactionRepProtocol;
import com.makethefuture.multiplayer.net.HyperspaceProtocol;
import com.makethefuture.multiplayer.net.NpcMirrorProtocol;
import com.makethefuture.multiplayer.net.Phase2Protocol;
import com.makethefuture.multiplayer.net.RegionAuthorityModel;
import com.makethefuture.multiplayer.net.SharedMissionProtocol;
import com.makethefuture.multiplayer.net.TradeProtocol;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol;
import com.makethefuture.multiplayer.net.ContactsAndWorldProtocol;
import com.makethefuture.multiplayer.net.PlayerFactionProtocol;
import com.makethefuture.multiplayer.net.SpaceEntitiesProtocol;
import com.makethefuture.multiplayer.net.WorldProgressProtocol;
import com.makethefuture.multiplayer.net.WorldStateProtocol;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.ModSpecAPI;

/**
 * Unified N-player Multiplayer session (0.7.1): connection state machine, greeting & mod-list check,
 * keep-alive, Host-side unified peer map (Players 2..8 identical), Joiner-side remote peer roster,
 * and temporary world-authority handoff when the Host enters tactical combat.
 *
 * Lives for the whole game session (static), so a link survives loading a different save.
 * Every method here is called ONLY from the game thread (EveryFrameScript / combat plugin).
 * Background threads only move bytes and put results into queues.
 */
public final class MultiplayerSession {
    private static final Logger log = Global.getLogger(MultiplayerSession.class);
    private static final MultiplayerSession INSTANCE = new MultiplayerSession();

    public static MultiplayerSession get() { return INSTANCE; }

    public enum State { OFF, HOSTING, CONNECTING, GREETING, LINKED }

    public static final String HOST_PEER_ID = "host";
    public static final long PING_INTERVAL_MS = 2000;
    public static final long ROSTER_BROADCAST_INTERVAL_MS = 1500;
    public static final long TIMEOUT_MS = 30000;
    public static final long GREETING_TIMEOUT_MS = 10000;
    public static final long RETRY_INTERVAL_MS = 3000;
    public static final int CONNECT_TIMEOUT_MS = 2500;

    private State state = State.OFF;
    /** True while the player wants to be linked (auto-connect or hotkey). */
    private boolean wanted = false;

    /**
     * Host: fresh random in-memory id for this hosting session. Never written to the save file; a Host
     * restart, reload, or new room gets a new id, so guests can tell a returning Host from a new session.
     */
    private String hostSessionId = "";
    /** Guest: session id of the Host this guest was last linked to (kept through the reconnect grace window). */
    private volatile String lastHostSessionId = "";
    private boolean autoConnectChecked = false;

    /** Role actually in use this session: commander or officer. */
    private String activeRole = null;

    // Host transport: ONE unified peer map keyed by stable peer ID ("peer_1", "peer_2", ...)
    private MultiplayerNetworkServer server;
    private final Map<String, PeerConn> peers = new LinkedHashMap<String, PeerConn>();
    private int peerSeq = 0;
    private long lastRosterBroadcastMs = 0;

    // Joiner transport: single link to Host + roster of all other peers
    private MultiplayerNetworkClient client;
    private MultiplayerTransport hostLink;
    private String myPeerId = null;
    private final Map<String, RemotePeer> joinerRemotePeers = new LinkedHashMap<String, RemotePeer>();

    // World/NPC authority handoff (0.7.2: full blocking-state audit)
    private String worldAuthorityPeerId = HOST_PEER_ID;
    private String worldAuthorityName = "";
    private int worldAuthSerial = 0;
    private boolean hostBlocking = false;

    // Local player cached summary (populated by sendFleetState for ROSTER broadcasts)
    private String localStatus = "";
    private String localLocationId = "";
    private float localX = 0f;
    private float localY = 0f;
    private long localCredits = -1L;
    private int localShips = -1;
    private int localColonies = -1;
    private float localFuelRatio = -1f;
    private float localSupplyRatio = -1f;
    private boolean localDistress = false;
    private float localSupplies = -1f;
    private float localSupplyDays = -1f;

    private long stateSinceMs;
    private long lastPingSentMs;
    private long nextRetryMs;
    private long lastAdvanceMs = System.currentTimeMillis();
    private boolean joinFailureReported = false;
    private int autoProbeStep = 0;

    private MultiplayerProtocol.Hello partner;
    private MultiplayerProtocol.ModDiff modDiff;
    private String partnerStatus = "";
    private MultiplayerMessage latestPartnerFleet;
    private long latestPartnerFleetMs;
    private final List<MultiplayerMessage> partnerFleetQueue = new ArrayList<MultiplayerMessage>();
    /** Latest ship list received per peer id (comma-separated base hull ids). */
    private final Map<String, String> peerHulls = new LinkedHashMap<String, String>();
    private String partnerHulls = null;
    private boolean partnerHullsChanged = false;
    /** Last ship list we sent; null means "send again". */
    private String lastSentHulls = null;
    /** Set whenever a new peer completes HELLO on Host, so world/rep controllers send a fresh snapshot. */
    private boolean newPeerJoined = false;

    private final List<MultiplayerMessage> npcQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> entityQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> battleQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> questNpcQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> hyperspaceQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> factionRepQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> worldStateQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> marketEconomyQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> worldProgressQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> speedPauseQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> playerFactionQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> spaceEntityQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> contactsWorldQueue = new ArrayList<MultiplayerMessage>();
    private volatile String helperRoomCode = "";
    private final List<MultiplayerMessage> clockSyncQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> orbitSyncQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> worldDriftQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> missionQueue = new ArrayList<MultiplayerMessage>();

    // 0.7.3: Per-Region Authority model (Host computes & broadcasts REGION_TABLE; Joiners decode into regionSnapshot)
    private final RegionAuthorityModel regionModel = new RegionAuthorityModel();
    private final RegionAuthorityModel.BlockingDebouncer blockingDebouncer = new RegionAuthorityModel.BlockingDebouncer();
    private String hostBlockingReason = "";
    private volatile RegionAuthorityModel.Snapshot regionSnapshot = null;
    private String lastRegionTableKey = "";
    private String lastRegionAuthKey = "";
    private final Map<String, String> peerLastLoc = new LinkedHashMap<String, String>();
    private final Map<String, Long> peerLocEnteredAt = new LinkedHashMap<String, Long>();

    private final List<Notice> notices = new ArrayList<Notice>();
    private final List<String> chatLines = new ArrayList<String>();
    private boolean passwordRejectReported = false;
    private boolean portBusyReported = false;
    private final List<MultiplayerMessage> tradeQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> liveCombatQueue = new ArrayList<MultiplayerMessage>();
    private final ConnectionQuality quality = new ConnectionQuality();
    private long lastQualitySampleMs = 0;
    private int linkEndSerial = 0;

    private volatile boolean sessionPvpEnabled = true;
    /** Host setting: Shared Radar allowed in this session (on by default for PvE and PvP). */
    private volatile boolean sessionSharedRadar = true;
    /** Host setting: Shared Surveys & Exploration allowed in this session. */
    private volatile boolean sessionSharedSurveys = false;
    /** Host setting: Co-op Loot Split (true = Shared, false = Finder's Keepers). */
    private volatile boolean sessionLootSplit = false;
    private final List<MultiplayerMessage> radarQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> qolQueue = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> riderQueue = new ArrayList<MultiplayerMessage>();
    /** Guest side: latest remembered-ship status received from the Host in RIDER_REJOIN_STATUS (NONE until received). */
    private volatile com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus riderRejoinStatus =
            new com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus();
    private final List<DisconnectedRider> disconnectedRiders = new ArrayList<DisconnectedRider>();

    /** Host-side record of a rider peer who just disconnected, used to trigger the Host disconnect dialog. */
    public static final class DisconnectedRider {
        public final String peerId;
        public final String name;
        public final String shipId;
        /** Stable nodeId of the departed rider ("" if unknown), captured before the PeerConn is dropped. */
        public final String nodeId;
        public DisconnectedRider(String peerId, String name, String shipId) {
            this(peerId, name, shipId, "");
        }
        public DisconnectedRider(String peerId, String name, String shipId, String nodeId) {
            this.peerId = peerId == null ? "" : peerId;
            this.name = (name == null || name.trim().isEmpty()) ? "Co-Pilot" : name.trim();
            this.shipId = shipId == null ? "" : shipId;
            this.nodeId = nodeId == null ? "" : nodeId.trim();
        }
        /** Owner key used in persisted rider ownership tags for this departed rider. */
        public String ownerKey() {
            return com.makethefuture.multiplayer.net.RiderProtocol.ownerKeyFor(nodeId, peerId);
        }
    }
    private volatile String sessionLobbyName = "";

    /** 0.7.6: Structured mod-list rejection payload received from Host for the client comparison window. */
    public static final class ModMismatchReport {
        public final String hostName;
        public final String hostGameVersion;
        public final String clientGameVersion;
        public final String hostModVersion;
        public final String clientModVersion;
        public final List<MultiplayerProtocol.ModCompareRow> rows;

        public ModMismatchReport(String hostName, String hostGameVersion, String clientGameVersion,
                                 String hostModVersion, String clientModVersion,
                                 List<MultiplayerProtocol.ModCompareRow> rows) {
            this.hostName = hostName == null || hostName.isEmpty() ? "Host" : hostName;
            this.hostGameVersion = hostGameVersion == null ? "" : hostGameVersion;
            this.clientGameVersion = clientGameVersion == null ? "" : clientGameVersion;
            this.hostModVersion = hostModVersion == null ? "" : hostModVersion;
            this.clientModVersion = clientModVersion == null ? "" : clientModVersion;
            this.rows = rows == null ? java.util.Collections.<MultiplayerProtocol.ModCompareRow>emptyList() : rows;
        }
    }

    private ModMismatchReport pendingModMismatchReport = null;
    /** 0.7.6: last mod-list rejection received from the Host (kept for inspection; not consumed by the popup). */
    private ModMismatchReport lastModMismatchReport = null;
    private String lastRejectReason = "";
    /** 0.9.0: Host-only session-scoped rejoin blocklist (cleared when hosting starts/stops). */
    private final Set<String> blockedNodeIds = new LinkedHashSet<String>();
    private final Set<String> blockedNames = new LinkedHashSet<String>();
    private String lastKickMessage = "";

    public synchronized String getLastKickMessage() { return lastKickMessage == null ? "" : lastKickMessage; }
    public synchronized String consumeLastKickMessage() {
        String m = lastKickMessage == null ? "" : lastKickMessage;
        lastKickMessage = "";
        return m;
    }
    public synchronized boolean isNodeBlockedForSession(String nodeId) {
        return nodeId != null && !nodeId.trim().isEmpty() && blockedNodeIds.contains(nodeId.trim());
    }
    public synchronized void clearSessionBlocks() {
        blockedNodeIds.clear();
        blockedNames.clear();
    }

    public synchronized ModMismatchReport getLastModMismatchReport() { return lastModMismatchReport; }
    public synchronized String getLastRejectReason() { return lastRejectReason == null ? "" : lastRejectReason; }

    public synchronized ModMismatchReport consumePendingModMismatchReport() {
        ModMismatchReport r = pendingModMismatchReport;
        pendingModMismatchReport = null;
        return r;
    }

    public static final class Notice {
        public final String text;
        public final int kind; // 0 normal, 1 good, 2 warning
        public Notice(String text, int kind) { this.text = text; this.kind = kind; }
    }

    /** Snapshot of one connected remote player (used by Player List HUD, stand-in fleets, and targeting). */
    public static final class RemotePeer {
        public final String id;
        public final String name;
        public final String status;
        public final MultiplayerMessage lastState;
        public final ConnectionQuality quality;
        public final long credits;
        public final int ships;
        public final int colonies;
        public final int pingMs;
        public final String locationId;
        public final float x;
        public final float y;
        public final float fuelRatio;
        public final float supplyRatio;
        public final boolean distress;
        public final String riderOf;
        public final String riderShipId;
        /**
         * Stable identity of this player (iroh nodeId exchanged in HELLO), or "" if unknown.
         * Unlike {@link #id} (sequential per connection), this survives disconnect/reconnect.
         * Populated on the Host from PeerConn.nodeId; "" on joiner-side roster snapshots.
         */
        public final String nodeId;
        /** Milestone H: supplies carried and days of supplies left (-1 = unknown). */
        public final float supplies;
        public final float supplyDays;

        public RemotePeer(String id, String name, String status, MultiplayerMessage lastState, ConnectionQuality quality) {
            this(id, name, status, lastState, quality, -1L, -1, -1,
                    quality == null ? -1 : quality.getPingMs(),
                    lastState == null ? "" : lastState.get("loc", ""),
                    lastState == null ? 0f : lastState.getFloat("x", 0f),
                    lastState == null ? 0f : lastState.getFloat("y", 0f),
                    lastState == null ? -1f : lastState.getFloat("fuel", -1f),
                    lastState == null ? -1f : lastState.getFloat("sup", -1f),
                    lastState != null && lastState.getBool("sos", false));
        }

        public RemotePeer(String id, String name, String status, MultiplayerMessage lastState, ConnectionQuality quality,
                          long credits, int ships, int colonies, int pingMs, String locationId, float x, float y) {
            this(id, name, status, lastState, quality, credits, ships, colonies, pingMs, locationId, x, y,
                    lastState == null ? -1f : lastState.getFloat("fuel", -1f),
                    lastState == null ? -1f : lastState.getFloat("sup", -1f),
                    lastState != null && lastState.getBool("sos", false));
        }

        public RemotePeer(String id, String name, String status, MultiplayerMessage lastState, ConnectionQuality quality,
                          long credits, int ships, int colonies, int pingMs, String locationId, float x, float y,
                          float fuelRatio, float supplyRatio, boolean distress) {
            this(id, name, status, lastState, quality, credits, ships, colonies, pingMs, locationId, x, y,
                    fuelRatio, supplyRatio, distress,
                    lastState == null ? "" : lastState.get(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_OF, ""),
                    lastState == null ? "" : lastState.get(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_SHIP_ID, ""));
        }

        public RemotePeer(String id, String name, String status, MultiplayerMessage lastState, ConnectionQuality quality,
                          long credits, int ships, int colonies, int pingMs, String locationId, float x, float y,
                          float fuelRatio, float supplyRatio, boolean distress,
                          String riderOf, String riderShipId) {
            this(id, name, status, lastState, quality, credits, ships, colonies, pingMs, locationId, x, y,
                    fuelRatio, supplyRatio, distress, riderOf, riderShipId,
                    lastState == null ? -1f : lastState.getFloat("supn", -1f),
                    lastState == null ? -1f : lastState.getFloat("supd", -1f));
        }

        public RemotePeer(String id, String name, String status, MultiplayerMessage lastState, ConnectionQuality quality,
                          long credits, int ships, int colonies, int pingMs, String locationId, float x, float y,
                          float fuelRatio, float supplyRatio, boolean distress,
                          String riderOf, String riderShipId, float supplies, float supplyDays) {
            this(id, name, status, lastState, quality, credits, ships, colonies, pingMs, locationId, x, y,
                    fuelRatio, supplyRatio, distress, riderOf, riderShipId, supplies, supplyDays, "");
        }

        public RemotePeer(String id, String name, String status, MultiplayerMessage lastState, ConnectionQuality quality,
                          long credits, int ships, int colonies, int pingMs, String locationId, float x, float y,
                          float fuelRatio, float supplyRatio, boolean distress,
                          String riderOf, String riderShipId, float supplies, float supplyDays, String nodeId) {
            this.id = id == null ? "" : id;
            this.name = (name == null || name.trim().isEmpty()) ? "Player" : name.trim();
            this.status = status == null ? "" : status;
            this.lastState = lastState;
            this.quality = quality == null ? new ConnectionQuality() : quality;
            this.credits = credits;
            this.ships = ships;
            this.colonies = colonies;
            this.pingMs = pingMs >= 0 ? pingMs : this.quality.getPingMs();
            this.locationId = locationId == null ? "" : locationId;
            this.x = x;
            this.y = y;
            this.fuelRatio = fuelRatio;
            this.supplyRatio = supplyRatio;
            this.distress = distress;
            this.riderOf = riderOf == null ? "" : riderOf;
            this.riderShipId = riderShipId == null ? "" : riderShipId;
            this.supplies = supplies;
            this.supplyDays = supplyDays;
            this.nodeId = nodeId == null ? "" : nodeId.trim();
        }
    }

    /** Host-side connection record for any remote player (Players 2..8). */
    private static final class PeerConn {
        final String id;
        final MultiplayerTransport transport;
        final long acceptedAtMs;
        MultiplayerProtocol.Hello hello;
        String status = "";
        MultiplayerMessage lastState;
        String hulls = null;
        final ConnectionQuality quality = new ConnectionQuality();
        long lastPingSentMs = 0;
        long lastQualitySampleMs = 0;
        boolean greeted = false;
        long credits = -1L;
        int ships = -1;
        int colonies = -1;
        String loc = "";
        float x = 0f;
        float y = 0f;
        float fuelRatio = -1f;
        float supplyRatio = -1f;
        boolean distress = false;
        String riderOf = "";
        String riderShipId = "";
        float supplies = -1f;
        float supplyDays = -1f;
        String nodeId = "";
        /** Host-assigned canonical unique name ("" until assigned on HELLO). */
        String assignedName = "";

        PeerConn(String id, MultiplayerTransport transport, long now) {
            this.id = id;
            this.transport = transport;
            this.acceptedAtMs = now;
        }

        String displayName() {
            if (assignedName != null && !assignedName.isEmpty()) return assignedName;
            if (hello != null && hello.callsign != null && !hello.callsign.trim().isEmpty()) {
                return hello.callsign.trim();
            }
            return "Player";
        }
    }

    private MultiplayerSession() {}

    // ------------------------------------------------------------------ queries

    public State getState() { return state; }
    public boolean isLinked() { return state == State.LINKED; }
    /** 0.9.0: True while hosting a session (even before the first guest links in). */
    public boolean isHosting() { return isHostSide() && (state == State.HOSTING || state == State.LINKED); }
    public String getHelperRoomCode() { return helperRoomCode == null ? "" : helperRoomCode; }
    public boolean isWanted() { return wanted; }
    public String getActiveRole() { return activeRole; }
    public MultiplayerProtocol.Hello getPartner() { return partner; }
    public MultiplayerProtocol.ModDiff getModDiff() { return modDiff; }
    public String getPartnerStatus() { return partnerStatus; }
    public String getMyPeerId() { return isHostSide() ? HOST_PEER_ID : myPeerId; }

    /** True when this game currently holds NPC/world broadcast authority (Host normally, or designated peer during Host combat). */
    public boolean isWorldAuthority() {
        if (isHostSide()) {
            return worldAuthorityPeerId == null || HOST_PEER_ID.equals(worldAuthorityPeerId);
        }
        return myPeerId != null && myPeerId.equals(worldAuthorityPeerId);
    }

    /** True when the Host has temporarily delegated NPC/world authority to another player during Host combat. */
    public boolean isWorldAuthorityDelegated() {
        return worldAuthorityPeerId != null && !HOST_PEER_ID.equals(worldAuthorityPeerId);
    }

    public String getLocalPeerId() { return isHostSide() ? HOST_PEER_ID : (myPeerId != null && !myPeerId.isEmpty() ? myPeerId : "joiner"); }

    public String getWorldAuthorityPeerId() {
        return worldAuthorityPeerId == null ? HOST_PEER_ID : worldAuthorityPeerId;
    }

    /** Increments whenever world authority changes, so NPC receivers reset their seq counters. */
    public int getWorldAuthSerial() { return worldAuthSerial; }

    /** 0.7.3: Returns the latest Per-Region Authority snapshot (may be null before first update). */
    public RegionAuthorityModel.Snapshot getRegionSnapshot() { return regionSnapshot; }

    /** 0.7.3: True when this player is the global campaign clock leader. */
    public boolean isClockAuthority() {
        RegionAuthorityModel.Snapshot snap = regionSnapshot;
        if (snap == null || snap.regions.isEmpty()) return isWorldAuthority();
        String me = getMyPeerId();
        return me != null && me.equals(snap.clockAuthorityPeerId);
    }

    /** 0.7.3: True when this player holds authority for the region covering locId (star system or own hyperspace cluster). */
    public boolean isRegionAuthorityForLocation(String locId) {
        return regionAuthorityForLocation(regionSnapshot, getMyPeerId(), locId, isWorldAuthority());
    }

    /** Pure form of {@link #isRegionAuthorityForLocation(String)}. */
    public static boolean regionAuthorityForLocation(RegionAuthorityModel.Snapshot snap, String me, String locId,
                                                     boolean worldAuthority) {
        if (snap == null || snap.regions.isEmpty()) return worldAuthority;
        if (me == null || me.isEmpty()) return false;
        if (locId != null && !locId.isEmpty() && !RegionAuthorityModel.HYPERSPACE_LOC.equals(locId)) {
            RegionAuthorityModel.RegionState rs = snap.regionForSystem(locId);
            if (rs != null) return me.equals(rs.authorityPeerId);
        }
        RegionAuthorityModel.RegionState mine = snap.regionOfPeer(me);
        // Never claim authority for a different location from our own region's authority.
        if (locId == null || locId.isEmpty()) {
            if (mine != null) return me.equals(mine.authorityPeerId);
            return worldAuthority;
        }
        if (mine != null && locationMatchesRegion(locId, mine)) return me.equals(mine.authorityPeerId);
        // Location not in the region table (nobody there): only the world authority owns it.
        return worldAuthority;
    }

    /** Pure: does locId name the location covered by region rs? */
    public static boolean locationMatchesRegion(String locId, RegionAuthorityModel.RegionState rs) {
        if (locId == null || rs == null) return false;
        if (RegionAuthorityModel.HYPERSPACE_LOC.equals(locId)) {
            return rs.regionId != null && rs.regionId.startsWith(RegionAuthorityModel.HYP_PREFIX);
        }
        return locId.equals(rs.locationId) || (RegionAuthorityModel.SYS_PREFIX + locId).equals(rs.regionId);
    }

    /** 0.7.3: Returns the active regionId for this player (or "sys:" + locId if known). */
    public String getMyRegionId(String fallbackLocId) {
        RegionAuthorityModel.Snapshot snap = regionSnapshot;
        String me = getMyPeerId();
        if (snap != null && me != null) {
            RegionAuthorityModel.RegionState mine = snap.regionOfPeer(me);
            if (mine != null) return mine.regionId;
        }
        if (fallbackLocId != null && !fallbackLocId.isEmpty()) {
            return RegionAuthorityModel.HYPERSPACE_LOC.equals(fallbackLocId)
                    ? RegionAuthorityModel.HYP_PREFIX + (me == null ? HOST_PEER_ID : me)
                    : RegionAuthorityModel.SYS_PREFIX + fallbackLocId;
        }
        return "";
    }

    /** 0.7.3: Returns the current epoch for regionId (default 1). */
    public int getRegionEpoch(String regionId) {
        RegionAuthorityModel.Snapshot snap = regionSnapshot;
        if (snap == null || regionId == null || regionId.isEmpty()) return 1;
        RegionAuthorityModel.RegionState rs = snap.regions.get(regionId);
        return rs == null ? 1 : rs.epoch;
    }

    /** 0.7.3: True if peerId is currently hosting ANY active region (rendered green in Player List). */
    public boolean isPeerAnyRegionAuthority(String peerId) {
        if (peerId == null || peerId.isEmpty()) return false;
        RegionAuthorityModel.Snapshot snap = regionSnapshot;
        if (snap == null || snap.regions.isEmpty()) {
            return peerId.equals(getWorldAuthorityPeerId());
        }
        return snap.isPeerAnyRegionAuthority(peerId);
    }

    public String getWorldAuthorityName() {
        if (!isWorldAuthorityDelegated()) return isHostSide() ? localPlayerDisplayName() : partnerDisplayName();
        return worldAuthorityName == null || worldAuthorityName.isEmpty() ? "Player" : worldAuthorityName;
    }

    /** Returns true once after any new peer completes HELLO on the Host (triggers world/rep/roster snapshot). */
    public boolean consumeNewPeerJoined() {
        boolean v = newPeerJoined;
        newPeerJoined = false;
        return v;
    }

    /** Returns all connected remote players (unified across Host and Joiner, supporting 2..8 players). */
    public synchronized List<RemotePeer> getRemotePeers() {
        List<RemotePeer> out = new ArrayList<RemotePeer>();
        if (isHostSide()) {
            for (PeerConn p : peers.values()) {
                if (p != null && p.id != null && !p.id.trim().isEmpty()
                        && p.transport != null && p.transport.isOpen() && p.greeted) {
                    String dn = p.displayName();
                    if (dn == null || dn.trim().isEmpty()) continue;
                    out.add(new RemotePeer(p.id, dn, p.status, p.lastState, p.quality,
                            p.credits, p.ships, p.colonies, p.quality.getPingMs(), p.loc, p.x, p.y,
                            p.fuelRatio, p.supplyRatio, p.distress, p.riderOf, p.riderShipId, p.supplies, p.supplyDays,
                            p.nodeId));
                }
            }
        } else if (state == State.LINKED && hostLink != null && hostLink.isOpen()) {
            if (!joinerRemotePeers.isEmpty()) {
                out.addAll(joinerRemotePeers.values());
            } else {
                out.add(new RemotePeer(HOST_PEER_ID, partnerDisplayName(), partnerStatus, latestPartnerFleet, quality));
            }
        }
        return out;
    }

    /** Returns the Host peer id this remote peer is riding in, or "" if flying their own fleet. */
    public synchronized String getPeerRiderOf(String peerId) {
        if (peerId == null || peerId.isEmpty()) return "";
        if (isHostSide()) {
            PeerConn p = peers.get(peerId);
            return p == null || p.riderOf == null ? "" : p.riderOf;
        }
        RemotePeer rp = joinerRemotePeers.get(peerId);
        return rp == null || rp.riderOf == null ? "" : rp.riderOf;
    }

    /**
     * Returns the stable nodeId of a remote peer (from HELLO), or "" if unknown or disconnected.
     * Host side reads PeerConn.nodeId; joiner side reads the RemotePeer snapshot (usually "").
     */
    public synchronized String getPeerNodeId(String peerId) {
        if (peerId == null || peerId.isEmpty()) return "";
        if (isHostSide()) {
            PeerConn p = peers.get(peerId);
            return p == null || p.nodeId == null ? "" : p.nodeId.trim();
        }
        RemotePeer rp = joinerRemotePeers.get(peerId);
        return rp == null || rp.nodeId == null ? "" : rp.nodeId;
    }

    /** Returns the assigned rider ship id for a remote peer, or "". */
    public synchronized String getPeerRiderShipId(String peerId) {
        if (peerId == null || peerId.isEmpty()) return "";
        if (isHostSide()) {
            PeerConn p = peers.get(peerId);
            return p == null || p.riderShipId == null ? "" : p.riderShipId;
        }
        RemotePeer rp = joinerRemotePeers.get(peerId);
        return rp == null || rp.riderShipId == null ? "" : rp.riderShipId;
    }

    /** Host side: updates the assigned rider ship id for a connected peer and broadcasts the updated roster. */
    public synchronized void setPeerRiderShip(String peerId, String shipId) {
        if (!isHostSide() || peerId == null) return;
        PeerConn p = peers.get(peerId);
        if (p == null) return;
        p.riderShipId = shipId == null ? "" : shipId;
        broadcastRosterLocked();
    }

    public List<MultiplayerMessage> drainRiderMessages() {
        synchronized (riderQueue) {
            if (riderQueue.isEmpty()) return java.util.Collections.emptyList();
            List<MultiplayerMessage> out = new ArrayList<MultiplayerMessage>(riderQueue);
            riderQueue.clear();
            return out;
        }
    }

    public List<DisconnectedRider> drainDisconnectedRiders() {
        synchronized (disconnectedRiders) {
            if (disconnectedRiders.isEmpty()) return java.util.Collections.emptyList();
            List<DisconnectedRider> out = new ArrayList<DisconnectedRider>(disconnectedRiders);
            disconnectedRiders.clear();
            return out;
        }
    }

    /** Union of all connected remote peers' current star-system / hyperspace location IDs. */
    public synchronized Set<String> getRemotePeerLocationIds() {
        Set<String> locs = new LinkedHashSet<String>();
        for (RemotePeer rp : getRemotePeers()) {
            if (rp.locationId != null && !rp.locationId.isEmpty()) {
                locs.add(rp.locationId);
            } else if (rp.lastState != null) {
                String l = rp.lastState.get("loc", "");
                if (!l.isEmpty()) locs.add(l);
            }
        }
        return locs;
    }

    /** Latest ship hull lists received per peer id. */
    public synchronized Map<String, String> getPeerHullsMap() {
        return new LinkedHashMap<String, String>(peerHulls);
    }

    public boolean isPvpEnabled() { return sessionPvpEnabled; }

    /** Host setting for this session: is Shared Radar allowed? */
    public boolean isSessionSharedRadar() {
        return isHostSide() ? MultiplayerConfig.get().hostSharedRadar : sessionSharedRadar;
    }

    /** Host setting for this session: are planet surveys and system discoveries shared? */
    public boolean isSessionSharedSurveys() {
        return isHostSide() ? MultiplayerConfig.get().hostSharedSurveys : sessionSharedSurveys;
    }

    /** Host setting for this session: are co-op battle bounties and salvage split evenly? */
    public boolean isSessionLootSplit() {
        return isHostSide() ? MultiplayerConfig.get().hostLootSplit : sessionLootSplit;
    }

    public List<MultiplayerMessage> drainRadarUpdates() {
        synchronized (radarQueue) { return drainList(radarQueue); }
    }

    public List<MultiplayerMessage> drainQolUpdates() {
        synchronized (qolQueue) { return drainList(qolQueue); }
    }

    /** Stable local peer id ("host" on Host, assigned peer id on Joiner). */
    public String localPeerId() {
        String id = getMyPeerId();
        return (id == null || id.isEmpty()) ? HOST_PEER_ID : id;
    }

    /** Resolves a specific peer's display name by peerId (N-player safe, never conflates peers). */
    public synchronized String displayNameForPeer(String peerId) {
        if (peerId == null || peerId.trim().isEmpty()) return "Player";
        String pid = peerId.trim();
        if (pid.equals(localPeerId())) return myDisplayName();
        if (isHostSide()) {
            PeerConn p = peers.get(pid);
            if (p != null) return p.displayName();
        } else {
            RemotePeer rp = joinerRemotePeers.get(pid);
            if (rp != null && rp.name != null && !rp.name.isEmpty()) return rp.name;
            if (HOST_PEER_ID.equals(pid)) return partnerDisplayName();
        }
        return "Player";
    }
    public String getLobbyName() {
        if (sessionLobbyName != null && !sessionLobbyName.isEmpty()) return sessionLobbyName;
        String cfgName = MultiplayerConfig.get().lobbyName;
        return cfgName == null ? "" : cfgName.trim();
    }

    /** Neutral local player name: callsign if set, else the active Starsector captain name, else "Player". */
    public static String localPlayerDisplayName() {
        String cs = MultiplayerConfig.get().callsign;
        if (cs != null && !cs.trim().isEmpty()) return cs.trim();
        try {
            com.fs.starfarer.api.campaign.SectorAPI s = Global.getSector();
            if (s != null && s.getPlayerPerson() != null && s.getPlayerPerson().getNameString() != null) {
                String n = s.getPlayerPerson().getNameString().trim();
                if (!n.isEmpty()) return n;
            }
        } catch (RuntimeException ignored) {}
        return "Player";
    }

    public String partnerDisplayName() {
        if (partner == null) return "Player";
        if (partner.callsign != null && !partner.callsign.trim().isEmpty()) return partner.callsign.trim();
        return "Player";
    }

    public List<Notice> drainNotices() {
        if (notices.isEmpty()) return Collections.emptyList();
        List<Notice> out = new ArrayList<Notice>(notices);
        notices.clear();
        return out;
    }

    /** Partner fleet updates received since the last call, oldest first (tagged with "peer"). */
    public List<MultiplayerMessage> drainPartnerFleetUpdates() {
        if (partnerFleetQueue.isEmpty()) return Collections.emptyList();
        List<MultiplayerMessage> out = new ArrayList<MultiplayerMessage>(partnerFleetQueue);
        partnerFleetQueue.clear();
        return out;
    }

    public MultiplayerMessage getLatestPartnerFleet() { return latestPartnerFleet; }

    /** Kicked mid-battle: the campaign message feed is hidden, so also show the yellow notice in the combat UI. */
    private static void showCombatKickNotice(String reason) {
        try {
            if (Global.getCurrentState() != com.fs.starfarer.api.GameState.COMBAT) return;
            com.fs.starfarer.api.combat.CombatEngineAPI engine = Global.getCombatEngine();
            if (engine == null || engine.getCombatUI() == null) return;
            engine.getCombatUI().addMessage(0, com.fs.starfarer.api.util.Misc.getHighlightColor(), "Multiplayer: " + reason);
        } catch (RuntimeException ignored) {}
    }

    private void notice(String text, int kind) {
        notices.add(new Notice(text, kind));
        log.info("Multiplayer: " + text);
    }

    // ------------------------------------------------------------------ control

    private volatile boolean inCampaignSession = false;

    public boolean wasInCampaignSession() { return inCampaignSession; }
    public void markInCampaignActive() { inCampaignSession = true; }

    /**
     * Rider recovery: the Host is gone and this player continues alone. Stops retrying the old Host so
     * a later Host restart cannot silently pull the player back into riding.
     */
    public synchronized void stopReconnectingAfterHostLoss() {
        lastHostSessionId = "";
        wanted = false;
        shutdownAll(null);
        clearRoster();
        stopListening();
        setState(State.OFF);
        nextRetryMs = Long.MAX_VALUE;
    }

    /** Called immediately when the player exits back to the main menu from a campaign. */
    public void leaveToMainMenu() {
        if (!inCampaignSession) return;
        inCampaignSession = false;
        if (wanted || state != State.OFF) {
            wanted = false;
            shutdownAll("returned to main menu");
            clearRoster();
            stopListening();
            setState(State.OFF);
        }
    }

    public void onCampaignLoaded() {
        String before = settingsFingerprint(MultiplayerConfig.get());
        MultiplayerConfig cfg = MultiplayerConfig.reload();
        if (autoConnectChecked && !before.equals(settingsFingerprint(cfg)) && (wanted || state != State.OFF)) {
            restart();
            if (cfg.autoConnect) wanted = true;
        }
        if (!autoConnectChecked) {
            autoConnectChecked = true;
            if (cfg.autoConnect) wanted = true;
        }
    }

    private static String settingsFingerprint(MultiplayerConfig c) {
        return c.role + "|" + c.hostAddress + "|" + c.port + "|" + c.roomPassword;
    }

    public void onMenuSettingsSaved() {
        clearHostSessionGuardForManualJoin();
        MultiplayerConfig cfg = MultiplayerConfig.get();
        if (cfg.autoConnect) wanted = true;
        restart();
        passwordRejectReported = false;
    }

    public boolean isHostSide() {
        if (MultiplayerConfig.ROLE_COMMANDER.equals(activeRole)) return true;
        if (MultiplayerConfig.ROLE_OFFICER.equals(activeRole)) return false;
        return server != null && server.isRunning();
    }

    public String myChatName() {
        return myDisplayName();
    }

    /**
     * Sends a chat message to all connected players and shows it locally.
     * Returns false (and adds a notice) if not linked or the message is empty.
     */
    public boolean sendChat(String text) {
        String clean = MultiplayerProtocol.cleanChatText(text);
        if (clean.isEmpty()) return false;
        if (!isLinked()) {
            notice("Chat: no other players are connected yet.", 2);
            return false;
        }
        String me = myChatName();
        send(MultiplayerProtocol.chatMessage(me, clean));
        addChatLine(MultiplayerProtocol.formatChatLine(me, clean));
        return true;
    }

    private void addChatLine(String line) {
        chatLines.add(line);
        while (chatLines.size() > 50) chatLines.remove(0);
        MultiplayerChatUI.recordPlayerOrRawLine(line);
    }

    /** 0.9.0: Adds a local system notification to the scrollable in-game chat history. */
    public synchronized void addSystemChatLine(String text) {
        String clean = MultiplayerProtocol.cleanChatText(text);
        if (clean.isEmpty()) return;
        MultiplayerChatUI.recordSystemMessage(clean);
    }

    /** 0.9.0: Records a system notification locally and broadcasts it to all connected peers. */
    public synchronized void broadcastSystemChat(String text) {
        String clean = MultiplayerProtocol.cleanChatText(text);
        if (clean.isEmpty()) return;
        MultiplayerChatUI.recordSystemMessage(clean);
        if (isLinked()) {
            send(MultiplayerProtocol.systemChatMessage(clean));
        }
    }

    /**
     * 0.9.0: Host-only kick with optional session-scoped rejoin block (by iroh node ID / identity).
     * Disconnects the guest, notifies them directly why they were removed, and broadcasts a clear
     * system chat message to all remaining players.
     */
    public synchronized boolean kickPeer(String peerId, boolean blockRejoin) {
        if (!isHostSide() || peerId == null || peerId.trim().isEmpty() || HOST_PEER_ID.equals(peerId)) {
            return false;
        }
        PeerConn target = peers.get(peerId);
        if (target == null) return false;
        String targetName = target.displayName();
        String hostName = localPlayerDisplayName();
        String nid = target.nodeId == null ? "" : target.nodeId.trim();
        if (blockRejoin) {
            if (!nid.isEmpty()) {
                blockedNodeIds.add(nid);
                MultiplayerHelperClient.blockNodeAsync(nid);
            } else if (!targetName.isEmpty()) {
                blockedNames.add(targetName.toLowerCase(java.util.Locale.ROOT));
            }
        }
        String directReason = blockRejoin
                ? ("You were removed from the game by " + hostName + " and blocked from rejoining this session.")
                : ("You were removed from the game by " + hostName + ".");
        if (target.transport != null && target.transport.isOpen()) {
            target.transport.send(MultiplayerProtocol.kickMessage(hostName, blockRejoin, directReason).put("to", peerId));
        }
        removeHostPeerLocked(peerId, null);
        broadcastRosterLocked();
        String broadcastText = hostName + " removed " + targetName + " from the game"
                + (blockRejoin ? " (blocked from rejoining)." : ".");
        notice(broadcastText, 3);
        broadcastSystemChat(broadcastText);
        return true;
    }

    private boolean isBlockedIdentityLocked(String nodeId, String callsign) {
        if (nodeId != null && !nodeId.trim().isEmpty() && blockedNodeIds.contains(nodeId.trim())) {
            return true;
        }
        if (callsign != null && !callsign.trim().isEmpty()
                && blockedNames.contains(callsign.trim().toLowerCase(java.util.Locale.ROOT))) {
            return true;
        }
        return false;
    }

    public List<String> drainChatLines() {
        if (chatLines.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<String>(chatLines);
        chatLines.clear();
        return out;
    }

    /** Manual join or link toggle by the player: forget any grace-window Host session id and connect normally. */
    public void clearHostSessionGuardForManualJoin() {
        lastHostSessionId = "";
    }

    public String getLastHostSessionId() { return lastHostSessionId; }
    public String getHostSessionId() { return hostSessionId; }

    public void toggleLink() {
        clearHostSessionGuardForManualJoin();
        if (wanted || state != State.OFF) {
            wanted = false;
            shutdownAll("they ended the link");
            clearRoster();
            stopListening();
            setState(State.OFF);
            notice("Multiplayer connection ended.", 0);
        } else {
            wanted = true;
            nextRetryMs = 0;
            joinFailureReported = false;
            autoProbeStep = 0;
            notice("Starting the Multiplayer connection...", 0);
        }
    }

    /**
     * 0.7.1 Option 1: Called by CombatLockdownPlugin (true) when the Host enters tactical combat,
     * and by MultiplayerCampaignScript (false) when the Host returns to the campaign map.
     * Temporarily delegates NPC/world broadcast authority to the first non-combat connected peer,
     * then cleanly reclaims it when the Host exits combat.
     */
    public synchronized void setHostInCombat(boolean inCombat) {
        setLocalBlockingState(inCombat, inCombat ? "host_combat" : "host_returned");
    }

    /**
     * 0.7.2: Full blocking-state authority handoff. Called whenever the Host enters or leaves
     * ANY state that pauses campaign simulation (tactical combat, interaction dialogs, core tabs,
     * pause menu, or manual pause).
     */
    public synchronized void setLocalBlockingState(boolean blocking, String reason) {
        if (!isHostSide() || server == null || !server.isRunning()) return;
        hostBlocking = blocking;
        hostBlockingReason = reason == null ? "" : reason;
        recomputeRegionsLocked(System.currentTimeMillis());
    }

    private void delegateWorldAuthorityLocked(String reason) {
        PeerConn chosen = pickWorldAuthorityDelegateLocked();
        if (chosen == null) return;
        if (chosen.id.equals(worldAuthorityPeerId)) return;
        worldAuthorityPeerId = chosen.id;
        worldAuthorityName = chosen.displayName();
        worldAuthSerial++;
        MultiplayerMessage msg = MultiplayerProtocol.worldAuthMessage(worldAuthorityPeerId, worldAuthorityName, reason);
        broadcast(msg, null);
        broadcastRosterLocked();
        log.info("Multiplayer: world authority handed off to " + worldAuthorityName + " (" + reason + ")");
    }

    private void reclaimWorldAuthorityLocked(String reason) {
        if (HOST_PEER_ID.equals(worldAuthorityPeerId)) return;
        worldAuthorityPeerId = HOST_PEER_ID;
        worldAuthorityName = localPlayerDisplayName();
        worldAuthSerial++;
        MultiplayerMessage msg = MultiplayerProtocol.worldAuthMessage(HOST_PEER_ID, worldAuthorityName, reason);
        broadcast(msg, null);
        broadcastRosterLocked();
        log.info("Multiplayer: Host reclaimed world authority (" + reason + ")");
    }

    private PeerConn pickWorldAuthorityDelegateLocked() {
        for (PeerConn p : peers.values()) {
            if (p.greeted && p.transport != null && p.transport.isOpen()
                    && !LocalFleetState.isBlockingStatus(p.status)) {
                return p;
            }
        }
        return null;
    }

    /** 0.7.3: Host recomputes Per-Region Authority across Host + all greeted peers and broadcasts REGION_TABLE on change. */
    private void recomputeRegionsLocked(long now) {
        if (!isHostSide()) return;
        List<RegionAuthorityModel.PlayerNode> nodes = new ArrayList<RegionAuthorityModel.PlayerNode>();
        // Local Host node (0.7.4: debounced so transient pause/alt-tab flickers never thrash authority)
        if (localLocationId != null && !localLocationId.isEmpty()) {
            long entered = recordRegionEntryLocked(HOST_PEER_ID, localLocationId, now);
            boolean rawBlocked = hostBlocking || LocalFleetState.isBlockingStatus(localStatus);
            boolean transientPause = rawBlocked && !LocalFleetState.IN_COMBAT.equalsIgnoreCase(localStatus)
                    && (LocalFleetState.PAUSED.equalsIgnoreCase(localStatus) || hostBlockingReason.contains("pause"));
            boolean effBlocked = blockingDebouncer.update(HOST_PEER_ID, rawBlocked, transientPause, now);
            nodes.add(new RegionAuthorityModel.PlayerNode(
                    HOST_PEER_ID, localPlayerDisplayName(), localLocationId, localX, localY,
                    effBlocked, entered));
        }
        // All greeted remote peers
        for (PeerConn p : peers.values()) {
            if (!p.greeted || p.transport == null || !p.transport.isOpen()) continue;
            if (p.loc == null || p.loc.isEmpty()) continue;
            long entered = recordRegionEntryLocked(p.id, p.loc, now);
            boolean rawBlocked = LocalFleetState.isBlockingStatus(p.status);
            boolean transientPause = rawBlocked && LocalFleetState.PAUSED.equalsIgnoreCase(p.status);
            boolean effBlocked = blockingDebouncer.update(p.id, rawBlocked, transientPause, now);
            nodes.add(new RegionAuthorityModel.PlayerNode(
                    p.id, p.displayName(), p.loc, p.x, p.y,
                    effBlocked, entered,
                    com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(p.riderOf)));
        }
        if (nodes.isEmpty()) return;
        RegionAuthorityModel.Snapshot prevSnap = regionSnapshot;
        RegionAuthorityModel.Snapshot snap = regionModel.recompute(nodes);
        regionSnapshot = snap;
        // 0.7.4: Derive worldAuthorityPeerId strictly from REGION_TABLE (eliminates split-brain).
        worldAuthorityPeerId = snap.clockAuthorityPeerId;
        worldAuthorityName = HOST_PEER_ID.equals(worldAuthorityPeerId)
                ? localPlayerDisplayName()
                : (peers.get(worldAuthorityPeerId) != null ? peers.get(worldAuthorityPeerId).displayName() : worldAuthorityPeerId);
        String regKey = RegionAuthorityModel.encodeRegions(snap);
        String key = snap.clockAuthorityPeerId + "#" + regKey;
        if (!key.equals(lastRegionTableKey)) {
            lastRegionTableKey = key;
            if (!regKey.equals(lastRegionAuthKey)) {
                lastRegionAuthKey = regKey;
                worldAuthSerial++;
            }
            logRegionAuthorityChanges(prevSnap, snap);
            WorldDriftChecksumController.get().noteGraceWindow("authority-handoff");
            broadcast(MultiplayerProtocol.regionTableMessage(snap), null);
        }
    }

    private long recordRegionEntryLocked(String peerId, String locId, long now) {
        String prev = peerLastLoc.get(peerId);
        if (prev == null || !prev.equals(locId)) {
            peerLastLoc.put(peerId, locId);
            peerLocEnteredAt.put(peerId, Long.valueOf(now));
            return now;
        }
        Long t = peerLocEnteredAt.get(peerId);
        return t == null ? now : t.longValue();
    }

    /** 0.7.3: True if peerId is authorized to broadcast region-scoped sync messages for message m. */
    private boolean isPeerAuthorizedForRegionMessage(String peerId, MultiplayerMessage m) {
        if (peerId == null || peerId.isEmpty()) return false;
        RegionAuthorityModel.Snapshot snap = regionSnapshot;
        if (snap == null || snap.regions.isEmpty()) return peerId.equals(worldAuthorityPeerId);
        String reg = m == null ? "" : m.get("reg", "");
        if (!reg.isEmpty()) {
            RegionAuthorityModel.RegionState rs = snap.regions.get(reg);
            if (rs != null) return peerId.equals(rs.authorityPeerId);
        }
        String loc = m == null ? "" : m.get("loc", "");
        if (!loc.isEmpty() && !RegionAuthorityModel.HYPERSPACE_LOC.equals(loc)) {
            RegionAuthorityModel.RegionState rs = snap.regionForSystem(loc);
            if (rs != null) return peerId.equals(rs.authorityPeerId);
        }
        return snap.isPeerAnyRegionAuthority(peerId);
    }

    private void restart() {
        shutdownAll(null);
        stopListening();
        setState(State.OFF);
        activeRole = null;
        nextRetryMs = 0;
        joinFailureReported = false;
        autoProbeStep = 0;
    }

    // ------------------------------------------------------------------ main loop

    public void advance() {
        long now = System.currentTimeMillis();
        long gap = now - lastAdvanceMs;
        lastAdvanceMs = now;
        if (gap > 5000) {
            lastPingSentMs = now;
            for (PeerConn p : peers.values()) p.lastPingSentMs = now;
        }

        if (!wanted) {
            if (state != State.OFF) {
                shutdownAll(null);
                stopListening();
                setState(State.OFF);
            }
            return;
        }

        if (isHostSide() && server != null && server.isRunning()) {
            pumpHost(now);
            return;
        }

        switch (state) {
            case OFF:
                beginConnecting(now);
                break;
            case HOSTING:
                beginConnecting(now);
                break;
            case CONNECTING:
                pollJoin(now);
                break;
            case GREETING:
            case LINKED:
                pumpJoiner(now);
                break;
        }
    }

    private void beginConnecting(long now) {
        if (now < nextRetryMs) return;
        MultiplayerConfig cfg = MultiplayerConfig.get();
        String roleSetting = cfg.effectiveRoleSetting();
        if (MultiplayerConfig.ROLE_COMMANDER.equals(roleSetting)) {
            startHosting(now);
        } else if (MultiplayerConfig.ROLE_OFFICER.equals(roleSetting)) {
            startJoining(now);
        } else {
            if (startHosting(now)) return;
            startJoining(now);
        }
    }

    private boolean startHosting(long now) {
        MultiplayerConfig cfg = MultiplayerConfig.get();
        if (server == null || !server.isRunning()) {
            clearSessionBlocks();
            stopListening();
            server = new MultiplayerNetworkServer(cfg.port, Math.max(1, cfg.maxPlayers - 1));
            // New hosting session: fresh in-memory id (never saved), so guests can detect a restarted Host.
            hostSessionId = java.util.UUID.randomUUID().toString();
            log.info("Multiplayer: host session id created | persisted=no");
            if (!server.start()) {
                String err = server.getBindError();
                server = null;
                boolean explicitHost = MultiplayerConfig.ROLE_COMMANDER.equals(cfg.effectiveRoleSetting());
                if (explicitHost) {
                    // 0.7.2: Avoid BindException spam across retries; notify once cleanly.
                    if (!portBusyReported) {
                        portBusyReported = true;
                        notice("Could not host the Multiplayer connection on port " + cfg.port + ". Another program may be using it. Retrying...", 2);
                    }
                    nextRetryMs = now + RETRY_INTERVAL_MS;
                }
                return false;
            }
        }
        portBusyReported = false;
        activeRole = MultiplayerConfig.ROLE_COMMANDER;
        worldAuthorityPeerId = HOST_PEER_ID;
        worldAuthorityName = localPlayerDisplayName();
        sessionPvpEnabled = cfg.pvpEnabled;
        sessionSharedRadar = cfg.hostSharedRadar;
        sessionSharedSurveys = cfg.hostSharedSurveys;
        sessionLootSplit = cfg.hostLootSplit;
        sessionLobbyName = cfg.lobbyName == null ? "" : cfg.lobbyName.trim();
        setState(State.HOSTING);
        logSessionHeader("host", HOST_PEER_ID);
        if (autoProbeStep == 0) {
            notice("Hosting Multiplayer on port " + server.getPort() + ". Waiting for players to join...", 0);
        }
        return true;
    }

    private void startJoining(long now) {
        MultiplayerConfig cfg = MultiplayerConfig.get();
        stopListening();
        activeRole = MultiplayerConfig.ROLE_OFFICER;
        client = new MultiplayerNetworkClient(cfg.hostAddress, cfg.port, CONNECT_TIMEOUT_MS);
        client.connectAsync();
        setState(State.CONNECTING);
    }

    // ------------------------------------------------------------------ Host pump (unified N-player)

    private synchronized void pumpHost(long now) {
        if (server == null || !server.isRunning()) {
            setState(State.OFF);
            return;
        }
        // Accept ALL incoming connections through one identical path.
        MultiplayerTransport incoming;
        while ((incoming = server.pollAccepted()) != null) {
            incoming.setAutoReplyPing(true);
            String pid = "peer_" + (++peerSeq);
            PeerConn pc = new PeerConn(pid, incoming, now);
            peers.put(pid, pc);
            server.setActive(incoming);
        }

        if (server.drainRejectedExtra() > 0) {
            notice("Another player tried to join, but this Multiplayer game is full.", 2);
        }

        boolean rosterDirty = false;
        List<String> toRemove = new ArrayList<String>();
        for (PeerConn p : new ArrayList<PeerConn>(peers.values())) {
            MultiplayerMessage m;
            while (p.transport != null && (m = p.transport.poll()) != null) {
                if (handleHostMessage(p, m, now)) {
                    rosterDirty = true;
                }
                if (!peers.containsKey(p.id)) break; // removed during handling (BYE / REJECT)
            }
            if (!peers.containsKey(p.id)) continue;

            if (p.transport == null || !p.transport.isOpen()) {
                toRemove.add(p.id);
                continue;
            }
            if (!p.greeted && now - p.acceptedAtMs > GREETING_TIMEOUT_MS) {
                p.transport.send(new MultiplayerMessage(MultiplayerProtocol.BYE).put("reason", "no answer"));
                toRemove.add(p.id);
                continue;
            }
            if (p.greeted) {
                if (now - p.lastQualitySampleMs >= 1000L) {
                    p.lastQualitySampleMs = now;
                    p.quality.sampleBytes(now, p.transport.getBytesSent(), p.transport.getBytesReceived());
                    p.quality.noteBacklog(now, p.transport.getPendingSendCount());
                }
                if (now - p.lastPingSentMs >= PING_INTERVAL_MS) {
                    p.lastPingSentMs = now;
                    p.transport.send(new MultiplayerMessage(MultiplayerProtocol.PING).put("t", now));
                }
                if (now - p.transport.getLastReceivedMs() > TIMEOUT_MS) {
                    toRemove.add(p.id);
                }
            }
        }

        for (String rid : toRemove) {
            removeHostPeerLocked(rid, "disconnected");
            rosterDirty = true;
        }

        // Keep Host state & summary quality synced with active peers.
        PeerConn firstGreeted = firstGreetedPeerLocked();
        if (firstGreeted != null) {
            if (state != State.LINKED) setState(State.LINKED);
            partner = firstGreeted.hello;
            partnerStatus = firstGreeted.status;
            if (firstGreeted.lastState != null) latestPartnerFleet = firstGreeted.lastState;
            // Mirror best peer ping into Host's primary quality readout.
            int bestPing = -1;
            for (PeerConn p : peers.values()) {
                if (p.greeted && p.quality.getPingMs() >= 0) {
                    if (bestPing < 0 || p.quality.getPingMs() < bestPing) bestPing = p.quality.getPingMs();
                }
            }
            if (bestPing >= 0) quality.setHelperPing(bestPing);
        } else {
            if (state == State.LINKED) {
                linkEndSerial++;
                tradeQueue.clear();
                liveCombatQueue.clear();
                quality.reset();
                partner = null;
                latestPartnerFleet = null;
                partnerStatus = "";
                setState(State.HOSTING);
            }
        }

        if (firstGreeted != null && (rosterDirty || now - lastRosterBroadcastMs >= ROSTER_BROADCAST_INTERVAL_MS)) {
            lastRosterBroadcastMs = now;
            recomputeRegionsLocked(now);
            broadcastRosterLocked();
        }
    }

    /** Unified Host-side handler for EVERY connected peer (Players 2..8 identical). Returns true if roster changed. */
    private boolean handleHostMessage(PeerConn from, MultiplayerMessage m, long now) {
        String type = m.type;
        if (MultiplayerProtocol.HELLO.equals(type)) {
            MultiplayerProtocol.Hello h = MultiplayerProtocol.Hello.fromMessage(m);
            if (h.protocol != MultiplayerProtocol.PROTOCOL_VERSION) {
                notice("Mod List Mismatch: " + h.callsign + " uses a different Multiplayer version ("
                        + h.protocol + ", yours " + MultiplayerProtocol.PROTOCOL_VERSION + ").", 2);
                from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", "different Multiplayer version"));
                removeHostPeerLocked(from.id, null);
                return false;
            }
            if (!MultiplayerProtocol.passwordAccepted(MultiplayerConfig.get().roomPassword, h.passwordProof)) {
                from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", MultiplayerProtocol.REJECT_WRONG_PASSWORD));
                notice("Connection rejected: wrong room password.", 2);
                removeHostPeerLocked(from.id, null);
                return false;
            }
            String localGameVer = localGameVersion();
            List<String> localMods = localModList();
            if (!MultiplayerProtocol.isStrictModListMatch(localGameVer, MultiplayerModPlugin.MOD_VERSION, localMods,
                    h.gameVersion, h.modVersion, h.mods)) {
                from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT)
                        .put("reason", MultiplayerProtocol.REJECT_MOD_MISMATCH)
                        .put("hostName", localPlayerDisplayName())
                        .put("hostGameVer", localGameVer)
                        .put("hostModVer", MultiplayerModPlugin.MOD_VERSION)
                        .put("hostMods", MultiplayerProtocol.joinMods(localMods)));
                notice("Rejected " + (h.callsign == null || h.callsign.isEmpty() ? "player" : h.callsign)
                        + ": mod list does not match Host.", 2);
                removeHostPeerLocked(from.id, null);
                return false;
            }
            if (isBlockedIdentityLocked(h.nodeId, h.callsign)) {
                from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT)
                        .put("reason", MultiplayerProtocol.REJECT_BLOCKED));
                notice("Blocked rejoin attempt from " + (h.callsign == null || h.callsign.isEmpty() ? "player" : h.callsign) + ".", 2);
                removeHostPeerLocked(from.id, null);
                return false;
            }
            // 0.9.0 / 1.1.0 security (CRITICAL #3): Seamless mid-session reconnect ONLY evicts stale/closed slots.
            // Never evict an actively open peer slot based on an unverified client-claimed nodeId in HELLO.
            String incomingNid = h.nodeId == null ? "" : h.nodeId.trim();
            String incomingName = h.callsign == null ? "" : h.callsign.trim();
            List<String> staleIds = new ArrayList<String>();
            for (PeerConn existing : peers.values()) {
                if (existing == from || !existing.greeted) continue;
                boolean existingOpen = existing.transport != null && existing.transport.isOpen();
                boolean sameNode = !incomingNid.isEmpty() && incomingNid.equals(existing.nodeId);
                boolean sameNameFallback = incomingNid.isEmpty() && existing.nodeId.isEmpty()
                        && !incomingName.isEmpty() && incomingName.equalsIgnoreCase(existing.displayName());
                if (existingOpen) {
                    if (sameNode) {
                        log.warn("Multiplayer: rejected HELLO claiming active peer's nodeId (" + existing.id + ")");
                        from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT)
                                .put("reason", "duplicate active session"));
                        removeHostPeerLocked(from.id, null);
                        return false;
                    }
                    continue;
                }
                boolean closedSameName = false;
                if (!incomingName.isEmpty()) {
                    String requested = incomingName.toLowerCase(java.util.Locale.ROOT);
                    String assigned = existing.displayName().trim().toLowerCase(java.util.Locale.ROOT);
                    String original = existing.hello != null && existing.hello.callsign != null
                            ? existing.hello.callsign.trim().toLowerCase(java.util.Locale.ROOT) : "";
                    closedSameName = requested.equals(assigned) || requested.equals(original);
                }
                if (sameNode || sameNameFallback || closedSameName) {
                    staleIds.add(existing.id);
                }
            }
            for (String staleId : staleIds) {
                log.info("Multiplayer: seamless reconnect — replacing stale peer slot " + staleId + " for " + incomingName);
                removeHostPeerLocked(staleId, null);
            }
            from.nodeId = incomingNid;
            from.hello = h;
            from.assignedName = assignCanonicalNameLocked(from, incomingName);
            from.greeted = true;
            from.lastPingSentMs = now;
            MultiplayerMessage ack = buildHello(MultiplayerProtocol.HELLO_ACK)
                    .put("you", from.id)
                    .put("auth", getWorldAuthorityPeerId())
                    .put("authName", getWorldAuthorityName());
            from.transport.send(ack);
            // Send an immediate PING so ping shows 0/1 ms right away instead of waiting 2s.
            from.transport.send(new MultiplayerMessage(MultiplayerProtocol.PING).put("t", now));
            onHostPeerLinked(from, h);
            return true;
        } else if (MultiplayerProtocol.PING.equals(type)) {
            from.transport.send(new MultiplayerMessage(MultiplayerProtocol.PONG).put("t", m.get("t", "0")));
            return false;
        } else if (MultiplayerProtocol.PONG.equals(type)) {
            long rtt = m.getLong("rtt", -1L);
            if (rtt >= 0L) {
                from.quality.addPingSample(rtt);
            } else {
                long sent = m.getLong("t", -1L);
                if (sent > 0 && now >= sent) from.quality.addPingSample(now - sent);
            }
            return false;
        } else if (MultiplayerProtocol.BYE.equals(type)) {
            String r = m.get("reason", "");
            removeHostPeerLocked(from.id, r.isEmpty() ? "left" : r);
            return true;
        }

        if (!from.greeted) return false;

        // Tag every peer-originated message with its stable peer ID.
        m.put("peer", from.id);

        if (MultiplayerProtocol.CHAT.equals(type)) {
            // 1.1.0 security (HIGH #6): Guests may never forge [System] chat broadcasts.
            m.remove("sys");
            String text = MultiplayerProtocol.cleanChatText(m.get("text", ""));
            if (!text.isEmpty()) {
                // The Host stamps the sender's canonical name so every window shows the same name.
                String sender = from.displayName();
                m.put("sender", sender);
                addChatLine(MultiplayerProtocol.formatChatLine(sender, text));
                broadcast(m, from.id);
            }
            return false;
        } else if (MultiplayerProtocol.FLEET_STATE.equals(type)) {
            String prevStatus = from.status;
            from.lastState = m;
            from.status = m.get("status", "");
            from.loc = m.get("loc", from.loc);
            from.x = m.getFloat("x", from.x);
            from.y = m.getFloat("y", from.y);
            from.fuelRatio = m.getFloat("fuel", from.fuelRatio);
            from.supplyRatio = m.getFloat("sup", from.supplyRatio);
            from.supplies = m.getFloat("supn", from.supplies);
            from.supplyDays = m.getFloat("supd", from.supplyDays);
            from.distress = m.getBool("sos", false);
            String rOf = m.get(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_OF, "");
            if (!rOf.isEmpty()) from.riderOf = rOf;
            String rShip = m.get(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_SHIP_ID, "");
            if (!rShip.isEmpty()) from.riderShipId = rShip;
            long cr = m.getLong("cr", -1L);
            if (cr >= 0L) from.credits = cr;
            int sh = m.getInt("sh", -1);
            if (sh >= 0) from.ships = sh;
            int col = m.getInt("col", -1);
            if (col >= 0) from.colonies = col;
            partnerFleetQueue.add(m);
            latestPartnerFleet = m;
            latestPartnerFleetMs = now;
            // 0.9.0: Stamp sender peer ID so 3+ player peers attribute relayed FLEET_STATE cleanly!
            m.put("peer", from.id);
            // Host-assigned canonical name travels with the fleet state so map labels agree everywhere.
            m.put("callsign", from.displayName());
            broadcast(m, from.id);
            // 0.10.1: World authority is decided only by the debounced per-region table
            // (recomputeRegionsLocked). The old immediate handoff/reclaim here fought that table on
            // every fleet update, flipping authority back and forth several times per second.
            return !from.status.equals(prevStatus);
        } else if (MultiplayerProtocol.FLEET_ROSTER.equals(type)) {
            String h = m.get("hulls", "");
            from.hulls = h;
            peerHulls.put(from.id, h);
            if (partnerHulls == null || !partnerHulls.equals(h)) {
                partnerHulls = h;
                partnerHullsChanged = true;
            }
            broadcast(m, from.id);
            return false;
        } else if (CombatProtocol.isCombatMessage(type)) {
            // 1.1.0 security (HIGH #5): Unconditionally bind combat sender identity to the authenticated connection.
            m.put("from", from.id);
            String target = m.get("to", "");
            if (target.isEmpty()) {
                // 0.7.4: N-player (3-8) tactical battle broadcast to all connected peers + local host.
                broadcast(m, from.id);
                enqueueBounded(liveCombatQueue, m, 400);
            } else {
                routeTargetedOrLocal(from, m, liveCombatQueue, 400);
            }
            return false;
        } else if (TradeProtocol.isTradeMessage(type)) {
            // 1.1.0 security (HIGH #5): Unconditionally stamp authenticated sender identity on all trade packets.
            m.put("peer", from.id);
            m.put("from", from.id);
            if (m.get("to", "").isEmpty()) broadcast(m, from.id);
            routeTargetedOrLocal(from, m, tradeQueue, 200);
            return false;
        } else if (NpcMirrorProtocol.NPC_DIALOG_HOLD.equals(type)) {
            // Item 8: Any player opening a fleet dialogue must freeze the fleet regardless of region authority.
            broadcast(m, from.id);
            enqueueBounded(npcQueue, m, 400);
            return false;
        } else if (NpcMirrorProtocol.NPC_SNAPSHOT.equals(type) || NpcMirrorProtocol.NPC_ROSTER.equals(type)
                || NpcMirrorProtocol.NPC_CLEAR.equals(type)) {
            if (isPeerAuthorizedForRegionMessage(from.id, m)) {
                broadcast(m, from.id);
                enqueueBounded(npcQueue, m, 400);
            }
            return false;
        } else if (Phase2Protocol.ENTITY_SNAPSHOT.equals(type) || Phase2Protocol.ENTITY_CLEAR.equals(type)
                || Phase2Protocol.ENTITY_EVENT.equals(type)) {
            if (Phase2Protocol.ENTITY_EVENT.equals(type) || isPeerAuthorizedForRegionMessage(from.id, m)) {
                enqueueBounded(entityQueue, m, 400);
                broadcast(m, from.id);
            }
            return false;
        } else if (Phase2Protocol.NPC_BATTLE_START.equals(type) || Phase2Protocol.NPC_BATTLE_RESULT.equals(type)
                || Phase2Protocol.NPC_BATTLE_LOCK.equals(type)) {
            enqueueBounded(battleQueue, m, 400);
            broadcast(m, from.id);
            return false;
        } else if (Phase2Protocol.QUEST_NPC_SNAPSHOT.equals(type) || Phase2Protocol.QUEST_NPC_ROSTER.equals(type)
                || Phase2Protocol.QUEST_NPC_CLEAR.equals(type)) {
            enqueueBounded(questNpcQueue, m, 400);
            broadcast(m, from.id);
            return false;
        } else if (HyperspaceProtocol.isHyperspaceMessage(type)) {
            if (isPeerAuthorizedForRegionMessage(from.id, m)) {
                enqueueBounded(hyperspaceQueue, m, 400);
                broadcast(m, from.id);
            }
            return false;
        } else if (FactionRepProtocol.isFactionRepMessage(type)) {
            if (isHostOnlyCampaignMessage(type) && !from.id.equals(worldAuthorityPeerId)) {
                log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return false;
            }
            enqueueBounded(factionRepQueue, m, 400);
            broadcast(m, from.id);
            return false;
        } else if (WorldStateProtocol.isWorldStateMessage(type)) {
            if (isHostOnlyCampaignMessage(type) && !from.id.equals(worldAuthorityPeerId)) {
                log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return false;
            }
            enqueueBounded(worldStateQueue, m, 400);
            broadcast(m, from.id);
            return false;
        } else if (MarketEconomyProtocol.isMarketEconomyMessage(type)) {
            enqueueBounded(marketEconomyQueue, m, 400);
            broadcast(m, from.id);
            return false;
        } else if (WorldProgressProtocol.isWorldProgressMessage(type)) {
            enqueueBounded(worldProgressQueue, m, 400);
            broadcast(m, from.id);
            return false;
        } else if (CampaignSpeedAndPauseController.MSG_RESUME.equals(type)) {
            enqueueBounded(speedPauseQueue, m, 32);
            broadcast(m, from.id);
            return false;
        } else if (PlayerFactionProtocol.isPlayerFactionMessage(type)) {
            if (isHostOnlyCampaignMessage(type) && !from.id.equals(worldAuthorityPeerId)) {
                log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return false;
            }
            enqueueBounded(playerFactionQueue, m, 200);
            broadcast(m, from.id);
            return false;
        } else if (SpaceEntitiesProtocol.isSpaceEntityMessage(type)) {
            enqueueBounded(spaceEntityQueue, m, 400);
            broadcast(m, from.id);
            return false;
        } else if (com.makethefuture.multiplayer.net.SharedRadarProtocol.isRadarMessage(type)) {
            synchronized (radarQueue) { enqueueBounded(radarQueue, m, 64); }
            broadcast(m, from.id);
            return false;
        } else if (com.makethefuture.multiplayer.net.MultiplayerQolProtocol.isQolMessage(type)) {
            synchronized (qolQueue) { enqueueBounded(qolQueue, m, 128); }
            broadcast(m, from.id);
            return false;
        } else if (com.makethefuture.multiplayer.net.RiderProtocol.isRiderMessage(type)) {
            // 1.1.0 security (CRITICAL #2): Drop Host-only Rider/SharedFleet control packets from guests,
            // unconditionally stamp authenticated sender peer id, and never relay guest Rider packets to other guests.
            if (isHostOnlyRiderMessage(type)) {
                log.warn("Multiplayer: dropped Host-only Rider/SharedFleet message " + type + " from guest " + from.id);
                return false;
            }
            m.put("peer", from.id);
            synchronized (riderQueue) {
                enqueueBounded(riderQueue, m, 128);
            }
            return false;
        } else if (ContactsAndWorldProtocol.isContactsOrWorldMgrMessage(type)) {
            if (isHostOnlyCampaignMessage(type) && !from.id.equals(worldAuthorityPeerId)) {
                log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return false;
            }
            enqueueBounded(contactsWorldQueue, m, 400);
            broadcast(m, from.id);
            return false;
        } else if (MultiplayerProtocol.CLOCK_SYNC.equals(type)) {
            RegionAuthorityModel.Snapshot snap = regionSnapshot;
            boolean ok = snap == null ? from.id.equals(worldAuthorityPeerId) : from.id.equals(snap.clockAuthorityPeerId);
            if (ok) {
                enqueueBounded(clockSyncQueue, m, 16);
                broadcast(m, from.id);
            }
            return false;
        } else if (MultiplayerProtocol.ORBIT_SYNC.equals(type)) {
            if (isPeerAuthorizedForRegionMessage(from.id, m)) {
                enqueueBounded(orbitSyncQueue, m, 64);
                broadcast(m, from.id);
            }
            return false;
        } else if (WorldDriftChecksumController.WORLD_DRIFT.equals(type)) {
            if (isPeerAuthorizedForRegionMessage(from.id, m)) {
                enqueueBounded(worldDriftQueue, m, 64);
                broadcast(m, from.id);
            }
            return false;
        } else if (SharedMissionProtocol.isMissionMessage(type)) {
            if (SharedMissionProtocol.MISSION_COMPLETE.equals(type)) {
                routeTargetedOrLocal(from, m, missionQueue, 200);
            } else {
                enqueueBounded(missionQueue, m, 200);
                broadcast(m, from.id);
            }
            return false;
        }
        return false;
    }

    /** 1.1.0 security (CRITICAL #2): True for Rider/SharedFleet packets that ONLY the Host may send. */
    public static boolean isHostOnlyRiderMessage(String type) {
        return com.makethefuture.multiplayer.net.RiderProtocol.RIDER_ASSIGN.equals(type)
                || com.makethefuture.multiplayer.net.RiderProtocol.RIDER_REJOIN_STATUS.equals(type)
                || com.makethefuture.multiplayer.net.RiderProtocol.RIDER_JOIN_DECISION.equals(type)
                || com.makethefuture.multiplayer.net.RiderProtocol.FLEET_WARNING_POPUP.equals(type)
                || com.makethefuture.multiplayer.net.SharedFleetProtocol.SHARED_FLEET_SYNC.equals(type)
                || com.makethefuture.multiplayer.net.SharedFleetProtocol.FLEET_EDIT_LOCK_GRANT.equals(type)
                || com.makethefuture.multiplayer.net.SharedFleetProtocol.FLEET_EDIT_LOCK_DENY.equals(type);
    }

    /** 1.1.0 security (HIGH #8): True for authoritative world-snapshot packets that non-authority guests may not inject. */
    public static boolean isHostOnlyCampaignMessage(String type) {
        return FactionRepProtocol.REP_SNAPSHOT.equals(type)
                || WorldStateProtocol.MARKET_STATE.equals(type)
                || WorldStateProtocol.STOCK_SYNC.equals(type)
                || WorldStateProtocol.CRISIS_SYNC.equals(type)
                || ContactsAndWorldProtocol.COMM_DIR_SYNC.equals(type)
                || ContactsAndWorldProtocol.WORLD_MGR_SYNC.equals(type)
                || ContactsAndWorldProtocol.CRISIS_SYNC.equals(type)
                || PlayerFactionProtocol.AI_REP_SYNC.equals(type)
                || PlayerFactionProtocol.ADMIN_POOL_SYNC.equals(type);
    }

    /** 1.1.0 security: Strips control chars and bounds length on untrusted peer/host display strings. */
    public static String sanitizeUntrustedLabel(String raw, int maxLen, String fallback) {
        if (raw == null) return fallback;
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        for (int i = 0; i < raw.length() && sb.length() < maxLen; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7F) sb.append(c);
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? fallback : out;
    }

    private void routeTargetedOrLocal(PeerConn from, MultiplayerMessage m, List<MultiplayerMessage> localQueue, int maxSize) {
        String to = m.get("to", "");
        if (!to.isEmpty() && !HOST_PEER_ID.equals(to) && !"local".equals(to)) {
            PeerConn target = peers.get(to);
            if (target != null && target.greeted && target.transport != null && target.transport.isOpen()) {
                target.transport.send(m);
            }
            return;
        }
        enqueueBounded(localQueue, m, maxSize);
    }

    /**
     * Host: picks this peer's canonical unique display name once on join. If the requested name matches the
     * Host's name or another connected player's assigned name (case-insensitive), " (2)", " (3)", ... is appended.
     */
    private String assignCanonicalNameLocked(PeerConn from, String requested) {
        String base = requested == null ? "" : requested.trim();
        if (base.isEmpty()) base = "Player";
        java.util.Set<String> taken = new java.util.HashSet<String>();
        taken.add(localPlayerDisplayName().trim().toLowerCase(java.util.Locale.ROOT));
        for (PeerConn p : peers.values()) {
            if (p == from || !p.greeted) continue;
            taken.add(p.displayName().trim().toLowerCase(java.util.Locale.ROOT));
        }
        return uniqueName(base, taken);
    }

    /** Pure: returns base if free, otherwise "base (2)", "base (3)", ... (first free suffix). */
    public static String uniqueName(String base, java.util.Set<String> takenLowerCase) {
        String b = base == null || base.trim().isEmpty() ? "Player" : base.trim();
        if (takenLowerCase == null || !takenLowerCase.contains(b.toLowerCase(java.util.Locale.ROOT))) return b;
        for (int n = 2; n < 1000; n++) {
            String cand = b + " (" + n + ")";
            if (!takenLowerCase.contains(cand.toLowerCase(java.util.Locale.ROOT))) return cand;
        }
        return b + " (" + System.currentTimeMillis() + ")";
    }

    /** Joiner: canonical name the Host assigned to the local player ("" until the roster arrives). */
    private volatile String myCanonicalName = "";

    /**
     * The local player's name as everyone in the session sees it (Host-assigned canonical name on a Guest,
     * the local name on the Host). Use this for chat sender, HUD self row and fleet labels.
     */
    public String myDisplayName() {
        if (!isHostSide()) {
            String c = myCanonicalName;
            if (c != null && !c.isEmpty()) return c;
        }
        return localPlayerDisplayName();
    }

    private void onHostPeerLinked(PeerConn pc, MultiplayerProtocol.Hello h) {
        pc.riderOf = h != null && h.riderOf != null ? h.riderOf.trim() : "";
        pc.riderShipId = h != null && h.riderShipId != null ? h.riderShipId.trim() : "";
        sessionPvpEnabled = MultiplayerConfig.get().pvpEnabled;
        sessionSharedRadar = MultiplayerConfig.get().hostSharedRadar;
        sessionLobbyName = MultiplayerConfig.get().lobbyName == null ? "" : MultiplayerConfig.get().lobbyName.trim();
        LiveCombatController.get().setPvpAllowed(sessionPvpEnabled);
        newPeerJoined = true;
        lastSentHulls = null; // trigger re-sending Host's fleet roster to the new peer
        setState(State.LINKED);
        WorldDriftChecksumController.get().noteGraceWindow("peer-joined");

        String who = pc.displayName();
        notice("Player Connected: " + who + " joined the game.", 1);
        addSystemChatLine(who + " joined the game.");
        checkPeerCompatibility(who, h);

        // Send existing peers' known fleet rosters to the newcomer so their stand-in ships render immediately.
        for (PeerConn other : peers.values()) {
            if (other != pc && other.greeted && other.hulls != null && !other.hulls.isEmpty()) {
                pc.transport.send(new MultiplayerMessage(MultiplayerProtocol.FLEET_ROSTER)
                        .put("peer", other.id).put("hulls", other.hulls));
            }
        }
        // 0.7.4: Immediately recompute regions and send REGION_TABLE directly to the newly linked peer
        // so Host and Joiner agree 100% on region authority from the first frame.
        recomputeRegionsLocked(System.currentTimeMillis());
        if (regionSnapshot != null && pc.transport != null && pc.transport.isOpen()) {
            pc.transport.send(MultiplayerProtocol.regionTableMessage(regionSnapshot));
        }
        broadcastRosterLocked();
    }

    private void removeHostPeerLocked(String peerId, String reason) {
        PeerConn removed = peers.remove(peerId);
        if (removed == null) return;
        if (removed.greeted && com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(removed.riderOf)) {
            synchronized (disconnectedRiders) {
                disconnectedRiders.add(new DisconnectedRider(removed.id, removed.displayName(), removed.riderShipId, removed.nodeId));
            }
        }
        peerHulls.remove(peerId);
        blockingDebouncer.remove(peerId);
        if (server != null) server.removePeer(removed.transport);
        if (removed.transport != null) {
            final MultiplayerTransport t = removed.transport;
            Thread closer = new Thread(new Runnable() {
                public void run() {
                    try { Thread.sleep(80); } catch (InterruptedException ignored) {}
                    t.close("peer removed");
                }
            }, "Multiplayer-PeerClose");
            closer.setDaemon(true);
            closer.start();
        }
        if (removed.greeted && reason != null) {
            notice(removed.displayName() + " disconnected (" + friendlyReason(reason) + ").", 2);
            addSystemChatLine(removed.displayName() + " left the game.");
        }
        if (peerId.equals(worldAuthorityPeerId)) {
            if (hostBlocking) {
                PeerConn next = pickWorldAuthorityDelegateLocked();
                if (next != null) delegateWorldAuthorityLocked("delegate_left");
                else reclaimWorldAuthorityLocked("delegate_left");
            } else {
                reclaimWorldAuthorityLocked("delegate_left");
            }
        }
    }

    private PeerConn firstGreetedPeerLocked() {
        for (PeerConn p : peers.values()) {
            if (p.greeted && p.transport != null && p.transport.isOpen()) return p;
        }
        return null;
    }

    private void broadcastRosterLocked() {
        List<MultiplayerProtocol.PeerSummary> list = new ArrayList<MultiplayerProtocol.PeerSummary>();
        MultiplayerProtocol.PeerSummary hostRow = new MultiplayerProtocol.PeerSummary();
        hostRow.id = HOST_PEER_ID;
        hostRow.name = localPlayerDisplayName();
        hostRow.status = localStatus;
        hostRow.pingMs = 0;
        hostRow.credits = localCredits;
        hostRow.ships = localShips;
        hostRow.colonies = localColonies;
        hostRow.loc = localLocationId;
        hostRow.x = localX;
        hostRow.y = localY;
        hostRow.fuelRatio = localFuelRatio;
        hostRow.supplyRatio = localSupplyRatio;
        hostRow.supplies = localSupplies;
        hostRow.supplyDays = localSupplyDays;
        hostRow.distress = localDistress;
        list.add(hostRow);

        for (PeerConn p : peers.values()) {
            if (!p.greeted || p.transport == null || !p.transport.isOpen()) continue;
            MultiplayerProtocol.PeerSummary ps = new MultiplayerProtocol.PeerSummary();
            ps.id = p.id;
            ps.name = p.displayName();
            ps.status = p.status;
            ps.pingMs = p.quality.getPingMs();
            ps.credits = p.credits;
            ps.ships = p.ships;
            ps.colonies = p.colonies;
            ps.loc = p.loc;
            ps.x = p.x;
            ps.y = p.y;
            ps.fuelRatio = p.fuelRatio;
            ps.supplyRatio = p.supplyRatio;
            ps.supplies = p.supplies;
            ps.supplyDays = p.supplyDays;
            ps.distress = p.distress;
            ps.riderOf = p.riderOf;
            ps.riderShipId = p.riderShipId;
            list.add(ps);
        }

        String authId = getWorldAuthorityPeerId();
        String authName = getWorldAuthorityName();
        MultiplayerConfig hostCfg = MultiplayerConfig.get();
        for (PeerConn p : peers.values()) {
            if (!p.greeted || p.transport == null || !p.transport.isOpen()) continue;
            MultiplayerMessage rm = MultiplayerProtocol.rosterMessage(p.id, authId, authName, list);
            rm.put("yourName", p.displayName());
            rm.put(com.makethefuture.multiplayer.net.SharedRadarProtocol.SESSION_KEY, hostCfg.hostSharedRadar);
            rm.put(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.KEY_SHARED_SURVEYS, hostCfg.hostSharedSurveys);
            rm.put(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.KEY_LOOT_SPLIT, hostCfg.hostLootSplit);
            p.transport.send(rm);
        }
    }

    // ------------------------------------------------------------------ Joiner pump

    private void pollJoin(long now) {
        if (client == null) { setState(State.OFF); return; }
        MultiplayerTransport t = client.pollConnected();
        if (t != null) {
            t.setAutoReplyPing(true);
            hostLink = t;
            setState(State.GREETING);
            hostLink.send(buildHello(MultiplayerProtocol.HELLO));
            return;
        }
        String fail = client.pollFailure();
        if (fail != null) {
            client = null;
            nextRetryMs = now + RETRY_INTERVAL_MS;
            MultiplayerConfig cfg = MultiplayerConfig.get();
            if (MultiplayerConfig.ROLE_AUTO.equals(cfg.effectiveRoleSetting())) {
                setState(State.OFF);
                return;
            }
            if (!joinFailureReported) {
                joinFailureReported = true;
                notice("Could not reach the Host at " + cfg.hostAddress + ":" + cfg.port
                        + ". Make sure the Host's game is running. Retrying...", 2);
            }
            setState(State.OFF);
        }
    }

    private void pumpJoiner(long now) {
        if (hostLink == null) { setState(State.OFF); return; }
        MultiplayerMessage m;
        while (hostLink != null && (m = hostLink.poll()) != null) {
            handleJoinerMessage(m, now);
        }
        if (hostLink == null) return;

        if (!hostLink.isOpen()) {
            onJoinerLinkLost(now, hostLink.getCloseReason());
            return;
        }

        if (state == State.GREETING && now - stateSinceMs > GREETING_TIMEOUT_MS) {
            hostLink.send(new MultiplayerMessage(MultiplayerProtocol.BYE).put("reason", "no answer"));
            onJoinerLinkLost(now, "Host did not answer");
            return;
        }

        if (state == State.LINKED) {
            if (now - lastQualitySampleMs >= 1000L) {
                lastQualitySampleMs = now;
                quality.sampleBytes(now, hostLink.getBytesSent(), hostLink.getBytesReceived());
                quality.noteBacklog(now, hostLink.getPendingSendCount());
            }
            if (now - lastPingSentMs >= PING_INTERVAL_MS) {
                lastPingSentMs = now;
                hostLink.send(new MultiplayerMessage(MultiplayerProtocol.PING).put("t", now));
            }
            if (now - hostLink.getLastReceivedMs() > TIMEOUT_MS) {
                onJoinerLinkLost(now, "Host stopped responding");
            }
        }
    }

    private synchronized void handleJoinerMessage(MultiplayerMessage m, long now) {
        String type = m.type;
        if (MultiplayerProtocol.HELLO_ACK.equals(type)) {
            MultiplayerProtocol.Hello h = MultiplayerProtocol.Hello.fromMessage(m);
            String answeredSessionId = h.sessionId;
            if (RiderHostDisconnectController.checkSession(RiderHostDisconnectController.get().isInGrace(),
                    lastHostSessionId, answeredSessionId) == RiderHostDisconnectController.SessionCheck.SESSION_ENDED) {
                log.info("Multiplayer: host session guard | result=session-changed action=return-to-single-player");
                shutdownAll(null);
                RiderHostDisconnectController.get().onHostSessionEnded(Global.getSector());
                return;
            }
            if (h.protocol != MultiplayerProtocol.PROTOCOL_VERSION) {
                notice("Mod List Mismatch: Host uses a different Multiplayer version ("
                        + h.protocol + ", yours " + MultiplayerProtocol.PROTOCOL_VERSION + ").", 2);
                hostLink.send(new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", "different Multiplayer version"));
                shutdownAll(null);
                setState(State.OFF);
                nextRetryMs = now + 15000;
                return;
            }
            partner = h;
            String assignedYou = sanitizeUntrustedLabel(m.get("you", "peer_1"), 64, "peer_1");
            if (HOST_PEER_ID.equals(assignedYou)) assignedYou = "peer_1";
            myPeerId = assignedYou;
            worldAuthorityPeerId = m.get("auth", HOST_PEER_ID);
            worldAuthorityName = m.get("authName", partnerDisplayName());
            sessionPvpEnabled = h.pvpEnabled;
            sessionSharedRadar = h.sharedRadar;
            sessionSharedSurveys = h.sharedSurveys;
            sessionLootSplit = h.lootSplit;
            if (h.lobbyName != null && !h.lobbyName.trim().isEmpty()) sessionLobbyName = h.lobbyName.trim();
            LiveCombatController.get().setPvpAllowed(sessionPvpEnabled);
            setState(State.LINKED);
            lastHostSessionId = answeredSessionId == null ? "" : answeredSessionId.trim();
            WorldDriftChecksumController.get().noteGraceWindow("room-join");
            logSessionHeader("guest", getLocalPeerId());
            sendRiderRejoinCheckLocked();
            passwordRejectReported = false;
            joinFailureReported = false;
            lastPingSentMs = now;
            hostLink.send(new MultiplayerMessage(MultiplayerProtocol.PING).put("t", now));
            joinerRemotePeers.put(HOST_PEER_ID,
                    new RemotePeer(HOST_PEER_ID, partnerDisplayName(), "", null, quality));
            notice("Connected to " + partnerDisplayName() + "'s Multiplayer game.", 1);
            checkPeerCompatibility(partnerDisplayName(), h);
            return;
        } else if (MultiplayerProtocol.REJECT.equals(type)) {
            String r = m.get("reason", "");
            if (MultiplayerProtocol.REJECT_WRONG_PASSWORD.equals(r)) {
                if (!passwordRejectReported) {
                    passwordRejectReported = true;
                    notice("Connection rejected: wrong room password.", 2);
                }
                shutdownAll(null);
                setState(State.OFF);
                nextRetryMs = now + 10000;
                return;
            }
            lastRejectReason = r;
            if (MultiplayerProtocol.REJECT_MOD_MISMATCH.equals(r)) {
                String hostName = m.get("hostName", "Host");
                String hostGameVer = m.get("hostGameVer", "");
                String hostModVer = m.get("hostModVer", "");
                List<String> hostMods = MultiplayerProtocol.splitMods(m.get("hostMods", ""));
                List<String> clientMods = localModList();
                lastModMismatchReport = new ModMismatchReport(
                        hostName, hostGameVer, localGameVersion(),
                        hostModVer, MultiplayerModPlugin.MOD_VERSION,
                        MultiplayerProtocol.buildAlphabeticalModComparison(hostMods, clientMods));
                pendingModMismatchReport = lastModMismatchReport;
                notice("Connection rejected: your enabled mods do not match " + hostName + ".", 2);
                shutdownAll(null);
                setState(State.OFF);
                nextRetryMs = now + 60000;
                return;
            }
            if (MultiplayerProtocol.REJECT_BLOCKED.equals(r)) {
                String msg = "You were removed from this session by the host and cannot rejoin.";
                lastKickMessage = msg;
                notice(msg, 2);
                addSystemChatLine(msg);
                wanted = false;
                shutdownAll(null);
                clearRoster();
                setState(State.OFF);
                nextRetryMs = Long.MAX_VALUE;
                return;
            }
            if ("full".equals(r)) notice("This Multiplayer game is full.", 2);
            else notice("The Host declined the Multiplayer connection" + (r.isEmpty() ? "." : ": " + r), 2);
            shutdownAll(null);
            setState(State.OFF);
            nextRetryMs = now + RETRY_INTERVAL_MS;
            return;
        } else if (MultiplayerProtocol.PING.equals(type)) {
            hostLink.send(new MultiplayerMessage(MultiplayerProtocol.PONG).put("t", m.get("t", "0")));
            return;
        } else if (MultiplayerProtocol.PONG.equals(type)) {
            long rtt = m.getLong("rtt", -1L);
            if (rtt >= 0L) {
                quality.addPingSample(rtt);
            } else {
                long sent = m.getLong("t", -1L);
                if (sent > 0 && now >= sent) quality.addPingSample(now - sent);
            }
            return;
        } else if (MultiplayerProtocol.KICK.equals(type)) {
            String to = m.get("to", "").trim();
            if (!to.isEmpty() && !to.equals(localPeerId())) return;
            String by = sanitizeUntrustedLabel(m.get("by", "the Host"), 64, "the Host");
            boolean blocked = m.getBool("block", false);
            String reason = sanitizeUntrustedLabel(m.get("reason", ""), 256, "");
            if (reason.isEmpty()) {
                reason = blocked
                        ? ("You were removed from the game by " + by + " and blocked from rejoining this session.")
                        : ("You were removed from the game by " + by + ".");
            }
            lastKickMessage = reason;
            lastRejectReason = blocked ? MultiplayerProtocol.REJECT_BLOCKED : "kicked";
            notice(reason, 3);
            showCombatKickNotice(reason);
            addSystemChatLine(reason);
            wanted = false;
            shutdownAll(null);
            clearRoster();
            setState(State.OFF);
            nextRetryMs = Long.MAX_VALUE;
            return;
        } else if (MultiplayerProtocol.BYE.equals(type)) {
            String r = m.get("reason", "");
            onJoinerLinkLost(now, r.isEmpty() ? "Host left" : "Host left: " + r);
            return;
        }

        if (state != State.LINKED) return;

        if (MultiplayerProtocol.ROSTER.equals(type)) {
            String you = sanitizeUntrustedLabel(m.get("you", ""), 64, "");
            if (!you.isEmpty() && !HOST_PEER_ID.equals(you)) myPeerId = you;
            String yourName = sanitizeUntrustedLabel(m.get("yourName", ""), 64, "");
            if (!yourName.isEmpty()) myCanonicalName = yourName;
            String auth = m.get("auth", "");
            if (!auth.isEmpty() && !auth.equals(worldAuthorityPeerId)) {
                worldAuthorityPeerId = auth;
                worldAuthSerial++;
            }
            String authName = m.get("authName", "");
            if (!authName.isEmpty()) worldAuthorityName = authName;
            List<MultiplayerProtocol.PeerSummary> decodedPeers = MultiplayerProtocol.decodePeerRoster(m.get("peers", ""));
            if (decodedPeers.size() > 32) decodedPeers = new ArrayList<MultiplayerProtocol.PeerSummary>(decodedPeers.subList(0, 32));
            applyRosterOnJoinerLocked(decodedPeers);
            sessionSharedRadar = m.getBool(com.makethefuture.multiplayer.net.SharedRadarProtocol.SESSION_KEY, sessionSharedRadar);
            sessionSharedSurveys = m.getBool(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.KEY_SHARED_SURVEYS, sessionSharedSurveys);
            sessionLootSplit = m.getBool(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.KEY_LOOT_SPLIT, sessionLootSplit);
        } else if (MultiplayerProtocol.WORLD_AUTH.equals(type)) {
            String prevAuth = worldAuthorityPeerId;
            String nextAuth = sanitizeUntrustedLabel(m.get("auth", HOST_PEER_ID), 64, HOST_PEER_ID);
            worldAuthorityPeerId = nextAuth;
            worldAuthorityName = sanitizeUntrustedLabel(m.get("name", ""), 64, "");
            if (!worldAuthorityPeerId.equals(prevAuth)) {
                worldAuthSerial++;
                WorldDriftChecksumController.get().noteGraceWindow("world-authority-handoff");
                log.info(formatAuthorityHandoff("world", "clock", worldAuthSerial, prevAuth, worldAuthorityPeerId));
            }
        } else if (MultiplayerProtocol.CHAT.equals(type)) {
            String text = MultiplayerProtocol.cleanChatText(m.get("text", ""));
            if (!text.isEmpty()) {
                if (m.getBool("sys", false)) {
                    addSystemChatLine(text);
                } else {
                    String sender = sanitizeUntrustedLabel(m.get("sender", ""), 64, partnerDisplayName());
                    addChatLine(MultiplayerProtocol.formatChatLine(sender, text));
                }
            }
        } else if (MultiplayerProtocol.FLEET_ROSTER.equals(type)) {
            String pid = m.get("peer", HOST_PEER_ID);
            String h = m.get("hulls", "");
            peerHulls.put(pid, h);
            if (HOST_PEER_ID.equals(pid) && (partnerHulls == null || !partnerHulls.equals(h))) {
                partnerHulls = h;
                partnerHullsChanged = true;
            }
        } else if (MultiplayerProtocol.FLEET_STATE.equals(type)) {
            String pid = m.get("peer", HOST_PEER_ID).trim();
            if (pid.isEmpty()) pid = HOST_PEER_ID;
            if (myPeerId != null && myPeerId.equals(pid)) return; // never mirror self as a remote peer
            if (m.get("peer", "").isEmpty()) m.put("peer", pid);
            partnerFleetQueue.add(m);
            if (HOST_PEER_ID.equals(pid) || latestPartnerFleet == null) {
                latestPartnerFleet = m;
                latestPartnerFleetMs = now;
                partnerStatus = m.get("status", "");
            }
            RemotePeer prev = joinerRemotePeers.get(pid);
            String relayed = m.get("callsign", "").trim();
            String name = !relayed.isEmpty() ? relayed
                    : prev != null ? prev.name : (HOST_PEER_ID.equals(pid) ? partnerDisplayName() : "Player");
            ConnectionQuality q = HOST_PEER_ID.equals(pid) ? quality : (prev != null ? prev.quality : new ConnectionQuality());
            long cr = m.getLong("cr", prev != null ? prev.credits : -1L);
            int sh = m.getInt("sh", prev != null ? prev.ships : -1);
            int col = m.getInt("col", prev != null ? prev.colonies : -1);
            int pm = HOST_PEER_ID.equals(pid) ? quality.getPingMs() : (prev != null ? prev.pingMs : -1);
            float fr = m.getFloat("fuel", prev != null ? prev.fuelRatio : -1f);
            float sr = m.getFloat("sup", prev != null ? prev.supplyRatio : -1f);
            float sn = m.getFloat("supn", prev != null ? prev.supplies : -1f);
            float sd = m.getFloat("supd", prev != null ? prev.supplyDays : -1f);
            boolean sos = m.getBool("sos", false);
            // Only update peers that are either the Host or already present in the authoritative roster
            // (prevents departed/kicked peers' in-flight FLEET_STATE packets from creating ghost rows).
            if (HOST_PEER_ID.equals(pid) || prev != null) {
                RemotePeer relayedPeer = new RemotePeer(pid, name, m.get("status", ""), m, q,
                        cr, sh, col, pm, m.get("loc", ""), m.getFloat("x", 0f), m.getFloat("y", 0f), fr, sr, sos,
                        m.get(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_OF, prev != null ? prev.riderOf : ""),
                        m.get(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_SHIP_ID, prev != null ? prev.riderShipId : ""),
                        sn, sd);
                joinerRemotePeers.put(pid, relayedPeer);
            }
        } else if (CombatProtocol.isCombatMessage(type)) {
            enqueueBounded(liveCombatQueue, m, 400);
        } else if (TradeProtocol.isTradeMessage(type)) {
            enqueueBounded(tradeQueue, m, 200);
        } else if (NpcMirrorProtocol.NPC_SNAPSHOT.equals(type) || NpcMirrorProtocol.NPC_ROSTER.equals(type)
                || NpcMirrorProtocol.NPC_CLEAR.equals(type)
                || NpcMirrorProtocol.NPC_DIALOG_HOLD.equals(type)) {
            enqueueBounded(npcQueue, m, 400);
        } else if (Phase2Protocol.ENTITY_SNAPSHOT.equals(type) || Phase2Protocol.ENTITY_CLEAR.equals(type)
                || Phase2Protocol.ENTITY_EVENT.equals(type)) {
            enqueueBounded(entityQueue, m, 400);
        } else if (Phase2Protocol.NPC_BATTLE_START.equals(type) || Phase2Protocol.NPC_BATTLE_RESULT.equals(type)
                || Phase2Protocol.NPC_BATTLE_LOCK.equals(type)) {
            enqueueBounded(battleQueue, m, 400);
        } else if (Phase2Protocol.QUEST_NPC_SNAPSHOT.equals(type) || Phase2Protocol.QUEST_NPC_ROSTER.equals(type)
                || Phase2Protocol.QUEST_NPC_CLEAR.equals(type)) {
            enqueueBounded(questNpcQueue, m, 400);
        } else if (HyperspaceProtocol.isHyperspaceMessage(type)) {
            enqueueBounded(hyperspaceQueue, m, 400);
        } else if (FactionRepProtocol.isFactionRepMessage(type)) {
            enqueueBounded(factionRepQueue, m, 400);
        } else if (WorldStateProtocol.isWorldStateMessage(type)) {
            enqueueBounded(worldStateQueue, m, 400);
        } else if (MarketEconomyProtocol.isMarketEconomyMessage(type)) {
            enqueueBounded(marketEconomyQueue, m, 400);
        } else if (WorldProgressProtocol.isWorldProgressMessage(type)) {
            enqueueBounded(worldProgressQueue, m, 400);
        } else if (CampaignSpeedAndPauseController.MSG_RESUME.equals(type)) {
            enqueueBounded(speedPauseQueue, m, 32);
        } else if (PlayerFactionProtocol.isPlayerFactionMessage(type)) {
            enqueueBounded(playerFactionQueue, m, 200);
        } else if (SpaceEntitiesProtocol.isSpaceEntityMessage(type)) {
            enqueueBounded(spaceEntityQueue, m, 400);
        } else if (com.makethefuture.multiplayer.net.SharedRadarProtocol.isRadarMessage(type)) {
            synchronized (radarQueue) { enqueueBounded(radarQueue, m, 64); }
        } else if (com.makethefuture.multiplayer.net.MultiplayerQolProtocol.isQolMessage(type)) {
            synchronized (qolQueue) { enqueueBounded(qolQueue, m, 128); }
        } else if (ContactsAndWorldProtocol.isContactsOrWorldMgrMessage(type)) {
            enqueueBounded(contactsWorldQueue, m, 400);
        } else if (MultiplayerProtocol.CLOCK_SYNC.equals(type)) {
            enqueueBounded(clockSyncQueue, m, 16);
        } else if (MultiplayerProtocol.ORBIT_SYNC.equals(type)) {
            enqueueBounded(orbitSyncQueue, m, 64);
        } else if (WorldDriftChecksumController.WORLD_DRIFT.equals(type)) {
            enqueueBounded(worldDriftQueue, m, 64);
        } else if (MultiplayerProtocol.REGION_TABLE.equals(type)) {
            RegionAuthorityModel.Snapshot prevSnap = regionSnapshot;
            RegionAuthorityModel.Snapshot nextSnap = RegionAuthorityModel.decodeRegions(
                    m.get("clk", HOST_PEER_ID), m.get("r", ""));
            regionSnapshot = nextSnap;
            worldAuthorityPeerId = nextSnap.clockAuthorityPeerId;
            worldAuthSerial++;
            if (logRegionAuthorityChanges(prevSnap, nextSnap)) {
                WorldDriftChecksumController.get().noteGraceWindow("region-authority-handoff");
            }
        } else if (SharedMissionProtocol.isMissionMessage(type)) {
            enqueueBounded(missionQueue, m, 200);
        } else if (com.makethefuture.multiplayer.net.RiderProtocol.isRiderMessage(type)) {
            if (com.makethefuture.multiplayer.net.RiderProtocol.RIDER_REJOIN_STATUS.equals(type)) {
                com.makethefuture.multiplayer.net.RiderProtocol.RiderRejoinStatus st =
                        com.makethefuture.multiplayer.net.RiderProtocol.RiderRejoinStatus.fromMessage(m);
                String me = myPeerId == null ? "" : myPeerId;
                if (st.riderPeerId.isEmpty() || me.isEmpty() || st.riderPeerId.equals(me)) {
                    riderRejoinStatus = st.ship;
                    log.info("Multiplayer: RIDER_REJOIN_STATUS stored owner=" + st.ownerKey + " -> " + st.ship);
                }
            }
            synchronized (riderQueue) { enqueueBounded(riderQueue, m, 128); }
        }
    }

    /** Guest side: after HELLO_ACK, a rider guest asks the Host for the status of its remembered ship. */
    private void sendRiderRejoinCheckLocked() {
        riderRejoinStatus = new com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus();
        riderRejoinChoice = "";
        if (isHostSide() || hostLink == null || !hostLink.isOpen()) return;
        if (!com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equalsIgnoreCase(MultiplayerConfig.get().guestStartChoice)) return;
        com.makethefuture.multiplayer.net.RiderProtocol.RiderRejoinCheck chk =
                new com.makethefuture.multiplayer.net.RiderProtocol.RiderRejoinCheck();
        chk.riderPeerId = myPeerId == null ? "" : myPeerId;
        chk.ownerKey = com.makethefuture.multiplayer.net.RiderProtocol.ownerKeyFor(
                MultiplayerHelperClient.getLocalNodeId(), chk.riderPeerId);
        hostLink.send(chk.toMessage());
        log.info("Multiplayer: RIDER_REJOIN_CHECK sent peer=" + chk.riderPeerId + " owner=" + chk.ownerKey);
    }

    /** Guest side: latest remembered-ship status from the Host (NONE until RIDER_REJOIN_STATUS arrives). */
    public com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus getRiderRejoinStatus() {
        com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus s = riderRejoinStatus;
        return s == null ? new com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus() : s;
    }

    /** Guest side: the returning rider's pick in the rejoin choice dialog (empty until chosen). */
    private volatile String riderRejoinChoice = "";

    public String getRiderRejoinChoice() {
        String c = riderRejoinChoice;
        return c == null ? "" : c;
    }

    public void setRiderRejoinChoice(String choice) {
        riderRejoinChoice = choice == null ? "" : choice;
    }

    /**
     * Guest side: records the returning rider's rejoin choice and sends it to the Host as
     * RIDER_REJOIN_CHOICE. ships is the imported save fleet text for "import", otherwise "".
     */
    public void sendRiderRejoinChoice(String choice, String ships) {
        String c = com.makethefuture.multiplayer.net.RiderProtocol.normalizeRejoinChoice(choice);
        riderRejoinChoice = c;
        if (isHostSide() || !isLinked()) {
            log.info("Multiplayer: rider rejoin choice=" + c + " recorded but not sent (not linked to a Host)");
            return;
        }
        com.makethefuture.multiplayer.net.RiderProtocol.RiderRejoinChoice msg =
                new com.makethefuture.multiplayer.net.RiderProtocol.RiderRejoinChoice();
        msg.riderPeerId = myPeerId == null ? "" : myPeerId;
        msg.choice = c;
        msg.ships = ships == null ? "" : ships;
        send(msg.toMessage());
        log.info("Multiplayer: RIDER_REJOIN_CHOICE sent peer=" + msg.riderPeerId + " choice=" + c
                + (msg.ships.isEmpty() ? "" : " ships=" + GuestFleetController.parse(msg.ships).ships.size()));
    }

    /** Stores a remembered-ship status received from the Host. */
    public void setRiderRejoinStatus(com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus s) {
        riderRejoinStatus = s == null ? new com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus() : s;
    }

    private void applyRosterOnJoinerLocked(List<MultiplayerProtocol.PeerSummary> entries) {
        Map<String, RemotePeer> next = new LinkedHashMap<String, RemotePeer>();
        for (MultiplayerProtocol.PeerSummary ps : entries) {
            if (ps.id == null || ps.id.trim().isEmpty()) continue;
            if (ps.name == null || ps.name.trim().isEmpty()) continue; // skip empty/uninitialized ghost rows
            if (myPeerId != null && myPeerId.equals(ps.id)) continue; // skip self
            RemotePeer prev = joinerRemotePeers.get(ps.id);
            ConnectionQuality q;
            int ping;
            if (HOST_PEER_ID.equals(ps.id)) {
                q = quality;
                ping = quality.getPingMs() >= 0 ? quality.getPingMs() : ps.pingMs;
            } else {
                q = prev != null ? prev.quality : new ConnectionQuality();
                if (ps.pingMs >= 0) q.setHelperPing(ps.pingMs);
                ping = ps.pingMs >= 0 ? ps.pingMs : q.getPingMs();
            }
            MultiplayerMessage last = prev != null ? prev.lastState : null;
            next.put(ps.id, new RemotePeer(ps.id, ps.name, ps.status, last, q,
                    ps.credits, ps.ships, ps.colonies, ping, ps.loc, ps.x, ps.y,
                    ps.fuelRatio, ps.supplyRatio, ps.distress, ps.riderOf, ps.riderShipId, ps.supplies, ps.supplyDays));
        }
        joinerRemotePeers.clear();
        joinerRemotePeers.putAll(next);
    }

    private void onJoinerLinkLost(long now, String reason) {
        boolean wasLinked = state == State.LINKED;
        if (wasLinked) {
            try {
                java.util.List<RiderHostDisconnectController.Candidate> snap =
                        new java.util.ArrayList<RiderHostDisconnectController.Candidate>();
                for (RemotePeer rp : joinerRemotePeers.values()) {
                    if (rp == null) continue;
                    snap.add(new RiderHostDisconnectController.Candidate(rp.id,
                            com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(rp.riderOf)));
                }
                RiderHostDisconnectController.get().onHostLinkLost(now, reason, myPeerId,
                        RiderFleetController.get().wasRidingBeforeLinkLoss(), snap);
            } catch (RuntimeException ignored) {}
        }
        shutdownAll(null);
        partnerFleetQueue.clear();
        npcQueue.clear();
        clearPhase2Queues();
        latestPartnerFleet = null;
        partner = null;
        clearRoster();
        if (wasLinked) {
            notice(RiderHostDisconnectController.MSG_LINK_LOST, 2);
        } else if (reason != null && !reason.isEmpty()) {
            log.info("Multiplayer: link closed before greeting completed: " + reason);
        }
        nextRetryMs = now + 1000;
        setState(State.OFF);
    }

    private void checkPeerCompatibility(String peerName, MultiplayerProtocol.Hello h) {
        if (!MultiplayerModPlugin.MOD_VERSION.equals(h.modVersion)) {
            notice("Mod List Mismatch: Multiplayer versions differ (yours " + MultiplayerModPlugin.MOD_VERSION
                    + ", " + peerName + "'s " + h.modVersion + ").", 2);
        }
        String gameVer = null;
        try { gameVer = Global.getSettings().getGameVersion(); } catch (RuntimeException ignored) {}
        if (gameVer != null && !gameVer.equals(h.gameVersion)) {
            notice("Mod List Mismatch: Starsector versions differ (yours " + gameVer + ", " + peerName + "'s "
                    + h.gameVersion + ").", 2);
        }
        modDiff = MultiplayerProtocol.compareMods(localModList(), h.mods, null);
        if (modDiff.hasMismatch()) {
            if (!modDiff.missingHere.isEmpty())
                notice("Mod List Mismatch: " + peerName + " has mods you don't: " + join(modDiff.missingHere), 2);
            if (!modDiff.missingThere.isEmpty())
                notice("Mod List Mismatch: you have mods " + peerName + " doesn't: " + join(modDiff.missingThere), 2);
            if (!modDiff.versionMismatch.isEmpty())
                notice("Mod List Mismatch: different versions (yours / " + peerName + "'s): " + join(modDiff.versionMismatch), 2);
        }
        checkSeed(h);
    }

    static String localSeed() {
        try {
            com.fs.starfarer.api.campaign.SectorAPI s = Global.getSector();
            if (s == null) return "";
            String seed = s.getSeedString();
            return seed == null ? "" : seed.trim();
        } catch (RuntimeException e) {
            return "";
        }
    }

    public static boolean seedsDiffer(String mine, String theirs) {
        String a = mine == null ? "" : mine.trim();
        String b = theirs == null ? "" : theirs.trim();
        return !a.isEmpty() && !b.isEmpty() && !a.equals(b);
    }

    private void checkSeed(MultiplayerProtocol.Hello h) {
        String mine = localSeed();
        String theirs = h.seed == null ? "" : h.seed;
        if (seedsDiffer(mine, theirs)) {
            notice("Sector seeds don't match — star systems outside the Core Worlds may differ.", 2);
        }
    }

    private static String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (String s : l) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(s);
        }
        return sb.toString();
    }

    private static String friendlyReason(String r) {
        if (r == null) return "connection closed";
        if (r.startsWith("Partner closed")) return "they left or closed the game";
        if (r.startsWith("Connection lost")) return "connection lost";
        return r;
    }

    private static void enqueueBounded(List<MultiplayerMessage> q, MultiplayerMessage m, int max) {
        q.add(m);
        while (q.size() > max) q.remove(0);
    }

    // ------------------------------------------------------------------ sends (unified N-player)

    public ConnectionQuality getQuality() { return quality; }

    public void applyHelperStatus(MultiplayerHelperClient.Status st) {
        if (st != null && st.roomCode != null && !st.roomCode.isEmpty()) {
            helperRoomCode = st.roomCode;
        }
        if (state != State.LINKED) return;
        String type = st == null ? "" : st.connectionType;
        boolean carries = "direct".equalsIgnoreCase(type) || "relayed".equalsIgnoreCase(type);
        quality.setConnectionType(type, carries);
        if (st != null && st.pingMs >= 0 && carries && quality.getPingMs() < 0) quality.setHelperPing(st.pingMs);
    }

    public int getLinkEndSerial() { return linkEndSerial; }

    /** Broadcasts a message to all greeted peers on Host (excluding exceptPeerId), or sends to Host on Joiner. */
    private synchronized void broadcast(MultiplayerMessage m, String exceptPeerId) {
        if (m == null) return;
        if (isHostSide()) {
            for (PeerConn p : peers.values()) {
                if (exceptPeerId != null && exceptPeerId.equals(p.id)) continue;
                if (p.greeted && p.transport != null && p.transport.isOpen()) {
                    p.transport.send(m);
                }
            }
        } else if (hostLink != null && hostLink.isOpen()) {
            hostLink.send(m);
        }
    }

    /** Sends a message to all connected peers (or to a specific target peer if "to" is set). */
    public synchronized void send(MultiplayerMessage m) {
        if (!isLinked() || m == null) return;
        if (CombatProtocol.isCombatMessage(m.type)) {
            String fromVal = m.get("from", "");
            if (fromVal.isEmpty() || "local".equals(fromVal)) {
                m.put("from", localPeerId());
            }
        }
        String to = m.get("to", "");
        if (!to.isEmpty()) {
            sendTo(to, m);
            return;
        }
        broadcast(m, null);
    }

    /** Sends a targeted message to one specific peer ID (Host routes directly; Joiner tags "to" for Host relay). */
    public synchronized void sendTo(String targetPeerId, MultiplayerMessage m) {
        if (!isLinked() || m == null) return;
        if (targetPeerId == null || targetPeerId.isEmpty()) {
            broadcast(m, null);
            return;
        }
        if (isHostSide()) {
            PeerConn target = peers.get(targetPeerId);
            if (target != null && target.greeted && target.transport != null && target.transport.isOpen()) {
                target.transport.send(m);
            }
        } else if (hostLink != null && hostLink.isOpen()) {
            m.put("to", targetPeerId);
            hostLink.send(m);
        }
    }

    /** Sends a FLEET_STATE (or general state) message to all connected peers and caches local stats on Host. */
    public void sendFleetState(MultiplayerMessage m) {
        if (!isLinked() || m == null) return;
        if (MultiplayerProtocol.FLEET_STATE.equals(m.type)) {
            localStatus = m.get("status", localStatus);
            localLocationId = m.get("loc", localLocationId);
            localX = m.getFloat("x", localX);
            localY = m.getFloat("y", localY);
            long cr = m.getLong("cr", -1L);
            if (cr >= 0L) localCredits = cr;
            int sh = m.getInt("sh", -1);
            if (sh >= 0) localShips = sh;
            int col = m.getInt("col", -1);
            if (col >= 0) localColonies = col;
            localFuelRatio = m.getFloat("fuel", localFuelRatio);
            localSupplyRatio = m.getFloat("sup", localSupplyRatio);
            localSupplies = m.getFloat("supn", localSupplies);
            localSupplyDays = m.getFloat("supd", localSupplyDays);
            localDistress = m.getBool("sos", false);
            m.put("callsign", myDisplayName());
            if (isHostSide()) {
                m.put("peer", HOST_PEER_ID);
                synchronized (this) { recomputeRegionsLocked(System.currentTimeMillis()); }
            }
        }
        send(m);
    }

    /** Sends FLEET_ROSTER whenever our ship list changes or a new peer joins. */
    public void sendFleetRosterIfChanged(String hulls) {
        if (!isLinked() || hulls == null) return;
        if (hulls.equals(lastSentHulls)) return;
        lastSentHulls = hulls;
        MultiplayerMessage m = new MultiplayerMessage(MultiplayerProtocol.FLEET_ROSTER).put("hulls", hulls);
        if (isHostSide()) m.put("peer", HOST_PEER_ID);
        send(m);
    }

    public String getPartnerHulls() { return partnerHulls; }

    public boolean consumePartnerHullsChanged() {
        boolean v = partnerHullsChanged;
        partnerHullsChanged = false;
        return v;
    }

    private void clearRoster() {
        partnerHulls = null;
        partnerHullsChanged = false;
        lastSentHulls = null;
        peerHulls.clear();
        joinerRemotePeers.clear();
        riderRejoinStatus = new com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus();
        riderRejoinChoice = "";
        myCanonicalName = "";
        worldAuthorityPeerId = HOST_PEER_ID;
        worldAuthorityName = "";
        hostBlocking = false;
        regionModel.reset();
        regionSnapshot = null;
        lastRegionTableKey = "";
        lastRegionAuthKey = "";
        peerLastLoc.clear();
        peerLocEnteredAt.clear();
    }

    // ------------------------------------------------------------------ drains

    public List<MultiplayerMessage> drainTradeUpdates() { return drainList(tradeQueue); }
    public List<MultiplayerMessage> drainLiveCombatUpdates() { return drainList(liveCombatQueue); }
    public List<MultiplayerMessage> drainNpcUpdates() { return drainList(npcQueue); }
    public List<MultiplayerMessage> drainEntityUpdates() { return drainList(entityQueue); }
    public List<MultiplayerMessage> drainBattleUpdates() { return drainList(battleQueue); }
    public List<MultiplayerMessage> drainQuestNpcUpdates() { return drainList(questNpcQueue); }
    public List<MultiplayerMessage> drainHyperspaceUpdates() { return drainList(hyperspaceQueue); }
    public List<MultiplayerMessage> drainFactionRepUpdates() { return drainList(factionRepQueue); }
    public List<MultiplayerMessage> drainWorldStateUpdates() { return drainList(worldStateQueue); }
    public List<MultiplayerMessage> drainMarketEconomyUpdates() { return drainList(marketEconomyQueue); }
    public List<MultiplayerMessage> drainWorldProgressUpdates() { return drainList(worldProgressQueue); }
    public List<MultiplayerMessage> drainSpeedPauseUpdates() { return drainList(speedPauseQueue); }
    public List<MultiplayerMessage> drainPlayerFactionUpdates() { return drainList(playerFactionQueue); }
    public List<MultiplayerMessage> drainSpaceEntityUpdates() { return drainList(spaceEntityQueue); }
    public List<MultiplayerMessage> drainContactsWorldUpdates() { return drainList(contactsWorldQueue); }
    public void sendMarketEconomy(MultiplayerMessage m) { send(m); }
    public void sendWorldProgress(MultiplayerMessage m) { send(m); }
    public List<MultiplayerMessage> drainClockSyncUpdates() { return drainList(clockSyncQueue); }
    public List<MultiplayerMessage> drainOrbitSyncUpdates() { return drainList(orbitSyncQueue); }
    public List<MultiplayerMessage> drainWorldDriftUpdates() { return drainList(worldDriftQueue); }
    public List<MultiplayerMessage> drainMissionUpdates() { return drainList(missionQueue); }

    private static List<MultiplayerMessage> drainList(List<MultiplayerMessage> q) {
        if (q.isEmpty()) return Collections.emptyList();
        List<MultiplayerMessage> out = new ArrayList<MultiplayerMessage>(q);
        q.clear();
        return out;
    }

    private void clearPhase2Queues() {
        entityQueue.clear();
        battleQueue.clear();
        questNpcQueue.clear();
        hyperspaceQueue.clear();
        factionRepQueue.clear();
        worldStateQueue.clear();
        marketEconomyQueue.clear();
        worldProgressQueue.clear();
        speedPauseQueue.clear();
        playerFactionQueue.clear();
        spaceEntityQueue.clear();
        contactsWorldQueue.clear();
        clockSyncQueue.clear();
        orbitSyncQueue.clear();
        missionQueue.clear();
        synchronized (radarQueue) { radarQueue.clear(); }
        synchronized (qolQueue) { qolQueue.clear(); }
        synchronized (riderQueue) { riderQueue.clear(); }
    }

    // ------------------------------------------------------------------ helpers

    private MultiplayerMessage buildHello(String type) {
        MultiplayerConfig cfg = MultiplayerConfig.get();
        MultiplayerProtocol.Hello h = new MultiplayerProtocol.Hello();
        h.protocol = MultiplayerProtocol.PROTOCOL_VERSION;
        h.modVersion = MultiplayerModPlugin.MOD_VERSION;
        h.gameVersion = Global.getSettings().getGameVersion();
        h.callsign = localPlayerDisplayName();
        h.role = activeRole == null ? "" : activeRole;
        h.mods = localModList();
        h.seed = localSeed();
        h.passwordProof = MultiplayerProtocol.passwordProof(cfg.roomPassword);
        h.pvpEnabled = cfg.pvpEnabled;
        h.sharedRadar = cfg.hostSharedRadar;
        h.sharedSurveys = cfg.hostSharedSurveys;
        h.lootSplit = cfg.hostLootSplit;
        h.lobbyName = cfg.lobbyName == null ? "" : cfg.lobbyName.trim();
        h.nodeId = MultiplayerHelperClient.getLocalNodeId();
        if (isHostSide()) h.sessionId = hostSessionId;
        if (!isHostSide() && com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equalsIgnoreCase(cfg.guestStartChoice)) {
            h.riderOf = HOST_PEER_ID;
            String assigned = RiderFleetController.get().getLocalRiderShipId();
            h.riderShipId = !assigned.isEmpty() ? assigned : (cfg.guestRiderShip == null ? "" : cfg.guestRiderShip.trim());
        }
        return h.toMessage(type);
    }

    public static String localGameVersion() {
        try {
            String v = Global.getSettings().getGameVersion();
            return v == null ? "" : v.trim();
        } catch (RuntimeException e) {
            return "";
        }
    }

    public static List<String> localModList() {
        List<String> out = new ArrayList<String>();
        try {
            java.util.TreeMap<String, String> sorted = new java.util.TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
            for (ModSpecAPI m : Global.getSettings().getModManager().getEnabledModsCopy()) {
                if (m == null || m.getId() == null) continue;
                String id = m.getId().trim();
                String ver = m.getVersion() == null ? "" : m.getVersion().trim();
                if (!id.isEmpty()) sorted.put(id, ver);
            }
            for (java.util.Map.Entry<String, String> e : sorted.entrySet()) {
                out.add(e.getKey() + "@" + e.getValue());
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    private synchronized void shutdownAll(String byeReason) {
        if (state == State.LINKED) linkEndSerial++;
        tradeQueue.clear();
        liveCombatQueue.clear();
        quality.reset();
        if (hostLink != null) {
            if (byeReason != null) hostLink.send(new MultiplayerMessage(MultiplayerProtocol.BYE).put("reason", byeReason));
            final MultiplayerTransport t = hostLink;
            hostLink = null;
            Thread closer = new Thread(new Runnable() {
                public void run() {
                    try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                    t.close("closed locally");
                }
            }, "Multiplayer-LinkClose");
            closer.setDaemon(true);
            closer.start();
        }
        for (PeerConn p : peers.values()) {
            if (p.transport != null) {
                if (byeReason != null) p.transport.send(new MultiplayerMessage(MultiplayerProtocol.BYE).put("reason", byeReason));
                p.transport.close("closed locally");
            }
        }
        peers.clear();
        if (client != null) {
            client.cancel();
            client = null;
        }
        clearRoster();
        partner = null;
        latestPartnerFleet = null;
        partnerFleetQueue.clear();
        clearPhase2Queues();
    }

    private void stopListening() {
        clearSessionBlocks();
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    private void setState(State s) {
        state = s;
        stateSinceMs = System.currentTimeMillis();
    }

    public long getLatestPartnerFleetMs() { return latestPartnerFleetMs; }

    public String statusText() {
        boolean host = isHostSide();
        switch (state) {
            case LINKED:
                return formatHud(host, partnerDisplayName(), partnerStatus);
            case HOSTING:
                return "Multiplayer: Host - Waiting for players to join";
            case CONNECTING:
            case GREETING:
                return "Multiplayer: " + (host ? "Host" : "Guest") + " - Connecting...";
            default:
                return wanted ? "Multiplayer: Reconnecting..." : "Multiplayer: Off";
        }
    }

    public static String formatHud(boolean iAmHost, String partnerName, String partnerStatus) {
        String partner = partnerName == null || partnerName.trim().isEmpty() ? "Partner" : partnerName.trim();
        String role = iAmHost ? "Host" : "Guest";
        String systemHost = iAmHost ? "You" : partner;
        return "Multiplayer: " + role + " | System Host: " + systemHost + " | Linked — " + partner
                + " (" + friendlyPartnerStatus(partnerStatus) + ")";
    }

    public static String friendlyPartnerStatus(String status) {
        if (status == null || status.trim().isEmpty()) return "Flying";
        String s = status.trim();
        if (LocalFleetState.IN_COMBAT.equalsIgnoreCase(s)) return "In Combat";
        if (LocalFleetState.IN_DIALOG.equalsIgnoreCase(s) || LocalFleetState.IN_MENU.equalsIgnoreCase(s)
                || LocalFleetState.REFITTING.equalsIgnoreCase(s)) return "In Dialog";
        return "Flying";
    }

    // ------------------------------------------------------------------ 0.10.0: Host migration, [H] badge & campaign identity

    private volatile String currentHostPeerId = HOST_PEER_ID;
    private volatile String activeCampaignId = "";

    public String getCurrentHostPeerId() { return currentHostPeerId; }
    public void setCurrentHostPeerId(String peerId) {
        if (peerId != null && !peerId.isEmpty()) this.currentHostPeerId = peerId;
    }

    public String getActiveCampaignId() { return activeCampaignId; }
    public void setActiveCampaignId(String cid) { this.activeCampaignId = cid == null ? "" : cid; }

    /** Pure: formats a player display name with the [H] Host badge when they are the current Host. */
    public static String formatPlayerWithHostBadge(String displayName, boolean isHost) {
        String baseName = (displayName == null || displayName.isEmpty()) ? "Player" : displayName;
        return isHost ? "[H] " + baseName : baseName;
    }

    /** Pure: deterministic next-Host election from sorted remaining peer IDs (never picks the departing Host). */
    public static String computeNextHostPeerId(java.util.List<String> peerIds, String departingHostId) {
        if (peerIds == null || peerIds.isEmpty()) return "";
        java.util.List<String> sorted = new java.util.ArrayList<String>();
        for (String id : peerIds) {
            if (id != null && !id.isEmpty() && !id.equals(departingHostId)) sorted.add(id);
        }
        if (sorted.isEmpty()) return "";
        java.util.Collections.sort(sorted);
        return sorted.get(0);
    }

    /** Pure: composite snapshot key for returning players across sessions (any player can host Tuesday's game). */
    public static String campaignPlayerKey(String campaignId, String playerNodeId) {
        String c = (campaignId == null || campaignId.isEmpty()) ? "default" : campaignId.replaceAll("[^A-Za-z0-9_\\-]", "_");
        String p = (playerNodeId == null || playerNodeId.isEmpty()) ? "local" : playerNodeId.replaceAll("[^A-Za-z0-9_\\-]", "_");
        return c + "__" + p;
    }

    /** Promotes this local client to Host cleanly on Host migration without double-spawning world managers. */
    public synchronized boolean promoteLocalToHostOnMigration() {
        if (isHostSide()) return false;
        this.currentHostPeerId = localPeerId();
        ContactsAndWorldManagersController.get().setPausedForGuest(false);
        return true;
    }

    /** Pure: compact post-mortem session header written once to starsector.log on host/join. */
    public static String formatSessionHeader(String modVersion, String gameVersion, String role,
                                             String peerId, String roomCode, String visibility, int enabledMods) {
        return "Multiplayer: session header | mod=" + safeDiag(modVersion)
                + " game=" + safeDiag(gameVersion)
                + " role=" + safeDiag(role)
                + " peer=" + safeDiag(peerId)
                + " room=" + safeDiag(roomCode)
                + " visibility=" + safeDiag(visibility)
                + " mods=" + Math.max(0, enabledMods);
    }

    /** Pure: compact post-mortem authority handoff line written to starsector.log on authority changes. */
    public static String formatAuthorityHandoff(String loc, String reg, int ep, String oldAuth, String newAuth) {
        return "Multiplayer: authority handoff | loc=" + safeDiag(loc)
                + " reg=" + safeDiag(reg)
                + " ep=" + ep
                + " auth=" + safeDiag(oldAuth) + "->" + safeDiag(newAuth);
    }

    private static String safeDiag(String v) {
        return (v == null || v.trim().isEmpty()) ? "-" : v.trim();
    }

    private void logSessionHeader(String role, String peerId) {
        try {
            String gameVer = "unknown";
            int modCount = 0;
            try {
                if (Global.getSettings() != null) {
                    if (Global.getSettings().getVersionString() != null) {
                        gameVer = Global.getSettings().getVersionString();
                    }
                    if (Global.getSettings().getModManager() != null) {
                        modCount = Global.getSettings().getModManager().getEnabledModsCopy().size();
                    }
                }
            } catch (RuntimeException ignored) {}
            MultiplayerConfig cfg = MultiplayerConfig.get();
            String roomCode = (sessionLobbyName != null && !sessionLobbyName.isEmpty())
                    ? sessionLobbyName
                    : (cfg.hostAddress + ":" + cfg.port);
            String visibility = (cfg.roomPassword != null && !cfg.roomPassword.isEmpty()) ? "password" : "open";
            log.info(formatSessionHeader(MultiplayerModPlugin.MOD_VERSION, gameVer, role, peerId,
                    roomCode, visibility, modCount));
        } catch (RuntimeException ignored) {}
    }

    private boolean logRegionAuthorityChanges(RegionAuthorityModel.Snapshot prev, RegionAuthorityModel.Snapshot next) {
        if (next == null) return false;
        boolean changed = false;
        try {
            if (prev != null && prev.clockAuthorityPeerId != null
                    && !prev.clockAuthorityPeerId.equals(next.clockAuthorityPeerId)) {
                log.info(formatAuthorityHandoff("world", "clock", worldAuthSerial,
                        prev.clockAuthorityPeerId, next.clockAuthorityPeerId));
                changed = true;
            }
            for (Map.Entry<String, RegionAuthorityModel.RegionState> e : next.regions.entrySet()) {
                String reg = e.getKey();
                RegionAuthorityModel.RegionState ns = e.getValue();
                if (ns == null) continue;
                RegionAuthorityModel.RegionState ps = prev == null ? null : prev.regions.get(reg);
                String oldAuth = ps == null ? "none" : ps.authorityPeerId;
                String newAuth = ns.authorityPeerId;
                if (ps == null || !oldAuth.equals(newAuth)) {
                    String loc = reg.startsWith("sys:") ? reg.substring(4) : reg;
                    log.info(formatAuthorityHandoff(loc, reg, ns.epoch, oldAuth, newAuth));
                    changed = true;
                }
            }
        } catch (RuntimeException ignored) {}
        return changed;
    }
}
