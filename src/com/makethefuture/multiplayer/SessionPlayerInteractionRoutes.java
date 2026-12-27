package com.makethefuture.multiplayer;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerQolProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.SharedLootProtocol;
import com.makethefuture.multiplayer.net.SharedMissionProtocol;
import com.makethefuture.multiplayer.net.SharedRadarProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;

/** Routes player-interaction features: radar, QoL, shared screen, shared loot, Rider/SharedFleet, and shared missions. */
final class SessionPlayerInteractionRoutes {
    private final MultiplayerSession session;

    SessionPlayerInteractionRoutes(MultiplayerSession session) {
        this.session = session;
    }

    /** Handles Host-side player-interaction packets. Returns true if handled. */
    boolean handleHost(MultiplayerSession.PeerConn from, MultiplayerMessage m, String type) {
        if (SharedRadarProtocol.isRadarMessage(type)) {
            synchronized (session.radarQueue) { MultiplayerSession.enqueueBounded(session.radarQueue, m, 64); }
            session.broadcast(m, from.id);
            return true;
        } else if (MultiplayerQolProtocol.isQolMessage(type)) {
            synchronized (session.qolQueue) { MultiplayerSession.enqueueBounded(session.qolQueue, m, 128); }
            session.broadcast(m, from.id);
            return true;
        } else if (SharedScreenSyncProtocol.isSharedScreenMessage(type)) {
            if (SessionAuthorityPolicy.isHostOnlySharedScreenMessage(type)) {
                MultiplayerSession.log.warn("Multiplayer: dropped Host-only SharedScreen message " + type + " from guest " + from.id);
                return true;
            }
            m.put("peer", from.id);
            synchronized (session.sharedScreenQueue) {
                MultiplayerSession.enqueueBounded(session.sharedScreenQueue, m, 256);
            }
            return true;
        } else if (SharedLootProtocol.isSharedLootMessage(type)) {
            // M5 security: drop Host-only loot packets from guests; stamp authenticated sender on client requests and never relay.
            if (SessionAuthorityPolicy.isHostOnlySharedLootMessage(type)) {
                MultiplayerSession.log.warn("Multiplayer: dropped Host-only SharedLoot message " + type + " from guest " + from.id);
                return true;
            }
            if (SharedLootProtocol.isClientRequestMessage(type)) {
                m.put("from", from.id);
                synchronized (session.sharedLootQueue) { MultiplayerSession.enqueueBounded(session.sharedLootQueue, m, 128); }
            }
            return true;
        } else if (RiderProtocol.isRiderMessage(type)) {
            // 1.1.0 security (CRITICAL #2): Drop Host-only Rider/SharedFleet control packets from guests,
            // unconditionally stamp authenticated sender peer id, and never relay guest Rider packets to other guests.
            if (SessionAuthorityPolicy.isHostOnlyRiderMessage(type)) {
                MultiplayerSession.log.warn("Multiplayer: dropped Host-only Rider/SharedFleet message " + type + " from guest " + from.id);
                return true;
            }
            m.put("peer", from.id);
            synchronized (session.riderQueue) {
                MultiplayerSession.enqueueBounded(session.riderQueue, m, 128);
            }
            return true;
        } else if (SharedMissionProtocol.isMissionMessage(type)) {
            // Host-authoritative validation & anti-spoofing for shared HubMission & contact sync
            if (SharedMissionProtocol.MISSION_OWNER_LEFT.equals(type)) {
                if (!SessionAuthorityPolicy.canPeerSendMissionOwnerLeft(from.id, session.worldAuthorityPeerId)) {
                    MultiplayerSession.log.warn("Multiplayer: dropped MISSION_OWNER_LEFT from non-authority peer " + from.id);
                    return true;
                }
            } else if (SharedMissionProtocol.MISSION_SYNC.equals(type)) {
                String err = SharedMissionProtocol.validateSyncMessage(m);
                String owner = m.get("owner", m.get("peer", ""));
                if (err != null || !from.id.equals(owner)) {
                    MultiplayerSession.log.warn("Multiplayer: dropped invalid/spoofed MISSION_SYNC from " + from.id + " (" + err + ")");
                    return true;
                }
            } else if (SharedMissionProtocol.MISSION_STAGE_SYNC.equals(type)) {
                String err = SharedMissionProtocol.validateStageMessage(m);
                String by = m.get("by", "");
                if (err != null || (!by.isEmpty() && !from.id.equals(by))) {
                    MultiplayerSession.log.warn("Multiplayer: dropped invalid/spoofed MISSION_STAGE_SYNC from " + from.id + " (" + err + ")");
                    return true;
                }
            } else if (SharedMissionProtocol.MISSION_CONTACT_SYNC.equals(type)) {
                String err = SharedMissionProtocol.validateContactMessage(m);
                String owner = m.get("owner", "");
                if (err != null || (!owner.isEmpty() && !from.id.equals(owner))) {
                    MultiplayerSession.log.warn("Multiplayer: dropped invalid/spoofed MISSION_CONTACT_SYNC from " + from.id + " (" + err + ")");
                    return true;
                }
            } else if (SharedMissionProtocol.MISSION_DONE.equals(type)) {
                String err = SharedMissionProtocol.validateDoneMessage(m);
                if (err != null) {
                    MultiplayerSession.log.warn("Multiplayer: dropped invalid MISSION_DONE from " + from.id + " (" + err + ")");
                    return true;
                }
            } else if (SharedMissionProtocol.MISSION_COMPLETE.equals(type)) {
                String err = SharedMissionProtocol.validateCompleteRequest(m);
                String by = m.get("by", "");
                if (err != null || !from.id.equals(by)) {
                    MultiplayerSession.log.warn("Multiplayer: dropped invalid/spoofed MISSION_COMPLETE from " + from.id + " (" + err + ")");
                    return true;
                }
                session.routeTargetedOrLocal(from, m, session.missionQueue, 200);
                return true;
            }
            m.put("senderPeer", from.id);
            MultiplayerSession.enqueueBounded(session.missionQueue, m, 200);
            session.broadcast(m, from.id);
            return true;
        }
        return false;
    }

