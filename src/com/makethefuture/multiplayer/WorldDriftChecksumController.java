package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RegionAuthorityModel;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;

/**
 * Periodic per-region world-drift checksum.
 *
 * Every CHECK_INTERVAL_MS the authority of each active region broadcasts WORLD_DRIFT for the locations it
 * shares, carrying a checksum of key region state: syncable custom objects (id + owner), NPC fleets (ids),
 * and the region epoch. Peers in that region compute the same checksum locally; a mismatch is logged and
 * triggers a resync (the object sync re-sends / re-applies its next snapshot straight away).
 */
public final class WorldDriftChecksumController {
    private static final Logger log = Global.getLogger(WorldDriftChecksumController.class);
    private static final WorldDriftChecksumController INSTANCE = new WorldDriftChecksumController();
    public static WorldDriftChecksumController get() { return INSTANCE; }

    public static final String WORLD_DRIFT = "WORLD_DRIFT";
    public static final long CHECK_INTERVAL_MS = 25000L;
    /** 0.10.1: settle window after room join, initial custom-entity sync, authority handoff, or combat return. */
    public static final long GRACE_WINDOW_MS = 20000L;

    private final Map<String, Long> lastSentByLoc = new HashMap<String, Long>();
    private final Map<String, Long> lastMismatchLogMs = new HashMap<String, Long>();
    private long graceUntilMs = 0L;
    private String graceReason = "";
    private long seq = 0;
    private int mismatches = 0;
    private int matches = 0;

    private WorldDriftChecksumController() {}

    public int getMismatches() { return mismatches; }
    public int getMatches() { return matches; }
    public long getGraceUntilMs() { return graceUntilMs; }
    public String getGraceReason() { return graceReason; }

    /** Starts or extends the transient-sync grace window so expected handoff/join transitions never log false drift. */
    public void noteGraceWindow(String reason) {
        noteGraceWindow(reason, System.currentTimeMillis(), GRACE_WINDOW_MS);
    }

    /** Testable overload with explicit clock and duration. */
    public void noteGraceWindow(String reason, long nowMs, long durationMs) {
        long until = nowMs + Math.max(0L, durationMs);
        if (until > graceUntilMs) {
            graceUntilMs = until;
            graceReason = reason == null ? "" : reason;
        }
    }

    public boolean isInGraceWindow(long nowMs) {
        return shouldSuppressMismatch(nowMs, graceUntilMs);
    }

    /** Pure: returns true when a checksum mismatch should be suppressed during an active settle/grace window. */
    public static boolean shouldSuppressMismatch(long nowMs, long graceUntilMs) {
        return nowMs < graceUntilMs;
    }

