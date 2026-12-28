package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;

/**
 * 0.7.1: Manages one PartnerFleetController per connected remote peer so all players (2..8)
 * see every other player's stand-in fleet on the campaign map identically.
 */
public final class PartnerFleetRegistry {
    private final Map<String, PartnerFleetController> byPeer = new LinkedHashMap<String, PartnerFleetController>();
    private final PartnerFleetController fallback = new PartnerFleetController();

    public int peerCount() { return byPeer.size(); }

    public PartnerFleetController getOrCreate(String peerId) {
        String key = (peerId == null || peerId.isEmpty()) ? MultiplayerSession.HOST_PEER_ID : peerId;
        PartnerFleetController c = byPeer.get(key);
        if (c == null) {
            c = new PartnerFleetController(key);
            byPeer.put(key, c);
        }
        return c;
    }

    /** Returns that peer's own controller, or null when the peer id is empty or unknown (never another peer's). */
    public PartnerFleetController getForPeer(String peerId) {
        if (peerId == null || peerId.isEmpty()) return null;
        return byPeer.get(peerId);
    }

    public CampaignFleetAPI getFleetForPeer(String peerId) {
        PartnerFleetController c = getForPeer(peerId);
        return c == null ? null : c.getFleet();
    }

    /** Primary controller (for legacy single-partner callers such as FollowPartnerController). */
    public PartnerFleetController primary() {
        for (PartnerFleetController c : byPeer.values()) {
            if (c.getLastState() != null || c.getFleet() != null) return c;
        }
        return byPeer.isEmpty() ? fallback : byPeer.values().iterator().next();
    }

    /** Routes peer-tagged FLEET_STATE updates to each peer's own controller. */
    public void receive(List<MultiplayerMessage> updates) {
        if (updates == null || updates.isEmpty()) return;
        Map<String, List<MultiplayerMessage>> grouped = new LinkedHashMap<String, List<MultiplayerMessage>>();
        for (MultiplayerMessage m : updates) {
            if (m == null) continue;
            String pid = m.get("peer", MultiplayerSession.HOST_PEER_ID);
            if (pid.isEmpty()) pid = MultiplayerSession.HOST_PEER_ID;
            List<MultiplayerMessage> list = grouped.get(pid);
            if (list == null) {
                list = new ArrayList<MultiplayerMessage>();
                grouped.put(pid, list);
            }
            list.add(m);
        }
        for (Map.Entry<String, List<MultiplayerMessage>> e : grouped.entrySet()) {
            getOrCreate(e.getKey()).receive(e.getValue());
        }
    }

    /** Applies latest hull rosters for every peer. */
    public void applyRosters(Map<String, String> peerHulls) {
        if (peerHulls == null || peerHulls.isEmpty()) return;
        for (Map.Entry<String, String> e : peerHulls.entrySet()) {
            if (e.getValue() != null) {
                getOrCreate(e.getKey()).setRoster(e.getValue());
            }
        }
    }

    /** Advances all active peer controllers and removes any peer that disconnected. */
    public void advance(List<MultiplayerSession.RemotePeer> activePeers) {
        Set<String> activeIds = new LinkedHashSet<String>();
        if (activePeers != null) {
            for (MultiplayerSession.RemotePeer rp : activePeers) {
                if (rp != null && !rp.spectator && rp.id != null && !rp.id.isEmpty()) activeIds.add(rp.id);
            }
        }
        for (String pid : new ArrayList<String>(byPeer.keySet())) {
            if (!activeIds.contains(pid)) {
                PartnerFleetController removed = byPeer.remove(pid);
                if (removed != null) removed.reset();
            }
        }
        for (PartnerFleetController c : byPeer.values()) {
            c.advance();
        }
    }

    /** Every frame: keep mirrored partner sensor strength applied (Shared Radar). */
    public void reapplySensorStrength() {
        for (PartnerFleetController c : byPeer.values()) c.reapplySensorStrength();
    }

    public void beforeSave() {
        for (PartnerFleetController c : byPeer.values()) c.beforeSave();
        fallback.beforeSave();
    }

    public void afterSave() {
        for (PartnerFleetController c : byPeer.values()) c.afterSave();
        fallback.afterSave();
    }

    public void reset() {
        for (PartnerFleetController c : byPeer.values()) c.reset();
        byPeer.clear();
        fallback.reset();
        PartnerFleetController.clearBattleHiddenState();
    }

    public List<PartnerFleetController> all() {
        return Collections.unmodifiableList(new ArrayList<PartnerFleetController>(byPeer.values()));
    }
}
