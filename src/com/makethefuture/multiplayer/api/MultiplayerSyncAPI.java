package com.makethefuture.multiplayer.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.makethefuture.multiplayer.LiveCombatController;
import com.makethefuture.multiplayer.MultiplayerSession;
import com.makethefuture.multiplayer.net.ModSyncProtocol;
import com.makethefuture.multiplayer.net.ModSyncProtocol.DecodedPacket;
import com.makethefuture.multiplayer.net.ModSyncProtocol.Route;
import com.makethefuture.multiplayer.net.MultiplayerMessage;

/**
 * Opt-in v1 modder synchronization API for Starsector Multiplayer.
 *
 * Disabled by default; enabled only when both Host and peer opt in and negotiate matching
 * namespaced channel IDs + versions after authentication. Isolated from combat queues and
 * strictly rate-limited per peer and globally.
 */
public final class MultiplayerSyncAPI {
    public static final int API_VERSION = ModSyncProtocol.API_VERSION;
    public static final int MAX_PAYLOAD_BYTES = ModSyncProtocol.MAX_PAYLOAD_BYTES;
    public static final int MAX_CHANNELS_PER_MOD = ModSyncProtocol.MAX_CHANNELS_PER_MOD;
    public static final int MAX_TOTAL_CHANNELS = ModSyncProtocol.MAX_TOTAL_CHANNELS;
    public static final int MAX_DISPATCH_QUEUE = 256;

    // Rate-limit constants
    public static final double PEER_MSG_PER_SEC = 20.0;
    public static final double PEER_MSG_BURST = 40.0;
    public static final double PEER_BYTES_PER_SEC = 32.0 * 1024.0;
    public static final double PEER_BYTES_BURST = 64.0 * 1024.0;
    public static final double GLOBAL_BYTES_PER_SEC = 128.0 * 1024.0;
    public static final double GLOBAL_BYTES_BURST = 128.0 * 1024.0;

    private static final Logger log = Global.getLogger(MultiplayerSyncAPI.class);

    public interface EnabledModChecker {
        boolean isModEnabled(String modId);
    }

    public interface MessageListener {
        void onMessage(IncomingMessage message);
    }

    public interface TransportHook {
        boolean isLinked();
        boolean isHost();
        String getLocalPeerId();
        boolean isKnownPeer(String peerId);
        void sendToHost(MultiplayerMessage m);
        void sendToPeer(String peerId, MultiplayerMessage m);
        void broadcastToPeers(MultiplayerMessage m, String excludePeerId);
    }

    public static final class IncomingMessage {
        public final String channel;
        public final int version;
        public final Route route;
        public final String fromPeerId;
        public final String battleId;
        public final long epoch;
        private final byte[] payload;

        public IncomingMessage(String channel, int version, Route route, String fromPeerId,
                               String battleId, long epoch, byte[] payload) {
            this.channel = channel;
            this.version = version;
            this.route = route;
            this.fromPeerId = fromPeerId == null ? "" : fromPeerId;
            this.battleId = battleId == null ? "" : battleId;
            this.epoch = epoch;
            this.payload = payload == null ? new byte[0] : payload.clone();
        }

        public byte[] getPayload() {
            return payload.clone();
        }
    }

    public static final class ChannelSpec {
        public final String channel;
        public final String namespace;
        public final int version;
        public final int maxPayloadBytes;
        public final MessageListener listener;

        ChannelSpec(String channel, String namespace, int version, int maxPayloadBytes, MessageListener listener) {
            this.channel = channel;
            this.namespace = namespace;
            this.version = version;
            this.maxPayloadBytes = maxPayloadBytes;
            this.listener = listener;
        }
    }

    private static final class TokenBucket {
        double tokens;
        final double capacity;
        final double refillPerSec;
        long lastRefillMs;

        TokenBucket(double capacity, double refillPerSec, long nowMs) {
            this.capacity = capacity;
            this.tokens = capacity;
            this.refillPerSec = refillPerSec;
            this.lastRefillMs = nowMs;
        }

