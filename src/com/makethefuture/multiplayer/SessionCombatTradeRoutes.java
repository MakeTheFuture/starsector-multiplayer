package com.makethefuture.multiplayer;

import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.TradeProtocol;

/** Routes live combat and player-to-player trade packets with unconditional sender identity stamping. */
final class SessionCombatTradeRoutes {
    private final MultiplayerSession session;
    private final SessionAuthorityPolicy.RelayBattleAuthorityTable battleAuthorities = new SessionAuthorityPolicy.RelayBattleAuthorityTable();

    SessionCombatTradeRoutes(MultiplayerSession session) {
        this.session = session;
    }

    /** Handles Host-side combat and trade packets. Returns true if handled. */
    boolean handleHost(MultiplayerSession.PeerConn from, MultiplayerMessage m, String type) {
        if (CombatProtocol.isCombatMessage(type)) {
            // 1.1.0 security (HIGH #5): Unconditionally bind combat sender identity to the authenticated connection.
            m.put("from", from.id);
            // 1.1.0 security (M5.2): Enforce per-battleId combat authority BEFORE relaying or enqueueing any packet.
            LiveCombatController lcc = LiveCombatController.get();
            String battleId = m.get("id", "");
            String authPeer = battleAuthorities.observeAndResolveAuthority(
                    type, battleId, from.id, lcc.getBattleId(), lcc.getBattleAuthorityPeerId(), lcc.getInviterPeerId());
            if (!SessionAuthorityPolicy.canSendCombatMessage(
                    type, from.id, authPeer, authPeer, false, m.getBool("claimedVictory", false))) {
                com.fs.starfarer.api.Global.getLogger(SessionCombatTradeRoutes.class)
                        .warn("Multiplayer: dropped unauthorized combat packet " + type + " from " + from.id
                                + " (battle=" + battleId + ", authority=" + authPeer + ")");
                return true;
            }
            if (CombatProtocol.CB_LEAVE.equals(type) && "over".equals(m.get("why", ""))
                    && !SessionAuthorityPolicy.canMarkBattleFinishedOnLeave(from.id, authPeer, authPeer, false)) {
                m.put("why", "leave");
            }
            battleAuthorities.applyPostAuthorization(type, battleId, m.get("auth", ""), m.get("why", ""));
            String target = m.get("to", "");
            if (target.isEmpty()) {
                // 0.7.4: N-player (3-8) tactical battle broadcast to all connected peers + local host.
                session.broadcast(m, from.id);
                MultiplayerSession.enqueueBounded(session.liveCombatQueue, m, 400);
            } else {
                session.routeTargetedOrLocal(from, m, session.liveCombatQueue, 400);
            }
            return true;
        } else if (TradeProtocol.isTradeMessage(type)) {
            // 1.1.0 security (HIGH #5): Unconditionally stamp authenticated sender identity on all trade packets.
            m.put("peer", from.id);
            m.put("from", from.id);
            if (m.get("to", "").isEmpty()) session.broadcast(m, from.id);
            session.routeTargetedOrLocal(from, m, session.tradeQueue, 200);
            return true;
        }
        return false;
    }

    /** Handles Joiner-side combat and trade packets. Returns true if handled. */
    boolean handleJoiner(MultiplayerMessage m, String type) {
        if (CombatProtocol.isCombatMessage(type)) {
            MultiplayerSession.enqueueBounded(session.liveCombatQueue, m, 400);
            return true;
        } else if (TradeProtocol.isTradeMessage(type)) {
            MultiplayerSession.enqueueBounded(session.tradeQueue, m, 200);
            return true;
        }
        return false;
    }
}
