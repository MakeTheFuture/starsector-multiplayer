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

/** Routes incoming Host and joiner messages. Callers hold the owning session's monitor. */
final class SessionMessageRouter {
    private final MultiplayerSession session;

    SessionMessageRouter(MultiplayerSession session) {
        this.session = session;
    }


    /** Unified Host-side handler for EVERY connected peer (Players 2..8 identical). Returns true if roster changed. */
    boolean handleHostMessage(MultiplayerSession.PeerConn from, MultiplayerMessage m, long now) {
        String type = m.type;
        if (MultiplayerProtocol.HELLO.equals(type)) {
            MultiplayerProtocol.Hello h = MultiplayerProtocol.Hello.fromMessage(m);
            boolean hasProfile = m.get("portraitPath") != null || m.get("displayName") != null;
            PlayerProfileConfig.Profile incomingProfile = null;
            if (hasProfile) {
                incomingProfile = PlayerProfileConfig.decode(m, null, from.id);
                h.callsign = incomingProfile.displayName;
            }
            if (h.protocol != MultiplayerProtocol.PROTOCOL_VERSION) {
                session.notice("Mod List Mismatch: " + h.callsign + " uses a different Multiplayer version ("
                        + h.protocol + ", yours " + MultiplayerProtocol.PROTOCOL_VERSION + ").", 2);
                from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", "different Multiplayer version"));
                session.removeHostPeerLocked(from.id, null);
                return false;
            }
            if (!MultiplayerProtocol.passwordAccepted(MultiplayerConfig.get().roomPassword, h.passwordProof)) {
                from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", MultiplayerProtocol.REJECT_WRONG_PASSWORD));
                session.notice("Connection rejected: wrong room password.", 2);
                session.removeHostPeerLocked(from.id, null);
                return false;
            }
            String localGameVer = MultiplayerSession.localGameVersion();
            List<String> localMods = MultiplayerSession.localModList();
            if (!MultiplayerProtocol.isStrictModListMatch(localGameVer, MultiplayerModPlugin.MOD_VERSION, localMods,
                    h.gameVersion, h.modVersion, h.mods)) {
                from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT)
                        .put("reason", MultiplayerProtocol.REJECT_MOD_MISMATCH)
                        .put("hostName", MultiplayerSession.localPlayerDisplayName())
                        .put("hostGameVer", localGameVer)
                        .put("hostModVer", MultiplayerModPlugin.MOD_VERSION)
                        .put("hostMods", MultiplayerProtocol.joinMods(localMods)));
                session.notice("Rejected " + (h.callsign == null || h.callsign.isEmpty() ? "player" : h.callsign)
                        + ": mod list does not match Host.", 2);
                session.removeHostPeerLocked(from.id, null);
                return false;
            }
            if (session.isBlockedIdentityLocked(h.nodeId, h.callsign)) {
                from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT)
                        .put("reason", MultiplayerProtocol.REJECT_BLOCKED));
                session.notice("Blocked rejoin attempt from " + (h.callsign == null || h.callsign.isEmpty() ? "player" : h.callsign) + ".", 2);
                session.removeHostPeerLocked(from.id, null);
                return false;
            }
            // 0.9.0 / 1.1.0 security (CRITICAL #3): Seamless mid-session reconnect ONLY evicts stale/closed slots.
            // Never evict an actively open peer slot based on an unverified client-claimed nodeId in HELLO.
            String incomingNid = h.nodeId == null ? "" : h.nodeId.trim();
            String incomingName = h.callsign == null ? "" : h.callsign.trim();
            List<String> staleIds = new ArrayList<String>();
            for (MultiplayerSession.PeerConn existing : session.peers.values()) {
                if (existing == from || !existing.greeted) continue;
                boolean existingOpen = existing.transport != null && existing.transport.isOpen();
                boolean sameNode = !incomingNid.isEmpty() && incomingNid.equals(existing.nodeId);
                boolean sameNameFallback = incomingNid.isEmpty() && existing.nodeId.isEmpty()
                        && !incomingName.isEmpty() && incomingName.equalsIgnoreCase(existing.displayName());
                if (existingOpen) {
                    if (sameNode) {
                        MultiplayerSession.log.warn("Multiplayer: rejected HELLO claiming active peer's nodeId (" + existing.id + ")");
                        from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT)
                                .put("reason", "duplicate active session"));
                        session.removeHostPeerLocked(from.id, null);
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
                MultiplayerSession.log.info("Multiplayer: seamless reconnect — replacing stale peer slot " + staleId + " for " + incomingName);
                session.removeHostPeerLocked(staleId, null);
            }
            from.nodeId = incomingNid;
            from.hello = h;
            from.portraitPath = incomingProfile == null ? "" : incomingProfile.portraitPath;
            from.assignedName = incomingProfile == null
                    ? session.assignCanonicalNameLocked(from, incomingName)
                    : session.uniqueProfileNameLocked(from, incomingProfile.displayName);
            from.greeted = true;
            from.lastPingSentMs = now;
            MultiplayerMessage ack = session.buildHello(MultiplayerProtocol.HELLO_ACK)
                    .put("you", from.id)
                    .put("auth", session.getWorldAuthorityPeerId())
                    .put("authName", session.getWorldAuthorityName());
            from.transport.send(ack);
            // Send an immediate PING so ping shows 0/1 ms right away instead of waiting 2s.
            from.transport.send(new MultiplayerMessage(MultiplayerProtocol.PING).put("t", now));
            session.onHostPeerLinked(from, h);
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
            session.removeHostPeerLocked(from.id, r.isEmpty() ? "left" : r);
            return true;
        }

        if (!from.greeted) return false;

        if (PlayerProfileConfig.MESSAGE.equals(type)) {
            // Security: captain identity is locked on join/reconnect; drop all mid-session PLAYER_PROFILE packets.
            session.receiveProfileUpdateLocked(from, m);
            return false;
        }

        return routeAuthenticatedHostMessage(from, m, type, now);
    }

    private boolean routeAuthenticatedHostMessage(MultiplayerSession.PeerConn from, MultiplayerMessage m,
                                                  String type, long now) {
        // Validate the supplied peer field before the generic router overwrites it.
        if (GroundRaidVfxSync.isRaid(m)) {
            GroundRaidVfxSync.routeFromGuest(session, from, m);
            return false;
        }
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
                session.addChatLine(MultiplayerProtocol.formatChatLine(sender, text));
                session.broadcast(m, from.id);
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
            session.partnerFleetQueue.add(m);
            session.latestPartnerFleet = m;
            session.latestPartnerFleetMs = now;
            // 0.9.0: Stamp sender peer ID so 3+ player peers attribute relayed FLEET_STATE cleanly!
            m.put("peer", from.id);
            // Host-assigned canonical name travels with the fleet state so map labels agree everywhere.
            m.put("callsign", from.displayName());
            session.broadcast(m, from.id);
            // 0.10.1: World authority is decided only by the debounced per-region table
            // (recomputeRegionsLocked). The old immediate handoff/reclaim here fought that table on
            // every fleet update, flipping authority back and forth several times per second.
            return !from.status.equals(prevStatus);
        } else if (MultiplayerProtocol.FLEET_ROSTER.equals(type)) {
            String h = m.get("hulls", "");
            from.hulls = h;
            session.peerHulls.put(from.id, h);
            if (session.partnerHulls == null || !session.partnerHulls.equals(h)) {
                session.partnerHulls = h;
                session.partnerHullsChanged = true;
            }
            session.broadcast(m, from.id);
            return false;
        } else if (CombatProtocol.isCombatMessage(type)) {
            // 1.1.0 security (HIGH #5): Unconditionally bind combat sender identity to the authenticated connection.
            m.put("from", from.id);
            String target = m.get("to", "");
            if (target.isEmpty()) {
                // 0.7.4: N-player (3-8) tactical battle broadcast to all connected peers + local host.
                session.broadcast(m, from.id);
                MultiplayerSession.enqueueBounded(session.liveCombatQueue, m, 400);
            } else {
                session.routeTargetedOrLocal(from, m, session.liveCombatQueue, 400);
            }
            return false;
        } else if (TradeProtocol.isTradeMessage(type)) {
            // 1.1.0 security (HIGH #5): Unconditionally stamp authenticated sender identity on all trade packets.
            m.put("peer", from.id);
            m.put("from", from.id);
            if (m.get("to", "").isEmpty()) session.broadcast(m, from.id);
            session.routeTargetedOrLocal(from, m, session.tradeQueue, 200);
            return false;
        } else if (NpcMirrorProtocol.NPC_DIALOG_HOLD.equals(type)) {
            // Item 8: Any player opening a fleet dialogue must freeze the fleet regardless of region authority.
            session.broadcast(m, from.id);
            MultiplayerSession.enqueueBounded(session.npcQueue, m, 400);
            return false;
        } else if (NpcMirrorProtocol.NPC_SNAPSHOT.equals(type) || NpcMirrorProtocol.NPC_ROSTER.equals(type)
                || NpcMirrorProtocol.NPC_CLEAR.equals(type)) {
            if (session.isPeerAuthorizedForRegionMessage(from.id, m)) {
                session.broadcast(m, from.id);
                MultiplayerSession.enqueueBounded(session.npcQueue, m, 400);
            }
            return false;
        } else if (Phase2Protocol.ENTITY_SNAPSHOT.equals(type) || Phase2Protocol.ENTITY_CLEAR.equals(type)
                || Phase2Protocol.ENTITY_EVENT.equals(type)) {
            if (Phase2Protocol.ENTITY_EVENT.equals(type) || session.isPeerAuthorizedForRegionMessage(from.id, m)) {
                MultiplayerSession.enqueueBounded(session.entityQueue, m, 400);
                session.broadcast(m, from.id);
            }
            return false;
        } else if (Phase2Protocol.NPC_BATTLE_START.equals(type) || Phase2Protocol.NPC_BATTLE_RESULT.equals(type)
                || Phase2Protocol.NPC_BATTLE_LOCK.equals(type)) {
            MultiplayerSession.enqueueBounded(session.battleQueue, m, 400);
            session.broadcast(m, from.id);
            return false;
        } else if (Phase2Protocol.QUEST_NPC_SNAPSHOT.equals(type) || Phase2Protocol.QUEST_NPC_ROSTER.equals(type)
                || Phase2Protocol.QUEST_NPC_CLEAR.equals(type)) {
            MultiplayerSession.enqueueBounded(session.questNpcQueue, m, 400);
            session.broadcast(m, from.id);
            return false;
        } else if (HyperspaceProtocol.isHyperspaceMessage(type)) {
            if (session.isPeerAuthorizedForRegionMessage(from.id, m)) {
                MultiplayerSession.enqueueBounded(session.hyperspaceQueue, m, 400);
                session.broadcast(m, from.id);
            }
            return false;
        } else if (FactionRepProtocol.isFactionRepMessage(type)) {
            if (MultiplayerSession.isHostOnlyCampaignMessage(type) && !from.id.equals(session.worldAuthorityPeerId)) {
                MultiplayerSession.log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return false;
            }
            MultiplayerSession.enqueueBounded(session.factionRepQueue, m, 400);
            session.broadcast(m, from.id);
            return false;
        } else if (WorldStateProtocol.isWorldStateMessage(type)) {
            if (MultiplayerSession.isHostOnlyCampaignMessage(type) && !from.id.equals(session.worldAuthorityPeerId)) {
                MultiplayerSession.log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return false;
            }
            MultiplayerSession.enqueueBounded(session.worldStateQueue, m, 400);
            session.broadcast(m, from.id);
            return false;
        } else if (MarketEconomyProtocol.isMarketEconomyMessage(type)) {
            MultiplayerSession.enqueueBounded(session.marketEconomyQueue, m, 400);
            session.broadcast(m, from.id);
            return false;
        } else if (WorldProgressProtocol.isWorldProgressMessage(type)) {
            MultiplayerSession.enqueueBounded(session.worldProgressQueue, m, 400);
            session.broadcast(m, from.id);
            return false;
        } else if (CampaignSpeedAndPauseController.MSG_RESUME.equals(type)) {
            MultiplayerSession.enqueueBounded(session.speedPauseQueue, m, 32);
            session.broadcast(m, from.id);
            return false;
        } else if (PlayerFactionProtocol.isPlayerFactionMessage(type)) {
            if (MultiplayerSession.isHostOnlyCampaignMessage(type) && !from.id.equals(session.worldAuthorityPeerId)) {
                MultiplayerSession.log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return false;
            }
            MultiplayerSession.enqueueBounded(session.playerFactionQueue, m, 200);
            session.broadcast(m, from.id);
            return false;
        } else if (SpaceEntitiesProtocol.isSpaceEntityMessage(type)) {
            MultiplayerSession.enqueueBounded(session.spaceEntityQueue, m, 400);
            session.broadcast(m, from.id);
            return false;
        } else if (com.makethefuture.multiplayer.net.SharedRadarProtocol.isRadarMessage(type)) {
            synchronized (session.radarQueue) { MultiplayerSession.enqueueBounded(session.radarQueue, m, 64); }
            session.broadcast(m, from.id);
            return false;
        } else if (com.makethefuture.multiplayer.net.MultiplayerQolProtocol.isQolMessage(type)) {
            synchronized (session.qolQueue) { MultiplayerSession.enqueueBounded(session.qolQueue, m, 128); }
            session.broadcast(m, from.id);
            return false;
        } else if (com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.isSharedScreenMessage(type)) {
            if (com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.isHostOnlySharedScreenMessage(type)) {
                MultiplayerSession.log.warn("Multiplayer: dropped Host-only SharedScreen message " + type + " from guest " + from.id);
                return false;
            }
            m.put("peer", from.id);
            synchronized (session.sharedScreenQueue) {
                MultiplayerSession.enqueueBounded(session.sharedScreenQueue, m, 256);
            }
            return false;
        } else if (com.makethefuture.multiplayer.net.SharedLootProtocol.isSharedLootMessage(type)) {
            // M5 security: drop Host-only loot packets from guests; stamp authenticated sender on client requests and never relay.
            if (com.makethefuture.multiplayer.net.SharedLootProtocol.isHostOnlyMessage(type)) {
                MultiplayerSession.log.warn("Multiplayer: dropped Host-only SharedLoot message " + type + " from guest " + from.id);
                return false;
            }
            if (com.makethefuture.multiplayer.net.SharedLootProtocol.isClientRequestMessage(type)) {
                m.put("from", from.id);
                synchronized (session.sharedLootQueue) { MultiplayerSession.enqueueBounded(session.sharedLootQueue, m, 128); }
            }
            return false;
        } else if (com.makethefuture.multiplayer.net.RiderProtocol.isRiderMessage(type)) {
            // 1.1.0 security (CRITICAL #2): Drop Host-only Rider/SharedFleet control packets from guests,
            // unconditionally stamp authenticated sender peer id, and never relay guest Rider packets to other guests.
            if (MultiplayerSession.isHostOnlyRiderMessage(type)) {
                MultiplayerSession.log.warn("Multiplayer: dropped Host-only Rider/SharedFleet message " + type + " from guest " + from.id);
                return false;
            }
            m.put("peer", from.id);
            synchronized (session.riderQueue) {
                MultiplayerSession.enqueueBounded(session.riderQueue, m, 128);
            }
            return false;
        } else if (ContactsAndWorldProtocol.isContactsOrWorldMgrMessage(type)) {
            if (MultiplayerSession.isHostOnlyCampaignMessage(type) && !from.id.equals(session.worldAuthorityPeerId)) {
                MultiplayerSession.log.warn("Multiplayer: dropped authority-only campaign message " + type + " from non-authority peer " + from.id);
                return false;
            }
            MultiplayerSession.enqueueBounded(session.contactsWorldQueue, m, 400);
            session.broadcast(m, from.id);
            return false;
        } else if (MultiplayerProtocol.CLOCK_SYNC.equals(type)) {
            RegionAuthorityModel.Snapshot snap = session.regionSnapshot;
            boolean ok = snap == null ? from.id.equals(session.worldAuthorityPeerId) : from.id.equals(snap.clockAuthorityPeerId);
            if (ok) {
                MultiplayerSession.enqueueBounded(session.clockSyncQueue, m, 16);
                session.broadcast(m, from.id);
            }
            return false;
        } else if (MultiplayerProtocol.ORBIT_SYNC.equals(type)) {
            if (session.isPeerAuthorizedForRegionMessage(from.id, m)) {
                MultiplayerSession.enqueueBounded(session.orbitSyncQueue, m, 64);
                session.broadcast(m, from.id);
            }
            return false;
        } else if (WorldDriftChecksumController.WORLD_DRIFT.equals(type)) {
            if (session.isPeerAuthorizedForRegionMessage(from.id, m)) {
                MultiplayerSession.enqueueBounded(session.worldDriftQueue, m, 64);
                session.broadcast(m, from.id);
            }
            return false;
        } else if (SharedMissionProtocol.isMissionMessage(type)) {
            // Host-authoritative validation & anti-spoofing for shared HubMission & contact sync
            if (SharedMissionProtocol.MISSION_OWNER_LEFT.equals(type)) {
                if (!from.id.equals(session.worldAuthorityPeerId)) {
                    MultiplayerSession.log.warn("Multiplayer: dropped MISSION_OWNER_LEFT from non-authority peer " + from.id);
                    return false;
                }
            } else if (SharedMissionProtocol.MISSION_SYNC.equals(type)) {
                String err = SharedMissionProtocol.validateSyncMessage(m);
                String owner = m.get("owner", m.get("peer", ""));
                if (err != null || !from.id.equals(owner)) {
                    MultiplayerSession.log.warn("Multiplayer: dropped invalid/spoofed MISSION_SYNC from " + from.id + " (" + err + ")");
                    return false;
                }
            } else if (SharedMissionProtocol.MISSION_STAGE_SYNC.equals(type)) {
                String err = SharedMissionProtocol.validateStageMessage(m);
                String by = m.get("by", "");
                if (err != null || (!by.isEmpty() && !from.id.equals(by))) {
                    MultiplayerSession.log.warn("Multiplayer: dropped invalid/spoofed MISSION_STAGE_SYNC from " + from.id + " (" + err + ")");
                    return false;
                }
            } else if (SharedMissionProtocol.MISSION_CONTACT_SYNC.equals(type)) {
                String err = SharedMissionProtocol.validateContactMessage(m);
                String owner = m.get("owner", "");
                if (err != null || (!owner.isEmpty() && !from.id.equals(owner))) {
                    MultiplayerSession.log.warn("Multiplayer: dropped invalid/spoofed MISSION_CONTACT_SYNC from " + from.id + " (" + err + ")");
                    return false;
                }
            } else if (SharedMissionProtocol.MISSION_DONE.equals(type)) {
                String err = SharedMissionProtocol.validateDoneMessage(m);
                if (err != null) {
                    MultiplayerSession.log.warn("Multiplayer: dropped invalid MISSION_DONE from " + from.id + " (" + err + ")");
                    return false;
                }
            } else if (SharedMissionProtocol.MISSION_COMPLETE.equals(type)) {
                String err = SharedMissionProtocol.validateCompleteRequest(m);
                String by = m.get("by", "");
                if (err != null || !from.id.equals(by)) {
                    MultiplayerSession.log.warn("Multiplayer: dropped invalid/spoofed MISSION_COMPLETE from " + from.id + " (" + err + ")");
                    return false;
                }
                session.routeTargetedOrLocal(from, m, session.missionQueue, 200);
                return false;
            }
            m.put("senderPeer", from.id);
            MultiplayerSession.enqueueBounded(session.missionQueue, m, 200);
            session.broadcast(m, from.id);
            return false;
        }
        return false;
        }

    void handleJoinerMessage(MultiplayerMessage m, long now) {
        String type = m.type;
        if (MultiplayerProtocol.HELLO_ACK.equals(type)) {
            MultiplayerProtocol.Hello h = MultiplayerProtocol.Hello.fromMessage(m);
            String answeredSessionId = h.sessionId;
            if (RiderHostDisconnectController.checkSession(RiderHostDisconnectController.get().isInGrace(),
                    session.lastHostSessionId, answeredSessionId) == RiderHostDisconnectController.SessionCheck.SESSION_ENDED) {
                MultiplayerSession.log.info("Multiplayer: host session guard | result=session-changed action=return-to-single-player");
                session.shutdownAll(null);
                RiderHostDisconnectController.get().onHostSessionEnded(Global.getSector());
                return;
            }
            if (h.protocol != MultiplayerProtocol.PROTOCOL_VERSION) {
                session.notice("Mod List Mismatch: Host uses a different Multiplayer version ("
                        + h.protocol + ", yours " + MultiplayerProtocol.PROTOCOL_VERSION + ").", 2);
                session.hostLink.send(new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", "different Multiplayer version"));
                session.shutdownAll(null);
                session.setState(MultiplayerSession.State.OFF);
                session.nextRetryMs = now + 15000;
                return;
            }
            session.partner = h;
            session.joinerProfiles.clear();
            if (m.get("portraitPath") != null || m.get("displayName") != null) {
                PlayerProfileConfig.Profile hostProfile = PlayerProfileConfig.decode(m, null, MultiplayerSession.HOST_PEER_ID);
                h.callsign = hostProfile.displayName;
                session.joinerProfiles.put(MultiplayerSession.HOST_PEER_ID, hostProfile);
            }
            String assignedYou = MultiplayerSession.sanitizeUntrustedLabel(m.get("you", "peer_1"), 64, "peer_1");
            if (MultiplayerSession.HOST_PEER_ID.equals(assignedYou)) assignedYou = "peer_1";
            session.myPeerId = assignedYou;
            session.worldAuthorityPeerId = m.get("auth", MultiplayerSession.HOST_PEER_ID);
            session.worldAuthorityName = m.get("authName", session.partnerDisplayName());
            session.sessionPvpEnabled = h.pvpEnabled;
            session.sessionSharedRadar = h.sharedRadar;
            session.sessionSharedSurveys = h.sharedSurveys;
            session.sessionLootSplit = h.lootSplit;
            if (h.lobbyName != null && !h.lobbyName.trim().isEmpty()) session.sessionLobbyName = h.lobbyName.trim();
            LiveCombatController.get().setPvpAllowed(session.sessionPvpEnabled);
            session.setState(MultiplayerSession.State.LINKED);
            session.lastHostSessionId = answeredSessionId == null ? "" : answeredSessionId.trim();
            WorldDriftChecksumController.get().noteGraceWindow("room-join");
            session.logSessionHeader("guest", session.getLocalPeerId());
            session.sendRiderRejoinCheckLocked();
            session.passwordRejectReported = false;
            session.joinFailureReported = false;
            session.lastPingSentMs = now;
            session.hostLink.send(new MultiplayerMessage(MultiplayerProtocol.PING).put("t", now));
            session.joinerRemotePeers.put(MultiplayerSession.HOST_PEER_ID,
                    new MultiplayerSession.RemotePeer(MultiplayerSession.HOST_PEER_ID, session.partnerDisplayName(), "", null, session.quality));
            session.notice("Connected to " + session.partnerDisplayName() + "'s Multiplayer game.", 1);
            session.checkPeerCompatibility(session.partnerDisplayName(), h);
            return;
        } else if (MultiplayerProtocol.REJECT.equals(type)) {
            String r = m.get("reason", "");
            if (MultiplayerProtocol.REJECT_WRONG_PASSWORD.equals(r)) {
                if (!session.passwordRejectReported) {
                    session.passwordRejectReported = true;
                    session.notice("Connection rejected: wrong room password.", 2);
                }
                session.shutdownAll(null);
                session.setState(MultiplayerSession.State.OFF);
                session.nextRetryMs = now + 10000;
                return;
            }
            session.lastRejectReason = r;
            if (MultiplayerProtocol.REJECT_MOD_MISMATCH.equals(r)) {
                String hostName = m.get("hostName", "Host");
                String hostGameVer = m.get("hostGameVer", "");
                String hostModVer = m.get("hostModVer", "");
                List<String> hostMods = MultiplayerProtocol.splitMods(m.get("hostMods", ""));
                List<String> clientMods = MultiplayerSession.localModList();
                session.lastModMismatchReport = new MultiplayerSession.ModMismatchReport(
                        hostName, hostGameVer, MultiplayerSession.localGameVersion(),
                        hostModVer, MultiplayerModPlugin.MOD_VERSION,
                        MultiplayerProtocol.buildAlphabeticalModComparison(hostMods, clientMods));
                session.pendingModMismatchReport = session.lastModMismatchReport;
                session.notice("Connection rejected: your enabled mods do not match " + hostName + ".", 2);
                session.shutdownAll(null);
                session.setState(MultiplayerSession.State.OFF);
                session.nextRetryMs = now + 60000;
                return;
            }
            if (MultiplayerProtocol.REJECT_BLOCKED.equals(r)) {
                String msg = "You were removed from this session by the host and cannot rejoin.";
                session.lastKickMessage = msg;
                session.notice(msg, 2);
                session.addSystemChatLine(msg);
                session.wanted = false;
                session.shutdownAll(null);
                session.clearRoster();
                session.setState(MultiplayerSession.State.OFF);
                session.nextRetryMs = Long.MAX_VALUE;
                return;
            }
            if ("full".equals(r)) session.notice("This Multiplayer game is full.", 2);
            else session.notice("The Host declined the Multiplayer connection" + (r.isEmpty() ? "." : ": " + r), 2);
            session.shutdownAll(null);
            session.setState(MultiplayerSession.State.OFF);
            session.nextRetryMs = now + MultiplayerSession.RETRY_INTERVAL_MS;
            return;
        } else if (MultiplayerProtocol.PING.equals(type)) {
            session.hostLink.send(new MultiplayerMessage(MultiplayerProtocol.PONG).put("t", m.get("t", "0")));
            return;
        } else if (MultiplayerProtocol.PONG.equals(type)) {
            long rtt = m.getLong("rtt", -1L);
            if (rtt >= 0L) {
                session.quality.addPingSample(rtt);
            } else {
                long sent = m.getLong("t", -1L);
                if (sent > 0 && now >= sent) session.quality.addPingSample(now - sent);
            }
            return;
        } else if (MultiplayerProtocol.KICK.equals(type)) {
            String to = m.get("to", "").trim();
            if (!to.isEmpty() && !to.equals(session.localPeerId())) return;
            String by = MultiplayerSession.sanitizeUntrustedLabel(m.get("by", "the Host"), 64, "the Host");
            boolean blocked = m.getBool("block", false);
            String reason = MultiplayerSession.sanitizeUntrustedLabel(m.get("reason", ""), 256, "");
            if (reason.isEmpty()) {
                reason = blocked
                        ? ("You were removed from the game by " + by + " and blocked from rejoining this session.")
                        : ("You were removed from the game by " + by + ".");
            }
            session.lastKickMessage = reason;
            session.lastRejectReason = blocked ? MultiplayerProtocol.REJECT_BLOCKED : "kicked";
            session.notice(reason, 3);
            MultiplayerSession.showCombatKickNotice(reason);
            session.addSystemChatLine(reason);
            session.wanted = false;
            session.shutdownAll(null);
            session.clearRoster();
            session.setState(MultiplayerSession.State.OFF);
            session.nextRetryMs = Long.MAX_VALUE;
            return;
        } else if (MultiplayerProtocol.BYE.equals(type)) {
            String r = m.get("reason", "");
            session.onJoinerLinkLost(now, r.isEmpty() ? "Host left" : "Host left: " + r);
            return;
        }

        if (session.state != MultiplayerSession.State.LINKED) return;
        routeLinkedJoinerMessage(m, type, now);
    }

    private void routeLinkedJoinerMessage(MultiplayerMessage m, String type, long now) {

        if (PlayerProfileConfig.MESSAGE.equals(type)) {
            // Security: reject mid-session PLAYER_PROFILE packets sent by a malicious Host.
            Global.getLogger(SessionMessageRouter.class).warn("Multiplayer: rejected mid-session PLAYER_PROFILE packet from Host (identity locked on join)");
            return;
        }
        if (MultiplayerProtocol.ROSTER.equals(type)) {
            String you = MultiplayerSession.sanitizeUntrustedLabel(m.get("you", ""), 64, "");
            if (!you.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(you)) session.myPeerId = you;
            String yourName = MultiplayerSession.sanitizeUntrustedLabel(m.get("yourName", ""), 64, "");
            if (!yourName.isEmpty() && (session.myCanonicalName == null || session.myCanonicalName.isEmpty())) {
                session.myCanonicalName = yourName;
            }
            String auth = m.get("auth", "");
            if (!auth.isEmpty() && !auth.equals(session.worldAuthorityPeerId)) {
                session.worldAuthorityPeerId = auth;
                session.worldAuthSerial++;
            }
            String authName = m.get("authName", "");
            if (!authName.isEmpty()) session.worldAuthorityName = authName;
            List<MultiplayerProtocol.PeerSummary> decodedPeers = MultiplayerProtocol.decodePeerRoster(m.get("peers", ""));
            if (decodedPeers.size() > 32) decodedPeers = new ArrayList<MultiplayerProtocol.PeerSummary>(decodedPeers.subList(0, 32));
            session.receiveRosterProfilesLocked(m, decodedPeers);
            session.applyRosterOnJoinerLocked(decodedPeers);
            session.sessionSharedRadar = m.getBool(com.makethefuture.multiplayer.net.SharedRadarProtocol.SESSION_KEY, session.sessionSharedRadar);
            session.sessionSharedSurveys = m.getBool(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.KEY_SHARED_SURVEYS, session.sessionSharedSurveys);
            session.sessionLootSplit = m.getBool(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.KEY_LOOT_SPLIT, session.sessionLootSplit);
        } else if (MultiplayerProtocol.WORLD_AUTH.equals(type)) {
            String prevAuth = session.worldAuthorityPeerId;
            String nextAuth = MultiplayerSession.sanitizeUntrustedLabel(m.get("auth", MultiplayerSession.HOST_PEER_ID), 64, MultiplayerSession.HOST_PEER_ID);
            session.worldAuthorityPeerId = nextAuth;
            session.worldAuthorityName = MultiplayerSession.sanitizeUntrustedLabel(m.get("name", ""), 64, "");
            if (!session.worldAuthorityPeerId.equals(prevAuth)) {
                session.worldAuthSerial++;
                WorldDriftChecksumController.get().noteGraceWindow("world-authority-handoff");
                MultiplayerSession.log.info(MultiplayerSession.formatAuthorityHandoff("world", "clock", session.worldAuthSerial, prevAuth, session.worldAuthorityPeerId));
            }
        } else if (MultiplayerProtocol.CHAT.equals(type)) {
            String text = MultiplayerProtocol.cleanChatText(m.get("text", ""));
            if (!text.isEmpty()) {
                if (m.getBool("sys", false)) {
                    session.addSystemChatLine(text);
                } else {
                    String sender = MultiplayerSession.sanitizeUntrustedLabel(m.get("sender", ""), 64, session.partnerDisplayName());
                    session.addChatLine(MultiplayerProtocol.formatChatLine(sender, text));
                }
            }
        } else if (MultiplayerProtocol.FLEET_ROSTER.equals(type)) {
            String pid = m.get("peer", MultiplayerSession.HOST_PEER_ID);
            String h = m.get("hulls", "");
            session.peerHulls.put(pid, h);
            if (MultiplayerSession.HOST_PEER_ID.equals(pid) && (session.partnerHulls == null || !session.partnerHulls.equals(h))) {
                session.partnerHulls = h;
                session.partnerHullsChanged = true;
            }
        } else if (MultiplayerProtocol.FLEET_STATE.equals(type)) {
            String pid = m.get("peer", MultiplayerSession.HOST_PEER_ID).trim();
            if (pid.isEmpty()) pid = MultiplayerSession.HOST_PEER_ID;
            if (session.myPeerId != null && session.myPeerId.equals(pid)) return; // never mirror self as a remote peer
            if (m.get("peer", "").isEmpty()) m.put("peer", pid);
            session.partnerFleetQueue.add(m);
            if (MultiplayerSession.HOST_PEER_ID.equals(pid) || session.latestPartnerFleet == null) {
                session.latestPartnerFleet = m;
                session.latestPartnerFleetMs = now;
                session.partnerStatus = m.get("status", "");
            }
            MultiplayerSession.RemotePeer prev = session.joinerRemotePeers.get(pid);
            String relayed = m.get("callsign", "").trim();
            PlayerProfileConfig.Profile knownProfile = session.joinerProfiles.get(pid);
            if (knownProfile != null) relayed = knownProfile.displayName;
            String name = !relayed.isEmpty() ? relayed
                    : prev != null ? prev.name : (MultiplayerSession.HOST_PEER_ID.equals(pid) ? session.partnerDisplayName() : "Player");
            ConnectionQuality q = MultiplayerSession.HOST_PEER_ID.equals(pid) ? session.quality : (prev != null ? prev.quality : new ConnectionQuality());
            long cr = m.getLong("cr", prev != null ? prev.credits : -1L);
            int sh = m.getInt("sh", prev != null ? prev.ships : -1);
            int col = m.getInt("col", prev != null ? prev.colonies : -1);
            int pm = MultiplayerSession.HOST_PEER_ID.equals(pid) ? session.quality.getPingMs() : (prev != null ? prev.pingMs : -1);
            float fr = m.getFloat("fuel", prev != null ? prev.fuelRatio : -1f);
            float sr = m.getFloat("sup", prev != null ? prev.supplyRatio : -1f);
            float sn = m.getFloat("supn", prev != null ? prev.supplies : -1f);
            float sd = m.getFloat("supd", prev != null ? prev.supplyDays : -1f);
            boolean sos = m.getBool("sos", false);
            // Only update peers that are either the Host or already present in the authoritative roster
            // (prevents departed/kicked peers' in-flight FLEET_STATE packets from creating ghost rows).
            if (MultiplayerSession.HOST_PEER_ID.equals(pid) || prev != null) {
                MultiplayerSession.RemotePeer relayedPeer = new MultiplayerSession.RemotePeer(pid, name, m.get("status", ""), m, q,
                        cr, sh, col, pm, m.get("loc", ""), m.getFloat("x", 0f), m.getFloat("y", 0f), fr, sr, sos,
                        m.get(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_OF, prev != null ? prev.riderOf : ""),
                        m.get(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_SHIP_ID, prev != null ? prev.riderShipId : ""),
                        sn, sd);
                session.joinerRemotePeers.put(pid, relayedPeer);
            }
        } else if (CombatProtocol.isCombatMessage(type)) {
            MultiplayerSession.enqueueBounded(session.liveCombatQueue, m, 400);
        } else if (TradeProtocol.isTradeMessage(type)) {
            MultiplayerSession.enqueueBounded(session.tradeQueue, m, 200);
        } else if (NpcMirrorProtocol.NPC_SNAPSHOT.equals(type) || NpcMirrorProtocol.NPC_ROSTER.equals(type)
                || NpcMirrorProtocol.NPC_CLEAR.equals(type)
                || NpcMirrorProtocol.NPC_DIALOG_HOLD.equals(type)) {
            MultiplayerSession.enqueueBounded(session.npcQueue, m, 400);
        } else if (Phase2Protocol.ENTITY_SNAPSHOT.equals(type) || Phase2Protocol.ENTITY_CLEAR.equals(type)
                || Phase2Protocol.ENTITY_EVENT.equals(type)) {
            MultiplayerSession.enqueueBounded(session.entityQueue, m, 400);
        } else if (Phase2Protocol.NPC_BATTLE_START.equals(type) || Phase2Protocol.NPC_BATTLE_RESULT.equals(type)
                || Phase2Protocol.NPC_BATTLE_LOCK.equals(type)) {
            MultiplayerSession.enqueueBounded(session.battleQueue, m, 400);
        } else if (Phase2Protocol.QUEST_NPC_SNAPSHOT.equals(type) || Phase2Protocol.QUEST_NPC_ROSTER.equals(type)
                || Phase2Protocol.QUEST_NPC_CLEAR.equals(type)) {
            MultiplayerSession.enqueueBounded(session.questNpcQueue, m, 400);
        } else if (HyperspaceProtocol.isHyperspaceMessage(type)) {
            MultiplayerSession.enqueueBounded(session.hyperspaceQueue, m, 400);
        } else if (FactionRepProtocol.isFactionRepMessage(type)) {
            MultiplayerSession.enqueueBounded(session.factionRepQueue, m, 400);
        } else if (WorldStateProtocol.isWorldStateMessage(type)) {
            MultiplayerSession.enqueueBounded(session.worldStateQueue, m, 400);
        } else if (MarketEconomyProtocol.isMarketEconomyMessage(type)) {
            MultiplayerSession.enqueueBounded(session.marketEconomyQueue, m, 400);
        } else if (WorldProgressProtocol.isWorldProgressMessage(type)) {
            MultiplayerSession.enqueueBounded(session.worldProgressQueue, m, 400);
        } else if (CampaignSpeedAndPauseController.MSG_RESUME.equals(type)) {
            MultiplayerSession.enqueueBounded(session.speedPauseQueue, m, 32);
        } else if (PlayerFactionProtocol.isPlayerFactionMessage(type)) {
            MultiplayerSession.enqueueBounded(session.playerFactionQueue, m, 200);
        } else if (SpaceEntitiesProtocol.isSpaceEntityMessage(type)) {
            MultiplayerSession.enqueueBounded(session.spaceEntityQueue, m, 400);
        } else if (com.makethefuture.multiplayer.net.SharedRadarProtocol.isRadarMessage(type)) {
            synchronized (session.radarQueue) { MultiplayerSession.enqueueBounded(session.radarQueue, m, 64); }
        } else if (com.makethefuture.multiplayer.net.MultiplayerQolProtocol.isQolMessage(type)) {
            synchronized (session.qolQueue) { MultiplayerSession.enqueueBounded(session.qolQueue, m, 128); }
        } else if (com.makethefuture.multiplayer.net.SharedLootProtocol.isSharedLootMessage(type)) {
            if (com.makethefuture.multiplayer.net.SharedLootProtocol.isHostOnlyMessage(type)) {
                synchronized (session.sharedLootQueue) { MultiplayerSession.enqueueBounded(session.sharedLootQueue, m, 128); }
            }
        } else if (ContactsAndWorldProtocol.isContactsOrWorldMgrMessage(type)) {
            MultiplayerSession.enqueueBounded(session.contactsWorldQueue, m, 400);
        } else if (MultiplayerProtocol.CLOCK_SYNC.equals(type)) {
            MultiplayerSession.enqueueBounded(session.clockSyncQueue, m, 16);
        } else if (MultiplayerProtocol.ORBIT_SYNC.equals(type)) {
            MultiplayerSession.enqueueBounded(session.orbitSyncQueue, m, 64);
        } else if (WorldDriftChecksumController.WORLD_DRIFT.equals(type)) {
            MultiplayerSession.enqueueBounded(session.worldDriftQueue, m, 64);
        } else if (MultiplayerProtocol.REGION_TABLE.equals(type)) {
            RegionAuthorityModel.Snapshot prevSnap = session.regionSnapshot;
            RegionAuthorityModel.Snapshot nextSnap = RegionAuthorityModel.decodeRegions(
                    m.get("clk", MultiplayerSession.HOST_PEER_ID), m.get("r", ""));
            session.regionSnapshot = nextSnap;
            session.worldAuthorityPeerId = nextSnap.clockAuthorityPeerId;
            session.worldAuthSerial++;
            if (session.logRegionAuthorityChanges(prevSnap, nextSnap)) {
                WorldDriftChecksumController.get().noteGraceWindow("region-authority-handoff");
            }
        } else if (SharedMissionProtocol.isMissionMessage(type)) {
            MultiplayerSession.enqueueBounded(session.missionQueue, m, 200);
        } else if (com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.isSharedScreenMessage(type)) {
            synchronized (session.sharedScreenQueue) {
                MultiplayerSession.enqueueBounded(session.sharedScreenQueue, m, 256);
            }
        } else if (com.makethefuture.multiplayer.net.RiderProtocol.isRiderMessage(type)) {
            if (com.makethefuture.multiplayer.net.RiderProtocol.RIDER_REJOIN_STATUS.equals(type)) {
                com.makethefuture.multiplayer.net.RiderProtocol.RiderRejoinStatus st =
                        com.makethefuture.multiplayer.net.RiderProtocol.RiderRejoinStatus.fromMessage(m);
                String me = session.myPeerId == null ? "" : session.myPeerId;
                if (st.riderPeerId.isEmpty() || me.isEmpty() || st.riderPeerId.equals(me)) {
                    session.riderRejoinStatus = st.ship;
                    MultiplayerSession.log.info("Multiplayer: RIDER_REJOIN_STATUS stored owner=" + st.ownerKey + " -> " + st.ship);
                }
            }
            synchronized (session.riderQueue) { MultiplayerSession.enqueueBounded(session.riderQueue, m, 128); }
        }
        }
}