        boolean tryConsume(double amount, long nowMs) {
            if (nowMs > lastRefillMs) {
                double elapsedSec = (nowMs - lastRefillMs) / 1000.0;
                tokens = Math.min(capacity, tokens + elapsedSec * refillPerSec);
                lastRefillMs = nowMs;
            }
            if (tokens + 1e-9 < amount) return false;
            tokens = Math.max(0.0, tokens - amount);
            return true;
        }
    }

    private static final class PeerRateState {
        final TokenBucket msgBucket;
        final TokenBucket byteBucket;

        PeerRateState(long nowMs) {
            this.msgBucket = new TokenBucket(PEER_MSG_BURST, PEER_MSG_PER_SEC, nowMs);
            this.byteBucket = new TokenBucket(PEER_BYTES_BURST, PEER_BYTES_PER_SEC, nowMs);
        }
    }

    private static final Object LOCK = new Object();
    private static volatile boolean enabled = false;
    private static volatile EnabledModChecker modChecker = defaultModChecker();
    private static volatile TransportHook transportHook = null;

    private static final Map<String, ChannelSpec> channels = new LinkedHashMap<String, ChannelSpec>();
    private static final Map<String, Integer> channelsPerMod = new HashMap<String, Integer>();
    private static final Map<String, Map<String, Integer>> peerNegotiatedChannels = new HashMap<String, Map<String, Integer>>();
    private static final Map<String, PeerRateState> peerRateStates = new HashMap<String, PeerRateState>();
    private static TokenBucket globalByteBucket = new TokenBucket(GLOBAL_BYTES_BURST, GLOBAL_BYTES_PER_SEC, 0L);
    private static final List<IncomingMessage> dispatchQueue = new ArrayList<IncomingMessage>();

    private MultiplayerSyncAPI() {}

    private static EnabledModChecker defaultModChecker() {
        return new EnabledModChecker() {
            @Override public boolean isModEnabled(String modId) {
                if (modId == null || modId.isEmpty()) return false;
                try {
                    return Global.getSettings() != null
                            && Global.getSettings().getModManager() != null
                            && Global.getSettings().getModManager().isModEnabled(modId);
                } catch (RuntimeException e) {
                    return false;
                }
            }
        };
    }

    /** Returns true when opt-in modder sync is enabled locally (false by default). */
    public static boolean isEnabled() {
        return enabled;
    }

    /** Enables or disables the opt-in modder sync API. Disabled by default. */
    public static void setEnabled(boolean optIn) {
        synchronized (LOCK) {
            enabled = optIn;
            if (!optIn) {
                peerNegotiatedChannels.clear();
                dispatchQueue.clear();
            }
        }
    }

    /** Injectable enabled-mod checker for unit tests. Pass null to restore default Starsector ModManager check. */
    public static void setEnabledModCheckerForTests(EnabledModChecker checker) {
        modChecker = checker == null ? defaultModChecker() : checker;
    }

    /** Injectable transport hook for unit tests. Pass null to use live MultiplayerSession. */
    public static void setTransportHookForTests(TransportHook hook) {
        transportHook = hook;
    }

    /**
     * Registers a namespaced mod sync channel.
     * Enforces regex, reserved namespaces, enabled mod ID match, no duplicates, 16/mod cap, 64 total cap,
     * version >= 1, and payload cap in [1..8192].
     */
    public static boolean registerChannel(String channel, int version, int maxPayloadBytes, MessageListener listener) {
        if (listener == null || version < 1 || maxPayloadBytes < 1 || maxPayloadBytes > MAX_PAYLOAD_BYTES) {
            return false;
        }
        if (!ModSyncProtocol.isValidChannelName(channel)) return false;
        String ns = ModSyncProtocol.namespaceOf(channel);
        if (ModSyncProtocol.isReservedNamespace(ns)) return false;
        EnabledModChecker checker = modChecker;
        if (checker == null || !checker.isModEnabled(ns)) return false;

        synchronized (LOCK) {
            if (channels.containsKey(channel)) return false;
            if (channels.size() >= MAX_TOTAL_CHANNELS) return false;
            int modCount = channelsPerMod.containsKey(ns) ? channelsPerMod.get(ns).intValue() : 0;
            if (modCount >= MAX_CHANNELS_PER_MOD) return false;
            channels.put(channel, new ChannelSpec(channel, ns, version, maxPayloadBytes, listener));
            channelsPerMod.put(ns, Integer.valueOf(modCount + 1));
            return true;
        }
    }

