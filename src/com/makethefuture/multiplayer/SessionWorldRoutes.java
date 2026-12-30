package com.makethefuture.multiplayer;

import com.fs.starfarer.api.Global;
import com.makethefuture.multiplayer.net.ContactsAndWorldProtocol;
import com.makethefuture.multiplayer.net.FactionRepProtocol;
import com.makethefuture.multiplayer.net.HyperspaceProtocol;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.makethefuture.multiplayer.net.NpcMirrorProtocol;
import com.makethefuture.multiplayer.net.Phase2Protocol;
import com.makethefuture.multiplayer.net.PlayerFactionProtocol;
import com.makethefuture.multiplayer.net.RegionAuthorityModel;
import com.makethefuture.multiplayer.net.SpaceEntitiesProtocol;
import com.makethefuture.multiplayer.net.WorldProgressProtocol;
import com.makethefuture.multiplayer.net.WorldStateProtocol;

/** Routes campaign world, NPC, entity, economy, clock, orbit, region-table, and drift packets. */
final class SessionWorldRoutes {
    private final MultiplayerSession session;

    SessionWorldRoutes(MultiplayerSession session) {
        this.session = session;
    }

    /** Handles Host-side world/campaign sync packets using SessionAuthorityPolicy. Returns true if handled. */
    boolean handleHost(MultiplayerSession.PeerConn from, MultiplayerMessage m, String type) {
        if (WorldProgressProtocol.isWorldProgressMessage(type) || MissionFlagFilter.handles(type)) {
            if (from == null || from.id == null || from.id.isEmpty()
                    || MultiplayerSession.HOST_PEER_ID.equals(from.id)) return true;
            MissionFlagFilter.stamp(m, from.id);
        }
        if (com.makethefuture.multiplayer.net.MarketStockProtocol.handles(type)) {
            if (com.makethefuture.multiplayer.net.MarketStockProtocol.REQUEST.equals(type)
                    && from != null && from.id != null && !from.id.isEmpty()
                    && !MultiplayerSession.HOST_PEER_ID.equals(from.id) && !from.spectator) {
                m.put("peer", from.id);
                MultiplayerSession.enqueueBounded(session.marketEconomyQueue, m, 400);
            } else {
                MultiplayerSession.log.warn("Multiplayer [SECURITY]: dropped unauthorized market stock message " + type);
            }
            return true;
        }
        if (MissionFlagFilter.handles(type)) {
            m = MissionFlagFilter.filter(Global.getSector(), session, m);
            if (m == null) return true;
        }
        if (NpcMirrorProtocol.NPC_DIALOG_HOLD.equals(type)) {
            // Item 8: Any player opening a fleet dialogue must freeze the fleet regardless of region authority.
            session.broadcast(m, from.id);
            MultiplayerSession.enqueueBounded(session.npcQueue, m, 400);
            return true;
        } else if (NpcMirrorProtocol.NPC_SNAPSHOT.equals(type) || NpcMirrorProtocol.NPC_ROSTER.equals(type)
                || NpcMirrorProtocol.NPC_CLEAR.equals(type)) {
            if (session.isPeerAuthorizedForRegionMessage(from.id, m)) {
                session.broadcast(m, from.id);
                MultiplayerSession.enqueueBounded(session.npcQueue, m, 400);
            }
            return true;
        } else if (Phase2Protocol.ENTITY_SNAPSHOT.equals(type) || Phase2Protocol.ENTITY_CLEAR.equals(type)
                || Phase2Protocol.ENTITY_EVENT.equals(type)) {
            if (Phase2Protocol.ENTITY_EVENT.equals(type) || session.isPeerAuthorizedForRegionMessage(from.id, m)) {
                MultiplayerSession.enqueueBounded(session.entityQueue, m, 400);
                session.broadcast(m, from.id);
            }
            return true;
        } else if (Phase2Protocol.NPC_BATTLE_START.equals(type) || Phase2Protocol.NPC_BATTLE_RESULT.equals(type)
                || Phase2Protocol.NPC_BATTLE_LOCK.equals(type)) {
            MultiplayerSession.enqueueBounded(session.battleQueue, m, 400);
            session.broadcast(m, from.id);
            return true;
        } else if (Phase2Protocol.QUEST_NPC_SNAPSHOT.equals(type) || Phase2Protocol.QUEST_NPC_ROSTER.equals(type)
                || Phase2Protocol.QUEST_NPC_CLEAR.equals(type)) {
            MultiplayerSession.enqueueBounded(session.questNpcQueue, m, 400);
            session.broadcast(m, from.id);
            return true;
        } else if (HyperspaceProtocol.isHyperspaceMessage(type)) {
            if (session.isPeerAuthorizedForRegionMessage(from.id, m)) {
                MultiplayerSession.enqueueBounded(session.hyperspaceQueue, m, 400);
                session.broadcast(m, from.id);
            }
            return true;
        } else if (FactionRepProtocol.isFactionRepMessage(type)) {
            if (!SessionAuthorityPolicy.canPeerSendCampaignMessage(type, from.id, session.worldAuthorityPeerId)) {
                MultiplayerSession.log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return true;
            }
            MultiplayerSession.enqueueBounded(session.factionRepQueue, m, 400);
            session.broadcast(m, from.id);
            return true;
        } else if (WorldStateProtocol.isWorldStateMessage(type)) {
            if (!SessionAuthorityPolicy.canPeerSendCampaignMessage(type, from.id, session.worldAuthorityPeerId)) {
                MultiplayerSession.log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return true;
            }
            MultiplayerSession.enqueueBounded(session.worldStateQueue, m, 400);
            session.broadcast(m, from.id);
            return true;
        } else if (MarketEconomyProtocol.isMarketEconomyMessage(type)) {
            if (MarketEconomyProtocol.MKT_TX.equals(type)) {
                // Shared-market trades go only to the Host, which publishes the resulting stock.
                // Guests never send private-storage or rider-storage transactions as MKT_TX.
                m.put("peer", from.id);
                MultiplayerSession.enqueueBounded(session.marketEconomyQueue, m, 400);
                return true;
            }
            MultiplayerSession.enqueueBounded(session.marketEconomyQueue, m, 400);
            session.broadcast(m, from.id);
            return true;
        } else if (WorldProgressProtocol.isWorldProgressMessage(type)) {
            MultiplayerSession.enqueueBounded(session.worldProgressQueue, m, 400);
            session.broadcast(m, from.id);
            return true;
        } else if (CampaignSpeedAndPauseController.MSG_RESUME.equals(type)) {
            MultiplayerSession.enqueueBounded(session.speedPauseQueue, m, 32);
            session.broadcast(m, from.id);
            return true;
        } else if (PlayerFactionProtocol.isPlayerFactionMessage(type)) {
            if (!SessionAuthorityPolicy.canPeerSendCampaignMessage(type, from.id, session.worldAuthorityPeerId)) {
                MultiplayerSession.log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return true;
            }
            MultiplayerSession.enqueueBounded(session.playerFactionQueue, m, 200);
            session.broadcast(m, from.id);
            return true;
        } else if (SpaceEntitiesProtocol.isSpaceEntityMessage(type)) {
            MultiplayerSession.enqueueBounded(session.spaceEntityQueue, m, 400);
            session.broadcast(m, from.id);
            return true;
        } else if (ContactsAndWorldProtocol.COMM_DIR_RESYNC_REQUEST.equals(type)) {
            String mid = m.get("mid", "");
            if (from != null && from.id != null && !from.id.isEmpty() && !mid.isEmpty() && mid.length() <= 256) {
                ContactsAndWorldManagersController.get().queueCommDirResync(mid, from.id);
            }
            return true;
        } else if (ContactsAndWorldProtocol.isContactsOrWorldMgrMessage(type)) {
            if (!SessionAuthorityPolicy.canPeerSendCampaignMessage(type, from.id, session.worldAuthorityPeerId)) {
                MultiplayerSession.log.warn("Multiplayer [SECURITY]: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return true;
            }
            m.put("origin", from.id);
            MultiplayerSession.enqueueBounded(session.contactsWorldQueue, m, 400);
            session.broadcast(m, from.id);
            return true;
        } else if (MultiplayerProtocol.CLOCK_SYNC.equals(type)) {
            // Only the Host owns the campaign clock. Guests never change or relay it.
            MultiplayerSession.log.warn("Multiplayer [SECURITY]: dropped campaign clock update from guest " + from.id);
            return true;
        } else if (MultiplayerProtocol.ORBIT_SYNC.equals(type)) {
            if (session.isPeerAuthorizedForRegionMessage(from.id, m)) {
                MultiplayerSession.enqueueBounded(session.orbitSyncQueue, m, 64);
                session.broadcast(m, from.id);
            }
            return true;
        } else if (WorldDriftChecksumController.WORLD_DRIFT.equals(type)) {
            if (session.isPeerAuthorizedForRegionMessage(from.id, m)) {
                MultiplayerSession.enqueueBounded(session.worldDriftQueue, m, 64);
                session.broadcast(m, from.id);
            }
            return true;
        }
        return false;
    }

    /** Handles Joiner-side world/campaign sync packets. Returns true if handled. */
    boolean handleJoiner(MultiplayerMessage m, String type) {
        if (com.makethefuture.multiplayer.net.MarketStockProtocol.handles(type)) {
            if (com.makethefuture.multiplayer.net.MarketStockProtocol.SNAPSHOT.equals(type)
                    || com.makethefuture.multiplayer.net.MarketStockProtocol.REJECT.equals(type)) {
                MultiplayerSession.enqueueBounded(session.marketEconomyQueue, m, 400);
            }
            return true;
        }
        if (MissionFlagFilter.handles(type)) {
            m = MissionFlagFilter.filter(Global.getSector(), session, m);
            if (m == null) return true;
        }
        if (NpcMirrorProtocol.NPC_SNAPSHOT.equals(type) || NpcMirrorProtocol.NPC_ROSTER.equals(type)
                || NpcMirrorProtocol.NPC_CLEAR.equals(type)
                || NpcMirrorProtocol.NPC_DIALOG_HOLD.equals(type)) {
            MultiplayerSession.enqueueBounded(session.npcQueue, m, 400);
            return true;
        } else if (Phase2Protocol.ENTITY_SNAPSHOT.equals(type) || Phase2Protocol.ENTITY_CLEAR.equals(type)
                || Phase2Protocol.ENTITY_EVENT.equals(type)) {
            MultiplayerSession.enqueueBounded(session.entityQueue, m, 400);
            return true;
        } else if (Phase2Protocol.NPC_BATTLE_START.equals(type) || Phase2Protocol.NPC_BATTLE_RESULT.equals(type)
                || Phase2Protocol.NPC_BATTLE_LOCK.equals(type)) {
            MultiplayerSession.enqueueBounded(session.battleQueue, m, 400);
            return true;
        } else if (Phase2Protocol.QUEST_NPC_SNAPSHOT.equals(type) || Phase2Protocol.QUEST_NPC_ROSTER.equals(type)
                || Phase2Protocol.QUEST_NPC_CLEAR.equals(type)) {
            MultiplayerSession.enqueueBounded(session.questNpcQueue, m, 400);
            return true;
        } else if (HyperspaceProtocol.isHyperspaceMessage(type)) {
            MultiplayerSession.enqueueBounded(session.hyperspaceQueue, m, 400);
            return true;
        } else if (FactionRepProtocol.isFactionRepMessage(type)) {
            MultiplayerSession.enqueueBounded(session.factionRepQueue, m, 400);
            return true;
        } else if (WorldStateProtocol.isWorldStateMessage(type)) {
            MultiplayerSession.enqueueBounded(session.worldStateQueue, m, 400);
            return true;
        } else if (MarketEconomyProtocol.isMarketEconomyMessage(type)) {
            MultiplayerSession.enqueueBounded(session.marketEconomyQueue, m, 400);
            return true;
        } else if (WorldProgressProtocol.isWorldProgressMessage(type)) {
            MultiplayerSession.enqueueBounded(session.worldProgressQueue, m, 400);
            return true;
        } else if (CampaignSpeedAndPauseController.MSG_RESUME.equals(type)) {
            MultiplayerSession.enqueueBounded(session.speedPauseQueue, m, 32);
            return true;
        } else if (PlayerFactionProtocol.isPlayerFactionMessage(type)) {
            MultiplayerSession.enqueueBounded(session.playerFactionQueue, m, 200);
            return true;
        } else if (SpaceEntitiesProtocol.isSpaceEntityMessage(type)) {
            MultiplayerSession.enqueueBounded(session.spaceEntityQueue, m, 400);
            return true;
        } else if (ContactsAndWorldProtocol.isContactsOrWorldMgrMessage(type)) {
            MultiplayerSession.enqueueBounded(session.contactsWorldQueue, m, 400);
            return true;
        } else if (MultiplayerProtocol.CLOCK_SYNC.equals(type)) {
            if (OrbitAndClockSyncController.isHostClockMessage(m)) {
                MultiplayerSession.enqueueBounded(session.clockSyncQueue, m, 16);
            }
            return true;
        } else if (MultiplayerProtocol.ORBIT_SYNC.equals(type)) {
            MultiplayerSession.enqueueBounded(session.orbitSyncQueue, m, 64);
            return true;
        } else if (WorldDriftChecksumController.WORLD_DRIFT.equals(type)) {
            MultiplayerSession.enqueueBounded(session.worldDriftQueue, m, 64);
            return true;
        } else if (MultiplayerProtocol.REGION_TABLE.equals(type)) {
            RegionAuthorityModel.Snapshot prevSnap = session.regionSnapshot;
            RegionAuthorityModel.Snapshot nextSnap = RegionAuthorityModel.decodeRegions(
                    MultiplayerSession.HOST_PEER_ID,
                    m.get("wa", m.get("clk", MultiplayerSession.HOST_PEER_ID)), m.get("r", ""));
            session.regionSnapshot = nextSnap;
            session.worldAuthorityPeerId = nextSnap.worldAuthorityPeerId;
            session.worldAuthSerial++;
            if (session.logRegionAuthorityChanges(prevSnap, nextSnap)) {
                WorldDriftChecksumController.get().noteGraceWindow("region-authority-handoff");
            }
            return true;
        }
        return false;
    }
}
