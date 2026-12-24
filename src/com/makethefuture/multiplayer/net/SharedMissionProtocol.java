package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 0.7.3: Pure-Java protocol and state machine for Shared Missions & Bounties.
 *
 * Strictly separates:
 *  - Mission Owner: the single player who accepted the vanilla mission/bounty and runs the
 *    authoritative HubMission / BaseMissionIntel script (never double-spawns or double-runs).
 *  - Region Authority: whoever is currently simulating the target star system at 60 FPS.
 *
 * Any player (including a Region Authority who is NOT the Mission Owner) can complete an
 * objective or destroy a bounty target and send MISSION_COMPLETE back to the Mission Owner,
 * who finishes the mission once and broadcasts MISSION_DONE with the single shared credit payout
 * (never double-counting Shared Faction Reputation).
 */
public final class SharedMissionProtocol {
    public static final String MISSION_SYNC = "MISSION_SYNC";
    public static final String MISSION_COMPLETE = "MISSION_COMPLETE";
    public static final String MISSION_DONE = "MISSION_DONE";
    public static final String MISSION_OWNER_LEFT = "MISSION_OWNER_LEFT";
    public static final String MISSION_ITEM_SYNC = "MISSION_ITEM_SYNC";
    public static final String MISSION_ITEM_CONSUME = "MISSION_ITEM_CONSUME";
    public static final String MISSION_DIALOG_CHOICE = "MISSION_DIALOG_CHOICE";

    public static final String OUTCOME_COMPLETED = "completed";
    public static final String OUTCOME_FAILED = "failed";
    public static final String OUTCOME_ABANDONED = "abandoned";

    private SharedMissionProtocol() {}

    public static boolean isMissionMessage(String type) {
        return MISSION_SYNC.equals(type) || MISSION_COMPLETE.equals(type)
                || MISSION_DONE.equals(type) || MISSION_OWNER_LEFT.equals(type)
                || MISSION_ITEM_SYNC.equals(type) || MISSION_ITEM_CONSUME.equals(type)
                || MISSION_DIALOG_CHOICE.equals(type);
    }

    /** Generic metadata snapshot for one active shared mission or bounty (no hardcoded vanilla IDs). */
    public static final class MissionRecord {
        public final String missionId;
        public final String ownerPeerId;
        public final String ownerName;
        public final String title;
        public final String factionId;
        public final String targetLocId;
        public final String targetName;
        public final String stage;
        public final long rewardCredits;
        public final int daysLeft;
        public final boolean bounty;
        public final String summary;
        /** Peer id of the player who accepted / last updated this shared mission ("by"). */
        public String byPeerId = "";
        /** Display name of the player who accepted / last updated this shared mission ("byName"). */
        public String byName = "";

        public MissionRecord withBy(String peerId, String name) {
            this.byPeerId = nz(peerId);
            this.byName = nz(name).trim();
            return this;
        }

        /** Name to show as the player who accepted/updated the mission; falls back to the owner. */
        public String updatedByDisplayName() {
            return byName.isEmpty() ? ownerName : byName;
        }

        public MissionRecord(String missionId, String ownerPeerId, String ownerName, String title,
                             String factionId, String targetLocId, String targetName, String stage,
                             long rewardCredits, int daysLeft, boolean bounty, String summary) {
            this.missionId = nz(missionId);
            this.ownerPeerId = nz(ownerPeerId);
            this.ownerName = nz(ownerName).isEmpty() ? "Player" : ownerName.trim();
            this.title = nz(title).isEmpty() ? (bounty ? "Shared Bounty" : "Shared Mission") : title.trim();
            this.factionId = nz(factionId);
            this.targetLocId = nz(targetLocId);
            this.targetName = nz(targetName);
            this.stage = nz(stage).isEmpty() ? "Active" : stage.trim();
            this.rewardCredits = Math.max(0L, rewardCredits);
            this.daysLeft = daysLeft;
            this.bounty = bounty;
            this.summary = nz(summary);
        }

        public String signature() {
            return missionId + "|" + ownerPeerId + "|" + title + "|" + factionId + "|"
                    + targetLocId + "|" + targetName + "|" + stage + "|" + rewardCredits + "|"
                    + daysLeft + "|" + (bounty ? "1" : "0") + "|" + summary
                    + "|" + byPeerId + "|" + byName;
        }
    }

    public static MultiplayerMessage syncMessage(MissionRecord r) {
        return new MultiplayerMessage(MISSION_SYNC)
                .put("mid", r.missionId)
                .put("owner", r.ownerPeerId)
                .put("ownerName", r.ownerName)
                .put("title", r.title)
                .put("fac", r.factionId)
                .put("loc", r.targetLocId)
                .put("target", r.targetName)
                .put("stage", r.stage)
                .put("rew", r.rewardCredits)
                .put("days", r.daysLeft)
                .put("bounty", r.bounty)
                .put("desc", r.summary)
                .put("by", r.byPeerId.isEmpty() ? r.ownerPeerId : r.byPeerId)
                .put("byName", r.byName.isEmpty() ? r.ownerName : r.byName);
    }

