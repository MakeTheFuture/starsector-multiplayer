package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerQolProtocol;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.loading.CampaignPingSpec;
import com.fs.starfarer.api.util.Misc;

/**
 * Manages shared tactical map pings and distress signals across connected players.
 * Renders pulsing campaign pings + transient Intel markers with one-click "Set Course",
 * and auto-expires them cleanly.
 */
public final class MapPingController {
    private static final Logger log = Global.getLogger(MapPingController.class);
    private static final MapPingController INSTANCE = new MapPingController();
    public static MapPingController get() { return INSTANCE; }

    private static final long PULSE_INTERVAL_MS = 4500L;
    private static final long LOCAL_DISTRESS_DURATION_MS = 60_000L;

    private final MultiplayerQolProtocol.PingTracker tracker = new MultiplayerQolProtocol.PingTracker();
    private final Map<String, MapPingIntelPlugin> intelById = new LinkedHashMap<String, MapPingIntelPlugin>();
    private final Map<String, Long> lastPulseMs = new LinkedHashMap<String, Long>();
    private long pingSeq = 0L;
    private long localDistressUntilMs = 0L;

    private MapPingController() {}

    /** True if the local player recently sent a distress ping (broadcast in FLEET_STATE as "sos"). */
    public boolean isLocalDistressActive(long nowMs) {
        return nowMs < localDistressUntilMs;
    }

    public void clearLocalDistress() {
        localDistressUntilMs = 0L;
    }

    /** Drops a tactical waypoint or distress ping at the local player's fleet position and syncs it to teammates. */
    public MultiplayerQolProtocol.PingEntry sendLocalPing(SectorAPI sector, MultiplayerSession session, boolean distress, String label) {
        if (sector == null || session == null || !session.isLinked()) return null;
        if (!session.isHostSide() && session.isLocalSpectator()) return null;
        CampaignFleetAPI me = sector.getPlayerFleet();
        if (me == null || me.getContainingLocation() == null || me.getLocation() == null) return null;
        long now = System.currentTimeMillis();
        String locId = LocalFleetState.locationId(me.getContainingLocation());
        String myPeerId = session.localPeerId();
        String myName = MultiplayerSession.localPlayerDisplayName();
        String id = myPeerId + "-" + (++pingSeq) + "-" + (now % 100000L);
        String kind = distress ? MultiplayerQolProtocol.KIND_DISTRESS : MultiplayerQolProtocol.KIND_WAYPOINT;
        long dur = distress ? MultiplayerQolProtocol.DEFAULT_DISTRESS_DURATION_MS : MultiplayerQolProtocol.DEFAULT_WAYPOINT_DURATION_MS;
        MultiplayerQolProtocol.PingEntry entry = new MultiplayerQolProtocol.PingEntry(
                id, myPeerId, myName, locId, me.getLocation().x, me.getLocation().y, kind, label, now, dur);
        if (distress) {
            localDistressUntilMs = now + LOCAL_DISTRESS_DURATION_MS;
        }
        session.send(MultiplayerQolProtocol.pingMessage(entry));
        addPingLocal(sector, entry, now, true);
        return entry;
    }

    /** Called when a remote MAP_PING message arrives from a teammate. */
    public void onRemotePing(SectorAPI sector, MultiplayerMessage msg, long now) {
        if (sector == null || msg == null) return;
        MultiplayerQolProtocol.PingEntry entry = MultiplayerQolProtocol.decodePing(msg, now);
        if (entry == null) return;
        addPingLocal(sector, entry, now, false);
    }

