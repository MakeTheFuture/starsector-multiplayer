package com.makethefuture.multiplayer;

import com.fs.starfarer.api.Global;
import com.makethefuture.multiplayer.net.MultiplayerMessage;

/**
 * Thin dispatcher for incoming Host and joiner messages. Callers hold the owning session's monitor.
 * Delegates protocol families to focused route handlers and enforces {@link SessionAuthorityPolicy}.
 */
final class SessionMessageRouter {
    private final MultiplayerSession session;
    private final SessionHandshakeRoutes handshakeRoutes;
    private final SessionPresenceRoutes presenceRoutes;
    private final SessionCombatTradeRoutes combatTradeRoutes;
    private final SessionWorldRoutes worldRoutes;
    private final SessionPlayerInteractionRoutes playerInteractionRoutes;
    private final SessionModSyncRoutes modSyncRoutes;

    SessionMessageRouter(MultiplayerSession session) {
        this.session = session;
        this.handshakeRoutes = new SessionHandshakeRoutes(session);
        this.presenceRoutes = new SessionPresenceRoutes(session);
        this.combatTradeRoutes = new SessionCombatTradeRoutes(session);
        this.worldRoutes = new SessionWorldRoutes(session);
        this.playerInteractionRoutes = new SessionPlayerInteractionRoutes(session);
        this.modSyncRoutes = new SessionModSyncRoutes(session);
    }

    /** Unified Host-side handler for EVERY connected peer (Players 2..8 identical). Returns true if roster changed. */
    boolean handleHostMessage(MultiplayerSession.PeerConn from, MultiplayerMessage m, long now) {
        CrashForensicsRecorder.get().recordPacket("IN", from != null ? from.id : "", m);
        String type = m.type;
        if (handshakeRoutes.isHostHandshakeMessage(type)) {
            return handshakeRoutes.handleHost(from, m, type, now);
        }
        if (!SessionAuthorityPolicy.isAuthenticatedGuest(from.greeted)) return false;

        // 1.1.0: One-way downgrade from normal guest to read-only Spectator (from GuestFleetSetupDialogPlugin).
        if (com.makethefuture.multiplayer.net.RiderProtocol.SPECTATOR_JOIN.equals(type)) {
            if (!from.spectator) {
                session.promotePeerToSpectatorLocked(from);
                return true;
            }
            return false;
        }

        // 1.1.0 security: Host-side read-only enforcement for Spectators (default-deny for all mutations).
        if (SessionAuthorityPolicy.isSpectatorMutationBlocked(from.spectator, type)) {
            Global.getLogger(SessionMessageRouter.class).warn(
                    "Multiplayer [SECURITY]: rejected mutating packet " + type + " from read-only Spectator peer=" + from.id);
            return false;
        }

        if (SessionAuthorityPolicy.isMidSessionProfileChangeRejected(type)) {
            // Security: captain identity is locked on join/reconnect; drop all mid-session PLAYER_PROFILE packets.
            session.receiveProfileUpdateLocked(from, m);
            return false;
        }

        // Validate the supplied peer field before the generic router overwrites it.
        if (SessionAuthorityPolicy.isGroundRaidPreStampRequired(m)) {
            GroundRaidVfxSync.routeFromGuest(session, from, m);
            return false;
        }

        // Tag every peer-originated message with its stable peer ID.
        m.put("peer", from.id);

        if (presenceRoutes.isHostPresenceMessage(type)) {
            return presenceRoutes.handleHost(from, m, type, now);
        }
        if (modSyncRoutes.handleHost(from, m, type, now)) return false;
        if (combatTradeRoutes.handleHost(from, m, type)) return false;
        if (worldRoutes.handleHost(from, m, type)) return false;
        playerInteractionRoutes.handleHost(from, m, type);
        return false;
    }

    void handleJoinerMessage(MultiplayerMessage m, long now) {
        CrashForensicsRecorder.get().recordPacket("IN", MultiplayerSession.HOST_PEER_ID, m);
        String type = m.type;
        if (handshakeRoutes.handleJoiner(m, type, now)) return;
        if (!SessionAuthorityPolicy.isLinkedJoiner(session.state)) return;

        if (SessionAuthorityPolicy.isMidSessionProfileChangeRejected(type)) {
            // Security: reject mid-session PLAYER_PROFILE packets sent by a malicious Host.
            Global.getLogger(SessionMessageRouter.class).warn("Multiplayer: rejected mid-session PLAYER_PROFILE packet from Host (identity locked on join)");
            return;
        }

        if (presenceRoutes.handleJoiner(m, type, now)) return;
        if (modSyncRoutes.handleJoiner(m, type, now)) return;
        if (combatTradeRoutes.handleJoiner(m, type)) return;
        if (worldRoutes.handleJoiner(m, type)) return;
        playerInteractionRoutes.handleJoiner(m, type);
    }
}
