package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.SharedMissionProtocol;
import com.makethefuture.multiplayer.net.SharedMissionProtocol.ActionResult;
import com.makethefuture.multiplayer.net.SharedMissionProtocol.HostAuthoritativeMissionRegistry;
import com.makethefuture.multiplayer.net.SharedMissionProtocol.MissionContactRecord;
import com.makethefuture.multiplayer.net.SharedMissionProtocol.MissionItemEntry;
import com.makethefuture.multiplayer.net.SharedMissionProtocol.MissionItemPool;
import com.makethefuture.multiplayer.net.SharedMissionProtocol.MissionRecord;
import com.makethefuture.multiplayer.net.SharedMissionProtocol.SharedMissionState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CommDirectoryAPI;
import com.fs.starfarer.api.campaign.CommDirectoryEntryAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.PersonImportance;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.SpecialItemSpecAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.impl.campaign.intel.BaseMissionIntel;
import com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel;
import com.fs.starfarer.api.impl.campaign.missions.hub.BaseHubMission;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.7.3 / 1.1.0 (M5): Synchronizes active Bar & Contact HubMissions, mission-spawned Comm
 * Directory contacts, stage progressions, and single-payout rewards across all linked Own-Fleet
 * co-op players with Host-authoritative validation.
 *
 * - Mission Owner runs the single authoritative vanilla BaseHubMission / BaseMissionIntel script.
 * - HostAuthoritativeMissionRegistry validates accepts, locks reward caps, enforces monotonic
 *   stage progression, deduplicates Comm Directory contact spawns, and prevents double payouts,
 *   forged rewards, or failed-mission credit payouts.
 * - Never double-counts Shared Faction Reputation (handled by FactionRepSyncController).
 */
public final class SharedMissionController {
    private static final Logger log = Global.getLogger(SharedMissionController.class);
    private static final SharedMissionController INSTANCE = new SharedMissionController();
    public static SharedMissionController get() { return INSTANCE; }

    private static final long POLL_INTERVAL_MS = 1500L;

    private final SharedMissionState state = new SharedMissionState();
    private final HostAuthoritativeMissionRegistry registry = new HostAuthoritativeMissionRegistry();
    /** Locally owned active missions keyed by missionId -> last broadcast signature. */
    private final Map<String, String> ownedSignatures = new LinkedHashMap<String, String>();
    private final Map<String, MissionRecord> ownedRecords = new LinkedHashMap<String, MissionRecord>();
    private final Set<String> quarantinedMissions = new HashSet<String>();
    private final Map<String, IntelInfoPlugin> ownedIntelRefs = new HashMap<String, IntelInfoPlugin>();
    /** Monotonic stage sequence per locally owned mission. */
    private final Map<String, Integer> ownedStageSeq = new HashMap<String, Integer>();
    /** Last canonical stage key per locally owned mission. */
    private final Map<String, String> ownedStageKey = new HashMap<String, String>();
    /** Last broadcast signature per locally synced mission contact (personId -> sig). */
    private final Map<String, String> ownedContactSignatures = new HashMap<String, String>();
    /** Peer-side mirrored Intel plugins keyed by missionId. */
    private final Map<String, SharedMissionIntelPlugin> mirroredIntel = new HashMap<String, SharedMissionIntelPlugin>();
    /** 0.10.0: Cross-fleet mission_item-tagged special items pool (ordinary resources are never lent). */
    private final MissionItemPool missionItemPool = new MissionItemPool();
    /** Temporary mission_item copies lent into local cargo while an interaction dialog is open. */
    private final Map<String, MissionItemEntry> lentMissionItems = new LinkedHashMap<String, MissionItemEntry>();
    private String lastLocalMissionItemsSig = "";
    private boolean dialogWasOpen = false;

    private final StoryUnlockSync unlockSync = new StoryUnlockSync();
    private final Set<String> announcedStoryMissions = new HashSet<String>();
    private final Set<String> receivedStoryNotices = new java.util.LinkedHashSet<String>();
    private final java.util.ArrayDeque<Long> storyNoticeTimes = new java.util.ArrayDeque<Long>();

    private long lastPollMs = 0L;
    private boolean wasLinked = false;
    private boolean saving = false;

    private SharedMissionController() {}

    public SharedMissionState getState() { return state; }

    boolean ownsMission(String missionId) {
        return missionId != null && ownedRecords.containsKey(missionId);
    }

    public HostAuthoritativeMissionRegistry getRegistry() { return registry; }

    public void triggerSnapshotForNewPeer() {
        ownedSignatures.clear();
        ownedContactSignatures.clear();
        lastLocalMissionItemsSig = "";
        unlockSync.requestSnapshot();
        lastPollMs = 0L;
    }

    public void onLoad(SectorAPI sector) {
        SharedMissionIntelPlugin.removeAll(sector);
        reset();
    }

    public void beforeSave(SectorAPI sector) {
        saving = true;
        reclaimAllLentMissionItems(sector);
        SharedMissionIntelPlugin.removeAll(sector);
        mirroredIntel.clear();
    }

    public void afterSave() {
        saving = false;
        // Re-create mirrored Intel cards on next advance tick from state.listRemote()
    }

    public void reset() {
        reclaimAllLentMissionItems(Global.getSector());
        state.clear();
        registry.clear();
        missionItemPool.clear();
        ownedSignatures.clear();
        ownedRecords.clear();
        quarantinedMissions.clear();
        ownedIntelRefs.clear();
        ownedStageSeq.clear();
        ownedStageKey.clear();
        ownedContactSignatures.clear();
        mirroredIntel.clear();
        lastLocalMissionItemsSig = "";
        dialogWasOpen = false;
        lastPollMs = 0L;
        wasLinked = false;
        unlockSync.reset();
        announcedStoryMissions.clear();
        receivedStoryNotices.clear();
        storyNoticeTimes.clear();
        StoryMissionGuard.bind(null);
    }

    /** Called by MultiplayerSession when a remote peer disconnects so their missions are cleaned up cleanly. */
    public void onPeerDisconnected(SectorAPI sector, String peerId, String peerName) {
        if (peerId == null || peerId.isEmpty()) return;
        missionItemPool.removePeer(peerId);
        registry.removeByOwner(peerId);
        List<MissionRecord> removed = state.removeByOwner(peerId);
        if (removed.isEmpty()) return;
        IntelManagerAPI im = sector == null ? null : sector.getIntelManager();
        for (MissionRecord r : removed) {
            SharedMissionIntelPlugin p = mirroredIntel.remove(r.missionId);
            if (p != null) {
                p.markRemoved();
                if (im != null) im.removeIntel(p);
            }
        }
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        if (ui != null) {
            String who = (peerName == null || peerName.trim().isEmpty()) ? "A player" : peerName.trim();
            MultiplayerChatUI.recordSystemNotice(who + " left the game — their shared missions were cleared.");
            ui.addMessage("Multiplayer: " + who + " left the game — their shared missions were cleared.", Misc.getGrayColor());
        }
    }

