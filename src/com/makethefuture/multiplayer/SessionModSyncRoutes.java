package com.makethefuture.multiplayer;

import java.util.Map;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.makethefuture.multiplayer.api.MultiplayerSyncAPI;
import com.makethefuture.multiplayer.net.ModSyncProtocol;
import com.makethefuture.multiplayer.net.ModSyncProtocol.DecodedPacket;
import com.makethefuture.multiplayer.net.ModSyncProtocol.Route;
import com.makethefuture.multiplayer.net.MultiplayerMessage;

/**
 * Host and Joiner router for opt-in MOD_SYNC / MOD_SYNC_HELLO messages.
 * Validates both guests AND Host, stamps sender identity unconditionally from the authenticated
 * connection, enforces rate limits & route authority, and uses a separate bounded queue so mod
 * traffic can never starve or evict combat messages.
 */
final class SessionModSyncRoutes {
    private static final Logger log = Global.getLogger(SessionModSyncRoutes.class);
    static final int MAX_MOD_SYNC_QUEUE = 256;

    private final MultiplayerSession session;

    SessionModSyncRoutes(MultiplayerSession session) {
        this.session = session;
    }

    boolean isModSyncMessage(String type) {
        return ModSyncProtocol.isModSyncMessage(type);
    }

    /** Handles authenticated guest MOD_SYNC / MOD_SYNC_HELLO packets on the Host. */
    boolean handleHost(MultiplayerSession.PeerConn from, MultiplayerMessage m, String type, long now) {
        if (!ModSyncProtocol.isModSyncMessage(type)) return false;
        if (!MultiplayerSyncAPI.isEnabled()) return true;

        // Unconditionally stamp sender from the authenticated connection (never trust client-supplied "from").
        m.put("from", from.id);

        if (ModSyncProtocol.MOD_SYNC_HELLO.equals(type)) {
            Map<String, Integer> peerCh = ModSyncProtocol.decodeHelloChannels(m);
            if (peerCh == null) {
                log.warn("MultiplayerSyncAPI: dropped malformed MOD_SYNC_HELLO from " + from.id);
                return true;
            }
            MultiplayerSyncAPI.recordPeerHello(from.id, peerCh);
            if (from.transport != null && from.transport.isOpen()) {
                from.transport.send(MultiplayerSyncAPI.buildHelloMessage());
            }
            return true;
        }

        // MOD_SYNC data message
        return processHostDataMessage(from.id, m, now);
    }

    /** Pure-testable Host data validation & routing entry point. */
    boolean processHostDataMessage(String authenticatedPeerId, MultiplayerMessage m, long now) {
        if (!MultiplayerSyncAPI.isEnabled() || authenticatedPeerId == null || authenticatedPeerId.isEmpty() || m == null) {
            return true;
        }
        m.put("from", authenticatedPeerId);
        DecodedPacket pkt = ModSyncProtocol.decodeStrictMessage(m, ModSyncProtocol.MAX_PAYLOAD_BYTES);
        if (pkt == null) {
            log.warn("MultiplayerSyncAPI: dropped malformed MOD_SYNC packet from " + authenticatedPeerId);
            return true;
        }
        if (!MultiplayerSyncAPI.isPeerOptedIn(authenticatedPeerId, pkt.channel, pkt.version)) {
            return true;
        }
        if (!MultiplayerSyncAPI.allowInboundRate(authenticatedPeerId, pkt.payload.length, now)) {
            return true;
        }

        MultiplayerSyncAPI.ChannelSpec spec = MultiplayerSyncAPI.getChannelSpec(pkt.channel);
        if (spec != null && (spec.version != pkt.version || pkt.payload.length > spec.maxPayloadBytes)) {
            return true;
        }

        if (pkt.route == Route.BATTLE_AUTHORITY) {
            if (!isAuthorizedBattleAuthority(authenticatedPeerId, pkt.battleId, pkt.epoch)) {
                log.warn("MultiplayerSyncAPI: dropped non-authority BATTLE_AUTHORITY MOD_SYNC from " + authenticatedPeerId);
                return true;
            }
        }

        if (pkt.route == Route.TARGET_PEER) {
            if (pkt.targetPeer.isEmpty()) return true; // Never broadcast on empty target!
            if (MultiplayerSession.HOST_PEER_ID.equals(pkt.targetPeer)) {
                enqueueModSyncLocal(m, pkt);
                return true;
            }
            if (!session.hasConnectedPeer(pkt.targetPeer)
                    || !MultiplayerSyncAPI.isPeerOptedIn(pkt.targetPeer, pkt.channel, pkt.version)) {
                return true; // Unknown or non-opted-in target: drop, never broadcast!
            }
            session.sendModSyncToPeer(pkt.targetPeer, m, pkt.channel, pkt.version);
            return true;
        }

        if (pkt.route == Route.HOST_ONLY) {
            enqueueModSyncLocal(m, pkt);
            return true;
        }

        // ALL_PEERS or validated BATTLE_AUTHORITY
        session.broadcastModSync(m, authenticatedPeerId, pkt.channel, pkt.version);
        enqueueModSyncLocal(m, pkt);
        return true;
    }

