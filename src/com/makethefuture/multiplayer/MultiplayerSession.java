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
    static final Logger log = Global.getLogger(MultiplayerSession.class);
    private static final MultiplayerSession INSTANCE = new MultiplayerSession();
    private final SessionMessageRouter messageRouter = new SessionMessageRouter(this);

    public static MultiplayerSession get() { return INSTANCE; }

    public enum State { OFF, HOSTING, CONNECTING, GREETING, LINKED }

    public static final String HOST_PEER_ID = "host";
    public static final long PING_INTERVAL_MS = 2000;
    public static final long ROSTER_BROADCAST_INTERVAL_MS = 1500;
    public static final long TIMEOUT_MS = 30000;
    public static final long GREETING_TIMEOUT_MS = 10000;
    public static final long RETRY_INTERVAL_MS = 3000;
    public static final int CONNECT_TIMEOUT_MS = 2500;

    State state = State.OFF;
    /** True while the player wants to be linked (auto-connect or hotkey). */
    boolean wanted = false;

    /**
     * Host: fresh random in-memory id for this hosting session. Never written to the save file; a Host
     * restart, reload, or new room gets a new id, so guests can tell a returning Host from a new session.
     */
    private String hostSessionId = "";
    /** Guest: session id of the Host this guest was last linked to (kept through the reconnect grace window). */
    volatile String lastHostSessionId = "";
    private boolean autoConnectChecked = false;

    /** Role actually in use this session: commander or officer. */
    private String activeRole = null;

    // Host transport: ONE unified peer map keyed by stable peer ID ("peer_1", "peer_2", ...)
    MultiplayerNetworkServer server;
    final Map<String, PeerConn> peers = new LinkedHashMap<String, PeerConn>();
    private int peerSeq = 0;
    private long lastRosterBroadcastMs = 0;

    // Joiner transport: single link to Host + roster of all other peers
    private MultiplayerNetworkClient client;
    MultiplayerTransport hostLink;
    String myPeerId = null;
    final Map<String, RemotePeer> joinerRemotePeers = new LinkedHashMap<String, RemotePeer>();
    /** Guest: validated profiles received from the Host, kept separately because fleet updates replace peer rows. */
    final Map<String, PlayerProfileConfig.Profile> joinerProfiles = new LinkedHashMap<String, PlayerProfileConfig.Profile>();

    // World/NPC authority handoff (0.7.2: full blocking-state audit)
    String worldAuthorityPeerId = HOST_PEER_ID;
    String worldAuthorityName = "";
    int worldAuthSerial = 0;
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
    long lastPingSentMs;
    long nextRetryMs;
    private long lastAdvanceMs = System.currentTimeMillis();
    boolean joinFailureReported = false;
    private int autoProbeStep = 0;

    MultiplayerProtocol.Hello partner;
    private MultiplayerProtocol.ModDiff modDiff;
    private List<String> guestCosmeticExemptions = Collections.emptyList();
    String partnerStatus = "";
    MultiplayerMessage latestPartnerFleet;
    long latestPartnerFleetMs;
    final List<MultiplayerMessage> partnerFleetQueue = new ArrayList<MultiplayerMessage>();
    /** Latest ship list received per peer id (comma-separated base hull ids). */
    final Map<String, String> peerHulls = new LinkedHashMap<String, String>();
    String partnerHulls = null;
    boolean partnerHullsChanged = false;
    /** Last ship list we sent; null means "send again". */
    private String lastSentHulls = null;
    /** Set whenever a new peer completes HELLO on Host, so world/rep controllers send a fresh snapshot. */
    private boolean newPeerJoined = false;

    final List<MultiplayerMessage> npcQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> entityQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> battleQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> questNpcQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> hyperspaceQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> factionRepQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> worldStateQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> marketEconomyQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> worldProgressQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> speedPauseQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> playerFactionQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> spaceEntityQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> contactsWorldQueue = new ArrayList<MultiplayerMessage>();
    private volatile String helperRoomCode = "";
    final List<MultiplayerMessage> clockSyncQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> orbitSyncQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> worldDriftQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> missionQueue = new ArrayList<MultiplayerMessage>();

    // 0.7.3: Per-Region Authority model (Host computes & broadcasts REGION_TABLE; Joiners decode into regionSnapshot)
    private final RegionAuthorityModel regionModel = new RegionAuthorityModel();
    private final RegionAuthorityModel.BlockingDebouncer blockingDebouncer = new RegionAuthorityModel.BlockingDebouncer();
    private final Map<String, String> lastAuthorityHoldLog = new LinkedHashMap<String, String>();
    private String hostBlockingReason = "";
    volatile RegionAuthorityModel.Snapshot regionSnapshot = null;
    private String lastRegionTableKey = "";
    private String lastRegionAuthKey = "";
    private final Map<String, String> peerLastLoc = new LinkedHashMap<String, String>();
    private final Map<String, Long> peerLocEnteredAt = new LinkedHashMap<String, Long>();

    private final List<Notice> notices = new ArrayList<Notice>();
    private final List<String> chatLines = new ArrayList<String>();
    boolean passwordRejectReported = false;
    private boolean portBusyReported = false;
    final List<MultiplayerMessage> tradeQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> liveCombatQueue = new ArrayList<MultiplayerMessage>();
    /** Separate bounded queue for opt-in MOD_SYNC messages so mod traffic can never evict combat messages. */
    final List<MultiplayerMessage> modSyncQueue = new ArrayList<MultiplayerMessage>();
    final ConnectionQuality quality = new ConnectionQuality();
    private long lastQualitySampleMs = 0;
    private int linkEndSerial = 0;

    /** Host setting: Shared Radar allowed in this session (on by default for PvE and PvP). */
    volatile boolean sessionSharedRadar = true;
    final List<MultiplayerMessage> radarQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> qolQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> sharedLootQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> riderQueue = new ArrayList<MultiplayerMessage>();
    final List<MultiplayerMessage> sharedScreenQueue = new ArrayList<MultiplayerMessage>();
    /** Guest side: latest remembered-ship status received from the Host in RIDER_REJOIN_STATUS (NONE until received). */
    volatile com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus riderRejoinStatus =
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
    volatile String sessionLobbyName = "";

    /** 0.7.6: Structured mod-list rejection payload received from Host for the client comparison window. */
    public static final class ModMismatchReport {
        public final String hostName;
        public final String hostGameVersion;
        public final String clientGameVersion;
        public final String hostModVersion;
        public final String clientModVersion;
        public final List<MultiplayerProtocol.ModCompareRow> rows;
        public final Set<String> hostCosmeticMods;

        public ModMismatchReport(String hostName, String hostGameVersion, String clientGameVersion,
                                 String hostModVersion, String clientModVersion,
                                 List<MultiplayerProtocol.ModCompareRow> rows) {
            this(hostName, hostGameVersion, clientGameVersion, hostModVersion, clientModVersion, rows, null);
        }

        public ModMismatchReport(String hostName, String hostGameVersion, String clientGameVersion,
                                 String hostModVersion, String clientModVersion,
                                 List<MultiplayerProtocol.ModCompareRow> rows,
                                 java.util.Collection<String> hostCosmeticMods) {
            this.hostName = hostName == null || hostName.isEmpty() ? "Host" : hostName;
            this.hostGameVersion = hostGameVersion == null ? "" : hostGameVersion;
            this.clientGameVersion = clientGameVersion == null ? "" : clientGameVersion;
            this.hostModVersion = hostModVersion == null ? "" : hostModVersion;
            this.clientModVersion = clientModVersion == null ? "" : clientModVersion;
            this.rows = rows == null ? java.util.Collections.<MultiplayerProtocol.ModCompareRow>emptyList() : rows;
            this.hostCosmeticMods = MultiplayerProtocol.normalizeCosmeticMods(hostCosmeticMods);
        }
    }

    ModMismatchReport pendingModMismatchReport = null;
    /** 0.7.6: last mod-list rejection received from the Host (kept for inspection; not consumed by the popup). */
    ModMismatchReport lastModMismatchReport = null;
    String lastRejectReason = "";
    /** 0.9.0: Host-only session-scoped rejoin blocklist (cleared when hosting starts/stops). */
    private final Set<String> blockedNodeIds = new LinkedHashSet<String>();
    private final Set<String> blockedNames = new LinkedHashSet<String>();
    /** M4.5: validated rich metadata for the Host's Blocked Players list, keyed by "n:<nodeId>" or "c:<lowercase name>". */
    private final Map<String, MultiplayerMetadata.BlockedMeta> blockedEntries =
            new LinkedHashMap<String, MultiplayerMetadata.BlockedMeta>();

    /** M4.3 / M4.5: one entry in the Host-only Blocked Players list (zero raw node IDs exposed to UI). */
    public static final class BlockedPlayer {
        private final String key;
        private final String name;
        private final String portrait;
        private final long blockedAt;
        private final String reason;

        BlockedPlayer(String key, String name) {
            this(key, name, MultiplayerMetadata.EMBLEM, 0L, "");
        }

        BlockedPlayer(String key, String name, String portrait, long blockedAt, String reason) {
            this.key = key == null ? "" : key;
            this.name = MultiplayerMetadata.sanitizeBlockedName(name);
            this.portrait = MultiplayerMetadata.validatePortraitOrEmblem(portrait);
            this.blockedAt = blockedAt > 0L ? blockedAt : 0L;
            this.reason = MultiplayerMetadata.sanitizeReason(reason);
        }

        public String key() { return key; }
        public String name() { return name; }
        public String portrait() { return portrait; }
        public long blockedAt() { return blockedAt; }
        public String reason() { return reason; }
    }

    static final String BLOCK_KEY_NODE = "n:";
    static final String BLOCK_KEY_NAME = "c:";
    static final int MAX_BLOCK_KEY_CHARS = 256;

    /** M4.3: true for ids that are safe to look up: non-empty, bounded, and free of control characters. */
    static boolean isSafeBlockKey(String key) {
        if (key == null) return false;
        String k = key.trim();
        if (k.isEmpty() || k.length() > MAX_BLOCK_KEY_CHARS) return false;
        for (int i = 0; i < k.length(); i++) {
            if (Character.isISOControl(k.charAt(i))) return false;
        }
        return true;
    }

    /** M4.3 / M4.5: Host-only snapshot of currently blocked players, in block order. Guests always get an empty list. */
    public synchronized List<BlockedPlayer> blockedPlayersForHost() {
        List<BlockedPlayer> out = new ArrayList<BlockedPlayer>();
        if (!isHostSide()) return out;
        for (String nid : blockedNodeIds) {
            String key = BLOCK_KEY_NODE + nid;
            MultiplayerMetadata.BlockedMeta meta = blockedEntries.get(key);
            if (meta != null) {
                out.add(new BlockedPlayer(key, meta.name, meta.portrait, meta.blockedAt, meta.reason));
            } else {
                out.add(new BlockedPlayer(key, MultiplayerMetadata.DEFAULT_BLOCKED_NAME));
            }
        }
        for (String nm : blockedNames) {
            String key = BLOCK_KEY_NAME + nm;
            MultiplayerMetadata.BlockedMeta meta = blockedEntries.get(key);
            if (meta != null) {
                out.add(new BlockedPlayer(key, meta.name, meta.portrait, meta.blockedAt, meta.reason));
            } else {
                out.add(new BlockedPlayer(key, nm));
            }
        }
        return out;
    }

    /**
     * M4.3: Host-only mid-session unblock of one entry from {@link #blockedPlayersForHost()}.
     * Returns false (changing nothing) for guests, malformed keys, or keys that are not blocked.
     */
    public synchronized boolean unblockBlockedPlayer(String key) {
        if (!isHostSide()) {
            log.warn("Multiplayer: ignored unblock request on a non-Host client");
            return false;
        }
        if (!isSafeBlockKey(key)) {
            log.warn("Multiplayer: rejected malformed unblock id");
            return false;
        }
        String k = key.trim();
        if (k.startsWith(BLOCK_KEY_NODE)) {
            return unblockNodeId(k.substring(BLOCK_KEY_NODE.length()));
        }
        if (k.startsWith(BLOCK_KEY_NAME)) {
            String nm = k.substring(BLOCK_KEY_NAME.length());
            if (!blockedNames.remove(nm)) return false;
            MultiplayerMetadata.BlockedMeta meta = blockedEntries.remove(k);
            announceUnblockLocked(meta == null ? nm : meta.name);
            return true;
        }
        log.warn("Multiplayer: rejected unknown unblock id");
        return false;
    }

    /**
     * M4.3: Host-only mid-session unblock by iroh node id. Also lifts the helper's tunnel-level block
     * so the player can rejoin immediately without restarting the lobby.
     */
    public synchronized boolean unblockNodeId(String nodeId) {
        if (!isHostSide()) {
            log.warn("Multiplayer: ignored unblock request on a non-Host client");
            return false;
        }
        if (!isSafeBlockKey(nodeId)) {
            log.warn("Multiplayer: rejected malformed unblock node id");
            return false;
        }
        String nid = nodeId.trim();
        if (!blockedNodeIds.remove(nid)) return false;
        MultiplayerMetadata.BlockedMeta meta = blockedEntries.remove(BLOCK_KEY_NODE + nid);
        MultiplayerHelperClient.unblockNodeAsync(nid);
        announceUnblockLocked(meta == null ? "A blocked player" : meta.name);
        return true;
    }

    private void announceUnblockLocked(String name) {
        String text = localPlayerDisplayName() + " unblocked " + name + ", who can rejoin this session again.";
        log.info("Multiplayer: " + text);
        notice(text, 3);
        broadcastSystemChat(text);
    }
    String lastKickMessage = "";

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
        blockedEntries.clear();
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
        /** 1.1.0: True when this peer is in Live Read-Only Spectator Mode. */
        public final boolean spectator;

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
            this(id, name, status, lastState, quality, credits, ships, colonies, pingMs, locationId, x, y,
                    fuelRatio, supplyRatio, distress, riderOf, riderShipId, supplies, supplyDays, nodeId, false);
        }

        public RemotePeer(String id, String name, String status, MultiplayerMessage lastState, ConnectionQuality quality,
                          long credits, int ships, int colonies, int pingMs, String locationId, float x, float y,
                          float fuelRatio, float supplyRatio, boolean distress,
                          String riderOf, String riderShipId, float supplies, float supplyDays, String nodeId,
                          boolean spectator) {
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
            this.spectator = spectator;
            this.riderOf = spectator ? "" : (riderOf == null ? "" : riderOf);
            this.riderShipId = spectator ? "" : (riderShipId == null ? "" : riderShipId);
            this.supplies = supplies;
            this.supplyDays = supplyDays;
            this.nodeId = nodeId == null ? "" : nodeId.trim();
        }
    }

    /** Host-side connection record for any remote player (Players 2..8). */
    static final long OVERFLOW_GREETING_TIMEOUT_MS = 5000L;
    static final long RECONNECT_GRACE_MS = 1500L;

    static final class PeerConn {
        final String id;
        final MultiplayerTransport transport;
        final long acceptedAtMs;
        MultiplayerProtocol.Hello hello;
        List<String> cosmeticExemptions = Collections.emptyList();
        String status = "";
        MultiplayerMessage lastState;
        String hulls = null;
        final ConnectionQuality quality = new ConnectionQuality();
        long lastPingSentMs = 0;
        long lastQualitySampleMs = 0;
        boolean greeted = false;
        boolean overflowHandshake = false;
        MultiplayerMessage deferredHello = null;
        long deferredHelloSinceMs = 0L;
        long credits = -1L;
        int ships = -1;
        int colonies = -1;
        String loc = "";
        /** Location id for which this peer has reported the current NPC snapshot + real rosters applied. */
        String npcReadyLoc = "";
        float x = 0f;
        float y = 0f;
        float fuelRatio = -1f;
        float supplyRatio = -1f;
        boolean distress = false;
        String riderOf = "";
        String riderShipId = "";
        boolean spectator = false;
        float supplies = -1f;
        float supplyDays = -1f;
        String nodeId = "";
        /** Host-assigned canonical unique name ("" until assigned on HELLO). */
        String assignedName = "";
        /** Validated profile portrait; empty for players who have not saved a profile. */
        String portraitPath = "";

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

    /** Host's active cosmeticMods list for debug bundles (host config on Host, HELLO_ACK list on Guest). */
    public synchronized Set<String> getDebugHostCosmeticMods() {
        if (state == State.OFF || isHostSide()) {
            return MultiplayerProtocol.normalizeCosmeticMods(MultiplayerConfig.get().cosmeticMods);
        }
        return partner == null
                ? Collections.<String>emptySet()
                : MultiplayerProtocol.normalizeCosmeticMods(partner.cosmeticMods);
    }

    /** Cosmetic mod exemptions currently in use for debug bundles (per greeted peer on Host, local diff on Guest). */
    public synchronized List<String> getDebugCosmeticExemptionsUsed() {
        if (state == State.OFF) return Collections.emptyList();
        if (isHostSide()) {
            List<String> out = new ArrayList<String>();
            for (PeerConn p : peers.values()) {
                if (p == null || !p.greeted || p.cosmeticExemptions == null || p.cosmeticExemptions.isEmpty()) continue;
                out.add(p.displayName() + ": " + join(p.cosmeticExemptions));
            }
            return Collections.unmodifiableList(out);
        }
        return guestCosmeticExemptions;
    }
    public String getPartnerStatus() { return partnerStatus; }
    public String getMyPeerId() { return isHostSide() ? HOST_PEER_ID : myPeerId; }

    /** True when this game currently holds NPC/world broadcast authority (Host normally, or designated peer during Host combat). */
    public boolean isWorldAuthority() {
        return SessionAuthorityPolicy.isWorldAuthority(isHostSide(), myPeerId, worldAuthorityPeerId);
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
        return isHostSide();
    }

    /** 0.7.3: True when this player holds authority for the region covering locId (star system or own hyperspace cluster). */
    public boolean isRegionAuthorityForLocation(String locId) {
        return regionAuthorityForLocation(regionSnapshot, getMyPeerId(), locId, isWorldAuthority());
    }

    /** Pure form of {@link #isRegionAuthorityForLocation(String)}. */
    public static boolean regionAuthorityForLocation(RegionAuthorityModel.Snapshot snap, String me, String locId,
                                                     boolean worldAuthority) {
        return SessionAuthorityPolicy.isRegionAuthorityForLocation(snap, me, locId, worldAuthority);
    }

    /** Pure: does locId name the location covered by region rs? */
    public static boolean locationMatchesRegion(String locId, RegionAuthorityModel.RegionState rs) {
        return SessionAuthorityPolicy.locationMatchesRegion(locId, rs);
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
                            p.nodeId, p.spectator));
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

    /** Returns the Host peer id this remote peer is riding in, or "" if flying their own fleet or spectating. */
    public synchronized String getPeerRiderOf(String peerId) {
        if (peerId == null || peerId.isEmpty()) return "";
        if (isHostSide()) {
            PeerConn p = peers.get(peerId);
            return p == null || p.spectator || p.riderOf == null ? "" : p.riderOf;
        }
        RemotePeer rp = joinerRemotePeers.get(peerId);
        return rp == null || rp.spectator || rp.riderOf == null ? "" : rp.riderOf;
    }

    /** 1.1.0: True when the local client is connected in Live Read-Only Spectator Mode (never true on Host). */
    public boolean isLocalSpectator() {
        if (isHostSide()) return false;
        try {
            return com.makethefuture.multiplayer.net.RiderProtocol.isSpectatorMode(MultiplayerConfig.get().guestStartChoice);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 1.1.0: True when the given peer id is a read-only Spectator peer. */
    public synchronized boolean isPeerSpectator(String peerId) {
        if (peerId == null || peerId.isEmpty() || HOST_PEER_ID.equals(peerId)) return false;
        if (isHostSide()) {
            PeerConn p = peers.get(peerId);
            return p != null && p.spectator;
        }
        if (myPeerId != null && myPeerId.equals(peerId)) return isLocalSpectator();
        RemotePeer rp = joinerRemotePeers.get(peerId);
        return rp != null && rp.spectator;
    }

    /** 1.1.0: Connected greeted Spectator peer IDs (Host side). */
    public synchronized java.util.Set<String> getActiveSpectatorPeerIds() {
        java.util.Set<String> out = new java.util.LinkedHashSet<String>();
        if (isHostSide()) {
            for (PeerConn p : peers.values()) {
                if (p != null && p.greeted && p.spectator && p.transport != null && p.transport.isOpen()) {
                    out.add(p.id);
                }
            }
        } else {
            for (RemotePeer rp : joinerRemotePeers.values()) {
                if (rp != null && rp.spectator) out.add(rp.id);
            }
        }
        return out;
    }

    /** 1.1.0: Guest switches into read-only Spectator mode (one-way downgrade for this connection). */
    public synchronized void enterLocalSpectatorMode() {
        if (isHostSide()) return;
        MultiplayerConfig.pinGuestStartChoice(com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_SPECTATOR, "", "");
        if (state == State.LINKED && hostLink != null && hostLink.isOpen()) {
            hostLink.send(new MultiplayerMessage(com.makethefuture.multiplayer.net.RiderProtocol.SPECTATOR_JOIN));
        }
    }

    /** 1.1.0: Host-side one-way transition of an authenticated guest into read-only Spectator mode. */
    void promotePeerToSpectatorLocked(PeerConn pc) {
        if (pc == null) return;
        pc.spectator = true;
        pc.riderOf = "";
        pc.riderShipId = "";
        pc.ships = 0;
        pc.credits = -1L;
        pc.colonies = -1;
        pc.hulls = null;
        peerHulls.remove(pc.id);
        syncCombatSpectatorsLocked();
        recomputeRegionsLocked(System.currentTimeMillis());
        broadcastRosterLocked();
        log.info("Multiplayer: peer " + pc.id + " (" + pc.displayName() + ") entered read-only Spectator mode");
    }

    private void syncCombatSpectatorsLocked() {
        try {
            LiveCombatController.get().setSpectatorPeerIds(getActiveSpectatorPeerIds());
        } catch (RuntimeException ignored) {}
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

    public List<MultiplayerMessage> drainSharedScreenMessages() {
        synchronized (sharedScreenQueue) { return drainList(sharedScreenQueue); }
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

    public boolean isPvpEnabled() { return MultiplayerConfig.DUELS_ALLOWED; }

    /** Host setting for this session: is Shared Radar allowed? */
    public boolean isSessionSharedRadar() {
        return isHostSide() ? MultiplayerConfig.get().hostSharedRadar : sessionSharedRadar;
    }

    /** Are planet surveys and system discoveries shared in this session? */
    public boolean isSessionSharedSurveys() {
        return MultiplayerConfig.SHARED_SURVEYS;
    }

    /** Are co-op battle bounties and salvage split evenly in this session? */
    public boolean isSessionLootSplit() {
        return MultiplayerConfig.SHARED_LOOT;
    }

    public List<MultiplayerMessage> drainRadarUpdates() {
        synchronized (radarQueue) { return drainList(radarQueue); }
    }

    public List<MultiplayerMessage> drainQolUpdates() {
        synchronized (qolQueue) { return drainList(qolQueue); }
    }

    public List<MultiplayerMessage> drainSharedLootUpdates() {
        synchronized (sharedLootQueue) { return drainList(sharedLootQueue); }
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
    /** Validated portrait for a player, or "" when that player has not saved a profile. */
    public synchronized String portraitForPeer(String peerId) {
        if (peerId == null) return "";
        if (peerId.equals(localPeerId())) {
            PlayerProfileConfig.Profile local = PlayerProfileConfig.get();
            return local == null ? "" : PlayerProfileConfig.safePortrait(local.portraitPath);
        }
        if (isHostSide()) {
            PeerConn p = peers.get(peerId);
            return p == null || !p.greeted ? "" : p.portraitPath;
        }
        PlayerProfileConfig.Profile p = joinerProfiles.get(peerId);
        return p == null ? "" : p.portraitPath;
    }

    /**
     * Profile identity is locked on session join/reconnect (main-menu-only editing).
     * Mid-session profile broadcasts are intentionally disabled.
     */
    public synchronized void publishLocalProfile() {
        if (isHosting() || isLinked()) {
            log.info("Multiplayer: ignoring mid-session publishLocalProfile (identity locks on session join)");
        }
    }

    /**
     * Security: reject and drop any mid-session PLAYER_PROFILE packet after a peer has joined.
     * Captain display name and portrait are exchanged strictly during the join/reconnect handshake.
     */
    void receiveProfileUpdateLocked(PeerConn from, MultiplayerMessage m) {
        String pid = from == null ? "unknown" : from.id;
        log.warn("Multiplayer: rejected mid-session PLAYER_PROFILE packet from peer " + pid + " (identity locked on join)");
    }

    String uniqueProfileNameLocked(PeerConn from, String requested) {
        java.util.Set<String> taken = new java.util.HashSet<String>();
        taken.add(localPlayerDisplayName().trim().toLowerCase(java.util.Locale.ROOT));
        for (PeerConn p : peers.values()) {
            if (p == from || !p.greeted) continue;
            taken.add(p.displayName().trim().toLowerCase(java.util.Locale.ROOT));
        }
        return PlayerProfileConfig.uniqueDisplayName(requested, taken);
    }

    public String getLobbyName() {
        if (sessionLobbyName != null && !sessionLobbyName.isEmpty()) return sessionLobbyName;
        String cfgName = MultiplayerConfig.get().lobbyName;
        return cfgName == null ? "" : cfgName.trim();
    }

    /** Neutral local player name: callsign if set, else the active Starsector captain name, else "Player". */
    public static String localPlayerDisplayName() {
        PlayerProfileConfig.Profile profile = PlayerProfileConfig.get();
        if (profile != null) {
            return PlayerProfileConfig.sanitizeDisplayName(profile.displayName, PlayerProfileConfig.localCaptainName(), null);
        }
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
    static void showCombatKickNotice(String reason) {
        try {
            if (Global.getCurrentState() != com.fs.starfarer.api.GameState.COMBAT) return;
            com.fs.starfarer.api.combat.CombatEngineAPI engine = Global.getCombatEngine();
            if (engine == null || engine.getCombatUI() == null) return;
            engine.getCombatUI().addMessage(0, com.fs.starfarer.api.util.Misc.getHighlightColor(), "Multiplayer: " + reason);
        } catch (RuntimeException ignored) {}
    }

    void notice(String text, int kind) {
        notices.add(new Notice(text, kind));
        log.info("Multiplayer: " + text);
    }

    // ------------------------------------------------------------------ control

    private volatile boolean inCampaignSession = false;
    private volatile boolean saveDownloadInProgress = false;

    public boolean wasInCampaignSession() { return inCampaignSession; }
    public void markInCampaignActive() { inCampaignSession = true; }
    public boolean isSaveDownloadInProgress() { return saveDownloadInProgress; }
    public void setSaveDownloadInProgress(boolean inProgress) { saveDownloadInProgress = inProgress; }

    /**
     * Rider recovery: the Host is gone and this player continues alone. Stops retrying the old Host so
     * a later Host restart cannot silently pull the player back into riding.
     */
    public synchronized void stopReconnectingAfterHostLoss() {
        explicitJoinPending = false;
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
        try {
            com.fs.starfarer.api.campaign.SectorAPI sec = null;
            try { sec = com.fs.starfarer.api.Global.getSector(); } catch (RuntimeException ignored) {}
            RollingExitBackupController.get().triggerOnGracefulExitIfNeeded(sec);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: graceful exit backup error: " + e);
        }
        inCampaignSession = false;
        explicitJoinPending = false;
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
        if (!isHostSide()) MultiplayerConfig.restoreGuestStartChoice();
        if (explicitJoinPending) {
            explicitJoinPending = false;
            autoConnectChecked = true;
            if (!before.equals(settingsFingerprint(cfg))) restart();
            wanted = true;
            nextRetryMs = 0L;
            return;
        }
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
        applyMenuConnection(false);
    }

    /** An explicit Lobby Browser join connects for this session without changing the auto-connect setting. */
    public void onLobbyJoin() {
        explicitJoinPending = true;
        autoConnectChecked = true;
        applyMenuConnection(true);
    }

    private boolean explicitJoinPending = false;

    private void applyMenuConnection(boolean explicitJoin) {
        clearHostSessionGuardForManualJoin();
        MultiplayerConfig cfg = MultiplayerConfig.get();
        if (explicitJoin || cfg.autoConnect) wanted = true;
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

    void addChatLine(String line) {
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
        return kickPeer(peerId, blockRejoin, "");
    }

    /**
     * Formats the direct notification sent to a kicked player, naming both the host role and display name
     * (without duplicating generic fallbacks such as "the Host").
     */
    public static String formatKickNotification(String hostName, boolean blockRejoin, String cleanReason) {
        String trimmed = hostName == null ? "" : hostName.trim();
        boolean generic = trimmed.isEmpty()
                || "the host".equalsIgnoreCase(trimmed)
                || "host".equalsIgnoreCase(trimmed);
        String byClause = generic ? "the host" : ("the host (" + trimmed + ")");
        String suffix = blockRejoin ? " and blocked from rejoining this session." : ".";
        String reasonPart = (cleanReason == null || cleanReason.trim().isEmpty())
                ? ""
                : (" Reason: " + cleanReason.trim());
        return "You were removed from the game by " + byClause + suffix + reasonPart;
    }

    /**
     * M4.5: Host-only kick with optional session-scoped rejoin block and optional short reason (max 60 chars).
     */
    public synchronized boolean kickPeer(String peerId, boolean blockRejoin, String reason) {
        if (!isHostSide() || peerId == null || peerId.trim().isEmpty() || HOST_PEER_ID.equals(peerId)) {
            return false;
        }
        PeerConn target = peers.get(peerId);
        if (target == null) return false;
        String targetName = target.displayName();
        String hostName = localPlayerDisplayName();
        String nid = target.nodeId == null ? "" : target.nodeId.trim();
        String cleanReason = MultiplayerMetadata.sanitizeReason(reason);
        if (blockRejoin) {
            MultiplayerMetadata.BlockedMeta meta = new MultiplayerMetadata.BlockedMeta(
                    targetName, target.portraitPath, System.currentTimeMillis(), cleanReason);
            if (!nid.isEmpty()) {
                blockedNodeIds.add(nid);
                blockedEntries.put(BLOCK_KEY_NODE + nid, meta);
                MultiplayerHelperClient.blockNodeAsync(nid, meta);
            } else if (!targetName.isEmpty()) {
                String lower = targetName.toLowerCase(java.util.Locale.ROOT);
                blockedNames.add(lower);
                blockedEntries.put(BLOCK_KEY_NAME + lower, meta);
            }
        }
        String directReason = formatKickNotification(hostName, blockRejoin, cleanReason);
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

    boolean isBlockedIdentityLocked(String nodeId, String callsign) {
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
        explicitJoinPending = false;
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
            if (p.greeted && !p.spectator && p.transport != null && p.transport.isOpen()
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
            boolean hostNpcReady = NpcMirrorController.get().isLocationNpcReady(localLocationId)
                    || isHostInitialAuthorityForLocked(localLocationId);
            nodes.add(new RegionAuthorityModel.PlayerNode(
                    HOST_PEER_ID, localPlayerDisplayName(), localLocationId, localX, localY,
                    effBlocked, entered, false, false, hostNpcReady));
        }
        // All greeted remote peers (Spectators never hold region/world authority)
        for (PeerConn p : peers.values()) {
            if (!p.greeted || p.spectator || p.transport == null || !p.transport.isOpen()) continue;
            if (p.loc == null || p.loc.isEmpty()) continue;
            long entered = recordRegionEntryLocked(p.id, p.loc, now);
            boolean rawBlocked = LocalFleetState.isBlockingStatus(p.status);
            boolean transientPause = rawBlocked && LocalFleetState.PAUSED.equalsIgnoreCase(p.status);
            boolean effBlocked = blockingDebouncer.update(p.id, rawBlocked, transientPause, now);
            boolean peerNpcReady = p.loc.equals(p.npcReadyLoc);
            nodes.add(new RegionAuthorityModel.PlayerNode(
                    p.id, p.displayName(), p.loc, p.x, p.y,
                    effBlocked, entered,
                    com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(p.riderOf),
                    false, peerNpcReady));
        }
        if (nodes.isEmpty()) return;
        RegionAuthorityModel.Snapshot prevSnap = regionSnapshot;
        RegionAuthorityModel.Snapshot snap = regionModel.recompute(nodes);
        regionSnapshot = snap;
        logDeferredRegionHandoffsLocked(nodes, snap);
        // 0.7.4: Derive worldAuthorityPeerId strictly from REGION_TABLE (eliminates split-brain).
        worldAuthorityPeerId = snap.worldAuthorityPeerId;
        worldAuthorityName = HOST_PEER_ID.equals(worldAuthorityPeerId)
                ? localPlayerDisplayName()
                : (peers.get(worldAuthorityPeerId) != null ? peers.get(worldAuthorityPeerId).displayName() : worldAuthorityPeerId);
        String regKey = RegionAuthorityModel.encodeRegions(snap);
        String key = snap.worldAuthorityPeerId + "#" + regKey;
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

    private boolean isHostInitialAuthorityForLocked(String locId) {
        if (locId == null || locId.isEmpty()) return true;
        RegionAuthorityModel.Snapshot snap = regionSnapshot;
        if (snap == null || snap.regions.isEmpty()) return true;
        if (RegionAuthorityModel.HYPERSPACE_LOC.equals(locId)) {
            RegionAuthorityModel.RegionState mine = snap.regionOfPeer(HOST_PEER_ID);
            return mine == null || HOST_PEER_ID.equals(mine.authorityPeerId);
        }
        RegionAuthorityModel.RegionState rs = snap.regionForSystem(locId);
        return rs == null || HOST_PEER_ID.equals(rs.authorityPeerId);
    }

    private void logDeferredRegionHandoffsLocked(List<RegionAuthorityModel.PlayerNode> nodes,
                                                 RegionAuthorityModel.Snapshot snap) {
        if (snap == null || nodes == null) return;
        Map<String, RegionAuthorityModel.PlayerNode> byPeer = new LinkedHashMap<String, RegionAuthorityModel.PlayerNode>();
        for (RegionAuthorityModel.PlayerNode n : nodes) byPeer.put(n.peerId, n);
        lastAuthorityHoldLog.keySet().retainAll(snap.regions.keySet());
        for (RegionAuthorityModel.RegionState rs : snap.regions.values()) {
            RegionAuthorityModel.PlayerNode auth = byPeer.get(rs.authorityPeerId);
            if (auth == null || !auth.blocked) {
                lastAuthorityHoldLog.remove(rs.regionId);
                continue;
            }
            StringBuilder unready = new StringBuilder();
            for (String m : rs.members) {
                if (m.equals(rs.authorityPeerId)) continue;
                RegionAuthorityModel.PlayerNode pn = byPeer.get(m);
                if (pn != null && !pn.rider && !pn.spectator && !pn.blocked && !pn.npcReady) {
                    if (unready.length() > 0) unready.append(',');
                    unready.append(pn.peerId);
                }
            }
            if (unready.length() > 0) {
                String key = rs.authorityPeerId + "|" + unready.toString();
                if (!key.equals(lastAuthorityHoldLog.get(rs.regionId))) {
                    lastAuthorityHoldLog.put(rs.regionId, key);
                    log.info("Multiplayer: region authority held on " + rs.authorityPeerId
                            + " for " + rs.regionId + " (waiting for NPC sync+rosters on " + unready + ")");
                }
            } else {
                lastAuthorityHoldLog.remove(rs.regionId);
            }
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
    boolean isPeerAuthorizedForRegionMessage(String peerId, MultiplayerMessage m) {
        return SessionAuthorityPolicy.isPeerAuthorizedForRegionMessage(peerId, m, regionSnapshot, worldAuthorityPeerId);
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
            server.setPendingHandshakesEnabled(true);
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
        sessionSharedRadar = cfg.hostSharedRadar;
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
        // Free slots whose sockets have already closed before handling new handshakes.
        boolean closedBeforeAccept = false;
        for (PeerConn p : new ArrayList<PeerConn>(peers.values())) {
            if (p.transport == null || !p.transport.isOpen()) {
                // Preserve queued messages (such as BYE) from a peer that closed after sending them.
                if (p.transport != null) {
                    MultiplayerMessage queued;
                    while (peers.get(p.id) == p && (queued = p.transport.poll()) != null) {
                        handleHostMessage(p, queued, now);
                    }
                }
                if (peers.get(p.id) == p) removeHostPeerLocked(p.id, "disconnected");
                closedBeforeAccept = true;
            }
        }
        if (closedBeforeAccept) lastRosterBroadcastMs = 0L;

        // Accept ALL incoming connections through one identical path.
        MultiplayerTransport incoming;
        while ((incoming = server.pollAccepted()) != null) {
            incoming.setAutoReplyPing(true);
            String pid = "peer_" + (++peerSeq);
            PeerConn pc = new PeerConn(pid, incoming, now);
            pc.overflowHandshake = server.isOverflowPeer(incoming);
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
            if (!p.greeted && now - p.acceptedAtMs > (p.overflowHandshake ? OVERFLOW_GREETING_TIMEOUT_MS : GREETING_TIMEOUT_MS)) {
                if (p.overflowHandshake) {
                    p.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", "full"));
                } else {
                    p.transport.send(new MultiplayerMessage(MultiplayerProtocol.BYE).put("reason", "no answer"));
                }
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

        // Retry deferred handshakes after all other peers' messages and disconnects have been processed.
        for (PeerConn p : new ArrayList<PeerConn>(peers.values())) {
            if (p.deferredHello == null || peers.get(p.id) != p) continue;
            if (p.transport == null || !p.transport.isOpen()) continue;
            MultiplayerMessage hello = p.deferredHello;
            if (handleHostMessage(p, hello, now)) rosterDirty = true;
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
                modSyncQueue.clear();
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
        return messageRouter.handleHostMessage(from, m, now);
    }

    /** 1.1.0 security (CRITICAL #2): True for Rider/SharedFleet packets that ONLY the Host may send. */
    public static boolean isHostOnlyRiderMessage(String type) {
        return SessionAuthorityPolicy.isHostOnlyRiderMessage(type);
    }

    /** 1.1.0 security (HIGH #8): True for authoritative world-snapshot packets that non-authority guests may not inject. */
    public static boolean isHostOnlyCampaignMessage(String type) {
        return SessionAuthorityPolicy.isHostOnlyCampaignMessage(type);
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

    void routeTargetedOrLocal(PeerConn from, MultiplayerMessage m, List<MultiplayerMessage> localQueue, int maxSize) {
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
    String assignCanonicalNameLocked(PeerConn from, String requested) {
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
    volatile String myCanonicalName = "";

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

    void onHostPeerLinked(PeerConn pc, MultiplayerProtocol.Hello h) {
        pc.spectator = h != null && h.spectator;
        pc.riderOf = pc.spectator ? "" : (h != null && h.riderOf != null ? h.riderOf.trim() : "");
        pc.riderShipId = pc.spectator ? "" : (h != null && h.riderShipId != null ? h.riderShipId.trim() : "");
        if (pc.spectator) {
            pc.ships = 0;
            pc.credits = -1L;
            pc.colonies = -1;
        }
        syncCombatSpectatorsLocked();
        sessionSharedRadar = MultiplayerConfig.get().hostSharedRadar;
        sessionLobbyName = MultiplayerConfig.get().lobbyName == null ? "" : MultiplayerConfig.get().lobbyName.trim();
        newPeerJoined = true;
        lastSentHulls = null; // trigger re-sending Host's fleet roster to the new peer
        setState(State.LINKED);
        WorldDriftChecksumController.get().noteGraceWindow("peer-joined");

        String who = pc.displayName();
        String joinText = pc.spectator ? (who + " joined as a spectator (read-only).") : (who + " joined the game.");
        notice("Player Connected: " + joinText, 1);
        addSystemChatLine(joinText);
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
        try {
            MultiplayerMessage initialClock = OrbitAndClockSyncController.currentClockMessage(Global.getSector(), true);
            if (initialClock != null && pc.transport != null && pc.transport.isOpen()) {
                pc.transport.send(initialClock);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not send initial campaign clock to " + pc.id, e);
        }
        broadcastRosterLocked();
    }

    void removeHostPeerLocked(String peerId, String reason) {
        PeerConn removed = peers.remove(peerId);
        if (removed == null) return;
        if (removed.greeted && !removed.spectator && com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(removed.riderOf)) {
            synchronized (disconnectedRiders) {
                disconnectedRiders.add(new DisconnectedRider(removed.id, removed.displayName(), removed.riderShipId, removed.nodeId));
            }
        }
        syncCombatSpectatorsLocked();
        peerHulls.remove(peerId);
        blockingDebouncer.remove(peerId);
        com.makethefuture.multiplayer.api.MultiplayerSyncAPI.onPeerDisconnected(peerId);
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
        // 1.1.0 (M5.2): Notify live combat controller so a battle-leader disconnect triggers deterministic handoff.
        try {
            java.util.Set<String> activeRiders = new java.util.HashSet<String>();
            for (PeerConn p : peers.values()) {
                if (p != null && p.greeted && com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(p.riderOf)) {
                    activeRiders.add(p.id);
                }
            }
            LiveCombatController lcc = LiveCombatController.get();
            lcc.setRiderPeerIds(activeRiders);
            lcc.onPeerDisconnected(peerId, new LiveCombatController.Sender() {
                @Override public void send(MultiplayerMessage m) {
                    if (m == null) return;
                    m.put("from", HOST_PEER_ID);
                    broadcast(m, null);
                }
            }, System.currentTimeMillis());
        } catch (RuntimeException ignored) {}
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
            ps.spectator = p.spectator;
            ps.riderOf = p.spectator ? "" : p.riderOf;
            ps.riderShipId = p.spectator ? "" : p.riderShipId;
            if (p.spectator) {
                ps.ships = 0;
                ps.credits = -1L;
                ps.colonies = -1;
            }
            list.add(ps);
        }

        String authId = getWorldAuthorityPeerId();
        String authName = getWorldAuthorityName();
        MultiplayerConfig hostCfg = MultiplayerConfig.get();
        for (PeerConn p : peers.values()) {
            if (!p.greeted || p.transport == null || !p.transport.isOpen()) continue;
            MultiplayerMessage rm = MultiplayerProtocol.rosterMessage(p.id, authId, authName, list);
            addProfilesToRosterLocked(rm);
            rm.put("yourName", p.displayName());
            rm.put(com.makethefuture.multiplayer.net.SharedRadarProtocol.SESSION_KEY, hostCfg.hostSharedRadar);
            rm.put(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.KEY_SHARED_SURVEYS, hostCfg.hostSharedSurveys);
            rm.put(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.KEY_LOOT_SPLIT, hostCfg.hostLootSplit);
            p.transport.send(rm);
        }
    }

    private void addProfilesToRosterLocked(MultiplayerMessage rm) {
        int count = 0;
        PlayerProfileConfig.Profile local = PlayerProfileConfig.get();
        if (local != null) {
            putRosterProfile(rm, count++, HOST_PEER_ID, localPlayerDisplayName(), local.portraitPath);
        }
        for (PeerConn p : peers.values()) {
            if (count >= 32) break;
            if (!p.greeted || p.transport == null || !p.transport.isOpen() || p.portraitPath.isEmpty()) continue;
            putRosterProfile(rm, count++, p.id, p.displayName(), p.portraitPath);
        }
        if (count > 0) rm.put("profile.count", count);
    }

    private static void putRosterProfile(MultiplayerMessage rm, int i, String id, String name, String portrait) {
        String k = "profile." + i + ".";
        rm.put(k + "id", id);
        rm.put(k + "displayName", PlayerProfileConfig.sanitizeDisplayName(name, null, id));
        rm.put(k + "portraitPath", PlayerProfileConfig.safePortrait(portrait));
    }

    /**
     * Guest: validates every profile in a Host roster and applies it to that roster before display.
     * Security: once a peer's identity is established on join, mid-session ROSTER packets from a
     * malicious Host cannot alter that peer's display name or portrait until disconnect/reconnect.
     */
    void receiveRosterProfilesLocked(MultiplayerMessage m, List<MultiplayerProtocol.PeerSummary> entries) {
        java.util.Set<String> rosterIds = new java.util.HashSet<String>();
        for (MultiplayerProtocol.PeerSummary e : entries) if (e.id != null) rosterIds.add(e.id);
        // Prune peers who have left the session so a future reconnect can establish a fresh identity.
        joinerProfiles.keySet().retainAll(rosterIds);

        int count = m.getInt("profile.count", 0);
        if (count < 0) count = 0;
        count = Math.min(count, 32);
        java.util.Set<String> seenInPacket = new java.util.HashSet<String>();
        for (int i = 0; i < count; i++) {
            String k = "profile." + i + ".";
            String id = m.get(k + "id", "");
            if (id.isEmpty() || !rosterIds.contains(id) || !seenInPacket.add(id)) continue;
            PlayerProfileConfig.Profile incoming = new PlayerProfileConfig.Profile(
                    PlayerProfileConfig.sanitizeDisplayName(m.get(k + "displayName", ""), null, id),
                    PlayerProfileConfig.safePortrait(m.get(k + "portraitPath", "")));
            if (id.equals(myPeerId)) {
                if (myCanonicalName == null || myCanonicalName.isEmpty()) {
                    myCanonicalName = incoming.displayName;
                }
                for (MultiplayerProtocol.PeerSummary e : entries) {
                    if (id.equals(e.id)) e.name = myCanonicalName;
                }
            } else {
                PlayerProfileConfig.Profile existing = joinerProfiles.get(id);
                PlayerProfileConfig.Profile effective = existing != null ? existing : incoming;
                if (existing == null) {
                    joinerProfiles.put(id, effective);
                }
                for (MultiplayerProtocol.PeerSummary e : entries) {
                    if (id.equals(e.id)) e.name = effective.displayName;
                }
            }
        }
        // Ensure already-locked peers retain their canonical display name even if omitted from profile.count.
        for (MultiplayerProtocol.PeerSummary e : entries) {
            if (e.id == null) continue;
            if (e.id.equals(myPeerId) && myCanonicalName != null && !myCanonicalName.isEmpty()) {
                e.name = myCanonicalName;
            } else {
                PlayerProfileConfig.Profile locked = joinerProfiles.get(e.id);
                if (locked != null) e.name = locked.displayName;
            }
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
        messageRouter.handleJoinerMessage(m, now);
    }

    /** Guest side: after HELLO_ACK, a rider guest asks the Host for the status of its remembered ship. */
    void sendRiderRejoinCheckLocked() {
        riderRejoinStatus = new com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus();
        riderRejoinChoice = "";
        if (isHostSide() || isLocalSpectator() || hostLink == null || !hostLink.isOpen()) return;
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
        if (!isHostSide() && isLocalSpectator()) return;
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

    void applyRosterOnJoinerLocked(List<MultiplayerProtocol.PeerSummary> entries) {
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
                    ps.fuelRatio, ps.supplyRatio, ps.distress, ps.riderOf, ps.riderShipId, ps.supplies, ps.supplyDays,
                    "", ps.spectator));
        }
        joinerRemotePeers.clear();
        joinerRemotePeers.putAll(next);
    }

    void onJoinerLinkLost(long now, String reason) {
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

    void checkPeerCompatibility(String peerName, MultiplayerProtocol.Hello h) {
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
        Set<String> activeCosmetic = isHostSide()
                ? MultiplayerProtocol.normalizeCosmeticMods(MultiplayerConfig.get().cosmeticMods)
                : MultiplayerProtocol.normalizeCosmeticMods(h.cosmeticMods);
        modDiff = MultiplayerProtocol.compareMods(localModList(), h.mods, activeCosmetic);
        if (!isHostSide()) {
            List<String> ex = MultiplayerProtocol.exemptedModDifferences(h.mods, localModList(), activeCosmetic);
            guestCosmeticExemptions = ex.isEmpty()
                    ? Collections.<String>emptyList()
                    : Collections.unmodifiableList(new ArrayList<String>(ex));
        }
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

    static void enqueueBounded(List<MultiplayerMessage> q, MultiplayerMessage m, int max) {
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
    synchronized void broadcast(MultiplayerMessage m, String exceptPeerId) {
        if (m == null) return;
        if (SessionAuthorityPolicy.isSpectatorMutationBlocked(!isHostSide() && isLocalSpectator(), m.type)) return;
        CrashForensicsRecorder.get().recordPacket("OUT", isHostSide() ? "broadcast" : HOST_PEER_ID, m);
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
        if (SessionAuthorityPolicy.isSpectatorMutationBlocked(!isHostSide() && isLocalSpectator(), m.type)) return;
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
        if (SessionAuthorityPolicy.isSpectatorMutationBlocked(!isHostSide() && isLocalSpectator(), m.type)) return;
        if (targetPeerId == null || targetPeerId.isEmpty()) {
            broadcast(m, null);
            return;
        }
        CrashForensicsRecorder.get().recordPacket("OUT", targetPeerId, m);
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
        if (!isHostSide() && isLocalSpectator()) return;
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
            CrashForensicsRecorder.get().recordFleetSnapshot(
                    localLocationId,
                    m.getBool("paused", false),
                    localX, localY,
                    m.getFloat("vx", 0f), m.getFloat("vy", 0f),
                    localShips);
        }
        send(m);
    }

    /** Sends FLEET_ROSTER whenever our ship list changes or a new peer joins. */
    public void sendFleetRosterIfChanged(String hulls) {
        if (!isLinked() || hulls == null) return;
        if (hulls.equals(lastSentHulls)) return;
        lastSentHulls = hulls;
        if (!isHostSide() && isLocalSpectator()) return;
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

    void clearRoster() {
        partnerHulls = null;
        partnerHullsChanged = false;
        lastSentHulls = null;
        peerHulls.clear();
        joinerRemotePeers.clear();
        joinerProfiles.clear();
        riderRejoinStatus = new com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus();
        riderRejoinChoice = "";
        myCanonicalName = "";
        worldAuthorityPeerId = HOST_PEER_ID;
        worldAuthorityName = "";
        hostBlocking = false;
        regionModel.reset();
        lastAuthorityHoldLog.clear();
        regionSnapshot = null;
        lastRegionTableKey = "";
        lastRegionAuthKey = "";
        peerLastLoc.clear();
        peerLocEnteredAt.clear();
    }

    // ------------------------------------------------------------------ drains

    public List<MultiplayerMessage> drainTradeUpdates() { return drainList(tradeQueue); }
    public List<MultiplayerMessage> drainLiveCombatUpdates() { return drainList(liveCombatQueue); }
    public List<MultiplayerMessage> drainModSyncUpdates() { return drainList(modSyncQueue); }

    public synchronized boolean hasConnectedPeer(String peerId) {
        if (peerId == null || peerId.isEmpty()) return false;
        PeerConn pc = peers.get(peerId);
        return pc != null && pc.greeted && pc.transport != null && pc.transport.isOpen();
    }

    public synchronized boolean sendModSyncToPeer(String peerId, MultiplayerMessage m, String channel, int version) {
        if (peerId == null || peerId.isEmpty() || m == null) return false;
        if (!com.makethefuture.multiplayer.api.MultiplayerSyncAPI.isPeerOptedIn(peerId, channel, version)) return false;
        PeerConn pc = peers.get(peerId);
        if (pc == null || !pc.greeted || pc.transport == null || !pc.transport.isOpen()) return false;
        pc.transport.send(m);
        return true;
    }

    public synchronized void broadcastModSync(MultiplayerMessage m, String excludePeerId, String channel, int version) {
        if (m == null) return;
        for (PeerConn pc : peers.values()) {
            if (pc == null || !pc.greeted || pc.transport == null || !pc.transport.isOpen()) continue;
            if (excludePeerId != null && excludePeerId.equals(pc.id)) continue;
            if (!com.makethefuture.multiplayer.api.MultiplayerSyncAPI.isPeerOptedIn(pc.id, channel, version)) continue;
            pc.transport.send(m);
        }
    }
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
        synchronized (sharedLootQueue) { sharedLootQueue.clear(); }
        synchronized (riderQueue) { riderQueue.clear(); }
        synchronized (sharedScreenQueue) { sharedScreenQueue.clear(); }
    }

    // ------------------------------------------------------------------ helpers

    MultiplayerMessage buildHello(String type) {
        MultiplayerConfig cfg = MultiplayerConfig.get();
        MultiplayerProtocol.Hello h = new MultiplayerProtocol.Hello();
        h.protocol = MultiplayerProtocol.PROTOCOL_VERSION;
        h.modVersion = MultiplayerModPlugin.MOD_VERSION;
        h.gameVersion = Global.getSettings().getGameVersion();
        h.callsign = localPlayerDisplayName();
        PlayerProfileConfig.Profile localProfile = PlayerProfileConfig.get();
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
        if (isHostSide()) {
            h.sessionId = hostSessionId;
            h.cosmeticMods = MultiplayerProtocol.normalizeCosmeticMods(cfg.cosmeticMods);
        }
        if (!isHostSide() && com.makethefuture.multiplayer.net.RiderProtocol.isSpectatorMode(cfg.guestStartChoice)) {
            h.spectator = true;
            h.riderOf = "";
            h.riderShipId = "";
        } else if (!isHostSide() && com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equalsIgnoreCase(cfg.guestStartChoice)) {
            h.riderOf = HOST_PEER_ID;
            String assigned = RiderFleetController.get().getLocalRiderShipId();
            h.riderShipId = !assigned.isEmpty() ? assigned : (cfg.guestRiderShip == null ? "" : cfg.guestRiderShip.trim());
        }
        MultiplayerMessage helloMessage = h.toMessage(type);
        if (localProfile != null) {
            helloMessage.put("displayName", h.callsign);
            helloMessage.put("portraitPath", PlayerProfileConfig.safePortrait(localProfile.portraitPath));
        }
        return helloMessage;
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

    /** Resolves a human-readable mod display name (ModSpecAPI.getName()) for a mod ID, or empty string if unknown. */
    public static String localModDisplayName(String modId) {
        if (modId == null || modId.trim().isEmpty()) return "";
        String want = modId.trim();
        try {
            if (Global.getSettings() == null || Global.getSettings().getModManager() == null) return "";
            ModSpecAPI direct = Global.getSettings().getModManager().getModSpec(want);
            if (direct != null && direct.getName() != null && !direct.getName().trim().isEmpty()) {
                return direct.getName().trim();
            }
            for (ModSpecAPI m : Global.getSettings().getModManager().getAvailableModsCopy()) {
                if (m != null && m.getId() != null && m.getId().trim().equalsIgnoreCase(want)
                        && m.getName() != null && !m.getName().trim().isEmpty()) {
                    return m.getName().trim();
                }
            }
        } catch (RuntimeException ignored) {}
        return "";
    }

    synchronized void shutdownAll(String byeReason) {
        guestCosmeticExemptions = Collections.emptyList();
        ControllerLifecycle.onSessionDisconnect();
        if (state == State.LINKED) linkEndSerial++;
        tradeQueue.clear();
        liveCombatQueue.clear();
        modSyncQueue.clear();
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

    void setState(State s) {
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

    void logSessionHeader(String role, String peerId) {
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

    boolean logRegionAuthorityChanges(RegionAuthorityModel.Snapshot prev, RegionAuthorityModel.Snapshot next) {
        if (next == null) return false;
        boolean changed = false;
        try {
            if (prev != null && prev.worldAuthorityPeerId != null
                    && !prev.worldAuthorityPeerId.equals(next.worldAuthorityPeerId)) {
                log.info(formatAuthorityHandoff("world", "world", worldAuthSerial,
                        prev.worldAuthorityPeerId, next.worldAuthorityPeerId));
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