    public static boolean unregisterChannel(String channel) {
        if (channel == null || channel.isEmpty()) return false;
        synchronized (LOCK) {
            ChannelSpec removed = channels.remove(channel);
            if (removed == null) return false;
            Integer c = channelsPerMod.get(removed.namespace);
            if (c != null) {
                if (c.intValue() <= 1) channelsPerMod.remove(removed.namespace);
                else channelsPerMod.put(removed.namespace, Integer.valueOf(c.intValue() - 1));
            }
            return true;
        }
    }

    public static Map<String, Integer> getRegisteredChannelVersions() {
        synchronized (LOCK) {
            Map<String, Integer> out = new LinkedHashMap<String, Integer>();
            for (ChannelSpec spec : channels.values()) {
                out.put(spec.channel, Integer.valueOf(spec.version));
            }
            return out;
        }
    }

    public static ChannelSpec getChannelSpec(String channel) {
        synchronized (LOCK) {
            return channels.get(channel);
        }
    }

    /** Records a peer's post-auth MOD_SYNC_HELLO negotiated channel map. */
    public static void recordPeerHello(String peerId, Map<String, Integer> peerChannels) {
        if (peerId == null || peerId.isEmpty()) return;
        synchronized (LOCK) {
            if (!enabled || peerChannels == null || peerChannels.isEmpty()) {
                peerNegotiatedChannels.remove(peerId);
                return;
            }
            peerNegotiatedChannels.put(peerId, new LinkedHashMap<String, Integer>(peerChannels));
        }
    }

    /** True only when local API is enabled AND peerId opted in for this exact channel + version. */
    public static boolean isPeerOptedIn(String peerId, String channel, int version) {
        if (!enabled || peerId == null || peerId.isEmpty() || channel == null) return false;
        synchronized (LOCK) {
            Map<String, Integer> map = peerNegotiatedChannels.get(peerId);
            if (map == null) return false;
            Integer v = map.get(channel);
            return v != null && v.intValue() == version;
        }
    }

    /** Builds a MOD_SYNC_HELLO message reflecting local opt-in state and registered channels. */
    public static MultiplayerMessage buildHelloMessage() {
        synchronized (LOCK) {
            return ModSyncProtocol.encodeHelloMessage(enabled, getRegisteredChannelVersions());
        }
    }

    /** Enforces per-peer (20 msg/s burst 40, 32 KiB/s burst 64 KiB) and global (128 KiB/s) inbound rate limits. */
    public static boolean allowInboundRate(String peerId, int payloadBytes, long nowMs) {
        if (peerId == null || peerId.isEmpty() || payloadBytes < 0) return false;
        int costBytes = Math.max(1, payloadBytes);
        synchronized (LOCK) {
            if (globalByteBucket.lastRefillMs == 0L) {
                globalByteBucket = new TokenBucket(GLOBAL_BYTES_BURST, GLOBAL_BYTES_PER_SEC, nowMs);
            }
            PeerRateState ps = peerRateStates.get(peerId);
            if (ps == null) {
                ps = new PeerRateState(nowMs);
                peerRateStates.put(peerId, ps);
            }
            if (!ps.msgBucket.tryConsume(1.0, nowMs)) return false;
            if (!ps.byteBucket.tryConsume(costBytes, nowMs)) return false;
            if (!globalByteBucket.tryConsume(costBytes, nowMs)) return false;
            return true;
        }
    }