    public static MissionRecord decodeSync(MultiplayerMessage m) {
        if (m == null) return null;
        String mid = m.get("mid", "");
        if (mid.isEmpty()) return null;
        return new MissionRecord(
                mid,
                m.get("owner", m.get("peer", "")),
                m.get("ownerName", "Player"),
                m.get("title", ""),
                m.get("fac", ""),
                m.get("loc", ""),
                m.get("target", ""),
                m.get("stage", "Active"),
                m.getLong("rew", 0L),
                m.getInt("days", -1),
                m.getBool("bounty", false),
                m.get("desc", "")).withBy(m.get("by", ""), m.get("byName", ""));
    }

    /** Sent by any player who completed an objective/bounty in their region back to the Mission Owner. */
    public static MultiplayerMessage completeRequest(String missionId, String ownerPeerId,
                                              String completedByPeerId, String completedByName,
                                              String targetLocId, String detail) {
        MultiplayerMessage m = new MultiplayerMessage(MISSION_COMPLETE)
                .put("mid", nz(missionId))
                .put("by", nz(completedByPeerId))
                .put("byName", nz(completedByName))
                .put("loc", nz(targetLocId))
                .put("detail", nz(detail));
        if (ownerPeerId != null && !ownerPeerId.isEmpty()) m.put("to", ownerPeerId);
        return m;
    }

    /** Broadcast by the Mission Owner when a mission finishes, fails, or is abandoned. */
    public static MultiplayerMessage doneMessage(String missionId, String title, String outcome,
                                          long sharedRewardCredits, String completedByName) {
        return new MultiplayerMessage(MISSION_DONE)
                .put("mid", nz(missionId))
                .put("title", nz(title))
                .put("out", nz(outcome))
                .put("rew", Math.max(0L, sharedRewardCredits))
                .put("byName", nz(completedByName));
    }

    public static MultiplayerMessage ownerLeftMessage(String ownerPeerId, String ownerName) {
        return new MultiplayerMessage(MISSION_OWNER_LEFT)
                .put("owner", nz(ownerPeerId))
                .put("ownerName", nz(ownerName));
    }

    /** Pure state tracker for shared missions on any peer, guarding against duplicate completions/payouts. */
    public static final class SharedMissionState {
        private final Map<String, MissionRecord> remoteMissions = new LinkedHashMap<String, MissionRecord>();
        private final Set<String> finishedMissionIds = new HashSet<String>();

        public synchronized void upsertRemote(MissionRecord r) {
            if (r == null || r.missionId.isEmpty()) return;
            if (finishedMissionIds.contains(r.missionId)) return;
            remoteMissions.put(r.missionId, r);
        }

        public synchronized MissionRecord getRemote(String missionId) {
            return remoteMissions.get(missionId);
        }

        public synchronized List<MissionRecord> listRemote() {
            return Collections.unmodifiableList(new ArrayList<MissionRecord>(remoteMissions.values()));
        }

        /**
         * Marks a mission finished once. Returns true ONLY on the first completion for this missionId,
         * guaranteeing single payout and zero duplicate notifications.
         */
        public synchronized boolean markFinishedOnce(String missionId) {
            if (missionId == null || missionId.isEmpty()) return false;
            remoteMissions.remove(missionId);
            return finishedMissionIds.add(missionId);
        }

        public synchronized boolean isFinished(String missionId) {
            return missionId != null && finishedMissionIds.contains(missionId);
        }

        /** Removes all remote missions owned by a disconnected peer and returns the removed records. */
        public synchronized List<MissionRecord> removeByOwner(String ownerPeerId) {
            List<MissionRecord> removed = new ArrayList<MissionRecord>();
            if (ownerPeerId == null || ownerPeerId.isEmpty()) return removed;
            List<String> keys = new ArrayList<String>();
            for (MissionRecord r : remoteMissions.values()) {
                if (ownerPeerId.equals(r.ownerPeerId)) {
                    keys.add(r.missionId);
                    removed.add(r);
                }
            }
            for (String k : keys) remoteMissions.remove(k);
            return removed;
        }

        public synchronized void clear() {
            remoteMissions.clear();
            finishedMissionIds.clear();
        }
    }

    /** One mission_item-tagged special item held in a player's fleet cargo (no hardcoded vanilla IDs). */
    public static final class MissionItemEntry {
        public final String peerId;
        public final String peerName;
        public final String specId;
        public final String data;
        public final String displayName;
        public final int qty;

        public MissionItemEntry(String peerId, String peerName, String specId, String data, String displayName, int qty) {
            this.peerId = nz(peerId);
            this.peerName = nz(peerName).isEmpty() ? "Player" : peerName.trim();
            this.specId = nz(specId);
            this.data = nz(data);
            this.displayName = nz(displayName).isEmpty() ? this.specId : displayName.trim();
            this.qty = Math.max(0, qty);
        }

        public String itemKey() {
            return specId + "|" + data;
        }
    }

    /** Pure-Java pool of mission_item special items held across connected peers. */
    public static final class MissionItemPool {
        private final Map<String, List<MissionItemEntry>> byPeer = new LinkedHashMap<String, List<MissionItemEntry>>();