    /** Handles Joiner-side player-interaction packets. Returns true if handled. */
    boolean handleJoiner(MultiplayerMessage m, String type) {
        if (SharedRadarProtocol.isRadarMessage(type)) {
            synchronized (session.radarQueue) { MultiplayerSession.enqueueBounded(session.radarQueue, m, 64); }
            return true;
        } else if (MultiplayerQolProtocol.isQolMessage(type)) {
            synchronized (session.qolQueue) { MultiplayerSession.enqueueBounded(session.qolQueue, m, 128); }
            return true;
        } else if (SharedLootProtocol.isSharedLootMessage(type)) {
            if (SessionAuthorityPolicy.isHostOnlySharedLootMessage(type)) {
                synchronized (session.sharedLootQueue) { MultiplayerSession.enqueueBounded(session.sharedLootQueue, m, 128); }
            }
            return true;
        } else if (SharedMissionProtocol.isMissionMessage(type)) {
            MultiplayerSession.enqueueBounded(session.missionQueue, m, 200);
            return true;
        } else if (SharedScreenSyncProtocol.isSharedScreenMessage(type)) {
            synchronized (session.sharedScreenQueue) {
                MultiplayerSession.enqueueBounded(session.sharedScreenQueue, m, 256);
            }
            return true;
        } else if (RiderProtocol.isRiderMessage(type)) {
            if (RiderProtocol.RIDER_REJOIN_STATUS.equals(type)) {
                RiderProtocol.RiderRejoinStatus st = RiderProtocol.RiderRejoinStatus.fromMessage(m);
                String me = session.myPeerId == null ? "" : session.myPeerId;
                if (st.riderPeerId.isEmpty() || me.isEmpty() || st.riderPeerId.equals(me)) {
                    session.riderRejoinStatus = st.ship;
                    MultiplayerSession.log.info("Multiplayer: RIDER_REJOIN_STATUS stored owner=" + st.ownerKey + " -> " + st.ship);
                }
            }
            synchronized (session.riderQueue) { MultiplayerSession.enqueueBounded(session.riderQueue, m, 128); }
            return true;
        }
        return false;
    }
}