    /** Enqueues a validated inbound packet onto the separate bounded mod dispatch queue (never touching combat queues). */
    public static boolean enqueueForDispatch(DecodedPacket pkt) {
        if (!enabled || pkt == null) return false;
        synchronized (LOCK) {
            ChannelSpec spec = channels.get(pkt.channel);
            if (spec == null || spec.version != pkt.version) return false;
            if (pkt.payload.length > spec.maxPayloadBytes) return false;
            if (dispatchQueue.size() >= MAX_DISPATCH_QUEUE) {
                dispatchQueue.remove(0);
            }
            dispatchQueue.add(new IncomingMessage(
                    pkt.channel, pkt.version, pkt.route, pkt.from, pkt.battleId, pkt.epoch, pkt.payload));
            return true;
        }
    }

    public static int pendingDispatchCount() {
        synchronized (LOCK) {
            return dispatchQueue.size();
        }
    }

    /**
     * Drains queued mod messages and invokes listeners on the game thread outside session monitors.
     * Catches and logs RuntimeException per listener (never Throwable) so one broken mod cannot break others.
     */
    public static int drainAndDispatch() {
        List<IncomingMessage> batch;
        Map<String, ChannelSpec> specSnap;
        synchronized (LOCK) {
            if (!enabled || dispatchQueue.isEmpty()) {
                dispatchQueue.clear();
                return 0;
            }
            batch = new ArrayList<IncomingMessage>(dispatchQueue);
            dispatchQueue.clear();
            specSnap = new HashMap<String, ChannelSpec>(channels);
        }
        int dispatched = 0;
        for (IncomingMessage msg : batch) {
            ChannelSpec spec = specSnap.get(msg.channel);
            if (spec == null || spec.version != msg.version || spec.listener == null) continue;
            try {
                spec.listener.onMessage(msg);
                dispatched++;
            } catch (RuntimeException e) {
                log.warn("MultiplayerSyncAPI: listener threw RuntimeException on channel " + msg.channel, e);
            }
        }
        return dispatched;
    }

    /** Convenience send methods. */
    public static boolean sendToHost(String channel, byte[] payload) {
        return send(channel, Route.HOST_ONLY, null, null, -1L, payload);
    }

    public static boolean broadcast(String channel, byte[] payload) {
        return send(channel, Route.ALL_PEERS, null, null, -1L, payload);
    }

    public static boolean sendToPeer(String channel, String targetPeerId, byte[] payload) {
        return send(channel, Route.TARGET_PEER, targetPeerId, null, -1L, payload);
    }

    public static boolean sendAsBattleAuthority(String channel, String battleId, long epoch, byte[] payload) {
        return send(channel, Route.BATTLE_AUTHORITY, null, battleId, epoch, payload);
    }