    private void addPingLocal(SectorAPI sector, MultiplayerQolProtocol.PingEntry entry, long now, boolean isSelf) {
        if (!tracker.addOrUpdate(entry, now)) return;
        MapPingIntelPlugin old = intelById.remove(entry.id);
        if (old != null) MapPingIntelPlugin.removeInstance(old, sector);

        MapPingIntelPlugin intel = new MapPingIntelPlugin(entry);
        intelById.put(entry.id, intel);
        try {
            IntelManagerAPI im = sector.getIntelManager();
            if (im != null) im.addIntel(intel, true);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not add map ping intel", e);
        }
        spawnVisualPulse(sector, intel, entry);
        lastPulseMs.put(entry.id, Long.valueOf(now));

        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                String locName = resolveLocationName(sector, entry.locId);
                String note = entry.label.isEmpty() ? "" : " - " + entry.label;
                if (entry.isDistress()) {
                    String text = isSelf
                            ? "Distress signal sent in " + locName + note
                            : entry.senderName + " sent a Distress Signal in " + locName + note;
                    MultiplayerChatUI.recordSystemNotice(text);
                    ui.addMessage(text, Misc.getNegativeHighlightColor());
                } else {
                    String text = isSelf
                            ? "Waypoint ping dropped in " + locName + note
                            : entry.senderName + " pinged " + locName + note;
                    MultiplayerChatUI.recordSystemNotice(text);
                    ui.addMessage(text, Misc.getHighlightColor());
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** Called every frame from MultiplayerCampaignScript to expire old pings and re-pulse active ones. */
    public void advance(SectorAPI sector, MultiplayerSession session, long now) {
        if (sector == null || session == null || !session.isLinked()) {
            if (!intelById.isEmpty() || tracker.size() > 0) clearAll(sector);
            return;
        }
        List<MultiplayerQolProtocol.PingEntry> expired = tracker.pruneExpired(now);
        for (MultiplayerQolProtocol.PingEntry e : expired) {
            MapPingIntelPlugin p = intelById.remove(e.id);
            lastPulseMs.remove(e.id);
            if (p != null) MapPingIntelPlugin.removeInstance(p, sector);
        }
        // Re-ensure intel markers after a save and spawn periodic pulsing rings while in same location.
        IntelManagerAPI im = sector.getIntelManager();
        for (MultiplayerQolProtocol.PingEntry e : tracker.listActive(now)) {
            MapPingIntelPlugin p = intelById.get(e.id);
            if (p == null) {
                p = new MapPingIntelPlugin(e);
                intelById.put(e.id, p);
                if (im != null) im.addIntel(p, true);
            } else if (im != null && !im.hasIntel(p)) {
                im.addIntel(p, true);
            }
            Long prev = lastPulseMs.get(e.id);
            if (prev == null || now - prev.longValue() >= PULSE_INTERVAL_MS) {
                spawnVisualPulse(sector, p, e);
                lastPulseMs.put(e.id, Long.valueOf(now));
            }
        }
    }

    /** Dismisses a specific active ping locally. */
    public boolean dismissPing(String pingId, SectorAPI sector) {
        if (pingId == null || pingId.isEmpty()) return false;
        tracker.remove(pingId);
        lastPulseMs.remove(pingId);
        MapPingIntelPlugin p = intelById.remove(pingId);
        if (p != null) {
            MapPingIntelPlugin.removeInstance(p, sector);
            return true;
        }
        return false;
    }

    /** Sets course to the most recent active ping (convenient for tests and quick navigation). */
    public boolean setCourseToPing(String pingId) {
        MapPingIntelPlugin p = pingId != null ? intelById.get(pingId) : null;
        if (p == null && !intelById.isEmpty()) {
            List<MapPingIntelPlugin> list = new ArrayList<MapPingIntelPlugin>(intelById.values());
            p = list.get(list.size() - 1);
        }
        return p != null && p.setCourseToPing();
    }

    public List<MultiplayerQolProtocol.PingEntry> listActivePings(long now) {
        return tracker.listActive(now);
    }

    public void beforeSave(SectorAPI sector) {
        MapPingIntelPlugin.removeAll(sector);
    }

    public void clearAll(SectorAPI sector) {
        tracker.clear();
        intelById.clear();
        lastPulseMs.clear();
        localDistressUntilMs = 0L;
        MapPingIntelPlugin.removeAll(sector);
    }

    private void spawnVisualPulse(SectorAPI sector, MapPingIntelPlugin intel, MultiplayerQolProtocol.PingEntry entry) {
        try {
            if (sector == null || intel == null || entry == null) return;
            CampaignFleetAPI me = sector.getPlayerFleet();
            if (me == null || me.getContainingLocation() == null) return;
            LocationAPI targetLoc = PartnerFleetController.resolveLocation(sector, entry.locId);
            if (targetLoc != me.getContainingLocation()) return;
            SectorEntityToken token = intel.resolveCourseTarget();
            if (token == null) return;
            CampaignPingSpec spec = new CampaignPingSpec();
            spec.setColor(entry.isDistress() ? new Color(255, 90, 75, 255) : new Color(100, 225, 255, 255));
            spec.setRange(entry.isDistress() ? 900f : 600f);
            spec.setDuration(entry.isDistress() ? 2.2f : 1.6f);
            spec.setWidth(entry.isDistress() ? 10f : 7f);
            spec.setNum(entry.isDistress() ? 3 : 2);
            spec.setAlphaMult(0.95f);
            sector.addPing(token, spec);
        } catch (RuntimeException ignored) {}
    }

    private static String resolveLocationName(SectorAPI sector, String locId) {
        try {
            LocationAPI loc = PartnerFleetController.resolveLocation(sector, locId);
            if (loc == null) return locId;
            if (loc.isHyperspace()) return "Hyperspace";
            String n = loc.getName();
            return n == null || n.isEmpty() ? locId : n;
        } catch (RuntimeException e) {
            return locId;
        }
    }
}
