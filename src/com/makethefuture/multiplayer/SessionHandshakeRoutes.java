package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;

import com.fs.starfarer.api.Global;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;

/** Routes unauthenticated/session-lifecycle messages (HELLO, HELLO_ACK, REJECT, PING, PONG, KICK, BYE). */
final class SessionHandshakeRoutes {
    private final MultiplayerSession session;

    SessionHandshakeRoutes(MultiplayerSession session) {
        this.session = session;
    }

    boolean isHostHandshakeMessage(String type) {
        return MultiplayerProtocol.HELLO.equals(type)
                || MultiplayerProtocol.PING.equals(type)
                || MultiplayerProtocol.PONG.equals(type)
                || MultiplayerProtocol.BYE.equals(type);
    }

    /** Handles Host-side handshake/keepalive/disconnect messages. Returns true if roster changed. */
    boolean handleHost(MultiplayerSession.PeerConn from, MultiplayerMessage m, String type, long now) {
        if (MultiplayerProtocol.HELLO.equals(type)) {
            if (from.deferredHello != null && from.deferredHello != m) return false;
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
            // Only the Host's cosmeticMods list counts; anything sent by the Guest is ignored.
            java.util.Set<String> hostCosmetic = MultiplayerProtocol.normalizeCosmeticMods(MultiplayerConfig.get().cosmeticMods);
            if (!MultiplayerProtocol.isStrictModListMatch(localGameVer, MultiplayerModPlugin.MOD_VERSION, localMods,
                    h.gameVersion, h.modVersion, h.mods, hostCosmetic)) {
                MultiplayerMessage rej = new MultiplayerMessage(MultiplayerProtocol.REJECT)
                        .put("reason", MultiplayerProtocol.REJECT_MOD_MISMATCH)
                        .put("hostName", MultiplayerSession.localPlayerDisplayName())
                        .put("hostGameVer", localGameVer)
                        .put("hostModVer", MultiplayerModPlugin.MOD_VERSION)
                        .put("hostMods", MultiplayerProtocol.joinMods(localMods));
                if (!hostCosmetic.isEmpty()) {
                    rej.put("hostCosmeticMods", MultiplayerProtocol.joinCosmeticMods(hostCosmetic));
                }
                from.transport.send(rej);
                session.notice("Rejected " + (h.callsign == null || h.callsign.isEmpty() ? "player" : h.callsign)
                        + ": mod list does not match Host.", 2);
                session.removeHostPeerLocked(from.id, null);
                return false;
            }
            List<String> exempted = MultiplayerProtocol.exemptedModDifferences(localMods, h.mods, hostCosmetic);
            from.cosmeticExemptions = exempted.isEmpty()
                    ? java.util.Collections.<String>emptyList()
                    : java.util.Collections.unmodifiableList(new ArrayList<String>(exempted));
            if (!exempted.isEmpty()) {
                String whoLabel = (h.callsign == null || h.callsign.isEmpty()) ? "player" : h.callsign;
                MultiplayerSession.log.info("Multiplayer: accepted " + whoLabel
                        + " with host cosmeticMods exemptions: " + exempted);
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
                        if (deferHello(from, m, now)) return false;
                        from.deferredHello = null;
                        MultiplayerSession.log.warn("Multiplayer: rejected HELLO claiming active peer's nodeId (" + existing.id + ")");
                        from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", "duplicate active session"));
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
            if (session.server != null && !from.greeted) {
                int occupied = 0;
                for (MultiplayerSession.PeerConn existing : new ArrayList<MultiplayerSession.PeerConn>(session.peers.values())) {
                    if (existing == from || !existing.greeted) continue;
                    if (existing.transport != null && existing.transport.isOpen()) {
                        occupied++;
                    } else {
                        session.removeHostPeerLocked(existing.id, "disconnected");
                    }
                }
                if (occupied >= session.server.getMaxPeers()) {
                    if (deferHello(from, m, now)) return false;
                    from.deferredHello = null;
                    from.transport.send(new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", "full"));
                    session.notice("Another player tried to join, but this Multiplayer game is full.", 2);
                    session.removeHostPeerLocked(from.id, null);
                    return false;
                }
            }
            from.deferredHello = null;
            from.overflowHandshake = false;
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
        return false;
    }

    private boolean deferHello(MultiplayerSession.PeerConn from, MultiplayerMessage m, long now) {
        if (from.greeted) return false;
        if (from.deferredHello == null) {
            from.deferredHello = m;
            from.deferredHelloSinceMs = now;
            return true;
        }
        return now - from.deferredHelloSinceMs < MultiplayerSession.RECONNECT_GRACE_MS;
    }

    /** Handles Joiner-side handshake/keepalive/kick/disconnect messages. Returns true if handled. */
    boolean handleJoiner(MultiplayerMessage m, String type, long now) {
        if (MultiplayerProtocol.HELLO_ACK.equals(type)) {
            MultiplayerProtocol.Hello h = MultiplayerProtocol.Hello.fromMessage(m);
            String answeredSessionId = h.sessionId;
            if (RiderHostDisconnectController.checkSession(RiderHostDisconnectController.get().isInGrace(),
                    session.lastHostSessionId, answeredSessionId) == RiderHostDisconnectController.SessionCheck.SESSION_ENDED) {
                MultiplayerSession.log.info("Multiplayer: host session guard | result=session-changed action=return-to-single-player");
                session.shutdownAll(null);
                RiderHostDisconnectController.get().onHostSessionEnded(Global.getSector());
                return true;
            }
            if (h.protocol != MultiplayerProtocol.PROTOCOL_VERSION) {
                session.notice("Mod List Mismatch: Host uses a different Multiplayer version ("
                        + h.protocol + ", yours " + MultiplayerProtocol.PROTOCOL_VERSION + ").", 2);
                session.hostLink.send(new MultiplayerMessage(MultiplayerProtocol.REJECT).put("reason", "different Multiplayer version"));
                session.shutdownAll(null);
                session.setState(MultiplayerSession.State.OFF);
                session.nextRetryMs = now + 15000;
                return true;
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
            session.sessionSharedRadar = h.sharedRadar;
            if (h.lobbyName != null && !h.lobbyName.trim().isEmpty()) session.sessionLobbyName = h.lobbyName.trim();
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
            return true;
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
                return true;
            }
            session.lastRejectReason = r;
            if (MultiplayerProtocol.REJECT_MOD_MISMATCH.equals(r)) {
                String hostName = m.get("hostName", "Host");
                String hostGameVer = m.get("hostGameVer", "");
                String hostModVer = m.get("hostModVer", "");
                List<String> hostMods = MultiplayerProtocol.splitMods(m.get("hostMods", ""));
                java.util.Set<String> hostCosmetic = MultiplayerProtocol.splitCosmeticMods(m.get("hostCosmeticMods", ""));
                List<String> clientMods = MultiplayerSession.localModList();
                session.lastModMismatchReport = new MultiplayerSession.ModMismatchReport(
                        hostName, hostGameVer, MultiplayerSession.localGameVersion(),
                        hostModVer, MultiplayerModPlugin.MOD_VERSION,
                        MultiplayerProtocol.buildAlphabeticalModComparison(hostMods, clientMods, hostCosmetic),
                        hostCosmetic);
                session.pendingModMismatchReport = session.lastModMismatchReport;
                session.notice("Connection rejected: your enabled mods do not match " + hostName + ".", 2);
                session.shutdownAll(null);
                session.setState(MultiplayerSession.State.OFF);
                session.nextRetryMs = now + 60000;
                return true;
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
                return true;
            }
            if ("full".equals(r)) session.notice("This Multiplayer game is full.", 2);
            else session.notice("The Host declined the Multiplayer connection" + (r.isEmpty() ? "." : ": " + r), 2);
            session.shutdownAll(null);
            session.setState(MultiplayerSession.State.OFF);
            session.nextRetryMs = now + MultiplayerSession.RETRY_INTERVAL_MS;
            return true;
        } else if (MultiplayerProtocol.PING.equals(type)) {
            session.hostLink.send(new MultiplayerMessage(MultiplayerProtocol.PONG).put("t", m.get("t", "0")));
            return true;
        } else if (MultiplayerProtocol.PONG.equals(type)) {
            long rtt = m.getLong("rtt", -1L);
            if (rtt >= 0L) {
                session.quality.addPingSample(rtt);
            } else {
                long sent = m.getLong("t", -1L);
                if (sent > 0 && now >= sent) session.quality.addPingSample(now - sent);
            }
            return true;
        } else if (MultiplayerProtocol.KICK.equals(type)) {
            String to = m.get("to", "").trim();
            if (!to.isEmpty() && !to.equals(session.localPeerId())) return true;
            String by = MultiplayerSession.sanitizeUntrustedLabel(m.get("by", "the Host"), 64, "the Host");
            boolean blocked = m.getBool("block", false);
            String reason = MultiplayerSession.sanitizeUntrustedLabel(m.get("reason", ""), 256, "");
            if (reason.isEmpty()) {
                reason = MultiplayerSession.formatKickNotification(by, blocked, "");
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
            return true;
        } else if (MultiplayerProtocol.BYE.equals(type)) {
            String r = m.get("reason", "");
            session.onJoinerLinkLost(now, r.isEmpty() ? "Host left" : "Host left: " + r);
            return true;
        }
        return false;
    }
}