    /** Sends a mod sync payload over the specified route with full opt-in, cap, and authority checks. */
    public static boolean send(String channel, Route route, String targetPeerId,
                               String battleId, long epoch, byte[] payload) {
        if (!enabled || route == null) return false;
        ChannelSpec spec = getChannelSpec(channel);
        if (spec == null) return false;
        byte[] data = payload == null ? new byte[0] : payload;
        if (data.length > spec.maxPayloadBytes || data.length > MAX_PAYLOAD_BYTES) return false;

        TransportHook hook = transportHook;
        boolean linked;
        boolean host;
        String localId;
        if (hook != null) {
            linked = hook.isLinked();
            host = hook.isHost();
            localId = hook.getLocalPeerId();
        } else {
            MultiplayerSession s = MultiplayerSession.get();
            linked = s.isLinked();
            host = s.isHostSide();
            localId = s.getLocalPeerId();
        }
        if (!linked) return false;

        if (route == Route.TARGET_PEER) {
            if (targetPeerId == null || targetPeerId.isEmpty()) return false; // Never broadcast on empty target!
            if (host) {
                boolean known = hook != null ? hook.isKnownPeer(targetPeerId)
                        : MultiplayerSession.get().hasConnectedPeer(targetPeerId);
                if (!known || !isPeerOptedIn(targetPeerId, channel, spec.version)) return false;
            }
        }
        if (route == Route.BATTLE_AUTHORITY) {
            LiveCombatController lcc = LiveCombatController.get();
            String activeBid = lcc.getBattleId();
            if (battleId == null || battleId.isEmpty() || !battleId.equals(activeBid)) return false;
            if (epoch != lcc.getBattleEpoch()) return false;
            if (!lcc.isAuthority() || !localId.equals(lcc.getBattleAuthorityPeerId())) return false;
        }

        MultiplayerMessage msg = ModSyncProtocol.encodeDataMessage(
                channel, spec.version, route, localId, targetPeerId, battleId, epoch, data);
        if (msg == null) return false;

        if (hook != null) {
            if (host) {
                if (route == Route.HOST_ONLY) {
                    return enqueueForDispatch(ModSyncProtocol.decodeStrictMessage(msg, spec.maxPayloadBytes));
                } else if (route == Route.TARGET_PEER) {
                    hook.sendToPeer(targetPeerId, msg);
                } else {
                    hook.broadcastToPeers(msg, null);
                }
            } else {
                hook.sendToHost(msg);
            }
            return true;
        }

        MultiplayerSession session = MultiplayerSession.get();
        if (host) {
            if (route == Route.HOST_ONLY) {
                return enqueueForDispatch(ModSyncProtocol.decodeStrictMessage(msg, spec.maxPayloadBytes));
            } else if (route == Route.TARGET_PEER) {
                return session.sendModSyncToPeer(targetPeerId, msg, channel, spec.version);
            } else {
                session.broadcastModSync(msg, null, channel, spec.version);
                return true;
            }
        } else {
            session.send(msg);
            return true;
        }
    }

    /** Clears per-peer negotiation and rate-limit state when a peer disconnects or is kicked. */
    public static void onPeerDisconnected(String peerId) {
        if (peerId == null || peerId.isEmpty()) return;
        synchronized (LOCK) {
            peerNegotiatedChannels.remove(peerId);
            peerRateStates.remove(peerId);
        }
    }

    /** Clears all per-session state (negotiated peers, rate limiters, queued dispatches) on disconnect / Host loss. */
    public static void onSessionDisconnect() {
        synchronized (LOCK) {
            peerNegotiatedChannels.clear();
            peerRateStates.clear();
            dispatchQueue.clear();
            globalByteBucket = new TokenBucket(GLOBAL_BYTES_BURST, GLOBAL_BYTES_PER_SEC, 0L);
        }
    }

    /** Clears all channel registrations and session state on game load (prevents cross-save leaks). */
    public static void onGameLoad() {
        synchronized (LOCK) {
            channels.clear();
            channelsPerMod.clear();
            peerNegotiatedChannels.clear();
            peerRateStates.clear();
            dispatchQueue.clear();
            globalByteBucket = new TokenBucket(GLOBAL_BYTES_BURST, GLOBAL_BYTES_PER_SEC, 0L);
            enabled = false;
        }
    }

    /** Resets everything cleanly for unit tests. */
    public static void resetForTests() {
        onGameLoad();
        modChecker = defaultModChecker();
        transportHook = null;
    }

    /** Returns an unmodifiable snapshot of opted-in peers (for tests & diagnostics). */
    public static Map<String, Map<String, Integer>> negotiatedPeersSnapshot() {
        synchronized (LOCK) {
            Map<String, Map<String, Integer>> out = new LinkedHashMap<String, Map<String, Integer>>();
            for (Map.Entry<String, Map<String, Integer>> e : peerNegotiatedChannels.entrySet()) {
                out.put(e.getKey(), Collections.unmodifiableMap(new LinkedHashMap<String, Integer>(e.getValue())));
            }
            return Collections.unmodifiableMap(out);
        }
    }
}
