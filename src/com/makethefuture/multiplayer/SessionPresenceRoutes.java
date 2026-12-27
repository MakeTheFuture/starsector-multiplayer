package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;

import com.makethefuture.multiplayer.net.ConnectionQuality;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.makethefuture.multiplayer.net.MultiplayerQolProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.SharedRadarProtocol;

/** Routes player presence, roster, chat, world-authority updates, and fleet state/roster packets. */
final class SessionPresenceRoutes {
    private final MultiplayerSession session;

    SessionPresenceRoutes(MultiplayerSession session) {
        this.session = session;
    }

    boolean isHostPresenceMessage(String type) {
        return MultiplayerProtocol.CHAT.equals(type)
                || MultiplayerProtocol.FLEET_STATE.equals(type)
                || MultiplayerProtocol.FLEET_ROSTER.equals(type);
    }

    /** Handles Host-side presence messages. Returns true if roster changed. */
    boolean handleHost(MultiplayerSession.PeerConn from, MultiplayerMessage m, String type, long now) {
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
            String rOf = m.get(RiderProtocol.KEY_RIDER_OF, "");
            if (!rOf.isEmpty()) from.riderOf = rOf;
            String rShip = m.get(RiderProtocol.KEY_RIDER_SHIP_ID, "");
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
        }
        return false;
    }

    /** Handles Joiner-side presence messages. Returns true if handled. */
    boolean handleJoiner(MultiplayerMessage m, String type, long now) {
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
            session.sessionSharedRadar = m.getBool(SharedRadarProtocol.SESSION_KEY, session.sessionSharedRadar);
            session.sessionSharedSurveys = m.getBool(MultiplayerQolProtocol.KEY_SHARED_SURVEYS, session.sessionSharedSurveys);
            session.sessionLootSplit = m.getBool(MultiplayerQolProtocol.KEY_LOOT_SPLIT, session.sessionLootSplit);
            return true;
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
            return true;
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
            return true;
        } else if (MultiplayerProtocol.FLEET_ROSTER.equals(type)) {
            String pid = m.get("peer", MultiplayerSession.HOST_PEER_ID);
            String h = m.get("hulls", "");
            session.peerHulls.put(pid, h);
            if (MultiplayerSession.HOST_PEER_ID.equals(pid) && (session.partnerHulls == null || !session.partnerHulls.equals(h))) {
                session.partnerHulls = h;
                session.partnerHullsChanged = true;
            }
            return true;
        } else if (MultiplayerProtocol.FLEET_STATE.equals(type)) {
            String pid = m.get("peer", MultiplayerSession.HOST_PEER_ID).trim();
            if (pid.isEmpty()) pid = MultiplayerSession.HOST_PEER_ID;
            if (session.myPeerId != null && session.myPeerId.equals(pid)) return true; // never mirror self as a remote peer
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
                        m.get(RiderProtocol.KEY_RIDER_OF, prev != null ? prev.riderOf : ""),
                        m.get(RiderProtocol.KEY_RIDER_SHIP_ID, prev != null ? prev.riderShipId : ""),
                        sn, sd);
                session.joinerRemotePeers.put(pid, relayedPeer);
            }
            return true;
        }
        return false;
    }
}
