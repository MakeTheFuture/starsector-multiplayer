package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 0.7.3 / 1.1.0 (M5): Pure-Java protocol and Host-authoritative state machine for Shared
 * Missions, Bounties, Bar & Contact HubMissions, and Mission-Spawned Comm Directory Contacts.
 *
 * Strictly separates:
 *  - Mission Owner: the single player who accepted the vanilla mission/bounty and runs the
 *    authoritative HubMission / BaseMissionIntel script (never double-spawns or double-runs).
 *  - Host Authority: validates accepted missions, locks authoritative reward caps, enforces
 *    monotonic stage progression, deduplicates Comm Directory contact spawns, and enforces
 *    strict single-payout conservation against both malicious clients and forged payloads.
 *  - Region Authority: whoever is currently simulating the target star system at 60 FPS.
 */
public final class SharedMissionProtocol {
    public static final String MISSION_SYNC = "MISSION_SYNC";
    public static final String MISSION_STAGE_SYNC = "MISSION_STAGE_SYNC";
    public static final String MISSION_CONTACT_SYNC = "MISSION_CONTACT_SYNC";
    public static final String MISSION_COMPLETE = "MISSION_COMPLETE";
    public static final String MISSION_DONE = "MISSION_DONE";
    public static final String MISSION_OWNER_LEFT = "MISSION_OWNER_LEFT";
    public static final String MISSION_ITEM_SYNC = "MISSION_ITEM_SYNC";
    public static final String MISSION_ITEM_CONSUME = "MISSION_ITEM_CONSUME";
    public static final String MISSION_DIALOG_CHOICE = "MISSION_DIALOG_CHOICE";
    public static final String MISSION_UNLOCKS = "MISSION_UNLOCKS";
    public static final String MISSION_STORY_START = "MISSION_STORY_START";

    public static boolean isHostOnlyStoryMessage(String type) {
        return MISSION_UNLOCKS.equals(type) || MISSION_STORY_START.equals(type);
    }

    /** The Janus Device is unique and is never copied through mission-item sharing. */
    public static boolean isUniqueMissionItem(String specId) {
        return specId != null && com.fs.starfarer.api.impl.campaign.ids.Items.JANUS.equalsIgnoreCase(specId.trim());
    }