    /**
     * Called when a player defeats an enemy bounty/mission fleet in another player's mission area.
     * Sends MISSION_COMPLETE to the Mission Owner so the vanilla mission finishes once.
     */
    public void reportCrossRegionObjectiveComplete(MultiplayerSession session, String targetLocId, String detail) {
        if (session == null || !session.isLinked() || targetLocId == null || targetLocId.isEmpty()) return;
        String myId = session.getMyPeerId();
        String myName = MultiplayerSession.localPlayerDisplayName();
        for (MissionRecord r : state.listRemote()) {
            if (r.scope != SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL
                    && targetLocId.equals(r.targetLocId) && !myId.equals(r.ownerPeerId)) {
                session.send(SharedMissionProtocol.completeRequest(
                        r.missionId, r.ownerPeerId, myId, myName, targetLocId, detail));
            }
        }
    }

    public void advance(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null) return;
        boolean linked = session.isLinked();
        StoryMissionGuard.bind(linked ? session : null);
        if (!linked) {
            session.drainMissionUpdates();
            if (wasLinked) {
                SharedMissionIntelPlugin.removeAll(sector);
                reset();
            }
            return;
        }
        if (saving) return;
        wasLinked = true;

        // 1. Drain incoming shared mission messages
        for (MultiplayerMessage m : session.drainMissionUpdates()) {
            handleMessage(sector, session, m);
        }

        // 2. Manage dialog-scoped cross-fleet mission_item lending & consumption detection
        tickMissionItemDialogBridge(sector, session);

        // 3. Ensure mirrored Intel cards match state.listRemote() (also restores after save)
        syncMirroredIntelCards(sector);