    /** Pure: FNV-1a 64-bit checksum over the sorted key state, returned as hex. */
    public static String checksum(List<String> entityKeys, List<String> npcIds, int epoch) {
        List<String> ents = new ArrayList<String>();
        if (entityKeys != null) ents.addAll(entityKeys);
        List<String> npcs = new ArrayList<String>();
        if (npcIds != null) npcs.addAll(npcIds);
        Collections.sort(ents);
        Collections.sort(npcs);
        StringBuilder sb = new StringBuilder();
        sb.append("ep=").append(epoch).append(";E=").append(ents.size()).append(':');
        for (String e : ents) sb.append(e).append(',');
        sb.append(";N=").append(npcs.size()).append(':');
        for (String n : npcs) sb.append(n).append(',');
        long h = 0xcbf29ce484222325L;
        String s = sb.toString();
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x100000001b3L;
        }
        return Long.toHexString(h);
    }

    /**
     * Pure: canonical id of one fleet for the drift checksum, or null when the fleet is not part of it.
     * Player and partner stand-in fleets and a non-authority client's hidden local NPC fleets are skipped;
     * mirrored NPC fleets (and quest mirrors) use the authority fleet id stored in their memory, so every
     * client hashes the same ids as the region authority.
     */
    static String canonicalNpcId(boolean playerOrPartner, boolean hiddenLocalNpc, String mirrorAuthorityId,
            String questMirrorAuthorityId, String localId) {
        if (playerOrPartner || hiddenLocalNpc) return null;
        if (mirrorAuthorityId != null && !mirrorAuthorityId.trim().isEmpty()) return mirrorAuthorityId.trim();
        if (questMirrorAuthorityId != null && !questMirrorAuthorityId.trim().isEmpty()) return questMirrorAuthorityId.trim();
        if (localId == null || localId.isEmpty()) return null;
        return localId;
    }

    /** Pure: true when both checksums are present and differ. */
    public static boolean isMismatch(String authoritySum, String localSum) {
        if (authoritySum == null || authoritySum.isEmpty() || localSum == null || localSum.isEmpty()) return false;
        return !authoritySum.equals(localSum);
    }

    public static MultiplayerMessage driftMessage(String loc, String reg, int ep, long seq, String sum, int entities, int npcs) {
        return new MultiplayerMessage(WORLD_DRIFT).put("loc", loc == null ? "" : loc).put("reg", reg == null ? "" : reg)
                .put("ep", ep).put("seq", seq).put("sum", sum == null ? "" : sum).put("ne", entities).put("nn", npcs);
    }

    /** Local key state of one location: syncable custom objects "id=faction" and non-player NPC fleet ids. */
    static String[] localChecksum(SectorAPI sector, LocationAPI loc, int epoch, int[] counts) {
        List<String> ents = new ArrayList<String>();
        List<String> npcs = new ArrayList<String>();
        try {
            for (com.makethefuture.multiplayer.net.Phase2Protocol.EntityState s : CustomEntitySyncController.capture(loc)) {
                ents.add(s.id + "=" + (s.faction == null ? "" : s.faction));
            }
        } catch (RuntimeException ignored) {}
        try {
            CampaignFleetAPI pf = sector.getPlayerFleet();
            for (CampaignFleetAPI f : loc.getFleets()) {
                if (f == null || f == pf || f.isDespawning()) continue;
                // Station fleets are tied to their station entity; player-built orbital stations carry a
                // locally generated id on every client, so they are not compared here.
                if (f.isStationMode()) continue;
                com.fs.starfarer.api.campaign.rules.MemoryAPI mem = f.getMemoryWithoutUpdate();
                boolean partner = PartnerFleetController.peerIdOf(f) != null
                        || (mem != null && mem.contains(PartnerFleetController.PARTNER_FLAG));
                boolean hiddenLocal = mem != null && mem.getBoolean(NpcMirrorController.HIDDEN_FLAG);
                String mirrorId = mem == null ? null : mem.getString(NpcMirrorController.MIRROR_FLAG);
                String questId = mem == null ? null : mem.getString(NpcMirrorController.QUEST_MIRROR_FLAG);
                String id = canonicalNpcId(partner, hiddenLocal, mirrorId, questId, f.getId());
                if (id != null) npcs.add(id);
            }
        } catch (RuntimeException ignored) {}
        if (counts != null) { counts[0] = ents.size(); counts[1] = npcs.size(); }
        return new String[] {checksum(ents, npcs, epoch)};
    }

    public void advance(SectorAPI sector, MultiplayerSession session, PartnerFleetRegistry registry) {
        if (sector == null || session == null || !session.isLinked()) return;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null || pf.getContainingLocation() == null) return;
        String myLocId = LocalFleetState.locationId(pf.getContainingLocation());
        long now = System.currentTimeMillis();

        if (session.isRegionAuthorityForLocation(myLocId)) {
            session.drainWorldDriftUpdates();
            LinkedHashMap<String, LocationAPI> locs = CustomEntitySyncController.sharedLocations(sector, null);
            for (Map.Entry<String, LocationAPI> e : locs.entrySet()) {
                if (!session.isRegionAuthorityForLocation(e.getKey())) continue;
                Long last = lastSentByLoc.get(e.getKey());
                if (last != null && now - last.longValue() < CHECK_INTERVAL_MS) continue;
                lastSentByLoc.put(e.getKey(), Long.valueOf(now));
                String reg = CustomEntitySyncController.regionIdForSnapshot(e.getKey());
                int ep = reg.isEmpty() ? 1 : session.getRegionEpoch(reg);
                int[] counts = new int[2];
                String sum = localChecksum(sector, e.getValue(), ep, counts)[0];
                session.send(driftMessage(e.getKey(), reg, ep, ++seq, sum, counts[0], counts[1]));
            }
            return;
        }

        for (MultiplayerMessage m : session.drainWorldDriftUpdates()) {
            if (!m.is(WORLD_DRIFT)) continue;
            String locId = m.get("loc", "");
            if (locId.isEmpty() || !locId.equals(myLocId)) continue; // only compare where we are
            String reg = m.get("reg", "");
            int ep = m.getInt("ep", 0);
            if (!CustomEntitySyncController.acceptEntitySnapshotRegion(locId, reg, ep, null, session.getRegionSnapshot())) continue;
            LocationAPI loc = PartnerFleetController.resolveLocation(sector, locId);
            if (loc == null) continue;
            int localEp = reg.isEmpty() ? ep : session.getRegionEpoch(reg);
            String local = localChecksum(sector, loc, ep > 0 ? ep : localEp, null)[0];
            if (isMismatch(m.get("sum", ""), local)) {
                if (shouldSuppressMismatch(now, graceUntilMs)) {
                    if (MultiplayerConfig.get().isVerboseLogging()) {
                        log.info("Multiplayer: world drift suppressed during grace window (" + graceReason
                                + ") in " + locId);
                    }
                    continue;
                }
                mismatches++;
                Long lastLog = lastMismatchLogMs.get(locId);
                if (lastLog == null || now - lastLog.longValue() > 10000L) {
                    lastMismatchLogMs.put(locId, Long.valueOf(now));
                    log.warn("Multiplayer: world drift detected in " + locId + " (authority " + m.get("sum", "")
                            + " vs local " + local + ", objects " + m.getInt("ne", -1) + ", NPC fleets "
                            + m.getInt("nn", -1) + "); requesting resync");
                    CrashForensicsRecorder.get().recordWarning("world_drift",
                            "loc=" + locId + " auth=" + m.get("sum", "") + " local=" + local
                            + " mismatches=" + mismatches);
                    if (mismatches >= 3) {
                        CrashForensicsRecorder.get().maybeTriggerAutoDump("world_drift");
                    }
                }
                CustomEntitySyncController.get().markCommanderDirty();
                CustomEntitySyncController.get().requestResync(locId);
            } else {
                matches++;
            }
        }
    }

    public void reset() {
        lastSentByLoc.clear();
        lastMismatchLogMs.clear();
        graceUntilMs = 0L;
        graceReason = "";
    }
}
