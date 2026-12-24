package com.makethefuture.multiplayer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.FactionRepProtocol;
import com.makethefuture.multiplayer.net.FactionRepProtocol.FactionDelta;
import com.makethefuture.multiplayer.net.FactionRepProtocol.FactionStanding;
import com.makethefuture.multiplayer.net.FactionRepProtocol.SyncTracker;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Shared Faction Reputation sync controller (0.5.0).
 *
 * Generic across all factions in {@link SectorAPI#getAllFactions()} (vanilla or modded).
 *  - On connect, Commander sends REP_SNAPSHOT for all known factions; Officer aligns local standings.
 *  - During play, either side's standing changes emit REP_DELTA without ping-pong loops.
 */
public final class FactionRepSyncController {
    private static final Logger log = Global.getLogger(FactionRepSyncController.class);
    private static final FactionRepSyncController INSTANCE = new FactionRepSyncController();

    /** How often local faction standings are polled for changes while linked. */
    private static final long POLL_INTERVAL_MS = 500L;
    /** Minimum standing shift from a partner to show a subtle campaign log message (1 rep point = 0.01). */
    private static final float NOTICE_THRESHOLD = 0.01f;

    private final SyncTracker tracker = new SyncTracker();
    private long seq = 0;
    private long lastPollMs = 0;
    private int lastLinkSerial = -1;
    private boolean saving = false;

    private FactionRepSyncController() {}

    public static FactionRepSyncController get() {
        return INSTANCE;
    }

    public void onLoad() {
        resetAll();
    }

    public void beforeSave() {
        saving = true;
    }

    public void afterSave() {
        saving = false;
    }

    public void resetAll() {
        tracker.reset();
        lastPollMs = 0;
        lastLinkSerial = -1;
        saving = false;
    }

    /** 0.7.1: Called when any new peer (Player 3..8) joins so they get the full faction standing snapshot. */
    public void triggerSnapshotForNewPeer() {
        tracker.reset();
    }

    /** Immediately polls and sends any local faction standing changes (e.g. hostility change right before combat). */
    public void pollNow() {
        lastPollMs = 0;
        advance();
    }

    public void advance() {
        if (saving) return;
        SectorAPI sector = Global.getSector();
        MultiplayerSession session = MultiplayerSession.get();
        if (sector == null) return;

        if (!session.isLinked()) {
            session.drainFactionRepUpdates();
            if (tracker.isInitialized() || lastLinkSerial != -1) {
                resetAll();
            }
            return;
        }

        // Detect a fresh link or reconnect so Commander re-sends REP_SNAPSHOT cleanly.
        int linkSerial = session.getLinkEndSerial();
        if (linkSerial != lastLinkSerial) {
            tracker.reset();
            lastLinkSerial = linkSerial;
            lastPollMs = 0;
        }

        String playerFactionId = getPlayerFactionId(sector);
        if (playerFactionId == null) return;

        // 1. Apply any incoming messages first so we don't poll stale local values over them.
        List<MultiplayerMessage> incoming = session.drainFactionRepUpdates();
        if (!incoming.isEmpty()) {
            Map<String, Float> local = captureLocalStandings(sector, playerFactionId);
            for (MultiplayerMessage m : incoming) {
                if (m == null) continue;
                if (FactionRepProtocol.REP_SNAPSHOT.equals(m.type)) {
                    if (MultiplayerConfig.ROLE_OFFICER.equals(session.getActiveRole())) {
                        List<FactionStanding> snap = FactionRepProtocol.decodeStandings(m.get("r", ""));
                        Map<String, Float> writes = tracker.applyRemoteSnapshot(snap, local);
                        applyWrites(sector, playerFactionId, writes, false);
                        for (Map.Entry<String, Float> w : writes.entrySet()) {
                            local.put(w.getKey(), w.getValue());
                        }
                        log.info("Multiplayer: aligned faction standings with Host (" + writes.size() + " updated)");
                    }
                } else if (FactionRepProtocol.REP_DELTA.equals(m.type)) {
                    List<FactionDelta> deltas = FactionRepProtocol.decodeDeltas(m.get("d", ""));
                    if (!tracker.isInitialized() && MultiplayerConfig.ROLE_COMMANDER.equals(session.getActiveRole())) {
                        tracker.seedFromLocal(local);
                    }
                    Map<String, Float> writes = tracker.applyRemoteDeltas(deltas, local);
                    applyWrites(sector, playerFactionId, writes, true);
                    for (Map.Entry<String, Float> w : writes.entrySet()) {
                        local.put(w.getKey(), w.getValue());
                    }
                }
            }
        }

        // 2. Commander sends initial REP_SNAPSHOT on fresh link.
        if (MultiplayerConfig.ROLE_COMMANDER.equals(session.getActiveRole()) && !tracker.isInitialized()) {
            Map<String, Float> local = captureLocalStandings(sector, playerFactionId);
            List<FactionStanding> snap = tracker.seedFromLocal(local);
            seq++;
            session.send(FactionRepProtocol.snapshotMessage(seq, snap));
            lastPollMs = System.currentTimeMillis();
            log.info("Multiplayer: sent initial faction standings (" + snap.size() + " factions)");
            return;
        }

        // 3. Periodic two-way local standing change detection (once initialized).
        long now = System.currentTimeMillis();
        if (tracker.isInitialized() && now - lastPollMs >= POLL_INTERVAL_MS) {
            lastPollMs = now;
            Map<String, Float> local = captureLocalStandings(sector, playerFactionId);
            List<FactionDelta> deltas = tracker.pollLocalChanges(local);
            if (!deltas.isEmpty()) {
                for (FactionDelta fd : deltas) {
                    if (fd != null && fd.resultingRel <= -0.5f) {
                        log.info("Multiplayer: syncing faction hostility for " + fd.factionId + " (rel=" + fd.resultingRel + ")");
                    }
                }
                seq++;
                session.send(FactionRepProtocol.deltaMessage(seq, deltas));
            }
        }
    }

    private static String getPlayerFactionId(SectorAPI sector) {
        FactionAPI pf = sector.getPlayerFaction();
        if (pf == null || pf.getId() == null || pf.getId().isEmpty()) return null;
        return pf.getId();
    }

    private static Map<String, Float> captureLocalStandings(SectorAPI sector, String playerFactionId) {
        Map<String, Float> out = new LinkedHashMap<String, Float>();
        List<FactionAPI> all = sector.getAllFactions();
        if (all == null) return out;
        for (FactionAPI f : all) {
            if (f == null || f.getId() == null || f.getId().isEmpty()) continue;
            if (playerFactionId.equals(f.getId())) continue;
            try {
                out.put(f.getId(), Float.valueOf(FactionRepProtocol.clampRel(f.getRelationship(playerFactionId))));
            } catch (RuntimeException e) {
                // Skip faction if relationship is unavailable.
            }
        }
        return out;
    }

    private static void applyWrites(
            SectorAPI sector,
            String playerFactionId,
            Map<String, Float> writes,
            boolean announce) {
        if (writes == null || writes.isEmpty()) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        for (Map.Entry<String, Float> e : writes.entrySet()) {
            FactionAPI f = sector.getFaction(e.getKey());
            if (f == null) continue;
            float before = f.getRelationship(playerFactionId);
            float after = FactionRepProtocol.clampRel(e.getValue().floatValue());
            try {
                f.setRelationship(playerFactionId, after);
                if (after <= -0.5f && before > -0.5f) {
                    log.info("Multiplayer: applied remote faction hostility for " + e.getKey() + " (" + before + " -> " + after + ")");
                }
            } catch (RuntimeException ex) {
                log.warn("Multiplayer: could not update standing for faction " + e.getKey(), ex);
                continue;
            }
            if (announce && ui != null && Math.abs(after - before) >= NOTICE_THRESHOLD) {
                int deltaPts = Math.round((after - before) * 100f);
                if (deltaPts != 0) {
                    String name = f.getDisplayName() != null && !f.getDisplayName().isEmpty()
                            ? f.getDisplayName() : f.getId();
                    String sign = deltaPts > 0 ? "+" : "";
                    MultiplayerChatUI.recordSystemNotice("Standing with " + name + " changed (" + sign + deltaPts + ").");
                    ui.addMessage("Multiplayer: Standing with " + name + " changed (" + sign + deltaPts + ").",
                            deltaPts > 0 ? Misc.getPositiveHighlightColor() : Misc.getNegativeHighlightColor());
                }
            }
        }
    }
}