        // 4. Periodically scan locally owned accepted missions, HubMissions, contacts & mission_item cargo
        long now = System.currentTimeMillis();
        if (now - lastPollMs >= POLL_INTERVAL_MS) {
            lastPollMs = now;
            pollOwnedMissions(sector, session);
            pollLocalMissionItems(sector, session);
            if (session.isHostSide()) {
                try {
                    unlockSync.poll(sector, session);
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: error polling story unlocks", e);
                }
            }
        }
    }

    private void handleMessage(SectorAPI sector, MultiplayerSession session, MultiplayerMessage m) {
        if (m == null) return;
        String type = m.type;
        String myId = session.getMyPeerId();
        boolean localIsHost = session.isHosting();
        // Guests preserve the original sender stamped by the Host relay.
        String invalid = SharedMissionProtocol.validateMessage(m);
        if (invalid != null) {
            log.warn("Multiplayer: rejected mission message reason=" + invalid);
            return;
        }
        String senderPeer = m.get("senderPeer", "");
        boolean senderIsHost = !localIsHost
                && (senderPeer.isEmpty() || MultiplayerSession.HOST_PEER_ID.equals(senderPeer));
        if (localIsHost && (senderPeer.isEmpty() || MultiplayerSession.HOST_PEER_ID.equals(senderPeer))) {
            log.warn("Multiplayer: rejected mission message without authenticated guest sender");
            return;
        }
        if (SharedMissionProtocol.isHostOnlyStoryMessage(type)) {
            if (!senderIsHost) {
                log.warn("Multiplayer: rejected " + type + " from non-Host sender");
                return;
            }
            if (SharedMissionProtocol.MISSION_UNLOCKS.equals(type)) {
                StoryUnlockSync.receive(sector, session, m, senderIsHost);
            } else {
                String mid = m.get("mid", "");
                if (receivedStoryNotices.contains(mid)) return;
                if (receivedStoryNotices.size() >= 1024) {
                    java.util.Iterator<String> it = receivedStoryNotices.iterator();
                    it.next();
                    it.remove();
                }
                receivedStoryNotices.add(mid);
                showStoryStart(sector, m.get("hostName", ""), m.get("title", ""));
            }
            return;
        }

        String incomingMid = m.get("mid", "");
        MissionRecord known = registry.getActive(incomingMid);
        if (known == null) known = ownedRecords.get(incomingMid);
        String claimedScope = m.get("scope");
        if (known != null && claimedScope != null && !known.scope.name().equals(claimedScope)) {
            log.warn("Multiplayer: rejected mission scope change mid=" + MissionScopeClassifier.clean(incomingMid));
            return;
        }
        if (ownedRecords.containsKey(incomingMid)
                && (SharedMissionProtocol.MISSION_SYNC.equals(type)
                    || SharedMissionProtocol.MISSION_DONE.equals(type)
                    || SharedMissionProtocol.MISSION_STAGE_SYNC.equals(type))) {
            log.warn("Multiplayer: rejected remote change to locally owned mission mid="
                    + MissionScopeClassifier.clean(incomingMid));
            return;
        }

        if (SharedMissionProtocol.MISSION_SYNC.equals(type)) {
            MissionRecord r = SharedMissionProtocol.decodeSync(m);
            if (r == null || myId.equals(r.ownerPeerId)) return; // never mirror our own owned mission
            String effectiveSender = senderPeer.isEmpty()
                    ? (senderIsHost ? MultiplayerSession.HOST_PEER_ID : r.ownerPeerId) : senderPeer;
            if (!senderIsHost && (r.scope != SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL
                    && MissionScopeClassifier.isKnownStoryMission(r.vanillaMissionId))) {
                log.warn("Multiplayer: rejected guest mission matching a known storyline mission");
                return;
            }
            if (senderIsHost && !MultiplayerSession.HOST_PEER_ID.equals(r.ownerPeerId)) {
                log.warn("Multiplayer: rejected Host mission claiming another owner");
                return;
            }
            ActionResult res = registry.registerAccept(effectiveSender, senderIsHost, r);
            if (!res.accepted) {
                log.warn("Multiplayer: rejected MISSION_SYNC mid=" + r.missionId + " reason=" + res.rejectReason);
                return;
            }
            state.upsertRemote(res.record);
        } else if (SharedMissionProtocol.MISSION_STAGE_SYNC.equals(type)) {
            if (SharedMissionProtocol.validateStageMessage(m) != null) return;
            String mid = m.get("mid", "");
            if (ownedRecords.containsKey(mid)) return; // owner already holds authoritative vanilla mission
            String by = m.get("by", "");
            String effectiveSender = senderPeer.isEmpty() ? by : senderPeer;
            ActionResult res = registry.applyStageTransition(
                    effectiveSender, senderIsHost, mid,
                    m.getInt("sseq", -1), m.get("skey", ""), m.get("stage", ""),
                    m.get("loc", ""), m.get("target", ""), by, m.get("byName", ""));
            if (!res.accepted) {
                log.warn("Multiplayer: rejected MISSION_STAGE_SYNC mid=" + mid + " reason=" + res.rejectReason);
                return;
            }
            state.upsertRemote(res.record);
        } else if (SharedMissionProtocol.MISSION_CONTACT_SYNC.equals(type)) {
            MissionContactRecord c = SharedMissionProtocol.decodeContactSync(m);
            if (c == null || myId.equals(c.ownerPeerId)) return;
            String effectiveSender = senderPeer.isEmpty() ? c.ownerPeerId : senderPeer;
            ActionResult res = registry.registerContactSpawn(effectiveSender, senderIsHost, c);
            if (!res.accepted) {
                if (!"duplicate_contact".equals(res.rejectReason)) {
                    log.warn("Multiplayer: rejected MISSION_CONTACT_SYNC cid=" + c.personId + " reason=" + res.rejectReason);
                }
                return;
            }
            applyMirroredMissionContact(sector, res.contact);
        } else if (SharedMissionProtocol.MISSION_COMPLETE.equals(type)) {
            if (SharedMissionProtocol.validateCompleteRequest(m) != null) return;
            String mid = m.get("mid", "");
            String byPeer = senderPeer.isEmpty() ? m.get("by", "") : senderPeer;
            String byName = m.get("byName", "A partner");
            MissionRecord owned = ownedRecords.get(mid);
            if (owned == null || state.isFinished(mid) || registry.isFinished(mid)) return;
            if (owned.scope == SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL && !senderIsHost) {
                log.warn("Multiplayer: rejected guest completion request for storyline mission");
                return;
            }
            if (!byPeer.isEmpty() && !myId.equals(byPeer)) {
                registry.recordParticipant(myId, session.isHosting(), mid, byPeer, isPeerRider(session, byPeer));
            }
            completeOwnedMissionFromRemote(sector, session, owned, byName);
        } else if (SharedMissionProtocol.MISSION_DONE.equals(type)) {
            if (SharedMissionProtocol.validateDoneMessage(m) != null) return;
            String mid = m.get("mid", "");
            String title = m.get("title", "Shared Mission");
            String outcome = m.get("out", SharedMissionProtocol.OUTCOME_COMPLETED);
            long claimedReward = m.getLong("rew", 0L);
            String byName = m.get("byName", "");
            Map<String, Long> wireShares = SharedMissionProtocol.decodePayoutShares(m);
            if (wireShares == null) {
                log.warn("Multiplayer: rejected MISSION_DONE mid=" + mid + " reason=invalid_payout_shares");
                return;
            }

            long lockedReward = registry.getAuthoritativeReward(mid);
            MissionRecord activeRec = registry.getActive(mid);
            if (SharedMissionProtocol.OUTCOME_COMPLETED.equals(outcome) && !wireShares.isEmpty() && activeRec != null) {
                String consErr = SharedMissionProtocol.verifyPayoutConservation(
                        activeRec, lockedReward, claimedReward, wireShares);
                if (consErr != null) {
                    log.warn("Multiplayer: rejected MISSION_DONE mid=" + mid + " reason=" + consErr);
                    return;
                }
            }

            // Host-authoritative single-payout & reward conservation check
            ActionResult auth = registry.authorizeCompletion(
                    senderPeer, senderIsHost, mid, outcome, claimedReward, senderPeer, byName);
            if (!auth.accepted) {
                log.warn("Multiplayer: rejected MISSION_DONE mid=" + mid + " reason=" + auth.rejectReason);
                return;
            }
            if (!state.markFinishedOnce(mid)) return; // defense-in-depth single-payout guard

            boolean storyline = (known != null && known.scope == SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL)
                    || (auth.record != null && auth.record.scope == SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL);
            boolean personalContract = (known != null && known.scope == SharedMissionProtocol.MissionScope.INDEPENDENT_PERSONAL)
                    || (auth.record != null && auth.record.scope == SharedMissionProtocol.MissionScope.INDEPENDENT_PERSONAL);
            long approvedReward = storyline ? 0L : auth.approvedPayout;
            if (storyline) receivedStoryNotices.remove(mid);
            SharedMissionIntelPlugin p = mirroredIntel.remove(mid);
            if (p != null) {
                p.markRemoved();
                if (sector.getIntelManager() != null) sector.getIntelManager().removeIntel(p);
            }

            // 1x per-fleet reward conservation: only verified participating Own-Fleet peers receive their share.
            // Riders share their Host's fleet and never receive a separate payout.
            Map<String, Long> effectiveShares = !wireShares.isEmpty() ? wireShares : auth.payoutShares;
            long myShare = 0L;
            if (SharedMissionProtocol.OUTCOME_COMPLETED.equals(outcome)
                    && approvedReward > 0L && !ownedRecords.containsKey(mid)
                    && !RiderFleetController.get().isLocalRider()
                    && !session.isLocalSpectator()) {
                Long s = effectiveShares.get(myId);
                if (s != null && s.longValue() > 0L) {
                    myShare = s.longValue();
                    try {
                        CampaignFleetAPI pf = sector.getPlayerFleet();
                        if (pf != null && pf.getCargo() != null && pf.getCargo().getCredits() != null) {
                            pf.getCargo().getCredits().add(myShare);
                        }
                    } catch (RuntimeException e) {
                        log.warn("Multiplayer: failed to apply mission share credits for mid=" + mid + ": " + e.getMessage());
                    }
                }
            }

            CampaignUIAPI ui = sector.getCampaignUI();
            boolean showNotice = !personalContract || myShare > 0L || MultiplayerConfig.get().isShowTeammateContracts();
            if (ui != null && showNotice) {
                if (SharedMissionProtocol.OUTCOME_COMPLETED.equals(outcome)) {
                    String extra = myShare > 0L ? " (+" + Misc.getDGSCredits(myShare) + " share)" : "";
                    String who = byName.isEmpty() ? "" : " by " + byName;
                    MultiplayerChatUI.recordSystemNotice("Shared mission completed" + who + ": " + title + extra);
                    ui.addMessage("Multiplayer: Shared mission completed" + who + ": " + title + extra,
                            Misc.getPositiveHighlightColor());
                } else {
                    MultiplayerChatUI.recordSystemNotice("Shared mission ended (" + outcome + "): " + title);
                    ui.addMessage("Multiplayer: Shared mission ended (" + outcome + "): " + title,
                            Misc.getGrayColor());
                }
            }
        } else if (SharedMissionProtocol.MISSION_OWNER_LEFT.equals(type)) {
            if (!senderIsHost || (myId != null && myId.equals(m.get("owner", "")))) {
                log.warn("Multiplayer: rejected unauthorized mission owner departure");
                return;
            }
            onPeerDisconnected(sector, m.get("owner", ""), m.get("ownerName", ""));
        } else if (SharedMissionProtocol.MISSION_ITEM_SYNC.equals(type)) {
            String peer = m.get("peer", "");
            if (!myId.equals(peer)) {
                List<MissionItemEntry> items = new ArrayList<MissionItemEntry>();
                for (MissionItemEntry item : SharedMissionProtocol.decodeMissionItems(m)) {
                    if (!SharedMissionProtocol.isUniqueMissionItem(item.specId)) items.add(item);
                }
                missionItemPool.updatePeer(peer, items);
            }
        } else if (SharedMissionProtocol.MISSION_ITEM_CONSUME.equals(type)) {
            handleMissionItemConsume(sector, session, m, myId);
        } else if (SharedMissionProtocol.MISSION_DIALOG_CHOICE.equals(type)) {
            String by = m.get("by", "");
            if (!myId.equals(by)) {
                String who = m.get("byName", "A player");
                String title = m.get("title", "a mission");
                String detail = m.get("detail", "");
                String line = detail.isEmpty() ? (who + " advanced " + title + ".") : (who + " " + detail + " (" + title + ").");
                CampaignUIAPI ui = sector.getCampaignUI();
                if (ui != null) ui.addMessage(line, Misc.getHighlightColor());
                session.addSystemChatLine(line);
            }
        }
    }

    /**
     * Mirrors a Host-validated HubMission contact into the target market's CommDirectory
     * with strict zero-duplicate spawning, plus ContactIntel promotion when applicable.
     */
    private void applyMirroredMissionContact(SectorAPI sector, MissionContactRecord c) {
        if (sector == null || c == null || c.personId.isEmpty() || c.marketId.isEmpty()) return;
        try {
            MarketAPI market = sector.getEconomy() == null ? null : sector.getEconomy().getMarket(c.marketId);
            if (market == null || market.getCommDirectory() == null) return;
            CommDirectoryAPI dir = market.getCommDirectory();
            CommDirectoryEntryAPI existing = dir.getEntryForPerson(c.personId);
            PersonAPI p;
            if (existing != null && existing.getEntryData() instanceof PersonAPI) {
                p = (PersonAPI) existing.getEntryData();
            } else {
                p = Global.getFactory().createPerson();
                p.setId(c.personId);
                p.setName(new FullName(c.firstName, c.lastName, FullName.Gender.ANY));
                if (!c.rankId.isEmpty()) p.setRankId(c.rankId);
                if (!c.postId.isEmpty()) p.setPostId(c.postId);
                if (!c.factionId.isEmpty()) p.setFaction(c.factionId);
                if (!c.portrait.isEmpty()) p.setPortraitSprite(c.portrait);
                if (!c.importance.isEmpty()) {
                    try { p.setImportance(PersonImportance.valueOf(c.importance)); } catch (RuntimeException ignored) {}
                }
                dir.addPerson(p);
            }

            // Mirror ContactIntel state without creating duplicate ContactIntel entries
            if (!c.contactState.isEmpty() && sector.getIntelManager() != null) {
                ContactIntel.ContactState targetState;
                try {
                    targetState = ContactIntel.ContactState.valueOf(c.contactState);
                } catch (RuntimeException ignored) {
                    return;
                }
                ContactIntel found = null;
                for (IntelInfoPlugin info : sector.getIntelManager().getIntel(ContactIntel.class)) {
                    if (info instanceof ContactIntel) {
                        ContactIntel ci = (ContactIntel) info;
                        if (ci.getPerson() != null && c.personId.equals(ci.getPerson().getId())) {
                            found = ci;
                            break;
                        }
                    }
                }
                if (found == null) {
                    if (targetState != ContactIntel.ContactState.LOST_CONTACT
                            && targetState != ContactIntel.ContactState.LOST_CONTACT_DECIV) {
                        ContactIntel ci = new ContactIntel(p, market);
                        ci.setState(targetState);
                        sector.getIntelManager().addIntel(ci, true);
                    }
                } else if (found.getState() != targetState) {
                    found.setState(targetState);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying mirrored mission contact " + c.personId, e);
        }
    }

    private void completeOwnedMissionFromRemote(SectorAPI sector, MultiplayerSession session,
                                                MissionRecord owned, String byName) {
        ActionResult auth = registry.authorizeCompletion(
                session.getMyPeerId(), session.isHosting(), owned.missionId,
                SharedMissionProtocol.OUTCOME_COMPLETED, owned.rewardCredits,
                session.getMyPeerId(), byName);
        if (!auth.accepted || !state.markFinishedOnce(owned.missionId)) return;

        IntelInfoPlugin ref = ownedIntelRefs.remove(owned.missionId);
        ownedRecords.remove(owned.missionId);
        ownedSignatures.remove(owned.missionId);
        ownedStageSeq.remove(owned.missionId);
        ownedStageKey.remove(owned.missionId);
        if (ref instanceof BaseMissionIntel) {
            try {
                ((BaseMissionIntel) ref).endMission();
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not end vanilla mission " + owned.missionId, e);
            }
        } else if (ref instanceof BaseHubMission) {
            try {
                BaseHubMission bhm = (BaseHubMission) ref;
                if (!bhm.isEnded() && !bhm.isEnding()) {
                    bhm.endAfterDelay();
                }
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not end vanilla HubMission " + owned.missionId, e);
            }
        }
        session.send(SharedMissionProtocol.doneMessage(
                owned.missionId, owned.title, SharedMissionProtocol.OUTCOME_COMPLETED,
                auth.approvedPayout, byName));
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui != null) {
            MultiplayerChatUI.recordSystemNotice(byName + " completed shared mission: " + owned.title);
            ui.addMessage("Multiplayer: " + byName + " completed shared mission: " + owned.title,
                    Misc.getPositiveHighlightColor());
        }
    }

    /** Pure visibility rule: Host storyline & shared world events always show; teammate personal contracts require opt-in. */
    public static boolean shouldShowMirroredCard(MissionRecord r, boolean showTeammateContracts) {
        if (r == null) return false;
        if (r.scope == SharedMissionProtocol.MissionScope.INDEPENDENT_PERSONAL) {
            return showTeammateContracts;
        }
        return true;
    }

    /** Immediately refreshes mirrored Intel cards after the user toggles the teammate contracts preference. */
    public void refreshMirroredIntelCards(SectorAPI sector) {
        if (sector == null || saving) return;
        syncMirroredIntelCards(sector);
    }

    private void syncMirroredIntelCards(SectorAPI sector) {
        IntelManagerAPI im = sector.getIntelManager();
        if (im == null) return;
        boolean showTeammateContracts = MultiplayerConfig.get().isShowTeammateContracts();
        Set<String> activeIds = new HashSet<String>();
        for (MissionRecord r : state.listRemote()) {
            if (!shouldShowMirroredCard(r, showTeammateContracts)) continue;
            activeIds.add(r.missionId);
            SharedMissionIntelPlugin existing = mirroredIntel.get(r.missionId);
            if (existing == null || !im.hasIntel(existing)) {
                SharedMissionIntelPlugin card = new SharedMissionIntelPlugin(r);
                mirroredIntel.put(r.missionId, card);
                im.addIntel(card, true);
            } else {
                existing.update(r);
            }
        }
        for (String id : new ArrayList<String>(mirroredIntel.keySet())) {
            if (!activeIds.contains(id)) {
                SharedMissionIntelPlugin p = mirroredIntel.remove(id);
                if (p != null) {
                    p.markRemoved();
                    im.removeIntel(p);
                }
            }
        }
    }

    private void pollOwnedMissions(SectorAPI sector, MultiplayerSession session) {
        IntelManagerAPI im = sector.getIntelManager();
        if (im == null) return;
        String myId = session.getMyPeerId();
        String myName = MultiplayerSession.localPlayerDisplayName();

        Set<String> seenNow = new HashSet<String>();
        for (IntelInfoPlugin info : new ArrayList<IntelInfoPlugin>(im.getIntel())) {
            if (info == null || info.isHidden() || info.shouldRemoveIntel()) continue;
            if (info instanceof PartnerIntelPlugin || info instanceof SharedMissionIntelPlugin) continue;

            boolean isAcceptedMission = false;
            boolean isBounty = false;
            String stage = "Active";
            int daysLeft = -1;
            String hubMissionType = "";
            String vanillaMissionId = "";
            String stageKey = "";
            String contactPersonId = "";
            String contactMarketId = "";
            PersonAPI missionContact = null;

            if (info instanceof BaseHubMission) {
                BaseHubMission bhm = (BaseHubMission) info;
                // Bytecode-verified: BaseHubMission extends BaseIntelPlugin (NOT BaseMissionIntel).
                // Ending/ended or result-bearing HubMissions are finished and handled by the completion block below.
                if (bhm.isEnded() || bhm.isEnding() || bhm.getResult() != null) {
                    continue;
                }
                isAcceptedMission = true;
                hubMissionType = bhm.isBarEvent() ? "bar" : "contact";
                try {
                    String vm = bhm.getMissionId();
                    if (vm != null) vanillaMissionId = vm;
                } catch (RuntimeException ignored) {}
                try {
                    Object cs = bhm.getCurrentStage();
                    if (cs != null) stageKey = cs.toString();
                } catch (RuntimeException ignored) {}
                try {
                    missionContact = bhm.getPerson();
                    if (missionContact != null && missionContact.getId() != null) {
                        contactPersonId = missionContact.getId();
                        if (missionContact.getMarket() != null && missionContact.getMarket().getId() != null) {
                            contactMarketId = missionContact.getMarket().getId();
                        }
                    }
                } catch (RuntimeException ignored) {}
            } else if (info instanceof BaseMissionIntel) {
                BaseMissionIntel bmi = (BaseMissionIntel) info;
                if (!bmi.isAccepted() || bmi.isCompleted() || bmi.isFailed() || bmi.isAbandoned() || bmi.isCancelled()) {
                    continue;
                }
                isAcceptedMission = true;
                if (bmi.getDuration() != null && bmi.getDuration().floatValue() > 0f) {
                    daysLeft = Math.max(0, Math.round(bmi.getDuration().floatValue() - bmi.getElapsedDays()));
                }
            }
            Set<String> tags = info.getIntelTags(null);
            if (tags != null) {
                if (tags.contains("Bounties")) isBounty = true;
                if (!isAcceptedMission && tags.contains("Accepted") && (tags.contains("Missions") || isBounty)) {
                    isAcceptedMission = true;
                }
            }
            if (!isAcceptedMission) continue;
            if (isBounty && hubMissionType.isEmpty()) hubMissionType = "bounty";
            SharedMissionProtocol.MissionScope scope = MissionScopeClassifier.classify(sector, info);

            String title = safeTitle(info, isBounty);
            String mid = stableMissionId(myId, info, title);
            if (state.isFinished(mid) || registry.isFinished(mid)) continue;
            seenNow.add(mid);
            if (!session.isHostSide() && scope != SharedMissionProtocol.MissionScope.INDEPENDENT_PERSONAL) {
                if (quarantinedMissions.add(mid)) {
                    log.info("Multiplayer: mission-quarantine local mission mid=" + MissionScopeClassifier.clean(mid)
                            + " scope=" + scope);
                    CampaignUIAPI ui = sector.getCampaignUI();
                    if (ui != null && scope == SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL) {
                        ui.addMessage("The Host leads the storyline. This mission is not shared with other players.",
                                Misc.getGrayColor());
                    }
                }
                continue;
            }

            String facId = "";
            try {
                FactionAPI fac = info.getFactionForUIColors();
                if (fac != null && fac.getId() != null) facId = fac.getId();
            } catch (RuntimeException ignored) {}

            String targetLocId = "";
            String targetName = "";
            String targetEntityId = "";
            long rewardCredits = 0L;
            String summary = "";
            if (info instanceof BaseHubMission) {
                BaseHubMission bhm = (BaseHubMission) info;
                try {
                    rewardCredits = Math.max(0L, Math.min(SharedMissionProtocol.MAX_REWARD_CREDITS, bhm.getCreditsReward()));
                } catch (RuntimeException ignored) {}
                try {
                    String sd = bhm.getStageDescriptionText();
                    if (sd != null && !sd.trim().isEmpty()) {
                        stage = sd.trim();
                        if (stage.length() > 90) stage = stage.substring(0, 87) + "...";
                    }
                } catch (RuntimeException ignored) {}
            }
            try {
                SectorEntityToken locTok = info.getMapLocation(null);
                if (locTok != null && locTok.getContainingLocation() != null) {
                    LocationAPI loc = locTok.getContainingLocation();
                    targetLocId = LocalFleetState.locationId(loc);
                    targetName = MultiplayerHudPanel.stripStarSystemSuffix(loc.getName() == null ? "" : loc.getName());
                    if (locTok.getId() != null && !locTok.getId().isEmpty()) {
                        targetEntityId = locTok.getId();
                    }
                    if (locTok.getMarket() != null) {
                        if (contactMarketId.isEmpty() && locTok.getMarket().getId() != null) {
                            contactMarketId = locTok.getMarket().getId();
                        }
                        ContactsAndWorldManagersController.get().syncMarketCommDirNow(locTok.getMarket(), session);
                    }
                }
            } catch (RuntimeException ignored) {}
            if (!targetEntityId.isEmpty()) {
                summary = "ent:" + targetEntityId;
            }

            boolean hadPrev = ownedSignatures.containsKey(mid);
            int curSeq = ownedStageSeq.containsKey(mid) ? ownedStageSeq.get(mid).intValue() : 0;
            String prevStageKey = ownedStageKey.get(mid);
            boolean stageChanged = hadPrev && !stageKey.isEmpty() && !stageKey.equals(prevStageKey);
            if (stageChanged) {
                curSeq++;
            }
            ownedStageSeq.put(mid, curSeq);
            ownedStageKey.put(mid, stageKey);

            // Preserve locked authoritative reward if already accepted
            MissionRecord prevRec = ownedRecords.get(mid);
            long lockedReward = prevRec != null ? prevRec.rewardCredits : rewardCredits;
            if (scope == SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL) lockedReward = 0L;

            MissionRecord rec = new MissionRecord(mid, myId, myName, title, facId, targetLocId,
                    targetName, stage, lockedReward, daysLeft, isBounty, summary)
                    .withBy(myId, myName)
                    .withHubMeta(hubMissionType, vanillaMissionId, stageKey, curSeq, contactPersonId, contactMarketId)
                    .withScope(scope);

            if (!hadPrev) {
                ActionResult regRes = registry.registerAccept(myId, session.isHosting(), rec);
                if (!regRes.accepted) continue;
            } else if (stageChanged) {
                ActionResult stgRes = registry.applyStageTransition(
                        myId, session.isHosting(), mid, curSeq, stageKey, stage,
                        targetLocId, targetName, myId, myName);
                if (stgRes.accepted) {
                    rec = stgRes.record;
                    session.send(SharedMissionProtocol.stageSyncMessage(
                            mid, curSeq, stageKey, stage, targetLocId, targetName, myId, myName));
                }
            }

            ownedRecords.put(mid, rec);
            ownedIntelRefs.put(mid, info);

            if (session.isHostSide() && scope == SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL
                    && announcedStoryMissions.add(mid)) {
                String noticeTitle = noticeText(rec.title, "Storyline mission");
                String hostName = noticeText(myName, "Host");
                session.send(new MultiplayerMessage(SharedMissionProtocol.MISSION_STORY_START)
                        .put("mid", mid).put("title", noticeTitle).put("hostName", hostName));
                showStoryStart(sector, hostName, noticeTitle);
                log.info("Multiplayer: story-start mid=" + MissionScopeClassifier.clean(mid));
            }

            // Sync spawned Comm Directory contact for this HubMission (deduplicated)
            if (missionContact != null && !contactPersonId.isEmpty() && !contactMarketId.isEmpty()) {
                syncOwnedMissionContact(sector, session, mid, missionContact, contactMarketId,
                        "bar".equals(hubMissionType), myId, myName);
            }

            String sig = rec.signature();
            if (!sig.equals(ownedSignatures.get(mid))) {
                ownedSignatures.put(mid, sig);
                session.send(SharedMissionProtocol.syncMessage(rec));
                if (hadPrev && dialogWasOpen) {
                    String detail = "advanced the mission dialogue";
                    session.send(SharedMissionProtocol.dialogChoiceMessage(myId, myName, rec.title, detail));
                    session.addSystemChatLine(myName + " " + detail + " (" + rec.title + ").");
                }
            }
        }

        // Detect locally owned missions & HubMissions that completed, failed, or were abandoned
        for (String oldId : new ArrayList<String>(ownedRecords.keySet())) {
            if (seenNow.contains(oldId)) continue;
            IntelInfoPlugin current = ownedIntelRefs.get(oldId);
            if (current instanceof BaseHubMission) {
                BaseHubMission bhm = (BaseHubMission) current;
                // A rule or dialog transition can hide an active mission briefly without ending it.
                if (!bhm.isEnded() && !bhm.isEnding() && bhm.getResult() == null && im.hasIntel(current)) {
                    continue;
                }
            }
            MissionRecord old = ownedRecords.remove(oldId);
            ownedSignatures.remove(oldId);
            ownedStageSeq.remove(oldId);
            ownedStageKey.remove(oldId);
            IntelInfoPlugin ref = ownedIntelRefs.remove(oldId);
            if (state.isFinished(oldId) || registry.isFinished(oldId)) continue;

            String outcome = SharedMissionProtocol.OUTCOME_COMPLETED;
            long payout = old.rewardCredits;
            if (ref instanceof BaseHubMission) {
                BaseHubMission bhm = (BaseHubMission) ref;
                BaseHubMission.HubMissionResult hmr = null;
                try { hmr = bhm.getResult(); } catch (RuntimeException ignored) {}
                if (hmr != null) {
                    if (hmr.success) {
                        outcome = SharedMissionProtocol.OUTCOME_COMPLETED;
                        long actual = hmr.reward > 0 ? hmr.reward : old.rewardCredits;
                        payout = Math.min(old.rewardCredits, Math.max(0L, actual));
                    } else {
                        String stgStr = "";
                        try {
                            Object cs = bhm.getCurrentStage();
                            if (cs != null) stgStr = cs.toString().toUpperCase();
                        } catch (RuntimeException ignored) {}
                        outcome = stgStr.contains("ABANDON")
                                ? SharedMissionProtocol.OUTCOME_ABANDONED
                                : SharedMissionProtocol.OUTCOME_FAILED;
                        payout = 0L;
                    }
                } else {
                    outcome = SharedMissionProtocol.OUTCOME_ABANDONED;
                    payout = 0L;
                }
            } else if (ref instanceof BaseMissionIntel) {
                BaseMissionIntel bmi = (BaseMissionIntel) ref;
                if (bmi.isFailed()) {
                    outcome = SharedMissionProtocol.OUTCOME_FAILED;
                    payout = 0L;
                } else if (bmi.isAbandoned() || bmi.isCancelled()) {
                    outcome = SharedMissionProtocol.OUTCOME_ABANDONED;
                    payout = 0L;
                }
            }

            if (old.scope == SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL) payout = 0L;
            ActionResult auth = registry.authorizeCompletion(
                    myId, session.isHosting(), oldId, outcome, payout, myId, myName);
            if (auth.accepted && state.markFinishedOnce(oldId)) {
                if (SharedMissionProtocol.OUTCOME_COMPLETED.equals(outcome)
                        && old.scope != SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL
                        && auth.approvedPayout > 0L && auth.payoutShares.size() > 1) {
                    Long ownerShareObj = auth.payoutShares.get(myId);
                    long ownerShare = ownerShareObj != null ? ownerShareObj.longValue() : auth.approvedPayout;
                    long deduct = auth.approvedPayout - ownerShare;
                    if (deduct > 0L) {
                        try {
                            CampaignFleetAPI pf = sector.getPlayerFleet();
                            if (pf != null && pf.getCargo() != null && pf.getCargo().getCredits() != null) {
                                float cur = pf.getCargo().getCredits().get();
                                pf.getCargo().getCredits().subtract(Math.min((float) deduct, Math.max(0f, cur)));
                            }
                        } catch (RuntimeException e) {
                            log.warn("Multiplayer: failed to adjust owner 1x credit share for mid=" + oldId + ": " + e.getMessage());
                        }
                    }
                }
                session.send(SharedMissionProtocol.doneMessage(
                        oldId, old.title, outcome, auth.approvedPayout, myName, auth.payoutShares));
            }
        }
    }

    private void syncOwnedMissionContact(SectorAPI sector, MultiplayerSession session,
                                         String missionId, PersonAPI person, String marketId,
                                         boolean barEvent, String myId, String myName) {
        try {
            String cid = person.getId();
            if (cid == null || cid.isEmpty()) return;
            String fn = person.getName() != null && person.getName().getFirst() != null ? person.getName().getFirst() : "";
            String ln = person.getName() != null && person.getName().getLast() != null ? person.getName().getLast() : "";
            String rk = person.getRankId() != null ? person.getRankId() : "";
            String pt = person.getPostId() != null ? person.getPostId() : "";
            String fac = person.getFaction() != null && person.getFaction().getId() != null ? person.getFaction().getId() : "";
            String img = person.getPortraitSprite() != null ? person.getPortraitSprite() : "";
            String imp = person.getImportance() != null ? person.getImportance().name() : "";
            String contactState = "";
            if (sector != null && sector.getIntelManager() != null) {
                for (IntelInfoPlugin info : sector.getIntelManager().getIntel(ContactIntel.class)) {
                    if (info instanceof ContactIntel) {
                        ContactIntel ci = (ContactIntel) info;
                        if (ci.getPerson() != null && cid.equals(ci.getPerson().getId()) && ci.getState() != null) {
                            contactState = ci.getState().name();
                            break;
                        }
                    }
                }
            }
            MissionContactRecord rec = new MissionContactRecord(
                    cid, missionId, marketId, fn, ln, rk, pt, fac, img, imp,
                    contactState, barEvent, myId, myName);
            String sig = rec.signature();
            if (sig.equals(ownedContactSignatures.get(cid))) return;
            ActionResult res = registry.registerContactSpawn(myId, session.isHosting(), rec);
            if (res.accepted) {
                ownedContactSignatures.put(cid, sig);
                session.send(SharedMissionProtocol.contactSyncMessage(rec));
            }
        } catch (RuntimeException ignored) {}
    }

    private void pollLocalMissionItems(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null || !session.isLinked()) return;
        if (!lentMissionItems.isEmpty()) return; // never broadcast temporary lent items as our own
        CampaignFleetAPI pf = sector.getPlayerFleet();
        CargoAPI cargo = pf == null ? null : pf.getCargo();
        if (cargo == null) return;
        String myId = session.getMyPeerId();
        String myName = MultiplayerSession.localPlayerDisplayName();
        List<MissionItemEntry> found = new ArrayList<MissionItemEntry>();
        StringBuilder sig = new StringBuilder();
        try {
            for (CargoStackAPI stack : cargo.getStacksCopy()) {
                if (stack == null || !stack.isSpecialStack() || stack.getSize() <= 0f) continue;
                SpecialItemData sd = stack.getSpecialDataIfSpecial();
                if (sd == null || sd.getId() == null || sd.getId().isEmpty()) continue;
                if (SharedMissionProtocol.isUniqueMissionItem(sd.getId())) continue;
                SpecialItemSpecAPI spec = Global.getSettings().getSpecialItemSpec(sd.getId());
                if (spec == null || !spec.hasTag("mission_item")) continue;
                int qty = Math.max(1, Math.round(stack.getSize()));
                String d = sd.getData() == null ? "" : sd.getData();
                String name = spec.getName() == null ? sd.getId() : spec.getName();
                found.add(new MissionItemEntry(myId, myName, sd.getId(), d, name, qty));
                sig.append(sd.getId()).append(':').append(d).append('=').append(qty).append(';');
            }
        } catch (RuntimeException ignored) {}
        String sigStr = sig.toString();
        if (!sigStr.equals(lastLocalMissionItemsSig)) {
            lastLocalMissionItemsSig = sigStr;
            session.send(SharedMissionProtocol.missionItemsMessage(myId, myName, found));
        }
    }

    /**
     * While the local player is in an interaction dialog, temporarily mirrors teammates'
     * mission_item-tagged special items so any player can complete quest dialogue steps.
     * Ordinary commodities/fuel/supplies/credits are NEVER lent.
     */
    private void tickMissionItemDialogBridge(SectorAPI sector, MultiplayerSession session) {
        CampaignUIAPI ui = sector.getCampaignUI();
        boolean openNow = ui != null && ui.isShowingDialog() && ui.getCurrentInteractionDialog() != null;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        CargoAPI cargo = pf == null ? null : pf.getCargo();
        if (cargo == null) {
            dialogWasOpen = openNow;
            return;
        }
        String myId = session.getMyPeerId();
        String myName = MultiplayerSession.localPlayerDisplayName();

        if (openNow && !dialogWasOpen) {
            // Dialog just opened: lend any remote mission_item we don't already carry.
            for (MissionItemEntry entry : missionItemPool.listFromOtherPeers(myId)) {
                if (SharedMissionProtocol.isUniqueMissionItem(entry.specId)) continue;
                if (lentMissionItems.containsKey(entry.itemKey())) continue;
                if (!hasSpecialItem(cargo, entry.specId, entry.data)) {
                    try {
                        cargo.addSpecial(new SpecialItemData(entry.specId, entry.data.isEmpty() ? null : entry.data), 1f);
                        lentMissionItems.put(entry.itemKey(), entry);
                    } catch (RuntimeException ignored) {}
                }
            }
        } else if (openNow && !lentMissionItems.isEmpty()) {
            // Check if the dialog consumed a lent mission_item!
            for (Map.Entry<String, MissionItemEntry> e : new ArrayList<Map.Entry<String, MissionItemEntry>>(lentMissionItems.entrySet())) {
                MissionItemEntry it = e.getValue();
                if (!hasSpecialItem(cargo, it.specId, it.data)) {
                    lentMissionItems.remove(e.getKey());
                    if (it.peerId != null && !it.peerId.isEmpty() && !myId.equals(it.peerId)) {
                        boolean lenderIsRider = isPeerRider(session, it.peerId);
                        for (MissionRecord ownedRec : ownedRecords.values()) {
                            if (ownedRec.scope == SharedMissionProtocol.MissionScope.INDEPENDENT_PERSONAL) {
                                registry.recordParticipant(myId, session.isHosting(),
                                        ownedRec.missionId, it.peerId, lenderIsRider);
                            }
                        }
                    }
                    session.send(SharedMissionProtocol.missionItemConsumeMessage(
                            myId, myName, it.peerId, it.peerName, it.specId, it.data, it.displayName, ""));
                    String line = SharedMissionProtocol.formatMissionItemUsedMessage(myName, it.displayName, it.peerName, false);
                    if (ui != null) ui.addMessage(line, Misc.getPositiveHighlightColor());
                    session.addSystemChatLine(line);
                }
            }
        } else if (!openNow && dialogWasOpen) {
            // Dialog closed: remove any unconsumed temporary lent items cleanly.
            reclaimAllLentMissionItems(sector);
        }
        dialogWasOpen = openNow;
    }

    private void reclaimAllLentMissionItems(SectorAPI sector) {
        if (lentMissionItems.isEmpty()) return;
        CampaignFleetAPI pf = sector == null ? null : sector.getPlayerFleet();
        CargoAPI cargo = pf == null ? null : pf.getCargo();
        if (cargo != null) {
            for (MissionItemEntry it : lentMissionItems.values()) {
                removeOneSpecialItem(cargo, it.specId, it.data);
            }
        }
        lentMissionItems.clear();
    }

    private void handleMissionItemConsume(SectorAPI sector, MultiplayerSession session,
                                          MultiplayerMessage m, String myId) {
        String actorId = m.get("actor", "");
        String actorName = m.get("actorName", "A player");
        String holderId = m.get("holder", "");
        String holderName = m.get("holderName", "a teammate");
        String specId = m.get("spec", "");
        String data = m.get("data", "");
        String itemName = m.get("itemName", specId);
        if (SharedMissionProtocol.isUniqueMissionItem(specId)) {
            log.warn("Multiplayer: rejected mission-item consumption for the Janus Device");
            return;
        }
        boolean isHolder = myId.equals(holderId);
        if (isHolder) {
            CampaignFleetAPI pf = sector.getPlayerFleet();
            if (pf != null && pf.getCargo() != null) {
                removeOneSpecialItem(pf.getCargo(), specId, data);
                lastLocalMissionItemsSig = ""; // force immediate re-broadcast of updated inventory
            }
        }
        if (!myId.equals(actorId)) {
            String line = SharedMissionProtocol.formatMissionItemUsedMessage(actorName, itemName, holderName, isHolder);
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) ui.addMessage(line, Misc.getPositiveHighlightColor());
            session.addSystemChatLine(line);
        }
    }

    private static boolean hasSpecialItem(CargoAPI cargo, String specId, String data) {
        if (cargo == null || specId == null || specId.isEmpty()) return false;
        String wantData = data == null ? "" : data;
        for (CargoStackAPI s : cargo.getStacksCopy()) {
            if (s == null || !s.isSpecialStack() || s.getSize() <= 0f) continue;
            SpecialItemData sd = s.getSpecialDataIfSpecial();
            if (sd == null || !specId.equals(sd.getId())) continue;
            String curData = sd.getData() == null ? "" : sd.getData();
            if (wantData.equals(curData)) return true;
        }
        return false;
    }

    private static void removeOneSpecialItem(CargoAPI cargo, String specId, String data) {
        if (cargo == null || specId == null || specId.isEmpty()) return;
        String wantData = data == null ? "" : data;
        for (CargoStackAPI s : new ArrayList<CargoStackAPI>(cargo.getStacksCopy())) {
            if (s == null || !s.isSpecialStack() || s.getSize() <= 0f) continue;
            SpecialItemData sd = s.getSpecialDataIfSpecial();
            if (sd == null || !specId.equals(sd.getId())) continue;
            String curData = sd.getData() == null ? "" : sd.getData();
            if (wantData.equals(curData)) {
                cargo.removeItems(CargoAPI.CargoItemType.SPECIAL, sd, 1f);
                return;
            }
        }
    }

    private static String noticeText(String value, String defaultValue) {
        if (value == null) return defaultValue;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isISOControl(ch) || ch == ' ' || ch == ' '
                    || Character.getType(ch) == Character.FORMAT) {
                b.append(' ');
            } else {
                b.append(ch);
            }
        }
        String s = b.toString().trim();
        if (s.isEmpty()) return defaultValue;
        int max = SharedMissionProtocol.MAX_NAME_LEN;
        if (s.length() > max) {
            int end = max - 3;
            if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
            s = s.substring(0, end) + "...";
        }
        return s;
    }

    private void showStoryStart(SectorAPI sector, String hostName, String title) {
        long now = System.currentTimeMillis();
        while (!storyNoticeTimes.isEmpty() && now - storyNoticeTimes.peekFirst().longValue() >= 30000L) {
            storyNoticeTimes.removeFirst();
        }
        if (storyNoticeTimes.size() >= 10) {
            log.warn("Multiplayer: story-start notice suppressed by rate limit");
            return;
        }
        storyNoticeTimes.addLast(Long.valueOf(now));
        String line = hostName + " started storyline mission: " + title;
        MultiplayerChatUI.recordSystemNotice(line);
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        if (ui != null) ui.addMessage(line, Misc.getHighlightColor());
    }

    private static String safeTitle(IntelInfoPlugin info, boolean isBounty) {
        try {
            String t = info.getSmallDescriptionTitle();
            if (t != null && !t.trim().isEmpty()) return t.trim();
        } catch (RuntimeException ignored) {}
        return isBounty ? "Shared Bounty" : "Shared Mission";
    }

    private static boolean isPeerRider(MultiplayerSession session, String peerId) {
        if (session == null || peerId == null || peerId.isEmpty()) return false;
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && peerId.equals(rp.id)) {
                return com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(rp.riderOf);
            }
        }
        return false;
    }

    private static String stableMissionId(String ownerPeerId, IntelInfoPlugin info, String title) {
        return ownerPeerId + "_" + info.getClass().getSimpleName() + "_" + Math.abs(title.hashCode());
    }
}