        public synchronized void updatePeer(String peerId, List<MissionItemEntry> items) {
            if (peerId == null || peerId.isEmpty()) return;
            if (items == null || items.isEmpty()) {
                byPeer.remove(peerId);
            } else {
                byPeer.put(peerId, new ArrayList<MissionItemEntry>(items));
            }
        }

        public synchronized void removePeer(String peerId) {
            if (peerId != null) byPeer.remove(peerId);
        }

        public synchronized List<MissionItemEntry> listFromOtherPeers(String localPeerId) {
            List<MissionItemEntry> out = new ArrayList<MissionItemEntry>();
            for (Map.Entry<String, List<MissionItemEntry>> e : byPeer.entrySet()) {
                if (e.getKey().equals(localPeerId)) continue;
                for (MissionItemEntry item : e.getValue()) {
                    if (item != null && item.qty > 0 && !item.specId.isEmpty()) out.add(item);
                }
            }
            return out;
        }

        public synchronized MissionItemEntry findHolder(String localPeerId, String specId, String data) {
            String key = nz(specId) + "|" + nz(data);
            for (Map.Entry<String, List<MissionItemEntry>> e : byPeer.entrySet()) {
                if (e.getKey().equals(localPeerId)) continue;
                for (MissionItemEntry item : e.getValue()) {
                    if (item != null && item.qty > 0 && key.equals(item.itemKey())) return item;
                }
            }
            return null;
        }

        public synchronized void clear() {
            byPeer.clear();
        }
    }

    public static MultiplayerMessage missionItemsMessage(String peerId, String peerName, List<MissionItemEntry> items) {
        StringBuilder sb = new StringBuilder();
        if (items != null) {
            for (MissionItemEntry it : items) {
                if (it == null || it.specId.isEmpty() || it.qty <= 0) continue;
                if (sb.length() > 0) sb.append(';');
                sb.append(esc(it.specId)).append(',')
                  .append(esc(it.data)).append(',')
                  .append(esc(it.displayName)).append(',')
                  .append(it.qty);
            }
        }
        return new MultiplayerMessage(MISSION_ITEM_SYNC)
                .put("peer", nz(peerId))
                .put("peerName", nz(peerName))
                .put("items", sb.toString());
    }

    public static List<MissionItemEntry> decodeMissionItems(MultiplayerMessage m) {
        List<MissionItemEntry> out = new ArrayList<MissionItemEntry>();
        if (m == null) return out;
        String peerId = m.get("peer", "");
        String peerName = m.get("peerName", "Player");
        String raw = m.get("items", "");
        if (raw.isEmpty()) return out;
        for (String rec : raw.split(";")) {
            String[] f = rec.split(",", -1);
            if (f.length < 4) continue;
            String specId = unesc(f[0]);
            if (specId.isEmpty()) continue;
            int qty = 1;
            try { qty = Integer.parseInt(f[3].trim()); } catch (NumberFormatException ignored) {}
            if (qty > 0) {
                out.add(new MissionItemEntry(peerId, peerName, specId, unesc(f[1]), unesc(f[2]), qty));
            }
        }
        return out;
    }

    public static MultiplayerMessage missionItemConsumeMessage(String actorPeerId, String actorName,
                                                               String holderPeerId, String holderName,
                                                               String specId, String data, String displayName,
                                                               String missionContext) {
        return new MultiplayerMessage(MISSION_ITEM_CONSUME)
                .put("actor", nz(actorPeerId))
                .put("actorName", nz(actorName))
                .put("holder", nz(holderPeerId))
                .put("holderName", nz(holderName))
                .put("spec", nz(specId))
                .put("data", nz(data))
                .put("itemName", nz(displayName))
                .put("ctx", nz(missionContext));
    }

    public static MultiplayerMessage dialogChoiceMessage(String actorPeerId, String actorName,
                                                         String missionTitle, String detail) {
        return new MultiplayerMessage(MISSION_DIALOG_CHOICE)
                .put("by", nz(actorPeerId))
                .put("byName", nz(actorName))
                .put("title", nz(missionTitle))
                .put("detail", nz(detail));
    }

    /** Formats the plain-English notification/chat line when a teammate's mission_item was used. */
    public static String formatMissionItemUsedMessage(String actorName, String itemName,
                                                      String holderName, boolean recipientIsHolder) {
        String actor = nz(actorName).trim().isEmpty() ? "A player" : actorName.trim();
        String item = nz(itemName).trim().isEmpty() ? "a mission item" : itemName.trim();
        String holder = nz(holderName).trim().isEmpty() ? "a teammate" : holderName.trim();
        if (recipientIsHolder) {
            return actor + " completed a mission step (used " + item + " from your fleet).";
        }
        return actor + " completed a mission step (used " + item + " from " + holder + "'s fleet).";
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("%", "%25").replace(",", "%2C").replace(";", "%3B");
    }

    private static String unesc(String s) {
        if (s == null) return "";
        return s.replace("%3B", ";").replace("%2C", ",").replace("%25", "%");
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