    public static boolean isNoticeText(String s, int max) {
        if (s == null || s.trim().isEmpty() || s.length() > max) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isISOControl(c) || c == ' ' || c == ' '
                    || Character.getType(c) == Character.FORMAT) return false;
        }
        return true;
    }

    public static final String OUTCOME_COMPLETED = "completed";
    public static final String OUTCOME_FAILED = "failed";
    public static final String OUTCOME_ABANDONED = "abandoned";

    // Security & DoS bounds (Malicious-Host + Malicious-Player threat model)
    public static final int MAX_ID_LEN = 96;
    public static final int MAX_NAME_LEN = 128;
    public static final int MAX_STAGE_LEN = 160;
    public static final int MAX_SUMMARY_LEN = 320;
    public static final long MAX_REWARD_CREDITS = 10_000_000L;
    public static final int MAX_STAGE_STEP = 1;
    public static final int MAX_ACTIVE_MISSIONS = 128;
    public static final int MAX_SYNCED_CONTACTS = 256;
    public static final int MAX_PARTICIPANTS = 32;

    private static final Map<String, Integer> CONTACT_STATE_RANK = new HashMap<String, Integer>();
    static {
        CONTACT_STATE_RANK.put("", 0);
        CONTACT_STATE_RANK.put("POTENTIAL", 1);
        CONTACT_STATE_RANK.put("NON_PRIORITY", 2);
        CONTACT_STATE_RANK.put("PRIORITY", 3);
        CONTACT_STATE_RANK.put("SUSPENDED", 4);
        CONTACT_STATE_RANK.put("LOST_CONTACT", 5);
        CONTACT_STATE_RANK.put("LOST_CONTACT_DECIV", 6);
    }

    private SharedMissionProtocol() {}

    public static boolean isMissionMessage(String type) {
        return MISSION_SYNC.equals(type)
                || MISSION_STAGE_SYNC.equals(type)
                || MISSION_CONTACT_SYNC.equals(type)
                || MISSION_COMPLETE.equals(type)
                || MISSION_DONE.equals(type)
                || MISSION_OWNER_LEFT.equals(type)
                || MISSION_ITEM_SYNC.equals(type)
                || MISSION_ITEM_CONSUME.equals(type)
                || MISSION_DIALOG_CHOICE.equals(type)
                || isHostOnlyStoryMessage(type);
    }

    // -------------------------------------------------------------------------
    // Strict input & wire payload validation helpers
    // -------------------------------------------------------------------------

    public static boolean isValidId(String id) {
        if (id == null || id.isEmpty() || id.length() > MAX_ID_LEN) return false;
        if (id.contains("..")) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (c < 0x20 || c == 0x7F) return false;
        }
        return true;
    }

    public static boolean isValidOptionalId(String id) {
        if (id == null || id.isEmpty()) return true;
        return isValidId(id);
    }

    public static boolean isValidBoundedText(String s, int maxLen) {
        if (s == null) return true;
        if (s.length() > maxLen) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\0' || (c < 0x20 && c != '\t') || c == 0x7F) return false;
        }
        return true;
    }

    public static boolean isValidOutcome(String outcome) {
        return OUTCOME_COMPLETED.equals(outcome)
                || OUTCOME_FAILED.equals(outcome)
                || OUTCOME_ABANDONED.equals(outcome);
    }

    public static boolean isValidContactState(String state) {
        return state != null && CONTACT_STATE_RANK.containsKey(state);
    }

    public static boolean isValidHubMissionType(String hmType) {
        return hmType == null || hmType.isEmpty()
                || "bar".equals(hmType) || "contact".equals(hmType) || "bounty".equals(hmType);
    }

    /** Returns null if valid, or a non-null rejection reason string. */
    public static String validateSyncMessage(MultiplayerMessage m) {
        if (m == null) return "null_message";
        if (validateScope(m) != null) return "invalid_mission_scope";
        if (!numeric(m.get("rew"), false) || !numeric(m.get("sseq"), false)
                || !numeric(m.get("days"), true)) return "invalid_mission_number";
        String mid = m.get("mid", "");
        if (!isValidId(mid)) return "invalid_mission_id";
        String owner = m.get("owner", m.get("peer", ""));
        if (!isValidOptionalId(owner)) return "invalid_owner_id";
        if (!isValidBoundedText(m.get("ownerName", ""), MAX_NAME_LEN)) return "oversized_owner_name";
        if (!isValidBoundedText(m.get("title", ""), MAX_NAME_LEN)) return "oversized_title";
        if (!isValidOptionalId(m.get("fac", ""))) return "invalid_faction_id";
        if (!isValidOptionalId(m.get("loc", ""))) return "invalid_loc_id";
        if (!isValidBoundedText(m.get("target", ""), MAX_NAME_LEN)) return "oversized_target";
        if (!isValidBoundedText(m.get("stage", ""), MAX_STAGE_LEN)) return "oversized_stage";
        if (!isValidBoundedText(m.get("desc", ""), MAX_SUMMARY_LEN)) return "oversized_summary";
        if (!isValidOptionalId(m.get("by", ""))) return "invalid_by_id";
        if (!isValidBoundedText(m.get("byName", ""), MAX_NAME_LEN)) return "oversized_by_name";
        if (!isValidHubMissionType(m.get("hmType", ""))) return "invalid_hub_mission_type";
        if (!isValidOptionalId(m.get("vmid", ""))) return "invalid_vanilla_mission_id";
        if (!isValidBoundedText(m.get("skey", ""), MAX_STAGE_LEN)) return "oversized_stage_key";
        if (!isValidOptionalId(m.get("cpid", ""))) return "invalid_contact_person_id";
        if (!isValidOptionalId(m.get("cmid", ""))) return "invalid_contact_market_id";
        long rew = m.getLong("rew", 0L);
        if (rew < 0L || rew > MAX_REWARD_CREDITS) return "invalid_reward_amount";
        int sseq = m.getInt("sseq", 0);
        if (sseq < 0 || sseq > 10000) return "invalid_stage_seq";
        return null;
    }

    private static boolean numeric(String value, boolean negativeAllowed) {
        if (value == null) return true;
        if (value.isEmpty() || value.length() > 12) return false;
        int start = negativeAllowed && value.charAt(0) == '-' ? 1 : 0;
        if (start == value.length()) return false;
        for (int i = start; i < value.length(); i++) {
            if (value.charAt(i) < '0' || value.charAt(i) > '9') return false;
        }
        return true;
    }

    /** Returns null if valid, or a non-null rejection reason string. */
    public static String validateStageMessage(MultiplayerMessage m) {
        if (m == null) return "null_message";
        if (validateScope(m) != null) return "invalid_mission_scope";
        if (!isValidId(m.get("mid", ""))) return "invalid_mission_id";
        int sseq = m.getInt("sseq", -1);
        if (sseq < 1 || sseq > 10000) return "invalid_stage_seq";
        if (!isValidBoundedText(m.get("skey", ""), MAX_STAGE_LEN)) return "oversized_stage_key";
        if (!isValidBoundedText(m.get("stage", ""), MAX_STAGE_LEN)) return "oversized_stage";
        if (!isValidOptionalId(m.get("loc", ""))) return "invalid_loc_id";
        if (!isValidBoundedText(m.get("target", ""), MAX_NAME_LEN)) return "oversized_target";
        if (!isValidOptionalId(m.get("by", ""))) return "invalid_by_id";
        if (!isValidBoundedText(m.get("byName", ""), MAX_NAME_LEN)) return "oversized_by_name";
        return null;
    }

    /** Returns null if valid, or a non-null rejection reason string. */
    public static String validateContactMessage(MultiplayerMessage m) {
        if (m == null) return "null_message";
        if (!isValidId(m.get("cid", ""))) return "invalid_contact_person_id";
        if (!isValidOptionalId(m.get("mid", ""))) return "invalid_mission_id";
        if (!isValidId(m.get("mkt", ""))) return "invalid_market_id";
        if (!isValidBoundedText(m.get("fn", ""), MAX_NAME_LEN)) return "oversized_first_name";
        if (!isValidBoundedText(m.get("ln", ""), MAX_NAME_LEN)) return "oversized_last_name";
        if (!isValidBoundedText(m.get("rk", ""), MAX_NAME_LEN)) return "oversized_rank";
        if (!isValidBoundedText(m.get("pt", ""), MAX_NAME_LEN)) return "oversized_post";
        if (!isValidOptionalId(m.get("fac", ""))) return "invalid_faction_id";
        if (!isValidBoundedText(m.get("img", ""), MAX_SUMMARY_LEN)) return "oversized_portrait";
        if (!isValidBoundedText(m.get("imp", ""), MAX_ID_LEN)) return "oversized_importance";
        if (!isValidContactState(m.get("st", ""))) return "invalid_contact_state";
        if (!isValidOptionalId(m.get("owner", ""))) return "invalid_owner_id";
        if (!isValidBoundedText(m.get("byName", ""), MAX_NAME_LEN)) return "oversized_by_name";
        return null;
    }

    /** Returns null if valid, or a non-null rejection reason string. */
    public static String validateDoneMessage(MultiplayerMessage m) {
        if (m == null) return "null_message";
        if (validateScope(m) != null) return "invalid_mission_scope";
        if (!numeric(m.get("rew"), false)) return "invalid_reward_amount";
        if (!isValidId(m.get("mid", ""))) return "invalid_mission_id";
        if (!isValidBoundedText(m.get("title", ""), MAX_NAME_LEN)) return "oversized_title";
        String out = m.get("out", "");
        if (!isValidOutcome(out)) return "invalid_outcome";
        long rew = m.getLong("rew", 0L);
        if (rew < 0L || rew > MAX_REWARD_CREDITS) return "invalid_reward_amount";
        if (!OUTCOME_COMPLETED.equals(out) && rew > 0L) return "nonzero_reward_on_non_completion";
        if (!isValidBoundedText(m.get("byName", ""), MAX_NAME_LEN)) return "oversized_by_name";
        String sh = m.get("sh");
        if (sh != null && !sh.isEmpty()) {
            if (!OUTCOME_COMPLETED.equals(out)) return "nonzero_shares_on_non_completion";
            if (decodePayoutShares(m) == null) return "invalid_payout_shares";
        }
        return null;
    }

    /** Computes the 1x per-fleet reward split (remainders go to the owner first). */
    public static Map<String, Long> computePayoutShares(String ownerPeerId,
                                                        Collection<String> participants,
                                                        long totalReward) {
        Map<String, Long> shares = new LinkedHashMap<String, Long>();
        if (totalReward <= 0L || !isValidId(ownerPeerId)) return shares;
        Set<String> fleets = new LinkedHashSet<String>();
        fleets.add(ownerPeerId);
        if (participants != null) {
            for (String p : participants) {
                if (fleets.size() >= MAX_PARTICIPANTS) break;
                if (isValidId(p)) fleets.add(p);
            }
        }
        int n = fleets.size();
        long base = totalReward / n;
        long rem = totalReward % n;
        for (String peer : fleets) {
            shares.put(peer, ownerPeerId.equals(peer) ? (base + rem) : base);
        }
        return shares;
    }

    /**
     * Client- and Host-side verifier enforcing 1x reward conservation and even per-fleet splits
     * against both a malicious guest and a malicious Host. Returns null if valid, or a reject reason.
     */
    public static String verifyPayoutConservation(MissionRecord record, long lockedReward,
                                                  long claimedTotal, Map<String, Long> shares) {
        if (record == null) return "unknown_mission";
        if (claimedTotal < 0L || claimedTotal > MAX_REWARD_CREDITS) return "reward_out_of_bounds";
        if (lockedReward >= 0L && claimedTotal > lockedReward) return "forged_reward_exceeds_authoritative";
        if (record.scope == MissionScope.STORYLINE_GLOBAL) {
            if (claimedTotal != 0L || (shares != null && !shares.isEmpty())) return "storyline_payout_forbidden";
            return null;
        }
        if (claimedTotal == 0L) {
            if (shares != null && !shares.isEmpty()) return "nonzero_shares_for_zero_reward";
            return null;
        }
        if (shares == null || shares.isEmpty()) return "missing_payout_shares";
        if (shares.size() > MAX_PARTICIPANTS) return "too_many_participants";
        if (!shares.containsKey(record.ownerPeerId)) return "owner_missing_from_payout";
        int n = shares.size();
        long base = claimedTotal / n;
        long rem = claimedTotal % n;
        long expectedOwner = base + rem;
        long sum = 0L;
        for (Map.Entry<String, Long> e : shares.entrySet()) {
            String peer = e.getKey();
            Long amt = e.getValue();
            if (!isValidId(peer) || amt == null || amt.longValue() < 0L) return "invalid_payout_shares";
            long v = amt.longValue();
            if (record.ownerPeerId.equals(peer)) {
                if (v != expectedOwner) return "invalid_owner_share";
            } else {
                if (v != base) return "invalid_participant_share";
            }
            sum += v;
            if (sum > claimedTotal) return "payout_sum_mismatch";
        }
        if (sum != claimedTotal) return "payout_sum_mismatch";
        return null;
    }

    public static String encodePayoutShares(Map<String, Long> shares) {
        if (shares == null || shares.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Map.Entry<String, Long> e : shares.entrySet()) {
            if (count >= MAX_PARTICIPANTS) break;
            String peer = e.getKey();
            Long v = e.getValue();
            if (!isValidId(peer) || v == null || v.longValue() < 0L) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(peer).append(':').append(v.longValue());
            count++;
        }
        return sb.toString();
    }

    /** Returns empty map if absent, parsed map if valid, or null if malformed/duplicate/negative. */
    public static Map<String, Long> decodePayoutShares(MultiplayerMessage m) {
        if (m == null) return Collections.emptyMap();
        String raw = m.get("sh");
        if (raw == null || raw.isEmpty()) return Collections.emptyMap();
        if (raw.length() > 2048) return null;
        Map<String, Long> out = new LinkedHashMap<String, Long>();
        String[] parts = raw.split(",", -1);
        if (parts.length > MAX_PARTICIPANTS) return null;
        for (String part : parts) {
            int sep = part.indexOf(':');
            if (sep <= 0 || sep >= part.length() - 1 || part.indexOf(':', sep + 1) >= 0) return null;
            String peer = part.substring(0, sep);
            String num = part.substring(sep + 1);
            if (!isValidId(peer) || !numeric(num, false) || out.containsKey(peer)) return null;
            long val;
            try {
                val = Long.parseLong(num);
            } catch (NumberFormatException e) {
                return null;
            }
            if (val < 0L || val > MAX_REWARD_CREDITS) return null;
            out.put(peer, val);
        }
        return out;
    }

    /** Returns null if valid, or a non-null rejection reason string. */
    public static String validateCompleteRequest(MultiplayerMessage m) {
        if (m == null) return "null_message";
        if (!isValidId(m.get("mid", ""))) return "invalid_mission_id";
        if (!isValidId(m.get("by", ""))) return "invalid_by_id";
        if (!isValidBoundedText(m.get("byName", ""), MAX_NAME_LEN)) return "oversized_by_name";
        if (!isValidOptionalId(m.get("loc", ""))) return "invalid_loc_id";
        if (!isValidBoundedText(m.get("detail", ""), MAX_SUMMARY_LEN)) return "oversized_detail";
        return null;
    }

    // -------------------------------------------------------------------------
    // MissionRecord
    // -------------------------------------------------------------------------

    public enum MissionScope {
        STORYLINE_GLOBAL,
        SHARED_WORLD_EVENT,
        INDEPENDENT_PERSONAL;

        public static MissionScope parse(String value) {
            for (MissionScope s : values()) if (s.name().equals(value)) return s;
            return null;
        }
    }

    /** Validates the category carried by any mission message. */
    public static String validateScope(MultiplayerMessage m) {
        if (m == null) return "null_message";
        String scope = m.get("scope");
        if (scope != null && MissionScope.parse(scope) == null) return "invalid_mission_scope";
        return null;
    }

    /** Bounds and validates every mission message before it is queued or relayed. */
    public static String validateMessage(MultiplayerMessage m) {
        if (m == null || !isMissionMessage(m.type)) return "invalid_mission_message";
        if (m.keys().size() > 40) return "too_many_mission_fields";
        int total = 0;
        for (String k : m.keys()) {
            String v = m.get(k);
            if (k == null || v == null || k.length() > 64) return "invalid_mission_field";
            total += k.length() + v.length();
            if (total > 65536) return "oversized_mission_message";
        }
        String err = validateScope(m);
        if (err != null) return err;
        if (!isValidOptionalId(m.get("senderPeer"))) return "invalid_sender_id";
        if (MISSION_UNLOCKS.equals(m.type)) return com.makethefuture.multiplayer.StoryUnlockSync.validate(m);
        if (MISSION_STORY_START.equals(m.type)) {
            if (!isValidId(m.get("mid"))) return "invalid_mission_id";
            if (!isNoticeText(m.get("title"), MAX_NAME_LEN)) return "invalid_story_title";
            if (!isNoticeText(m.get("hostName"), MAX_NAME_LEN)) return "invalid_story_host_name";
            return null;
        }
        if (MISSION_SYNC.equals(m.type)) return validateSyncMessage(m);
        if (MISSION_STAGE_SYNC.equals(m.type)) return validateStageMessage(m);
        if (MISSION_CONTACT_SYNC.equals(m.type)) return validateContactMessage(m);
        if (MISSION_DONE.equals(m.type)) return validateDoneMessage(m);
        if (MISSION_COMPLETE.equals(m.type)) return validateCompleteRequest(m);
        if (MISSION_OWNER_LEFT.equals(m.type)) {
            if (!isValidId(m.get("owner"))) return "invalid_owner_id";
            if (!isValidBoundedText(m.get("ownerName"), MAX_NAME_LEN)) return "oversized_owner_name";
        }
        return null;
    }

    /** Generic metadata snapshot for one active shared mission, bounty, or HubMission. */
    public static final class MissionRecord {
        /** Authority and visibility category, locked when the mission is first registered. */
        public MissionScope scope = MissionScope.INDEPENDENT_PERSONAL;

        public MissionRecord withScope(MissionScope value) {
            this.scope = value;
            return this;
        }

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
        /** HubMission kind: "", "bar", "contact", or "bounty". */
        public String hubMissionType = "";
        /** Vanilla BaseHubMission.getMissionId() when applicable. */
        public String vanillaMissionId = "";
        /** Canonical stage key (e.g. BaseHubMission.getCurrentStage().toString()). */
        public String stageKey = "";
        /** Monotonic stage sequence number (0 on accept, +1 per stage transition). */
        public int stageSeq = 0;
        /** Mission giver / spawned Comm Directory contact person ID, if any. */
        public String contactPersonId = "";
        /** Market ID hosting the mission giver / Comm Directory contact, if any. */
        public String contactMarketId = "";

        public MissionRecord withBy(String peerId, String name) {
            this.byPeerId = nz(peerId);
            this.byName = nz(name).trim();
            return this;
        }

        public MissionRecord withHubMeta(String hubMissionType, String vanillaMissionId,
                                         String stageKey, int stageSeq,
                                         String contactPersonId, String contactMarketId) {
            this.hubMissionType = nz(hubMissionType);
            this.vanillaMissionId = nz(vanillaMissionId);
            this.stageKey = nz(stageKey);
            this.stageSeq = Math.max(0, stageSeq);
            this.contactPersonId = nz(contactPersonId);
            this.contactMarketId = nz(contactMarketId);
            return this;
        }

        /** Returns a new MissionRecord with updated stage progression while preserving locked reward/owner. */
        public MissionRecord withStageUpdate(int nextStageSeq, String nextStageKey, String nextStageText,
                                             String nextTargetLocId, String nextTargetName,
                                             String updatedByPeerId, String updatedByName) {
            String loc = (nextTargetLocId != null && !nextTargetLocId.isEmpty()) ? nextTargetLocId : this.targetLocId;
            String tgt = (nextTargetName != null && !nextTargetName.isEmpty()) ? nextTargetName : this.targetName;
            String stg = (nextStageText != null && !nextStageText.trim().isEmpty()) ? nextStageText.trim() : this.stage;
            return new MissionRecord(
                    this.missionId, this.ownerPeerId, this.ownerName, this.title,
                    this.factionId, loc, tgt, stg,
                    this.rewardCredits, this.daysLeft, this.bounty, this.summary)
                    .withBy(updatedByPeerId, updatedByName)
                    .withHubMeta(this.hubMissionType, this.vanillaMissionId,
                            nextStageKey, nextStageSeq, this.contactPersonId, this.contactMarketId)
                    .withScope(this.scope);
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
                    + "|" + byPeerId + "|" + byName
                    + "|" + hubMissionType + "|" + vanillaMissionId + "|" + stageKey + "|" + stageSeq
                    + "|" + contactPersonId + "|" + contactMarketId + "|" + scope;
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
                .put("byName", r.byName.isEmpty() ? r.ownerName : r.byName)
                .put("hmType", r.hubMissionType)
                .put("vmid", r.vanillaMissionId)
                .put("skey", r.stageKey)
                .put("sseq", r.stageSeq)
                .put("cpid", r.contactPersonId)
                .put("cmid", r.contactMarketId)
                .put("scope", r.scope == null ? "" : r.scope.name());
    }

    public static MissionRecord decodeSync(MultiplayerMessage m) {
        if (m == null) return null;
        if (validateSyncMessage(m) != null) return null;
        String mid = m.get("mid", "");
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
                m.get("desc", ""))
                .withBy(m.get("by", ""), m.get("byName", ""))
                .withHubMeta(
                        m.get("hmType", ""),
                        m.get("vmid", ""),
                        m.get("skey", ""),
                        m.getInt("sseq", 0),
                        m.get("cpid", ""),
                        m.get("cmid", ""))
                .withScope(m.get("scope") == null ? MissionScope.INDEPENDENT_PERSONAL
                        : MissionScope.parse(m.get("scope")));
    }

    /** Host-authoritative monotonic stage progression message for an active HubMission. */
    public static MultiplayerMessage stageSyncMessage(String missionId, int stageSeq, String stageKey,
                                                      String stageText, String targetLocId, String targetName,
                                                      String byPeerId, String byName) {
        return new MultiplayerMessage(MISSION_STAGE_SYNC)
                .put("mid", nz(missionId))
                .put("sseq", stageSeq)
                .put("skey", nz(stageKey))
                .put("stage", nz(stageText))
                .put("loc", nz(targetLocId))
                .put("target", nz(targetName))
                .put("by", nz(byPeerId))
                .put("byName", nz(byName));
    }

    // -------------------------------------------------------------------------
    // MissionContactRecord (Comm Directory / ContactIntel sync for HubMissions)
    // -------------------------------------------------------------------------

    /** Spawned or updated Comm Directory contact tied to an accepted Bar or Contact HubMission. */
    public static final class MissionContactRecord {
        public final String personId;
        public final String missionId;
        public final String marketId;
        public final String firstName;
        public final String lastName;
        public final String rankId;
        public final String postId;
        public final String factionId;
        public final String portrait;
        public final String importance;
        public final String contactState;
        public final boolean barEvent;
        public final String ownerPeerId;
        public final String byName;

        public MissionContactRecord(String personId, String missionId, String marketId,
                                    String firstName, String lastName, String rankId, String postId,
                                    String factionId, String portrait, String importance,
                                    String contactState, boolean barEvent,
                                    String ownerPeerId, String byName) {
            this.personId = nz(personId);
            this.missionId = nz(missionId);
            this.marketId = nz(marketId);
            this.firstName = nz(firstName);
            this.lastName = nz(lastName);
            this.rankId = nz(rankId);
            this.postId = nz(postId);
            this.factionId = nz(factionId);
            this.portrait = nz(portrait);
            this.importance = nz(importance);
            this.contactState = nz(contactState);
            this.barEvent = barEvent;
            this.ownerPeerId = nz(ownerPeerId);
            this.byName = nz(byName).trim();
        }

        public String dedupKey() {
            return personId;
        }

        public String signature() {
            return personId + "|" + missionId + "|" + marketId + "|" + firstName + "|" + lastName
                    + "|" + rankId + "|" + postId + "|" + factionId + "|" + portrait + "|" + importance
                    + "|" + contactState + "|" + (barEvent ? "1" : "0");
        }
    }

    public static MultiplayerMessage contactSyncMessage(MissionContactRecord c) {
        return new MultiplayerMessage(MISSION_CONTACT_SYNC)
                .put("cid", c.personId)
                .put("mid", c.missionId)
                .put("mkt", c.marketId)
                .put("fn", c.firstName)
                .put("ln", c.lastName)
                .put("rk", c.rankId)
                .put("pt", c.postId)
                .put("fac", c.factionId)
                .put("img", c.portrait)
                .put("imp", c.importance)
                .put("st", c.contactState)
                .put("bar", c.barEvent)
                .put("owner", c.ownerPeerId)
                .put("byName", c.byName);
    }

    public static MissionContactRecord decodeContactSync(MultiplayerMessage m) {
        if (m == null) return null;
        if (validateContactMessage(m) != null) return null;
        return new MissionContactRecord(
                m.get("cid", ""),
                m.get("mid", ""),
                m.get("mkt", ""),
                m.get("fn", ""),
                m.get("ln", ""),
                m.get("rk", ""),
                m.get("pt", ""),
                m.get("fac", ""),
                m.get("img", ""),
                m.get("imp", ""),
                m.get("st", ""),
                m.getBool("bar", false),
                m.get("owner", ""),
                m.get("byName", ""));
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

    /** Broadcast by the Mission Owner / Host when a mission finishes, fails, or is abandoned. */
    public static MultiplayerMessage doneMessage(String missionId, String title, String outcome,
                                          long sharedRewardCredits, String completedByName) {
        return doneMessage(missionId, title, outcome, sharedRewardCredits, completedByName, null);
    }

    /** Broadcast by the Mission Owner / Host with explicit 1x per-fleet payout shares. */
    public static MultiplayerMessage doneMessage(String missionId, String title, String outcome,
                                          long sharedRewardCredits, String completedByName,
                                          Map<String, Long> payoutShares) {
        MultiplayerMessage m = new MultiplayerMessage(MISSION_DONE)
                .put("mid", nz(missionId))
                .put("title", nz(title))
                .put("out", nz(outcome))
                .put("rew", Math.max(0L, sharedRewardCredits))
                .put("byName", nz(completedByName));
        String encoded = encodePayoutShares(payoutShares);
        if (!encoded.isEmpty()) m.put("sh", encoded);
        return m;
    }

    public static MultiplayerMessage ownerLeftMessage(String ownerPeerId, String ownerName) {
        return new MultiplayerMessage(MISSION_OWNER_LEFT)
                .put("owner", nz(ownerPeerId))
                .put("ownerName", nz(ownerName));
    }

    // -------------------------------------------------------------------------
    // Host-Authoritative Mission & Contact Registry
    // -------------------------------------------------------------------------

    /** Typed outcome of a Host-authoritative mission/contact validation step. */
    public static final class ActionResult {
        public final boolean accepted;
        public final String rejectReason;
        public final long approvedPayout;
        public final MissionRecord record;
        public final MissionContactRecord contact;
        public final Map<String, Long> payoutShares;

        private ActionResult(boolean accepted, String rejectReason, long approvedPayout,
                             MissionRecord record, MissionContactRecord contact,
                             Map<String, Long> payoutShares) {
            this.accepted = accepted;
            this.rejectReason = rejectReason == null ? "" : rejectReason;
            this.approvedPayout = Math.max(0L, approvedPayout);
            this.record = record;
            this.contact = contact;
            this.payoutShares = payoutShares == null || payoutShares.isEmpty()
                    ? Collections.<String, Long>emptyMap()
                    : Collections.unmodifiableMap(new LinkedHashMap<String, Long>(payoutShares));
        }

        public static ActionResult ok(MissionRecord record) {
            return new ActionResult(true, "", 0L, record, null, null);
        }

        public static ActionResult okPayout(long payout, MissionRecord record) {
            return new ActionResult(true, "", payout, record, null, null);
        }

        public static ActionResult okPayout(long payout, MissionRecord record, Map<String, Long> shares) {
            return new ActionResult(true, "", payout, record, null, shares);
        }

        public static ActionResult okContact(MissionContactRecord contact) {
            return new ActionResult(true, "", 0L, null, contact, null);
        }

        public static ActionResult reject(String reason) {
            return new ActionResult(false, reason, 0L, null, null, null);
        }
    }

    /**
     * Pure-Java Host-authoritative state machine enforcing:
     *  - Strict ID/string/reward validation on every operation
     *  - Sender authority (no peer spoofing)
     *  - Locked authoritative reward cap per accepted mission (cannot inflate on re-sync or completion)
     *  - Strict monotonic stage progression (no regression, no unauthorized stage jump)
     *  - Zero duplicate Comm Directory contact spawns (allows valid state promotions in place)
     *  - Strict single-payout conservation (0 payout on failed/abandoned, replay rejection)
     *  - Bounded DoS caps (MAX_ACTIVE_MISSIONS, MAX_SYNCED_CONTACTS)
     */
    public static final class HostAuthoritativeMissionRegistry {
        private final Map<String, MissionRecord> activeMissions = new LinkedHashMap<String, MissionRecord>();
        private final Map<String, Integer> missionStageSeq = new HashMap<String, Integer>();
        private final Map<String, Long> authoritativeRewards = new HashMap<String, Long>();
        private final Set<String> finishedMissions = new HashSet<String>();
        private final Set<String> paidOutMissions = new HashSet<String>();
        private final Map<String, MissionContactRecord> spawnedContacts = new LinkedHashMap<String, MissionContactRecord>();
        private final Map<String, Set<String>> missionParticipants = new HashMap<String, Set<String>>();

        public synchronized ActionResult registerAccept(String senderPeerId, boolean senderIsHost, MissionRecord rec) {
            if (rec == null) return ActionResult.reject("null_record");
            if (!isValidId(rec.missionId)) return ActionResult.reject("invalid_mission_id");
            if (!isValidId(rec.ownerPeerId)) return ActionResult.reject("invalid_owner_id");
            if (!isValidBoundedText(rec.ownerName, MAX_NAME_LEN)) return ActionResult.reject("oversized_owner_name");
            if (!isValidBoundedText(rec.title, MAX_NAME_LEN)) return ActionResult.reject("oversized_title");
            if (!isValidOptionalId(rec.factionId)) return ActionResult.reject("invalid_faction_id");
            if (!isValidOptionalId(rec.targetLocId)) return ActionResult.reject("invalid_loc_id");
            if (!isValidBoundedText(rec.targetName, MAX_NAME_LEN)) return ActionResult.reject("oversized_target");
            if (!isValidBoundedText(rec.stage, MAX_STAGE_LEN)) return ActionResult.reject("oversized_stage");
            if (!isValidBoundedText(rec.summary, MAX_SUMMARY_LEN)) return ActionResult.reject("oversized_summary");
            if (!isValidHubMissionType(rec.hubMissionType)) return ActionResult.reject("invalid_hub_mission_type");
            if (!isValidOptionalId(rec.vanillaMissionId)) return ActionResult.reject("invalid_vanilla_mission_id");
            if (!isValidBoundedText(rec.stageKey, MAX_STAGE_LEN)) return ActionResult.reject("oversized_stage_key");
            if (!isValidOptionalId(rec.contactPersonId)) return ActionResult.reject("invalid_contact_person_id");
            if (!isValidOptionalId(rec.contactMarketId)) return ActionResult.reject("invalid_contact_market_id");
            if (rec.rewardCredits < 0L || rec.rewardCredits > MAX_REWARD_CREDITS) {
                return ActionResult.reject("reward_out_of_bounds");
            }
            if (rec.stageSeq < 0 || rec.stageSeq > 10000) {
                return ActionResult.reject("invalid_stage_seq");
            }

            if (rec.scope == null) return ActionResult.reject("invalid_mission_scope");
            if (rec.scope != MissionScope.INDEPENDENT_PERSONAL
                    && (!senderIsHost || !"host".equals(rec.ownerPeerId))) {
                return ActionResult.reject("host_only_mission_scope");
            }

            // Authority: non-Host sender must match ownerPeerId
            if (!senderIsHost && (senderPeerId == null || !senderPeerId.equals(rec.ownerPeerId))) {
                return ActionResult.reject("sender_owner_mismatch");
            }

            // Replay guard: cannot re-accept a finished mission
            if (finishedMissions.contains(rec.missionId)) {
                return ActionResult.reject("already_finished");
            }

            MissionRecord existing = activeMissions.get(rec.missionId);
            if (existing != null) {
                if (!existing.ownerPeerId.equals(rec.ownerPeerId)) {
                    return ActionResult.reject("owner_change_forbidden");
                }
                if (existing.scope != rec.scope) {
                    return ActionResult.reject("mission_scope_change_forbidden");
                }
                if (existing.scope == MissionScope.INDEPENDENT_PERSONAL
                        && (senderPeerId == null || !senderPeerId.equals(existing.ownerPeerId))) {
                    return ActionResult.reject("unauthorized_contract_update");
                }
                long lockedReward = authoritativeRewards.containsKey(rec.missionId)
                        ? authoritativeRewards.get(rec.missionId).longValue() : existing.rewardCredits;
                if (rec.rewardCredits > lockedReward) {
                    return ActionResult.reject("reward_inflation_forbidden");
                }
                int curSeq = missionStageSeq.containsKey(rec.missionId)
                        ? missionStageSeq.get(rec.missionId).intValue() : 0;
                if (rec.stageSeq < curSeq) {
                    return ActionResult.reject("stage_regression");
                }
                if (rec.stageSeq > curSeq + MAX_STAGE_STEP) {
                    return ActionResult.reject("unauthorized_stage_jump");
                }
                activeMissions.put(rec.missionId, rec);
                missionStageSeq.put(rec.missionId, rec.stageSeq);
                return ActionResult.ok(rec);
            }

            if (activeMissions.size() >= MAX_ACTIVE_MISSIONS) {
                return ActionResult.reject("max_active_missions_reached");
            }
            if (rec.stageSeq != 0 && !senderIsHost) {
                return ActionResult.reject("initial_stage_seq_must_be_zero");
            }

            activeMissions.put(rec.missionId, rec);
            missionStageSeq.put(rec.missionId, rec.stageSeq);
            authoritativeRewards.put(rec.missionId, rec.rewardCredits);
            Set<String> parts = new LinkedHashSet<String>();
            parts.add(rec.ownerPeerId);
            missionParticipants.put(rec.missionId, parts);
            return ActionResult.ok(rec);
        }

        public synchronized ActionResult applyStageTransition(String senderPeerId, boolean senderIsHost,
                                                              String missionId, int nextStageSeq,
                                                              String nextStageKey, String nextStageText,
                                                              String targetLocId, String targetName,
                                                              String byPeerId, String byName) {
            if (!isValidId(missionId)) return ActionResult.reject("invalid_mission_id");
            if (!isValidBoundedText(nextStageKey, MAX_STAGE_LEN)) return ActionResult.reject("oversized_stage_key");
            if (!isValidBoundedText(nextStageText, MAX_STAGE_LEN)) return ActionResult.reject("oversized_stage");
            if (!isValidOptionalId(targetLocId)) return ActionResult.reject("invalid_loc_id");
            if (!isValidBoundedText(targetName, MAX_NAME_LEN)) return ActionResult.reject("oversized_target");
            if (!isValidOptionalId(byPeerId)) return ActionResult.reject("invalid_by_id");
            if (!isValidBoundedText(byName, MAX_NAME_LEN)) return ActionResult.reject("oversized_by_name");

            if (finishedMissions.contains(missionId)) {
                return ActionResult.reject("already_finished");
            }
            MissionRecord existing = activeMissions.get(missionId);
            if (existing == null) {
                return ActionResult.reject("unknown_mission");
            }
            if (!senderIsHost && (senderPeerId == null || !senderPeerId.equals(existing.ownerPeerId))) {
                return ActionResult.reject("unauthorized_stage_sender");
            }

            int curSeq = missionStageSeq.containsKey(missionId)
                    ? missionStageSeq.get(missionId).intValue() : 0;
            if (nextStageSeq <= curSeq) {
                return ActionResult.reject("stage_regression_or_duplicate");
            }
            if (nextStageSeq > curSeq + MAX_STAGE_STEP) {
                return ActionResult.reject("unauthorized_stage_jump");
            }

            MissionRecord updated = existing.withStageUpdate(
                    nextStageSeq, nextStageKey, nextStageText, targetLocId, targetName, byPeerId, byName);
            activeMissions.put(missionId, updated);
            missionStageSeq.put(missionId, nextStageSeq);
            if (isValidId(byPeerId)) {
                Set<String> parts = missionParticipants.get(missionId);
                if (parts == null) {
                    parts = new LinkedHashSet<String>();
                    parts.add(existing.ownerPeerId);
                    missionParticipants.put(missionId, parts);
                }
                if (parts.size() < MAX_PARTICIPANTS) parts.add(byPeerId);
            }
            return ActionResult.ok(updated);
        }

        /**
         * Records a verified Own-Fleet participant on an active mission.
         * Only the mission owner (or Host for Host-owned/world missions) may record a participant.
         * Riders share their Host's fleet and never count as a separate fleet.
         */
        public synchronized ActionResult recordParticipant(String senderPeerId, boolean senderIsHost,
                                                           String missionId, String participantPeerId,
                                                           boolean participantIsRider) {
            if (!isValidId(missionId)) return ActionResult.reject("invalid_mission_id");
            if (!isValidId(participantPeerId)) return ActionResult.reject("invalid_participant_id");
            if (finishedMissions.contains(missionId)) return ActionResult.reject("already_finished");
            MissionRecord existing = activeMissions.get(missionId);
            if (existing == null) return ActionResult.reject("unknown_mission");
            boolean isOwner = senderPeerId != null && senderPeerId.equals(existing.ownerPeerId);
            boolean hostAllowed = senderIsHost
                    && (existing.scope != MissionScope.INDEPENDENT_PERSONAL || "host".equals(existing.ownerPeerId));
            if (!isOwner && !hostAllowed) {
                return ActionResult.reject("unauthorized_participant_claim");
            }
            if (participantIsRider) {
                return ActionResult.reject("rider_shares_host_fleet");
            }
            Set<String> parts = missionParticipants.get(missionId);
            if (parts == null) {
                parts = new LinkedHashSet<String>();
                parts.add(existing.ownerPeerId);
                missionParticipants.put(missionId, parts);
            }
            if (!parts.contains(participantPeerId)) {
                if (parts.size() >= MAX_PARTICIPANTS) return ActionResult.reject("max_participants_reached");
                parts.add(participantPeerId);
            }
            return ActionResult.ok(existing);
        }

        public synchronized List<String> getParticipants(String missionId) {
            Set<String> parts = missionParticipants.get(missionId);
            if (parts == null || parts.isEmpty()) return Collections.emptyList();
            return Collections.unmodifiableList(new ArrayList<String>(parts));
        }

        public synchronized ActionResult registerContactSpawn(String senderPeerId, boolean senderIsHost,
                                                              MissionContactRecord contact) {
            if (contact == null) return ActionResult.reject("null_contact");
            if (!isValidId(contact.personId)) return ActionResult.reject("invalid_contact_person_id");
            if (!isValidOptionalId(contact.missionId)) return ActionResult.reject("invalid_mission_id");
            if (!isValidId(contact.marketId)) return ActionResult.reject("invalid_market_id");
            if (!isValidBoundedText(contact.firstName, MAX_NAME_LEN)) return ActionResult.reject("oversized_first_name");
            if (!isValidBoundedText(contact.lastName, MAX_NAME_LEN)) return ActionResult.reject("oversized_last_name");
            if (!isValidBoundedText(contact.rankId, MAX_NAME_LEN)) return ActionResult.reject("oversized_rank");
            if (!isValidBoundedText(contact.postId, MAX_NAME_LEN)) return ActionResult.reject("oversized_post");
            if (!isValidOptionalId(contact.factionId)) return ActionResult.reject("invalid_faction_id");
            if (!isValidBoundedText(contact.portrait, MAX_SUMMARY_LEN)) return ActionResult.reject("oversized_portrait");
            if (!isValidBoundedText(contact.importance, MAX_ID_LEN)) return ActionResult.reject("oversized_importance");
            if (!isValidContactState(contact.contactState)) return ActionResult.reject("invalid_contact_state");
            if (!isValidOptionalId(contact.ownerPeerId)) return ActionResult.reject("invalid_owner_id");
            if (!isValidBoundedText(contact.byName, MAX_NAME_LEN)) return ActionResult.reject("oversized_by_name");

            if (!senderIsHost) {
                if (contact.missionId.isEmpty()) {
                    return ActionResult.reject("guest_contact_requires_mission");
                }
                MissionRecord linked = activeMissions.get(contact.missionId);
                if (linked == null) {
                    return ActionResult.reject("unknown_mission_for_contact");
                }
                if (senderPeerId == null || !senderPeerId.equals(linked.ownerPeerId)) {
                    return ActionResult.reject("unauthorized_contact_sender");
                }
            }

            MissionContactRecord prev = spawnedContacts.get(contact.dedupKey());
            if (prev != null) {
                int prevRank = CONTACT_STATE_RANK.containsKey(prev.contactState)
                        ? CONTACT_STATE_RANK.get(prev.contactState).intValue() : 0;
                int nextRank = CONTACT_STATE_RANK.containsKey(contact.contactState)
                        ? CONTACT_STATE_RANK.get(contact.contactState).intValue() : 0;
                if (nextRank <= prevRank) {
                    return ActionResult.reject("duplicate_contact");
                }
                spawnedContacts.put(contact.dedupKey(), contact);
                return ActionResult.okContact(contact);
            }

            if (spawnedContacts.size() >= MAX_SYNCED_CONTACTS) {
                return ActionResult.reject("max_synced_contacts_reached");
            }
            spawnedContacts.put(contact.dedupKey(), contact);
            return ActionResult.okContact(contact);
        }

        public synchronized ActionResult authorizeCompletion(String senderPeerId, boolean senderIsHost,
                                                             String missionId, String outcome,
                                                             long claimedReward,
                                                             String completedByPeerId, String completedByName) {
            if (!isValidId(missionId)) return ActionResult.reject("invalid_mission_id");
            if (!isValidOutcome(outcome)) return ActionResult.reject("invalid_outcome");
            if (!isValidOptionalId(completedByPeerId)) return ActionResult.reject("invalid_by_id");
            if (!isValidBoundedText(completedByName, MAX_NAME_LEN)) return ActionResult.reject("oversized_by_name");
            if (claimedReward < 0L || claimedReward > MAX_REWARD_CREDITS) {
                return ActionResult.reject("reward_out_of_bounds");
            }

            if (finishedMissions.contains(missionId) || paidOutMissions.contains(missionId)) {
                return ActionResult.reject("already_finished_or_paid");
            }

            MissionRecord existing = activeMissions.get(missionId);
            if (existing == null) {
                return ActionResult.reject("unknown_mission");
            }

            if (!senderIsHost && (senderPeerId == null || !senderPeerId.equals(existing.ownerPeerId))) {
                return ActionResult.reject("unauthorized_completion_sender");
            }
            if (existing.scope == MissionScope.INDEPENDENT_PERSONAL
                    && senderIsHost && !"host".equals(existing.ownerPeerId)
                    && !existing.ownerPeerId.equals(senderPeerId)) {
                return ActionResult.reject("unauthorized_contract_completion");
            }

            if (!OUTCOME_COMPLETED.equals(outcome)) {
                if (claimedReward > 0L) {
                    return ActionResult.reject("nonzero_reward_on_non_completion");
                }
                activeMissions.remove(missionId);
                missionStageSeq.remove(missionId);
                missionParticipants.remove(missionId);
                finishedMissions.add(missionId);
                paidOutMissions.add(missionId);
                return ActionResult.okPayout(0L, existing);
            }

            long lockedReward = authoritativeRewards.containsKey(missionId)
                    ? authoritativeRewards.get(missionId).longValue() : existing.rewardCredits;
            if (claimedReward > lockedReward) {
                return ActionResult.reject("forged_reward_exceeds_authoritative");
            }

            Set<String> parts = missionParticipants.remove(missionId);
            activeMissions.remove(missionId);
            missionStageSeq.remove(missionId);
            finishedMissions.add(missionId);
            paidOutMissions.add(missionId);
            // The Host alone runs storyline missions and keeps their vanilla rewards.
            if (existing.scope == MissionScope.STORYLINE_GLOBAL) return ActionResult.okPayout(0L, existing);
            Map<String, Long> shares = computePayoutShares(existing.ownerPeerId, parts, claimedReward);
            return ActionResult.okPayout(claimedReward, existing, shares);
        }

        public synchronized MissionRecord getActive(String missionId) {
            return activeMissions.get(missionId);
        }

        public synchronized List<MissionRecord> listActive() {
            return Collections.unmodifiableList(new ArrayList<MissionRecord>(activeMissions.values()));
        }

        public synchronized int getStageSeq(String missionId) {
            Integer v = missionStageSeq.get(missionId);
            return v == null ? -1 : v.intValue();
        }

        public synchronized long getAuthoritativeReward(String missionId) {
            Long v = authoritativeRewards.get(missionId);
            return v == null ? -1L : v.longValue();
        }

        public synchronized boolean isFinished(String missionId) {
            return missionId != null && finishedMissions.contains(missionId);
        }

        public synchronized MissionContactRecord getContact(String personId) {
            return spawnedContacts.get(personId);
        }

        public synchronized List<MissionContactRecord> listContacts() {
            return Collections.unmodifiableList(new ArrayList<MissionContactRecord>(spawnedContacts.values()));
        }

        public synchronized List<MissionRecord> removeByOwner(String ownerPeerId) {
            List<MissionRecord> removed = new ArrayList<MissionRecord>();
            if (ownerPeerId == null || ownerPeerId.isEmpty()) return removed;
            List<String> keys = new ArrayList<String>();
            for (MissionRecord r : activeMissions.values()) {
                if (ownerPeerId.equals(r.ownerPeerId)) {
                    keys.add(r.missionId);
                    removed.add(r);
                }
            }
            for (String k : keys) {
                activeMissions.remove(k);
                missionStageSeq.remove(k);
                missionParticipants.remove(k);
            }
            return removed;
        }

        public synchronized void clear() {
            activeMissions.clear();
            missionStageSeq.clear();
            authoritativeRewards.clear();
            finishedMissions.clear();
            paidOutMissions.clear();
            spawnedContacts.clear();
            missionParticipants.clear();
        }
    }

    // -------------------------------------------------------------------------
    // Legacy SharedMissionState (kept backward-compatible for LoopbackProtocolTest)
    // -------------------------------------------------------------------------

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

    // -------------------------------------------------------------------------
    // mission_item special item lending pool
    // -------------------------------------------------------------------------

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
            List<MissionItemEntry> kept = new ArrayList<MissionItemEntry>();
            if (items != null) {
                for (MissionItemEntry item : items) {
                    if (item != null && !isUniqueMissionItem(item.specId)) kept.add(item);
                }
            }
            if (kept.isEmpty()) {
                byPeer.remove(peerId);
            } else {
                byPeer.put(peerId, kept);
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
                if (it == null || it.specId.isEmpty() || it.qty <= 0 || isUniqueMissionItem(it.specId)) continue;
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
        String peer = m.get("peer", "");
        String peerName = m.get("peerName", "Player");
        String raw = m.get("items", "");
        if (raw.isEmpty()) return out;
        for (String rec : raw.split(";")) {
            String[] f = rec.split(",", -1);
            if (f.length < 4) continue;
            String spec = unesc(f[0]);
            if (spec.isEmpty() || isUniqueMissionItem(spec)) continue;
            int qty = WireCodec.parseInt(f[3].trim(), 0);
            if (qty <= 0) continue;
            out.add(new MissionItemEntry(peer, peerName, spec, unesc(f[1]), unesc(f[2]), qty));
        }
        return out;
    }

    public static MultiplayerMessage missionItemConsumeMessage(String actorPeerId, String actorName,
                                                               String holderPeerId, String holderName,
                                                               String specId, String data,
                                                               String displayName, String missionContext) {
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
        return WireCodec.escapePercent(s, ",;");
    }

    private static String unesc(String s) {
        return WireCodec.unescapePercent(s, ",;");
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
