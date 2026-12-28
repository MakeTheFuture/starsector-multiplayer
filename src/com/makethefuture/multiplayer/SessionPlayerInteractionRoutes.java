package com.makethefuture.multiplayer;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerQolProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.SharedLootProtocol;
import com.makethefuture.multiplayer.net.SharedMissionProtocol;
import java.util.List;
import com.makethefuture.multiplayer.net.SharedRadarProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;

/** Routes player-interaction features: radar, QoL, shared screen, shared loot, Rider/SharedFleet, and shared missions. */
final class SessionPlayerInteractionRoutes {
    private final MultiplayerSession session;
    private final java.util.Map<String, String> relayedMissionOwners = new java.util.LinkedHashMap<String, String>();

    private String checkGuestMission(String from, MultiplayerMessage m) {
        String err = SharedMissionProtocol.validateMessage(m);
        if (err != null) return err;
        if (from == null || from.isEmpty() || MultiplayerSession.HOST_PEER_ID.equals(from)) return "invalid_sender";
        if (SharedMissionProtocol.isHostOnlyStoryMessage(m.type)) return "host_only_story_message";
        if (SharedMissionProtocol.MISSION_ITEM_CONSUME.equals(m.type)
                && SharedMissionProtocol.isUniqueMissionItem(m.get("spec", ""))) return "unique_mission_item";
        if (SharedMissionProtocol.MISSION_ITEM_SYNC.equals(m.type)) {
            String peer = m.get("peer", "");
            if (!from.equals(peer)) return "unauthorized_mission_item_sender";
            List<SharedMissionProtocol.MissionItemEntry> items = SharedMissionProtocol.decodeMissionItems(m);
            MultiplayerMessage filtered = SharedMissionProtocol.missionItemsMessage(peer, m.get("peerName", ""), items);
            m.put("items", filtered.get("items", ""));
        }
        String mid = m.get("mid", "");
        SharedMissionController controller = SharedMissionController.get();
        SharedMissionProtocol.MissionRecord known = controller.getRegistry().getActive(mid);
        String owner = known != null ? known.ownerPeerId : relayedMissionOwners.get(mid);
        if (controller.ownsMission(mid)) owner = MultiplayerSession.HOST_PEER_ID;

        if (SharedMissionProtocol.MISSION_SYNC.equals(typeOf(m))) {
            String scope = m.get("scope", SharedMissionProtocol.MissionScope.INDEPENDENT_PERSONAL.name());
            if (!SharedMissionProtocol.MissionScope.INDEPENDENT_PERSONAL.name().equals(scope)) {
                return "host_only_mission_scope";
            }
            com.fs.starfarer.api.campaign.SectorAPI sector = com.fs.starfarer.api.Global.getSector();
            MissionScopeClassifier.refresh(sector);
            if (MissionScopeClassifier.isKnownStoryMission(m.get("vmid", ""))) return "host_only_mission_scope";
            if (owner != null && !owner.equals(from)) return "owner_change_forbidden";
            if (known != null && !known.scope.name().equals(scope)) return "mission_scope_change_forbidden";
            if (controller.getRegistry().isFinished(mid)) return "already_finished";
            if (!relayedMissionOwners.containsKey(mid) && relayedMissionOwners.size() >= 1024) {
                java.util.Iterator<String> it = relayedMissionOwners.keySet().iterator();
                while (it.hasNext()) {
                    String id = it.next();
                    if (controller.getRegistry().isFinished(id)) it.remove();
                }
                if (relayedMissionOwners.size() >= 1024) return "max_relayed_missions_reached";
            }
        } else if (SharedMissionProtocol.MISSION_STAGE_SYNC.equals(m.type)
                || SharedMissionProtocol.MISSION_DONE.equals(m.type)
                || SharedMissionProtocol.MISSION_CONTACT_SYNC.equals(m.type)) {
            if (owner != null && !owner.equals(from)) return "unauthorized_mission_sender";
            if (known != null && m.get("scope") != null && !known.scope.name().equals(m.get("scope"))) {
                return "mission_scope_change_forbidden";
            }
            if (SharedMissionProtocol.MISSION_DONE.equals(m.type)
                    && SharedMissionProtocol.OUTCOME_COMPLETED.equals(m.get("out", ""))
                    && known != null) {
                java.util.Map<String, Long> shares = SharedMissionProtocol.decodePayoutShares(m);
                if (shares == null) return "invalid_payout_shares";
                if (!shares.isEmpty()) {
                    String cons = SharedMissionProtocol.verifyPayoutConservation(
                            known, controller.getRegistry().getAuthoritativeReward(mid),
                            m.getLong("rew", 0L), shares);
                    if (cons != null) return cons;
                }
            }
        } else if (SharedMissionProtocol.MISSION_COMPLETE.equals(m.type)) {
            if (known != null && known.scope == SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL) {
                return "host_only_mission_scope";
            }
        }
        return null;
    }