    /** Handles authenticated Host MOD_SYNC / MOD_SYNC_HELLO packets on a Joiner (validating malicious Host too!). */
    boolean handleJoiner(MultiplayerMessage m, String type, long now) {
        if (!ModSyncProtocol.isModSyncMessage(type)) return false;
        if (!MultiplayerSyncAPI.isEnabled()) return true;

        if (ModSyncProtocol.MOD_SYNC_HELLO.equals(type)) {
            Map<String, Integer> hostCh = ModSyncProtocol.decodeHelloChannels(m);
            if (hostCh == null) {
                log.warn("MultiplayerSyncAPI: dropped malformed MOD_SYNC_HELLO from Host");
                return true;
            }
            MultiplayerSyncAPI.recordPeerHello(MultiplayerSession.HOST_PEER_ID, hostCh);
            return true;
        }

        return processJoinerDataMessage(m, now);
    }

    /** Pure-testable Joiner data validation (protects against malicious Host flooding, spoofing, or bad payloads). */
    boolean processJoinerDataMessage(MultiplayerMessage m, long now) {
        if (!MultiplayerSyncAPI.isEnabled() || m == null) return true;
        DecodedPacket pkt = ModSyncProtocol.decodeStrictMessage(m, ModSyncProtocol.MAX_PAYLOAD_BYTES);
        if (pkt == null) {
            log.warn("MultiplayerSyncAPI: dropped malformed MOD_SYNC packet on joiner");
            return true;
        }
        String sender = pkt.from.isEmpty() ? MultiplayerSession.HOST_PEER_ID : pkt.from;
        // Require Host opt-in for this channel + version
        if (!MultiplayerSyncAPI.isPeerOptedIn(MultiplayerSession.HOST_PEER_ID, pkt.channel, pkt.version)) {
            return true;
        }
        // Rate-limit inbound traffic from Host/sender identically so a malicious Host cannot starve combat
        if (!MultiplayerSyncAPI.allowInboundRate(sender, pkt.payload.length, now)) {
            return true;
        }
        MultiplayerSyncAPI.ChannelSpec spec = MultiplayerSyncAPI.getChannelSpec(pkt.channel);
        if (spec == null || spec.version != pkt.version || pkt.payload.length > spec.maxPayloadBytes) {
            return true;
        }
        if (pkt.route == Route.BATTLE_AUTHORITY) {
            if (!isAuthorizedBattleAuthority(sender, pkt.battleId, pkt.epoch)) {
                log.warn("MultiplayerSyncAPI: joiner dropped non-authority/stale BATTLE_AUTHORITY MOD_SYNC from " + sender);
                return true;
            }
        }
        if (pkt.route == Route.TARGET_PEER) {
            String me = session.getLocalPeerId();
            if (pkt.targetPeer.isEmpty() || !pkt.targetPeer.equals(me)) {
                return true;
            }
        }
        enqueueModSyncLocal(m, pkt);
        return true;
    }

    private void enqueueModSyncLocal(MultiplayerMessage m, DecodedPacket pkt) {
        MultiplayerSession.enqueueBounded(session.modSyncQueue, m, MAX_MOD_SYNC_QUEUE);
        MultiplayerSyncAPI.enqueueForDispatch(pkt);
    }

    private static boolean isAuthorizedBattleAuthority(String senderPeerId, String battleId, long epoch) {
        if (senderPeerId == null || senderPeerId.isEmpty() || battleId == null || battleId.isEmpty() || epoch < 0L) {
            return false;
        }
        LiveCombatController lcc = LiveCombatController.get();
        String activeBid = lcc.getBattleId();
        if (activeBid == null || !activeBid.equals(battleId)) return false;
        if (epoch != lcc.getBattleEpoch()) return false;
        String auth = lcc.getBattleAuthorityPeerId();
        return auth != null && !auth.isEmpty() && auth.equals(senderPeerId);
    }
}