    private static String typeOf(MultiplayerMessage m) { return m.type; }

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
            String routeError = checkGuestMission(from.id, m);
            if (routeError != null) {
                MultiplayerSession.log.warn("Multiplayer: mission-quarantine reject type="
                        + MissionScopeClassifier.clean(type) + " from=" + MissionScopeClassifier.clean(from.id)
                        + " reason=" + routeError);
                return true;
            }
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
            if (SharedMissionProtocol.MISSION_SYNC.equals(type)) {
                relayedMissionOwners.put(m.get("mid", ""), from.id);
            } else if (SharedMissionProtocol.MISSION_DONE.equals(type)) {
                relayedMissionOwners.remove(m.get("mid", ""));
            }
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
            String err = SharedMissionProtocol.validateMessage(m);
            if (err == null) {
                String sender = m.get("senderPeer", "");
                if (err == null && SharedMissionProtocol.isHostOnlyStoryMessage(type)
                        && !sender.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(sender)) {
                    err = "host_only_story_message";
                }
                SharedMissionProtocol.MissionRecord known = SharedMissionController.get().getRegistry()
                        .getActive(m.get("mid", ""));
                if (SharedMissionProtocol.MISSION_SYNC.equals(type)) {
                    String owner = m.get("owner", m.get("peer", ""));
                    String scope = m.get("scope", SharedMissionProtocol.MissionScope.INDEPENDENT_PERSONAL.name());
                    if (!sender.isEmpty() && !sender.equals(owner)) err = "sender_owner_mismatch";
                    else if (sender.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(owner)) err = "sender_owner_mismatch";
                    else if (!MultiplayerSession.HOST_PEER_ID.equals(owner)
                            && !SharedMissionProtocol.MissionScope.INDEPENDENT_PERSONAL.name().equals(scope)) {
                        err = "host_only_mission_scope";
                    }
                }
                if (err == null && known != null) {
                    if (m.get("scope") != null && !known.scope.name().equals(m.get("scope"))) {
                        err = "mission_scope_change_forbidden";
                    } else if (SharedMissionProtocol.MISSION_SYNC.equals(type)
                            && !known.ownerPeerId.equals(m.get("owner", m.get("peer", "")))) {
                        err = "owner_change_forbidden";
                    }
                }
                if (err == null && SharedMissionController.get().ownsMission(m.get("mid", ""))
                        && (SharedMissionProtocol.MISSION_SYNC.equals(type)
                            || SharedMissionProtocol.MISSION_DONE.equals(type)
                            || SharedMissionProtocol.MISSION_STAGE_SYNC.equals(type))) {
                    err = "local_contract_protected";
                }
            }
            if (err != null) {
                MultiplayerSession.log.warn("Multiplayer: mission-quarantine reject type="
                        + MissionScopeClassifier.clean(type) + " from=host reason=" + err);
                return true;
            }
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
