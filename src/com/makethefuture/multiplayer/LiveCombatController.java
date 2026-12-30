package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.makethefuture.multiplayer.combat.CombatAttribution;
import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.CombatProtocol.Participant;
import com.makethefuture.multiplayer.net.CombatProtocol.RosterShip;
import com.makethefuture.multiplayer.net.CombatProtocol.ShipState;
import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.makethefuture.multiplayer.net.MultiplayerMessage;

/**
 * 0.6.0: live battles fought together in real time.
 *
 * The handshake and bookkeeping live in a state machine that does not use game classes, so it can
 * be tested outside the game. The game parts (starting the battle, sending ship positions, applying
 * the partner's ship positions) are in {@link LiveCombatPlugin} and the methods at the bottom.
 *
 * Co-op battle:
 *   fighter  -- CB_INVITE (coop) -->  partner      "Your partner is fighting X. Click their fleet to join."
 *   fighter  <-- CB_JOIN --  partner              partner chose "Join Partner's Battle"
 *   fighter  -- CB_JOIN_OK -->  partner           both send CB_ROSTER, then fight
 * Player battle (PvP):
 *   challenger -- CB_INVITE (pvp) --> partner     partner sees the challenge and accepts or declines
 *   challenger <-- CB_JOIN (accept) / CB_DECLINE -- partner
 * During the battle both sides send CB_SHIPS about 20 times a second.
 * The battle ends with CB_END, or CB_LEAVE / the connection ending, which hands ships back to the
 * computer so the battle never freezes.
 */
public final class LiveCombatController {
    private static final Logger log = Global.getLogger(LiveCombatController.class);
    private static final LiveCombatController INSTANCE = new LiveCombatController();

    public static LiveCombatController get() { return INSTANCE; }

    /** How often ship states are sent during a live battle (about 20 times a second). */
    public static final long SHIP_SYNC_INTERVAL_MS = 50L;
    /** A challenge or invite that nobody answers is dropped after this time. */
    public static final long INVITE_TIMEOUT_MS = 60000L;
    /** If no ship update arrives from the partner for this long during a battle, treat the partner as gone. */
    public static final long PARTNER_SILENT_MS = 8000L;
    /** A battle that was agreed but never started on the campaign map is given up after this time. */
    public static final long BATTLE_START_TIMEOUT_MS = 18000L;
    /** After returning from the battle screen, a battle that never finished is cleared after this time. */
    public static final long BATTLE_RETURN_GRACE_MS = 5000L;
    /** How often the battle authority re-advertises an active co-op battle so peers can always rejoin cleanly. */
    public static final long COOP_REANNOUNCE_INTERVAL_MS = 4000L;

    public interface Sender {
        void send(MultiplayerMessage m);
    }

    public enum Phase {
        IDLE,
        /** We are fighting a computer fleet and told the partner. */
        HOSTING_COOP,
        /** The partner is fighting a computer fleet; we may join. */
        CAN_JOIN,
        /** We asked to join and wait for the answer. */
        JOIN_REQUESTED,
        /** We challenged the partner to a player battle. */
        PVP_SENT,
        /** The partner challenged us. */
        PVP_RECEIVED,
        /** Both players are in the live battle. */
        IN_BATTLE,
        /** Battle finished; results are being applied. */
        ENDED
    }

    private Phase phase = Phase.IDLE;
    private String battleId = null;
    private String kind = CombatProtocol.KIND_COOP;
    private String locationId = "";
    private String enemyName = "";
    private String enemyFleetId = "";
    private String enemyMarketId = "";
    private boolean enemyInLiveCombat = false;
    private boolean localBusyForPvp = false;
    private long lastCoopReannounceMs = 0L;
    private String lastNotifiedCoopBattleId = "";
    private boolean mapResendNeeded = false;
    private final java.util.Set<String> destroyedRemoteKeys = new java.util.HashSet<String>();
    private final java.util.Set<String> riderPeerIds = new java.util.HashSet<String>();
    private final java.util.Set<String> spectatorPeerIds = new java.util.HashSet<String>();
    private boolean localSpectatorObserver = false;
    private boolean localRiderMode = false;
    private String authorityEndSentForBattleId = "";
    private String authorityCombatOverBattleId = "";
    private final java.util.Set<String> deployedShipKeys = new java.util.HashSet<String>();
    private int side0ReservedDp = 0;
    private int side1ReservedDp = 0;
    private final java.util.LinkedHashSet<String> recentlyFinishedBattleIds = new java.util.LinkedHashSet<String>();
    private void recordFinishedBattle(String id) {
        if (id == null || id.isEmpty()) return;
        recentlyFinishedBattleIds.remove(id);
        recentlyFinishedBattleIds.add(id);
        while (recentlyFinishedBattleIds.size() > 16) {
            java.util.Iterator<String> it = recentlyFinishedBattleIds.iterator();
            if (it.hasNext()) { it.next(); it.remove(); } else break;
        }
    }
    private boolean localCombatSpeedVote = false;
    private final Map<String, Boolean> remoteCombatSpeedVotes = new LinkedHashMap<String, Boolean>();
    /** True if we started the battle (fighter in co-op, challenger in PvP). */
    private boolean authority = false;
    private long phaseSinceMs = 0;
    /** Per-peer last CB_SHIPS receive timestamp (N-player safe). */
    private final Map<String, Long> lastShipsMsByPeer = new LinkedHashMap<String, Long>();
    private long battleEnteredMs = 0L;
    private int seenLinkEndSerial = 0;
    private int counter = 0;
    private boolean partnerLeft = false;
    private String concededBy = null;
    private boolean launchRequested = false;
    private boolean enemyRosterResendNeeded = false;

    public synchronized boolean consumeEnemyRosterResendNeeded() {
        boolean r = enemyRosterResendNeeded;
        enemyRosterResendNeeded = false;
        return r;
    }
    private boolean sawBattleScreen = false;
    private long backOnMapSinceMs = 0;
    private MultiplayerMessage pendingSupersedingInvite = null;
    /** 0.7.4: N-player (3-8) battle roster, per-peer ship rosters, DP budgets, and authority epoch. */
    private String localPeerId = "local";
    private String localPlayerName = "Player";
    private int localSide = 0;
    private String battleAuthorityPeerId = "";
    private String inviterPeerId = "";
    private String inviterName = "";
    /** Peer id of the player we challenged to PvP ("" if unknown). */
    private String pvpTargetPeerId = "";
    public synchronized void setPvpTargetPeerId(String peerId) { pvpTargetPeerId = peerId == null ? "" : peerId.trim(); }
    /** Our own peer id, resolving the "local" placeholder through the session. */
    private String myPeerIdResolved() {
        if (localPeerId != null && !localPeerId.isEmpty() && !"local".equals(localPeerId)) return localPeerId;
        try { return MultiplayerSession.get().localPeerId(); } catch (Throwable e) { return ""; }
    }

    private boolean addressedToSomeoneElse(MultiplayerMessage m) {
        String to = m.get("to", "").trim();
        if (to.isEmpty() || "local".equals(to)) return false;
        String me = myPeerIdResolved();
        return !me.isEmpty() && !to.equals(me);
    }

    public synchronized String getPvpTargetPeerId() { return pvpTargetPeerId == null ? "" : pvpTargetPeerId; }

    /** Public view of the other player in the current 1v1 PvP battle (the challenged player or the challenger). */
    public synchronized String getPvpOpponentPeerId() { return pvpOtherPeer(); }

    /** The other player in the current PvP challenge: the player we challenged, or the challenger. */
    private String pvpOtherPeer() {
        if (phase == Phase.PVP_RECEIVED && inviterPeerId != null && !inviterPeerId.isEmpty()) return inviterPeerId;
        if (pvpTargetPeerId != null && !pvpTargetPeerId.isEmpty()) return pvpTargetPeerId;
        if (inviterPeerId != null && !inviterPeerId.isEmpty() && isPvp()) return inviterPeerId;
        return PartnerTradeController.soleRemotePeerId();
    }

    private static MultiplayerMessage addressTo(MultiplayerMessage m, String peerId) {
        if (m != null && peerId != null && !peerId.isEmpty() && m.get("to", "").isEmpty()) m.put("to", peerId);
        return m;
    }
    private int localDpUsed = 0;
    private long battleEpoch = 0L;
    private int totalSideDp = 240;
    private final Map<String, Participant> participants = new LinkedHashMap<String, Participant>();
    private final Map<String, List<RosterShip>> remoteRostersByPeer = new LinkedHashMap<String, List<RosterShip>>();
    private final Map<String, Integer> dpBudgets = new LinkedHashMap<String, Integer>();
    private final Set<String> disconnectedPeers = new java.util.LinkedHashSet<String>();
    private final List<RosterShip> partnerRoster = new ArrayList<RosterShip>();
    private final List<RosterShip> enemyRoster = new ArrayList<RosterShip>();
    private float syncedMapWidth = 0f;
    private float syncedMapHeight = 0f;
    private final List<CombatProtocol.ObjectiveState> syncedObjectives = new ArrayList<CombatProtocol.ObjectiveState>();
    private boolean hasReceivedAuthorityShips = false;
    private final java.util.Set<String> latestAuthorityEnemyKeys = new java.util.LinkedHashSet<String>();
    private final Map<String, ShipState> partnerShips = new LinkedHashMap<String, ShipState>();
    /** Sender wall-clock timestamp ("t") and sender peer of the latest CB_SHIPS state per ship key. */
    private final Map<String, Long> partnerShipSenderT = new LinkedHashMap<String, Long>();
    private final Map<String, String> partnerShipSender = new LinkedHashMap<String, String>();
    private final Map<String, Long> partnerShipRecvMs = new LinkedHashMap<String, Long>();
    private long shipsUpdateSerial = 0L;
    private final List<String> partnerDeploys = new ArrayList<String>();
    private final List<CombatProtocol.RosterShip> partnerDeployShips = new ArrayList<CombatProtocol.RosterShip>();
    private CombatProtocol.Aftermath pendingAftermath = null;
    private CombatProtocol.Aftermath lastBattleAftermath = null;
    private MultiplayerMessage endMessage = null;
    private final List<String> notes = new ArrayList<String>();

    private LiveCombatController() {}

    // ------------------------------------------------------------------ queries

    public synchronized Phase getPhase() { return phase; }
    public synchronized String getBattleId() { return battleId; }
    public synchronized String getInviterPeerId() { return inviterPeerId == null ? "" : inviterPeerId; }

    /** Display name for a specific peer; if unknown, the only other player when exactly one is connected, else "The other player". */
    static String peerName(String peerId) {
        try {
            MultiplayerSession session = MultiplayerSession.get();
            if (peerId != null && !peerId.trim().isEmpty() && !"partner".equals(peerId.trim())) {
                return session.displayNameForPeer(peerId.trim());
            }
            java.util.List<MultiplayerSession.RemotePeer> peers = session.getRemotePeers();
            if (peers.size() == 1 && peers.get(0).name != null && !peers.get(0).name.isEmpty()) return peers.get(0).name;
            if (peers.size() > 1) return "The other player";
            return session.partnerDisplayName();
        } catch (RuntimeException e) {
            return "The other player";
        }
    }
    public synchronized String getInviterName() { return inviterName == null ? "" : inviterName; }
    public synchronized String getKind() { return kind; }
    public synchronized String getEnemyName() { return enemyName; }
    public synchronized String getEnemyFleetId() { return enemyFleetId; }
    public synchronized String getEnemyMarketId() { return enemyMarketId; }
    public synchronized boolean isEnemyInLiveCombat() { return enemyInLiveCombat; }
    public synchronized void setLocalBusyForPvp(boolean busy) { this.localBusyForPvp = busy; }
    public synchronized boolean isRemoteShipDestroyed(String key) { return key != null && destroyedRemoteKeys.contains(key); }
    public synchronized boolean consumeMapResendNeeded() {
        boolean r = mapResendNeeded;
        mapResendNeeded = false;
        return r;
    }
    /** Called from LiveCombatPlugin.init/advance so the campaign watchdog knows combat started cleanly. */
    public synchronized void markBattleScreenActive() {
        if (phase == Phase.IN_BATTLE || phase == Phase.ENDED) {
            sawBattleScreen = true;
            backOnMapSinceMs = 0;
        }
    }

    /** Item 10: Pure helper for multi-player combat speed-up consensus. */
    public static boolean evaluateCombatSpeedConsensus(int participantCount, boolean localVote,
                                                       Map<String, Boolean> remoteVotes,
                                                       Set<String> remotePeerIds) {
        if (participantCount < 2 || !localVote) return false;
        if (remotePeerIds == null || remotePeerIds.isEmpty()) return false;
        for (String pid : remotePeerIds) {
            Boolean v = remoteVotes == null ? null : remoteVotes.get(pid);
            if (v == null || !v.booleanValue()) return false;
        }
        return true;
    }

    public synchronized void setLocalCombatSpeedVote(boolean want) {
        this.localCombatSpeedVote = want;
    }

    public synchronized boolean isLocalCombatSpeedVote() {
        return localCombatSpeedVote;
    }

    public synchronized void recordRemoteCombatSpeedVote(String peerId, boolean want) {
        if (peerId == null || peerId.isEmpty() || localPeerId.equals(peerId)) return;
        remoteCombatSpeedVotes.put(peerId, Boolean.valueOf(want));
    }

    /** True when all participating players in a live multiplayer battle agree to speed up. */
    public synchronized boolean isCombatSpeedUpConsensus() {
        if (phase != Phase.IN_BATTLE || participants.size() < 2) return false;
        Set<String> remoteIds = new java.util.LinkedHashSet<String>();
        for (String pid : participants.keySet()) {
            if (pid != null && !pid.isEmpty() && !pid.equals(localPeerId)) remoteIds.add(pid);
        }
        return evaluateCombatSpeedConsensus(participants.size(), localCombatSpeedVote, remoteCombatSpeedVotes, remoteIds);
    }

    /** Name of the first remote participant currently requesting combat speed-up, or empty. */
    public synchronized String firstRemoteCombatSpeedVoterName() {
        for (Map.Entry<String, Boolean> e : remoteCombatSpeedVotes.entrySet()) {
            if (Boolean.TRUE.equals(e.getValue())) {
                Participant p = participants.get(e.getKey());
                return p != null && !p.name.isEmpty() ? p.name : "Your partner";
            }
        }
        return "";
    }
    public synchronized String getLocationId() { return locationId; }
    public synchronized boolean isAuthority() { return authority; }
    public synchronized boolean isPvp() { return CombatProtocol.isPvpKind(kind); }
    public synchronized boolean isSimulatedPvp() { return CombatProtocol.isSimulatedPvpKind(kind); }
    public synchronized boolean isPartnerInCoopBattle() {
        return phase == Phase.CAN_JOIN || phase == Phase.IN_BATTLE;
    }

    public synchronized boolean isInLiveBattle() { return phase == Phase.IN_BATTLE; }
    public synchronized boolean partnerLeft() { return partnerLeft; }
    public synchronized String getConcededBy() { return concededBy; }
    public synchronized void setLocalIdentity(String peerId, String name) {
        if (peerId != null && !peerId.isEmpty()) {
            if (!peerId.equals(this.localPeerId)) recentlyFinishedBattleIds.clear();
            this.localPeerId = peerId;
        }
        if (name != null && !name.isEmpty()) this.localPlayerName = name;
    }
    public synchronized String getLocalPeerId() { return localPeerId; }
    public synchronized int getLocalSide() { return localSide; }
    public synchronized String getBattleAuthorityPeerId() { return battleAuthorityPeerId; }
    public synchronized long getBattleEpoch() { return battleEpoch; }
    public synchronized int getTotalSideDp() { return totalSideDp; }
    public synchronized void setTotalSideDp(int dp) { if (dp > 0) this.totalSideDp = dp; }
    public synchronized List<Participant> getParticipants() { return new ArrayList<Participant>(participants.values()); }
    public synchronized Map<String, List<RosterShip>> getRemoteRostersByPeer() {
        Map<String, List<RosterShip>> out = new LinkedHashMap<String, List<RosterShip>>();
        for (Map.Entry<String, List<RosterShip>> e : remoteRostersByPeer.entrySet()) {
            out.put(e.getKey(), new ArrayList<RosterShip>(e.getValue()));
        }
        return out;
    }
    public synchronized int getLocalDpBudget() {
        Integer v = dpBudgets.get(localPeerId);
        return v == null ? totalSideDp : v.intValue();
    }
    public synchronized Map<String, Integer> getDpBudgets() { return new LinkedHashMap<String, Integer>(dpBudgets); }
    public synchronized int getLocalDpUsed() { return localDpUsed; }

    public synchronized void updateLocalDpUsed(int dpUsed) {
        this.localDpUsed = Math.max(0, dpUsed);
        Participant me = participants.get(localPeerId);
        if (me != null) me.dpUsed = this.localDpUsed;
    }

    public synchronized int getPeerDpUsed(String peerId) {
        Participant p = peerId == null ? null : participants.get(peerId);
        return p == null ? 0 : Math.max(0, p.dpUsed);
    }

    public synchronized int getTotalSideDpUsed(int side) {
        int sum = 0;
        for (Participant p : participants.values()) {
            if (p != null && p.side == side && p.isFighting()) sum += Math.max(0, p.dpUsed);
        }
        return sum;
    }

    public synchronized String formatDpSummary() {
        int budget = getLocalDpBudget();
        int sideUsed = getTotalSideDpUsed(localSide);
        if (budget > 0) {
            return "DP: " + localDpUsed + "/" + budget + " (team " + sideUsed + "/" + totalSideDp + ")";
        }
        return localDpUsed > 0 ? ("DP: " + localDpUsed) : "";
    }

    /** N-player summary of allied participants on our side (excluding local player). */
    public synchronized String alliedParticipantsSummary(String fallback) {
        StringBuilder sb = new StringBuilder();
        for (Participant p : participants.values()) {
            if (p == null || localPeerId.equals(p.peerId)) continue;
            if (p.side != localSide) continue;
            String n = (p.name == null || p.name.isEmpty()) ? p.peerId : p.name;
            if (n.isEmpty()) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(n);
        }
        if (sb.length() > 0) return sb.toString();
        if (!isPvp() && inviterName != null && !inviterName.isEmpty()) return inviterName;
        return fallback == null || fallback.isEmpty() ? "your allies" : fallback;
    }

    /** N-player summary of opposing participants (e.g. PvP challenger / enemy team). */
    public synchronized String opposingParticipantsSummary(String fallback) {
        StringBuilder sb = new StringBuilder();
        for (Participant p : participants.values()) {
            if (p == null || localPeerId.equals(p.peerId)) continue;
            if (p.side == localSide) continue;
            String n = (p.name == null || p.name.isEmpty()) ? p.peerId : p.name;
            if (n.isEmpty()) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(n);
        }
        if (sb.length() > 0) return sb.toString();
        if (isPvp() && inviterName != null && !inviterName.isEmpty()) return inviterName;
        return fallback == null || fallback.isEmpty() ? "Opponent Fleet" : fallback;
    }
    public synchronized int getParticipantSlot(String peerId) {
        Participant p = participants.get(peerId);
        return p == null ? 0 : p.slot;
    }
    public synchronized int getParticipantSide(String peerId) {
        Participant p = participants.get(peerId);
        return p == null ? (isPvp() ? (localSide == 0 ? 1 : 0) : 0) : p.side;
    }
    public synchronized int getPlayersOnSide(int side) {
        int c = 0;
        for (Participant p : participants.values()) {
            if (p.side == side && p.active) c++;
        }
        return Math.max(1, c);
    }
    public synchronized boolean isPeerDisconnected(String peerId) { return disconnectedPeers.contains(peerId); }

    /** Pure: true only when a CB_SHIPS packet comes from the battle authority (never another non-authority joiner). */
    public static boolean isAuthorityShipPacket(boolean localIsAuthority, String fromPeer, String authorityPeerId) {
        return SessionAuthorityPolicy.isAuthorityShipPacket(localIsAuthority, fromPeer, authorityPeerId);
    }

    /** 0.7.1: Either player concedes a PvP battle cleanly. */
    public synchronized boolean concedePvp(String who, Sender out) {
        if (phase != Phase.IN_BATTLE || !isPvp()) return false;
        String me = myPeerIdResolved();
        String known = attributionName(me);
        boolean linked = false;
        try { linked = MultiplayerSession.get().isLinked(); } catch (RuntimeException e) { log.warn("Multiplayer: could not read session link state for concede", e); }
        String name;
        if (linked) {
            name = CombatAttribution.sanitize(known, CombatAttribution.MAX_NAME_LENGTH);
            if (name.isEmpty()) name = "A player";
        } else if (known != null && !known.trim().isEmpty() && !"local".equals(localPeerId)) {
            name = CombatAttribution.sanitize(known, CombatAttribution.MAX_NAME_LENGTH);
            if (name.isEmpty()) name = "A player";
        } else {
            // Offline legacy caller with no registered local identity.
            name = (who == null || who.trim().isEmpty()) ? "Player" : CombatAttribution.sanitize(who, CombatAttribution.MAX_NAME_LENGTH);
            if (name.isEmpty()) name = "Player";
        }
        concededBy = name;
        phase = Phase.ENDED;
        phaseSinceMs = System.currentTimeMillis();
        if (out != null) out.send(CombatProtocol.concedeMessage(battleId, name).put("from", me));
        attribute(CombatAttribution.Action.CONCEDE, me, who, "", "concede|" + me, false);
        note(CombatAttribution.format(CombatAttribution.Action.CONCEDE, name, ""));
        return true;
    }
    public synchronized List<RosterShip> getPartnerRoster() { return new ArrayList<RosterShip>(partnerRoster); }
    public synchronized List<RosterShip> getEnemyRoster() { return new ArrayList<RosterShip>(enemyRoster); }
    public synchronized List<ShipState> getPartnerShips() { return new ArrayList<ShipState>(partnerShips.values()); }
    public synchronized long getPartnerShipSenderT(String key) { Long v = partnerShipSenderT.get(key); return v == null ? 0L : v.longValue(); }
    public synchronized String getPartnerShipSender(String key) { String v = partnerShipSender.get(key); return v == null ? "" : v; }
    public synchronized long getPartnerShipRecvMs(String key) { Long v = partnerShipRecvMs.get(key); return v == null ? 0L : v.longValue(); }
    /** Removes a cached mirrored ship/fighter state (e.g. after fighter destruction or TTL expiry) so it cannot respawn from stale state. */
    public synchronized void removePartnerShip(String key) {
        if (key == null || key.isEmpty()) return;
        partnerShips.remove(key);
        partnerShipSenderT.remove(key);
        partnerShipSender.remove(key);
        partnerShipRecvMs.remove(key);
    }
    /** Increments whenever a CB_SHIPS packet is stored, so consumers can record each new sample once. */

    public synchronized List<CombatProtocol.RosterShip> drainDeployShips() {
        List<CombatProtocol.RosterShip> out = new ArrayList<CombatProtocol.RosterShip>(partnerDeployShips);
        partnerDeployShips.clear();
        return out;
    }

    public synchronized CombatProtocol.Aftermath takePendingAftermath() {
        CombatProtocol.Aftermath a = pendingAftermath;
        pendingAftermath = null;
        return a;
    }

    /** Records the authority's own authoritative Aftermath when broadcasting CB_END. */
    public synchronized void recordAuthorityAftermath(CombatProtocol.Aftermath af) {
        if (af != null) {
            this.lastBattleAftermath = af;
        }
    }

    /** Returns the most recent authoritative Aftermath (survives combat-to-campaign transition for summary mirroring). */
    public synchronized CombatProtocol.Aftermath getLastBattleAftermath() {
        return lastBattleAftermath;
    }

    /** Returns the last authoritative Aftermath if it matches the given campaign enemy entityId (or when enemyId is unset). */
    public synchronized CombatProtocol.Aftermath getLastBattleAftermathForEnemy(String enemyId) {
        if (lastBattleAftermath == null) return null;
        if (enemyId == null || enemyId.isEmpty()) return lastBattleAftermath;
        if (lastBattleAftermath.enemyId == null || lastBattleAftermath.enemyId.isEmpty()) return lastBattleAftermath;
        return enemyId.equals(lastBattleAftermath.enemyId) ? lastBattleAftermath : null;
    }

    public synchronized void clearLastBattleAftermath() {
        lastBattleAftermath = null;
    }

    public synchronized boolean hasSyncedMap() {
        return syncedMapWidth > 100f && syncedMapHeight > 100f;
    }

    public synchronized float getSyncedMapWidth() { return syncedMapWidth; }
    public synchronized float getSyncedMapHeight() { return syncedMapHeight; }

    public synchronized List<CombatProtocol.ObjectiveState> getSyncedObjectives() {
        return new ArrayList<CombatProtocol.ObjectiveState>(syncedObjectives);
    }

    public synchronized boolean hasReceivedAuthorityShips() { return hasReceivedAuthorityShips; }

    public synchronized java.util.Set<String> getLatestAuthorityEnemyKeys() {
        return new java.util.LinkedHashSet<String>(latestAuthorityEnemyKeys);
    }

    public synchronized RosterShip findEnemyRosterShip(String key) {
        if (key == null || key.isEmpty()) return null;
        for (RosterShip r : enemyRoster) {
            if (r != null && key.equals(r.key)) return r;
        }
        return null;
    }

    public synchronized RosterShip findPartnerRosterShip(String key) {
        if (key == null || key.isEmpty()) return null;
        for (RosterShip r : partnerRoster) {
            if (r != null && key.equals(r.key)) return r;
        }
        return null;
    }

    public synchronized boolean hasVerifiedEnemyRoster() {
        return !enemyRoster.isEmpty();
    }

    public synchronized MultiplayerMessage getEndMessage() { return endMessage; }

    public synchronized List<String> drainDeploys() {
        List<String> out = new ArrayList<String>(partnerDeploys);
        partnerDeploys.clear();
        return out;
    }

    public synchronized List<String> drainNotes() {
        List<String> out = new ArrayList<String>(notes);
        notes.clear();
        return out;
    }

    /**
     * True once when this player should start the live battle on screen. Unlike watching the phase
     * change, this also works when the battle was agreed from a dialog click between two checks.
     */
    public synchronized boolean consumeLaunchRequested() {
        return takeLaunchRequest();
    }

    /** True once when this player should start the live battle on screen. */
    public synchronized boolean takeLaunchRequest() {
        boolean r = launchRequested;
        launchRequested = false;
        return r;
    }

    /** True if the partner is fighting a computer fleet here and we could join. */
    public synchronized boolean canJoinPartnerBattle(String myLocationId) {
        return phase == Phase.CAN_JOIN && (locationId.isEmpty() || myLocationId == null || locationId.equals(myLocationId));
    }

    private void note(String s) { if (s != null && !s.isEmpty()) notes.add(s); }

    // ------------------------------------------------------------------ shared combat attribution

    private final CombatAttribution attribution = new CombatAttribution();
    private final List<String> attributionNotices = new ArrayList<String>();
    private String attributionBattle = null;
    private String claimProcessingFrom = null;
    private String claimCompletedBy = null;
    private final Map<String, String> remotePilotedShips = new LinkedHashMap<String, String>();

    private void syncAttributionBattle() {
        if (battleId == null ? attributionBattle != null : !battleId.equals(attributionBattle)) {
            attribution.clear();
            attributionNotices.clear();
            remotePilotedShips.clear();
            attributionBattle = battleId;
        }
    }

    private void clearAttribution() {
        attribution.clear();
        attributionNotices.clear();
        remotePilotedShips.clear();
        attributionBattle = null;
        claimProcessingFrom = null;
        claimCompletedBy = null;
    }

    /** For tests: capture forensic log lines; null restores starsector.log. */
    public synchronized void setAttributionSinkForTests(CombatAttribution.Sink sink) {
        attribution.setSink(sink);
    }

    synchronized String attributionLocalPeer() { return myPeerIdResolved(); }

    /** Server-known name for a peer, or null if the peer cannot be identified. */
    synchronized String attributionName(String peerId) {
        if (peerId == null || peerId.isEmpty()) return null;
        MultiplayerSession session = null;
        try { session = MultiplayerSession.get(); } catch (RuntimeException e) { log.warn("Multiplayer: could not read session for combat attribution name", e); }
        if (session != null && session.isLinked()) {
            String me = session.localPeerId();
            if (peerId.equals(me) || ("local".equals(localPeerId) && peerId.equals(localPeerId))) {
                return nonNullName(session.myDisplayName());
            }
            if (session.isHostSide()) {
                MultiplayerSession.PeerConn peer = session.peers.get(peerId);
                return peer == null ? null : nonNullName(peer.displayName());
            }
            MultiplayerSession.RemotePeer peer = session.joinerRemotePeers.get(peerId);
            if (peer != null) return nonNullName(peer.name);
            if (MultiplayerSession.HOST_PEER_ID.equals(peerId)) return nonNullName(session.partnerDisplayName());
            return null;
        }
        // Offline controller tests and battles have no live session directory.
        Participant p = participants.get(peerId);
        if (p != null) return nonNullName(p.name);
        if (peerId.equals(localPeerId) || peerId.equals(myPeerIdResolved())) return nonNullName(localPlayerName);
        return null;
    }

    private static String nonNullName(String name) { return name == null ? "" : name; }

    private String attributionSlot(String slot) {
        return myPeerIdResolved() + "|" + slot;
    }

    /** Records an accepted action using only the trusted identity directory. */
    public synchronized CombatAttribution.Event attribute(CombatAttribution.Action action, String peerId,
                                                          String untrustedClientName, String detail, String slot) {
        return attribute(action, peerId, untrustedClientName, detail, slot, true);
    }

    synchronized CombatAttribution.Event attributeDistinct(CombatAttribution.Action action, String peerId,
                                                           String detail, String slot, String discriminator) {
        CombatAttribution.Event e;
        syncAttributionBattle();
        e = attribution.recordDistinct(action, battleId, battleEpoch, peerId, new CombatAttribution.Lookup() {
            @Override public String nameOf(String id) { return attributionName(id); }
        }, null, detail, attributionSlot(slot), discriminator);
        if (e != null) {
            if (attributionNotices.size() >= 64) attributionNotices.remove(0);
            attributionNotices.add(e.message);
        }
        return e;
    }

    synchronized CombatAttribution.Event attribute(CombatAttribution.Action action, String peerId,
                                                   String untrustedClientName, String detail, String slot,
                                                   boolean queueNotice) {
        syncAttributionBattle();
        CombatAttribution.Event e = attribution.record(action, battleId, battleEpoch, peerId,
                new CombatAttribution.Lookup() {
                    @Override public String nameOf(String id) { return attributionName(id); }
                }, untrustedClientName, detail, attributionSlot(slot));
        if (e != null && queueNotice) {
            if (attributionNotices.size() >= 64) attributionNotices.remove(0);
            attributionNotices.add(e.message);
        }
        return e;
    }

    synchronized void forgetAttribution(String slot) {
        attribution.forget(battleId, attributionSlot(slot));
    }

    public synchronized List<String> drainAttributionNotices() {
        syncAttributionBattle();
        List<String> out = new ArrayList<String>(attributionNotices);
        attributionNotices.clear();
        return out;
    }

    synchronized String attributionShipName(String key) {
        if (key == null || key.isEmpty()) return "";
        for (RosterShip r : partnerRoster) {
            if (r != null && key.equals(r.key) && r.name != null && !r.name.isEmpty()) return r.name;
        }
        for (List<RosterShip> roster : remoteRostersByPeer.values()) {
            for (RosterShip r : roster) {
                if (r != null && key.equals(r.key) && r.name != null && !r.name.isEmpty()) return r.name;
            }
        }
        return "";
    }

    synchronized void setClaimProcessingFrom(String peerId) { claimProcessingFrom = peerId; }

    synchronized MultiplayerMessage attributedClaimEnd(CombatProtocol.Aftermath af) {
        String claimant = claimCompletedBy == null ? myPeerIdResolved() : claimCompletedBy;
        String name = attributionName(claimant);
        return CombatProtocol.claimedEndMessage(battleId, myPeerIdResolved(), battleEpoch, af,
                claimant, name == null ? "" : name);
    }

    private void attributeRemoteDeployment(MultiplayerMessage m) {
        if (phase != Phase.IN_BATTLE || m.getBool("initial", false)) return;
        String from = CombatProtocol.authenticatedActor(m);
        if (from.isEmpty()) return;
        Participant sender = participants.get(from);
        if (sender == null || disconnectedPeers.contains(from)) return;
        List<RosterShip> ships = CombatProtocol.decodeRoster(m.get("ships", ""));
        String key = m.get("key", "");
        if (ships.isEmpty() && !key.isEmpty()) {
            RosterShip r = new RosterShip();
            r.key = key;
            ships = new ArrayList<RosterShip>();
            ships.add(r);
        }
        for (RosterShip ship : ships) {
            if (ship == null) continue;
            String k = ship.key == null || ship.key.isEmpty() ? key : ship.key;
            if (k.isEmpty()) continue;
            if (!isPvp() && (m.getInt("side", 0) != 0 || LiveCombatPlugin.isNonPeerShipKey(k))) continue;
            String name = ship.name == null || ship.name.isEmpty() ? ship.hull : ship.name;
            attribute(CombatAttribution.Action.REINFORCEMENT_DEPLOY, from, m.get("name", ""),
                    name == null ? "" : name, "deploy|" + from + "|" + k);
        }
    }

    /** Own-fleet and PvP battles replicate piloting through ship-state flags. */
    private void attributeRemotePiloting(String from, List<ShipState> states) {
        if (phase != Phase.IN_BATTLE || from == null || from.isEmpty() || !participants.containsKey(from)) return;
        try {
            MultiplayerSession s = MultiplayerSession.get();
            if (!isPvp() && s != null && s.isLinked() && (s.isHostSide() || RiderCombatParity.localIsRider())) return;
        } catch (RuntimeException e) { log.warn("Multiplayer: could not read session for remote piloting attribution", e); }
        String piloted = null;
        for (ShipState st : states) {
            if (st == null || st.key == null || !st.has(CombatProtocol.F_PLAYER)
                    || st.has(CombatProtocol.F_FIGHTER) || st.has(CombatProtocol.F_DESTROYED)) continue;
            String owner = LiveCombatPlugin.ownerPeerFromKey(st.key, this);
            if (!from.equals(owner)) continue;
            piloted = st.key;
            break;
        }
        if (piloted == null) return;
        String previous = remotePilotedShips.put(from, piloted);
        if (previous != null && !previous.equals(piloted)) {
            attributeDistinct(CombatAttribution.Action.SHIP_TRANSFER, from, attributionShipName(piloted),
                    "transfer|" + from, piloted);
        }
    }

    private String newId(long now) {
        counter++;
        return "b" + now + "_" + counter;
    }

    // ------------------------------------------------------------------ local actions

    /** We started fighting a computer fleet: tell the partner so they can join. */
    public synchronized boolean announceCoopBattle(String loc, String enemy, boolean linked, Sender out, long now) {
        return announceCoopBattle(loc, enemy, "", linked, out, now);
    }

    /** We started fighting a computer fleet (with exact enemy fleet ID for map visuals & dual Join Battle entry). */
    public synchronized boolean announceCoopBattle(String loc, String enemy, String enemyId,
                                                   boolean linked, Sender out, long now) {
        return announceCoopBattle(loc, enemy, enemyId, "", linked, out, now);
    }

    /** We started fighting a computer fleet or colony station (includes optional marketId for station-click join). */
    public synchronized boolean announceCoopBattle(String loc, String enemy, String enemyId, String marketId,
                                                   boolean linked, Sender out, long now) {
        if (!linked || phase != Phase.IDLE) return false;
        battleId = newId(now);
        kind = CombatProtocol.KIND_COOP;
        locationId = loc == null ? "" : loc;
        enemyName = enemy == null ? "" : enemy;
        enemyFleetId = enemyId == null ? "" : enemyId;
        enemyMarketId = marketId == null ? "" : marketId;
        enemyInLiveCombat = true;
        authority = true;
        localSide = 0;
        battleAuthorityPeerId = localPeerId;
        battleEpoch = 1L;
        localCombatSpeedVote = false;
        remoteCombatSpeedVotes.clear();
        participants.clear();
        participants.put(localPeerId, new Participant(localPeerId, localPlayerName, 0, 0, 0));
        recomputeDpBudgets(null);
        phase = Phase.HOSTING_COOP;
        phaseSinceMs = now;
        CrashForensicsRecorder.get().recordCombatPhase(phase.name(), battleId, participants.size(), "announce_coop");
        lastCoopReannounceMs = now;
        sendCoopInviteMessage(out, false);
        return true;
    }

    private void sendCoopInviteMessage(Sender out, boolean reannounce) {
        if (out == null || battleId == null) return;
        MultiplayerMessage inv = CombatProtocol.invite(battleId, kind, locationId, enemyName)
                .put("from", localPeerId).put("name", localPlayerName).put("live", 1);
        if (!enemyFleetId.isEmpty()) inv.put("eid", enemyFleetId);
        if (!enemyMarketId.isEmpty()) inv.put("mid", enemyMarketId);
        if (reannounce) inv.put("reannounce", 1);
        out.send(inv);
    }

    /** Partner chose "Join Partner's Battle". */
    public synchronized boolean requestJoin(Sender out, long now) {
        if (phase != Phase.CAN_JOIN) {
            log.info("Multiplayer: requestJoin ignored (phase=" + phase + ", battleId=" + battleId + ")");
            return false;
        }
        log.info("Multiplayer: requesting join for battle " + battleId + " as " + localPlayerName);
        return requestJoinAs(localPeerId, localPlayerName, 0, 0, out, now);
    }

    /** Challenge the partner to a player battle (Real Battle). */
    public synchronized boolean challengePvp(String loc, boolean linked, Sender out, long now) {
        return challengePvp(loc, false, linked, out, now);
    }

    /** Challenge the partner to a Real or Simulated PvP battle. */
    public synchronized boolean challengePvp(String loc, boolean simulated, boolean linked, Sender out, long now) {
        if (!linked || phase != Phase.IDLE || localSpectatorObserver) return false;
        try {
            if (MultiplayerSession.get().isLocalSpectator()) return false;
        } catch (RuntimeException e) {
            log.debug("Multiplayer: could not check local spectator mode during PvP challenge", e);
        }
        String riderCheckTarget = (pvpTargetPeerId == null || pvpTargetPeerId.isEmpty())
                ? PartnerTradeController.soleRemotePeerId() : pvpTargetPeerId;
        if (RiderInputGuards.isPvpBlocked(riderCheckTarget)) {
            RiderInputGuards.logPvpBlocked("challenge", riderCheckTarget);
            note(RiderInputGuards.PVP_BLOCKED_MESSAGE);
            return false;
        }
        battleId = newId(now);
        kind = simulated ? CombatProtocol.KIND_PVP_SIM : CombatProtocol.KIND_PVP;
        locationId = loc == null ? "" : loc;
        enemyName = "";
        enemyFleetId = "";
        localCombatSpeedVote = false;
        remoteCombatSpeedVotes.clear();
        authority = true;
        localSide = 0;
        battleAuthorityPeerId = localPeerId;
        battleEpoch = 1L;
        participants.clear();
        participants.put(localPeerId, new Participant(localPeerId, localPlayerName, 0, 0, 0));
        recomputeDpBudgets(null);
        phase = Phase.PVP_SENT;
        phaseSinceMs = now;
        if (pvpTargetPeerId == null || pvpTargetPeerId.isEmpty()) pvpTargetPeerId = PartnerTradeController.soleRemotePeerId();
        log.info("Multiplayer: combat challenge | battleId=" + battleId
                + " mode=" + (simulated ? "pvp_sim" : "pvp")
                + " opponentPeer=" + (pvpTargetPeerId == null || pvpTargetPeerId.isEmpty() ? "-" : pvpTargetPeerId));
        out.send(addressTo(CombatProtocol.invite(battleId, kind, locationId, "").put("from", localPeerId).put("name", localPlayerName), pvpTargetPeerId));
        note((simulated ? "Simulated PvP Battle" : "Real PvP Battle") + " challenge sent. Waiting for an answer.");
        return true;
    }

    /** Accept the partner's player battle challenge. */
    public synchronized boolean acceptPvp(Sender out, long now) {
        if (phase != Phase.PVP_RECEIVED) return false;
        localSide = 1;
        String opp = pvpOtherPeer();
        if (RiderInputGuards.isPvpBlocked(opp)) {
            RiderInputGuards.logPvpBlocked("accept", opp);
            out.send(addressTo(CombatProtocol.msg(CombatProtocol.CB_DECLINE, battleId), opp));
            reset(RiderInputGuards.PVP_BLOCKED_MESSAGE);
            return false;
        }
        log.info("Multiplayer: combat accept | battleId=" + battleId
                + " mode=" + (isSimulatedPvp() ? "pvp_sim" : "pvp")
                + " opponentPeer=" + (opp == null || opp.isEmpty() ? "-" : opp));
        out.send(addressTo(CombatProtocol.msg(CombatProtocol.CB_JOIN, battleId).put("from", localPeerId).put("name", localPlayerName).put("side", 1), opp));
        startBattle(now);
        return true;
    }

    /** Decline the partner's challenge, or take back our own challenge. */
    public synchronized void declinePvp(Sender out) {
        if (phase == Phase.PVP_RECEIVED) {
            out.send(addressTo(CombatProtocol.msg(CombatProtocol.CB_DECLINE, battleId), pvpOtherPeer()));
            reset("You declined the challenge.");
        } else if (phase == Phase.PVP_SENT) {
            out.send(addressTo(CombatProtocol.msg(CombatProtocol.CB_DECLINE, battleId), pvpOtherPeer()));
            reset("Challenge cancelled.");
        }
    }

    private void startBattle(long now) {
        clearAttribution();
        phase = Phase.IN_BATTLE;
        phaseSinceMs = now;
        CrashForensicsRecorder.get().recordCombatPhase(phase.name(), battleId, participants.size(), "start_battle");
        battleEnteredMs = now;
        lastShipsMsByPeer.clear();
        partnerLeft = false;
        concededBy = null;
        launchRequested = true;
    }

    // ------------------------------------------------------------------ incoming messages

    public synchronized void handle(MultiplayerMessage m, Sender out, long now) {
        if (m == null || !CombatProtocol.isCombatMessage(m.type)) return;
        String type = m.type;
        // 1.1.0 security: Read-only Spectators have ZERO combat authority (claims, deploys, orders, damage, PvP).
        String wirePeer = m.get("peer", "").trim();
        String wireFrom = m.get("from", "").trim();
        if (isSpectatorPeer(wirePeer) || isSpectatorPeer(wireFrom)) {
            log.warn("Multiplayer [SECURITY]: rejected combat packet " + type + " from read-only Spectator peer="
                    + (!wirePeer.isEmpty() ? wirePeer : wireFrom));
            return;
        }
        String id = m.get("id", "");
        if (CombatPauseController.MSG_TIME.equals(type)) {
            CombatPauseController.get().onRemote(m);
            return;
        }
        if (RiderCombatParity.isParityMessage(type)) {
            RiderCombatParity.get().onMessage(m);
            return;
        }
        if (CombatProtocol.isClaimMessage(type)) {
            handleClaimMessage(m, out);
            return;
        }
        if (CombatProtocol.CB_INVITE.equals(type)) {
            String k = m.get("kind", CombatProtocol.KIND_COOP);
            boolean incomingPvp = CombatProtocol.isPvpKind(k);
            String inviteTo = m.get("to", "").trim();
            String inviteFrom = m.get("from", "").trim();
            // A PvP challenge addressed to another player is not ours.
            if (incomingPvp && addressedToSomeoneElse(m)) return;
            // Never re-open a co-op invite for a battle this client already finished or left.
            if (!incomingPvp && recentlyFinishedBattleIds.contains(id)) {
                return;
            }
            // Refresh an already-open co-op invite when the Host re-advertises the live battle.
            if (!incomingPvp && phase == Phase.CAN_JOIN && id.equals(battleId)) {
                phaseSinceMs = now;
                enemyInLiveCombat = m.getInt("live", 1) != 0;
                String mid = m.get("mid", "");
                if (!mid.isEmpty()) enemyMarketId = mid;
                String eid = m.get("eid", "");
                if (!eid.isEmpty()) enemyFleetId = eid;
                return;
            }
            // A newer co-op battle invite supersedes a stale CAN_JOIN or JOIN_REQUESTED for an older battle.
            if (!incomingPvp && (phase == Phase.CAN_JOIN || phase == Phase.JOIN_REQUESTED) && !id.equals(battleId)) {
                recordFinishedBattle(battleId);
                reset("");
            }
            // If the Host started a brand-new co-op battle while a Ride-Along/Spectator client is still
            // inside an older battle, end the old battle immediately so Riders are never stranded behind.
            if (!incomingPvp && phase == Phase.IN_BATTLE && battleId != null && !id.equals(battleId)
                    && (localRiderMode || localSpectatorObserver)
                    && (MultiplayerSession.HOST_PEER_ID.equals(inviteFrom)
                        || (!inviteFrom.isEmpty() && inviteFrom.equals(inviterPeerId)))) {
                log.info("Multiplayer: combat rider_battle_end | battleId=" + battleId
                        + " reason=host_new_battle newBattleId=" + id);
                recordFinishedBattle(battleId);
                pendingSupersedingInvite = m;
                endMessage = m;
                phase = Phase.ENDED;
                phaseSinceMs = now;
                return;
            }
            if (phase != Phase.IDLE || (incomingPvp && localBusyForPvp)) {
                // Already busy: refuse a join-type invite quietly, reply "busy" to a PvP challenge.
                if (incomingPvp) {
                    log.info("Multiplayer: refusing PvP challenge " + id + " (busy: phase=" + phase + ", localBusy=" + localBusyForPvp + ")");
                    // Busy with someone else's challenge or battle: never answer a challenge meant for another player.
                    out.send(addressTo(CombatProtocol.msg(CombatProtocol.CB_DECLINE, id).put("reason", "busy"), inviteFrom));
                }
                return;
            }
            battleId = id;
            kind = CombatProtocol.KIND_PVP_SIM.equals(k) ? CombatProtocol.KIND_PVP_SIM
                    : (CombatProtocol.KIND_PVP.equals(k) ? CombatProtocol.KIND_PVP : CombatProtocol.KIND_COOP);
            locationId = m.get("loc", "");
            enemyName = m.get("enemy", "");
            enemyFleetId = m.get("eid", "");
            enemyMarketId = m.get("mid", "");
            enemyInLiveCombat = !incomingPvp && m.getInt("live", 1) != 0;
            authority = false;
            phaseSinceMs = now;
            inviterPeerId = m.get("from", "");
            inviterName = m.get("name", "");
            if (!inviterPeerId.isEmpty()) {
                participants.put(inviterPeerId, new Participant(inviterPeerId,
                        inviterName.isEmpty() ? inviterPeerId : inviterName, 0, 0, 0));
            }
            if (isPvp() && RiderInputGuards.isPvpBlocked(inviterPeerId)) {
                RiderInputGuards.logPvpBlocked("incoming challenge", inviterPeerId);
                out.send(addressTo(CombatProtocol.msg(CombatProtocol.CB_DECLINE, id).put("reason", "riders"), inviterPeerId));
                reset(RiderInputGuards.PVP_BLOCKED_MESSAGE);
                return;
            }
            if (isPvp()) {
                phase = Phase.PVP_RECEIVED;
            CrashForensicsRecorder.get().recordCombatPhase(phase.name(), battleId, participants.size(), "pvp_invite");
                String challenger = m.get("name", "");
                if (challenger.isEmpty()) challenger = peerName(inviterPeerId);
                note(challenger + " challenged you to a " + (isSimulatedPvp() ? "Simulated PvP Battle" : "Real PvP Battle")
                        + ". Click their fleet to accept or decline.");
            } else {
                phase = Phase.CAN_JOIN;
            CrashForensicsRecorder.get().recordCombatPhase(phase.name(), battleId, participants.size(), "coop_invite");
                if (!id.equals(lastNotifiedCoopBattleId)) {
                    lastNotifiedCoopBattleId = id;
                    String fighter = m.get("name", "");
                    if (fighter.isEmpty()) fighter = peerName(inviterPeerId);
                    note(fighter + " is fighting " + (enemyName.isEmpty() ? "a fleet" : enemyName)
                            + ". Click their fleet or the enemy fleet to join the battle.");
                }
            }
            return;
        }
        String senderPeer = m.get("from", "").trim();
        boolean senderIsHost = MultiplayerSession.HOST_PEER_ID.equals(senderPeer);
        if (!SessionAuthorityPolicy.canSendCombatMessage(
                type, senderPeer, battleAuthorityPeerId, inviterPeerId, senderIsHost, m.getBool("claimedVictory", false))) {
            log.warn("Multiplayer: rejected unauthorized combat message " + type + " from " + senderPeer
                    + " (authority=" + battleAuthorityPeerId + ")");
            return;
        }
        if (CombatProtocol.CB_END.equals(type) && m.getBool("claimedVictory", false)) {
            if (battleId == null || !battleId.equals(id) || isPvp() || !senderPeer.equals(claimAuthority())
                    || m.getLong("ep", -1L) != battleEpoch) return;
            if (phase == Phase.ENDED && endMessage != null) return;
        }
        if (!id.isEmpty() && CombatProtocol.CB_LEAVE.equals(type) && "over".equals(m.get("why", ""))
                && SessionAuthorityPolicy.canMarkBattleFinishedOnLeave(senderPeer, battleAuthorityPeerId, inviterPeerId, senderIsHost)) {
            recordFinishedBattle(id);
        }
        if (battleId == null || !battleId.equals(id)) return;
        // PvP replies from a player who is not part of this challenge never cancel it.
        if (isPvp() && (phase == Phase.PVP_SENT || phase == Phase.PVP_RECEIVED)
                && (CombatProtocol.CB_DECLINE.equals(type) || CombatProtocol.CB_JOIN.equals(type))) {
            String replyFrom = m.get("from", "").trim();
            if (replyFrom.isEmpty()) replyFrom = m.get("peer", "").trim();
            String other = phase == Phase.PVP_SENT ? getPvpTargetPeerId() : (inviterPeerId == null ? "" : inviterPeerId);
            if (!other.isEmpty() && !replyFrom.isEmpty() && !replyFrom.equals(other) && !"partner".equals(replyFrom)) return;
            String replyTo = m.get("to", "").trim();
            if (addressedToSomeoneElse(m)) return;
        }
        if (CombatProtocol.CB_JOIN.equals(type)) {
            String joinPeer = m.get("from", "partner_" + (participants.size() + 1));
            String joinName = m.get("name", "Partner");
            int joinSide = isPvp() ? m.getInt("side", 1) : 0;
            int joinDemand = m.getInt("dp", 0);
            if (phase == Phase.HOSTING_COOP || (phase == Phase.IN_BATTLE && authority)) {
                boolean rejoin = participants.containsKey(joinPeer);
                addOrUpdateParticipant(joinPeer, joinName, joinSide, joinDemand);
                log.info("Multiplayer: accepted " + (rejoin ? "rejoin" : "join") + " from " + joinName + " (" + joinPeer + ") for battle " + battleId);
                out.send(CombatProtocol.msg(CombatProtocol.CB_JOIN_OK, battleId).put("to", joinPeer));
                if (phase == Phase.HOSTING_COOP) {
                    startBattle(now);
                    launchRequested = false; // we are already in our battle
                }
                enemyRosterResendNeeded = true;
                mapResendNeeded = true;
                recomputeDpBudgets(out);
                broadcastParticipants(out);
                note(joinName + " joined the battle.");
            } else if (phase == Phase.PVP_SENT) {
                addOrUpdateParticipant(joinPeer, joinName, joinSide, joinDemand);
                startBattle(now);
                recomputeDpBudgets(out);
                broadcastParticipants(out);
                note(joinName + " accepted the challenge.");
            }
        } else if (CombatProtocol.CB_PARTICIPANTS.equals(type)) {
            long ep = m.getLong("ep", 0L);
            if (ep >= battleEpoch) {
                String previousAuth = battleAuthorityPeerId;
                long previousEpoch = battleEpoch;
                battleEpoch = ep;
                String auth = m.get("auth", "");
                if (ep > previousEpoch || (!auth.isEmpty() && !previousAuth.isEmpty() && !auth.equals(previousAuth))) {
                    claimAuthorityChanged();
                }
                if (!auth.isEmpty()) {
                    battleAuthorityPeerId = auth;
                    if (!"local".equals(localPeerId)) authority = localPeerId.equals(auth);
                }
                List<Participant> list = CombatProtocol.decodeParticipants(m.get("p", ""));
                if (!list.isEmpty()) {
                    participants.clear();
                    for (Participant p : list) {
                        participants.put(p.peerId, p);
                        if (localPeerId.equals(p.peerId)) localSide = p.side;
                        if (p.dpBudget > 0) dpBudgets.put(p.peerId, Integer.valueOf(p.dpBudget));
                        if (!p.isFighting() && p.peerId != null && !p.peerId.isEmpty() && !p.peerId.equals(localPeerId)) {
                            disconnectedPeers.add(p.peerId);
                        } else if (p.isFighting() && p.peerId != null) {
                            disconnectedPeers.remove(p.peerId);
                        }
                    }
                }
            }
        } else if (CombatProtocol.CB_AUTH_HANDOFF.equals(type)) {
            long ep = m.getLong("ep", 0L);
            if (ep > battleEpoch) {
                battleEpoch = ep;
                claimAuthorityChanged();
                String newAuth = m.get("auth", "");
                if (!newAuth.isEmpty()) {
                    battleAuthorityPeerId = newAuth;
                    authority = localPeerId.equals(newAuth);
                    Participant np = participants.get(newAuth);
                    String label = np != null && !np.name.isEmpty() ? np.name : newAuth;
                    note("Battle command passed to " + label + ".");
                }
            }
        } else if (CombatProtocol.CB_DP_BUDGET.equals(type)) {
            Map<String, Integer> alloc = CombatProtocol.decodeDpBudgets(m.get("alloc", ""));
            for (Map.Entry<String, Integer> e : alloc.entrySet()) {
                dpBudgets.put(e.getKey(), e.getValue());
                Participant p = participants.get(e.getKey());
                if (p != null) p.dpBudget = e.getValue().intValue();
            }
        } else if (CombatProtocol.CB_JOIN_OK.equals(type)) {
            if (phase == Phase.JOIN_REQUESTED) {
                startBattle(now);
            }
        } else if (CombatProtocol.CB_JOIN_NO.equals(type)) {
            log.info("Multiplayer: join refused for battle " + battleId + " (phase=" + phase + ")");
            if (phase == Phase.JOIN_REQUESTED) reset("Your partner could not let you join the battle.");
        } else if (CombatProtocol.CB_DECLINE.equals(type)) {
            String fromPeer = m.get("peer", m.get("from", ""));
            String who = peerName(fromPeer.isEmpty() ? inviterPeerId : fromPeer);
            String reason = m.get("reason", "");
            if (phase == Phase.PVP_SENT) {
                if ("busy".equals(reason)) reset(who + " is currently busy.");
                else if ("riders".equals(reason)) reset(RiderInputGuards.PVP_BLOCKED_MESSAGE);
                else reset(who + " declined the challenge.");
            } else if (phase == Phase.PVP_RECEIVED) {
                reset(who + " withdrew the challenge.");
            }
        } else if (CombatProtocol.CB_ROSTER.equals(type)) {
            String fromPeer = m.get("from", "partner");
            List<RosterShip> prev = remoteRostersByPeer.get(fromPeer);
            List<RosterShip> decoded = CombatProtocol.decodeRoster(m.get("ships", ""));
            remoteRostersByPeer.put(fromPeer, decoded);
            rebuildFlatPartnerRoster();
            if (prev == null || prev.size() != decoded.size()) {
                log.info("Multiplayer: combat roster_recv | battleId=" + battleId
                        + " from=" + fromPeer + " ships=" + decoded.size());
            }
        } else if (CombatProtocol.CB_ENEMY.equals(type)) {
            enemyRoster.clear();
            enemyRoster.addAll(CombatProtocol.decodeRoster(m.get("ships", "")));
        } else if (CombatProtocol.CB_MAP.equals(type)) {
            float mw = m.getFloat("mw", 0f);
            float mh = m.getFloat("mh", 0f);
            if (mw > 100f && mh > 100f) {
                syncedMapWidth = mw;
                syncedMapHeight = mh;
            }
            String rawObj = m.get("obj", "");
            syncedObjectives.clear();
            if (rawObj != null && !rawObj.isEmpty()) {
                syncedObjectives.addAll(CombatProtocol.decodeObjectives(rawObj));
            }
        } else if (CombatProtocol.CB_SHIPS.equals(type)) {
            String fromPeer = m.get("from", "");
            lastShipsMsByPeer.put(fromPeer.isEmpty() ? "_peer" : fromPeer, Long.valueOf(now));
            if (!fromPeer.isEmpty()) {
                if (!m.get("dpUsed", "").isEmpty()) {
                    Participant senderPart = participants.get(fromPeer);
                    if (senderPart != null) senderPart.dpUsed = Math.max(0, m.getInt("dpUsed", senderPart.dpUsed));
                }
                if (!m.get("ff", "").isEmpty()) {
                    recordRemoteCombatSpeedVote(fromPeer, m.getBool("ff", false));
                }
            }
            List<ShipState> decoded = CombatProtocol.decodeShips(m.get("s", ""));
            syncAttributionBattle();
            attributeRemotePiloting(fromPeer, decoded);
            long senderT = m.getLong("t", 0L);
            shipsUpdateSerial++;
            boolean fromAuth = isAuthorityShipPacket(authority, fromPeer, battleAuthorityPeerId);
            int chunkIndex = m.getInt("ci", 0);
            if (fromAuth && !decoded.isEmpty()) {
                hasReceivedAuthorityShips = true;
                if (chunkIndex <= 0) {
                    latestAuthorityEnemyKeys.clear();
                }
            }
            java.util.Collection<String> knownIds = participants.keySet();
            for (ShipState s : decoded) {
                if (s == null || s.key == null || s.key.isEmpty()) continue;
                String effPilot = RiderCombatParity.get().effectivePilotOf(s.key);
                if (!SessionAuthorityPolicy.canSenderMutateCombatShip(
                        fromPeer, battleAuthorityPeerId, inviterPeerId, s.key, s.side, effPilot, knownIds)) {
                    continue;
                }
                if (s.has(CombatProtocol.F_DESTROYED) || (!s.has(CombatProtocol.F_ALIVE) && !s.has(CombatProtocol.F_DISABLED))) {
                    // Carrier fighters can land and relaunch with the same ShipAPI key, so only permanently tombstone non-fighters.
                    if (!s.has(CombatProtocol.F_FIGHTER)) {
                        destroyedRemoteKeys.add(s.key);
                    }
                    partnerShips.put(s.key, s);
                    partnerShipRecvMs.put(s.key, Long.valueOf(now));
                    continue;
                }
                if (destroyedRemoteKeys.contains(s.key)) {
                    // Never let a stale out-of-order packet revive an already-destroyed ship.
                    continue;
                }
                partnerShips.put(s.key, s);
                partnerShipSenderT.put(s.key, Long.valueOf(senderT));
                partnerShipSender.put(s.key, fromPeer);
                partnerShipRecvMs.put(s.key, Long.valueOf(now));
                if (fromAuth && s.side == 1 && s.has(CombatProtocol.F_ALIVE) && !s.has(CombatProtocol.F_DESTROYED)) {
                    latestAuthorityEnemyKeys.add(s.key);
                }
            }
        } else if (CombatProtocol.CB_DEPLOY.equals(type)) {
            String key = m.get("key", "");
            String deployFrom = m.get("from", "").trim();
            int dpCost = m.getInt("dp", 0);
            int deploySide = isPvp() ? m.getInt("side", 0) : 0;
            if (!key.isEmpty()) {
                if (destroyedRemoteKeys.contains(key) || deployedShipKeys.contains(key)) {
                    return;
                }
                if (dpCost > 0 && !tryReserveDeployment(deployFrom, key, dpCost, deploySide)) {
                    return;
                }
                deployedShipKeys.add(key);
                partnerDeploys.add(key);
            }
            String raw = m.get("ships", "");
            if (raw != null && !raw.isEmpty()) {
                for (RosterShip rs : CombatProtocol.decodeRoster(raw)) {
                    if (rs == null || rs.key == null || rs.key.isEmpty()) continue;
                    if (destroyedRemoteKeys.contains(rs.key)) continue;
                    partnerDeployShips.add(rs);
                }
            }
            attributeRemoteDeployment(m);
        } else if (CombatProtocol.CB_END.equals(type)) {
            if (m.getBool("claimedVictory", false)) {
                String from = m.get("from", "");
                if (isPvp() || !from.equals(claimAuthority()) || m.getLong("ep", -1L) != battleEpoch) return;
                if (phase == Phase.ENDED && endMessage != null) return;
            }
            recordFinishedBattle(id);
            endMessage = m;
            pendingAftermath = CombatProtocol.decodeAftermath(m);
            lastBattleAftermath = pendingAftermath;
            phase = Phase.ENDED;
            phaseSinceMs = now;
            if (m.getBool("claimedVictory", false)) {
                String claimant = CombatProtocol.claimantActor(m);
                if (participants.containsKey(claimant)) {
                    attribute(CombatAttribution.Action.CLAIM_VICTORY, claimant, m.get("claimantName", ""),
                            "", "claim");
                }
            }
        } else if (CombatProtocol.CB_CONCEDE.equals(type)) {
            String fromPeer = CombatProtocol.authenticatedActor(m);
            if (fromPeer.isEmpty()) {
                try {
                    if (!MultiplayerSession.get().isLinked()) fromPeer = pvpOtherPeer();
                } catch (RuntimeException e) { log.warn("Multiplayer: could not read session link state for concede message", e); }
            }
            if (fromPeer == null) fromPeer = "";
            String known = participants.containsKey(fromPeer) ? attributionName(fromPeer) : null;
            String who = known == null ? "" : CombatAttribution.sanitize(known, CombatAttribution.MAX_NAME_LENGTH);
            if (who.isEmpty()) who = "Opponent";
            boolean duplicateConcede = phase != Phase.IN_BATTLE && known != null;
            if (phase == Phase.IN_BATTLE && known != null) {
                attribute(CombatAttribution.Action.CONCEDE, fromPeer, m.get("who", ""), "",
                        "concede|" + fromPeer, false);
            }
            if (participants.size() > 2 && !fromPeer.isEmpty()) {
                handleParticipantDeparture(fromPeer, who, true, out, now);
            } else {
                concededBy = who;
                phase = Phase.ENDED;
                phaseSinceMs = now;
                if (!duplicateConcede) {
                    note(CombatAttribution.format(CombatAttribution.Action.CONCEDE, concededBy, ""));
                }
            }
        } else if (CombatProtocol.CB_LEAVE.equals(type)) {
            String fromPeer = m.get("from", "").trim();
            boolean overAuthorized = "over".equals(m.get("why", ""))
                    && SessionAuthorityPolicy.canMarkBattleFinishedOnLeave(
                            fromPeer, battleAuthorityPeerId, inviterPeerId,
                            MultiplayerSession.HOST_PEER_ID.equals(fromPeer));
            if (overAuthorized && !id.isEmpty()) {
                recordFinishedBattle(id);
            }
            if (phase == Phase.IN_BATTLE) {
                if (shouldEndLocalBattleOnHostLeave(overAuthorized, localRiderMode, localSpectatorObserver)) {
                    log.info("Multiplayer: combat rider_battle_end | battleId=" + id + " reason=host_leave_over");
                    recordFinishedBattle(id);
                    endMessage = m;
                    phase = Phase.ENDED;
                    phaseSinceMs = now;
                    if (localSpectatorObserver) {
                        note("The Host's battle has ended.");
                    }
                } else if (participants.size() > 2 && !fromPeer.isEmpty()) {
                    if (!participants.containsKey(fromPeer) || disconnectedPeers.contains(fromPeer)) return;
                    handleParticipantDeparture(fromPeer, m.get("name", "A player"), false, out, now);
                } else {
                    if (!fromPeer.isEmpty() && !participants.isEmpty() && !participants.containsKey(fromPeer)) return;
                    if (localSpectatorObserver) {
                        partnerLeft = true;
                        note("The Host left the battle.");
                    } else {
                        partnerLeft = true;
                        note("Your partner left the battle. Your ships are back under your command.");
                    }
                }
            } else if (phase == Phase.HOSTING_COOP || phase == Phase.CAN_JOIN || phase == Phase.JOIN_REQUESTED) {
                if ((id.isEmpty() || id.equals(battleId)) && overAuthorized) {
                    recordFinishedBattle(battleId);
                    reset("");
                }
            }
        }
    }

    // ------------------------------------------------------------------ shared Claim Victory (co-op)

    private boolean claimAvailable = false;
    private boolean claimEnemyTaskRetreat = false;
    private long claimReceivedSeq = -1L;
    private long claimReceivedEpoch = -1L;
    private long claimRequestSeq = 0L;
    private boolean claimPending = false;
    private String claimAcceptedFrom = null;
    private boolean claimAccepted = false;
    private boolean claimRejectedNotice = false;

    private void clearClaimState() {
        clearRetreatRequests();
        receivedCommandState = null;
        claimAvailable = false;
        claimEnemyTaskRetreat = false;
        claimReceivedSeq = -1L;
        claimReceivedEpoch = -1L;
        claimRequestSeq = 0L;
        claimPending = false;
        claimAcceptedFrom = null;
        claimAccepted = false;
        claimRejectedNotice = false;
    }

    private String claimAuthority() {
        return battleAuthorityPeerId != null && !battleAuthorityPeerId.isEmpty()
                ? battleAuthorityPeerId : (inviterPeerId == null ? "" : inviterPeerId);
    }

    private static boolean strictBool(String v) { return "0".equals(v) || "1".equals(v); }

    private void handleClaimMessage(MultiplayerMessage m, Sender out) {
        if (isPvp() || phase != Phase.IN_BATTLE || battleId == null || !battleId.equals(m.get("id", ""))) return;
        String from = m.get("from", "");
        long ep = m.getLong("ep", -1L);
        long seq = m.getLong("seq", -1L);
        if (from.isEmpty() || from.length() > 128 || ep < 0L || (seq < 0L && !CombatProtocol.CB_CLAIM_NO.equals(m.type))) return;

        if (CombatProtocol.CB_CLAIM_STATE.equals(m.type)) {
            if (authority || localSide != 0 || !from.equals(claimAuthority())) return;
            if (battleEpoch == 0L && from.equals(inviterPeerId) && ep > 0L) {
                battleEpoch = ep;
                battleAuthorityPeerId = from;
            }
            if (ep != battleEpoch) return;
            if (!strictBool(m.get("enemyInFullRetreat")) || !strictBool(m.get("enemyTaskRetreat"))
                    || !strictBool(m.get("enemyReserves"))) return;
            if (claimReceivedEpoch == ep && seq <= claimReceivedSeq) return;
            claimReceivedEpoch = ep;
            claimReceivedSeq = seq;
            claimAvailable = "1".equals(m.get("enemyInFullRetreat"));
            claimEnemyTaskRetreat = "1".equals(m.get("enemyTaskRetreat"));
            receivedCommandState = CombatProtocol.mergeCommandState(receivedCommandState,
                    CombatProtocol.decodeCommandState(m));
        } else if (CombatProtocol.CB_RETREAT_REQ.equals(m.type)) {
            if (!authority || ep != battleEpoch || seq <= 0L || !isActiveCoopParticipant(from)) return;
            String to = m.get("to", "");
            if (!to.isEmpty() && !to.equals(myPeerIdResolved())) return;
            Long previous = retreatRequestSeqByPeer.get(from);
            if (previous != null && seq <= previous.longValue()) return;
            retreatRequestSeqByPeer.put(from, Long.valueOf(seq));
            // Only the authenticated sender is retained; client-supplied identity or name fields are ignored.
            retreatRequests.remove(from);
            retreatRequests.put(from, Long.valueOf(seq));
        } else if (CombatProtocol.CB_RETREAT_NO.equals(m.type)) {
            if (authority || localSide != 0 || ep != battleEpoch || !from.equals(claimAuthority())) return;
            if (!myPeerIdResolved().equals(m.get("to", ""))) return;
            retreatRejectedSeq = Math.max(retreatRejectedSeq, seq);
        } else if (CombatProtocol.CB_CLAIM_REQ.equals(m.type)) {
            if (!authority || ep != battleEpoch) return;
            Participant p = participants.get(from);
            if (p == null || p.side != 0 || !p.isFighting() || disconnectedPeers.contains(from)) return;
            if (claimAccepted) return;
            if (!claimAvailable) {
                if (out != null) out.send(CombatProtocol.msg(CombatProtocol.CB_CLAIM_NO, battleId)
                        .put("from", myPeerIdResolved()).put("ep", battleEpoch).put("seq", seq).put("to", from));
                return;
            }
            claimAccepted = true;
            claimAcceptedFrom = from;
        } else if (CombatProtocol.CB_CLAIM_NO.equals(m.type)) {
            if (authority || ep != battleEpoch || !from.equals(claimAuthority())) return;
            if (!myPeerIdResolved().equals(m.get("to", ""))) return;
            if (claimPending) {
                claimPending = false;
                claimRejectedNotice = true;
            }
        }
    }

    synchronized void setAuthorityClaimState(boolean available, boolean enemyTaskRetreat) {
        if (!authority || isPvp()) return;
        claimAvailable = available;
        claimEnemyTaskRetreat = enemyTaskRetreat;
    }

    public synchronized boolean isClaimVictoryAvailable() {
        return !isPvp() && phase == Phase.IN_BATTLE && claimAvailable;
    }

    synchronized boolean isClaimEnemyTaskRetreat() { return claimEnemyTaskRetreat; }

    public synchronized boolean requestClaimVictory(Sender out) {
        if (authority || isPvp() || localSide != 0 || phase != Phase.IN_BATTLE || battleId == null || out == null) return false;
        if (localSpectatorObserver) return false;
        if (claimPending) return false;
        claimPending = true;
        claimRequestSeq++;
        sendClaimRequest(out);
        return true;
    }

    private void sendClaimRequest(Sender out) {
        MultiplayerMessage m = CombatProtocol.msg(CombatProtocol.CB_CLAIM_REQ, battleId)
                .put("from", myPeerIdResolved()).put("ep", battleEpoch).put("seq", claimRequestSeq);
        out.send(addressTo(m, claimAuthority()));
    }

    synchronized void resendPendingClaim(Sender out) {
        if (claimPending && !authority && !isPvp() && phase == Phase.IN_BATTLE && out != null) sendClaimRequest(out);
    }

    public synchronized boolean isClaimPending() { return claimPending; }

    synchronized boolean consumeClaimRejected() {
        boolean r = claimRejectedNotice;
        claimRejectedNotice = false;
        return r;
    }

    synchronized boolean hasPendingClaimRequest() { return claimAcceptedFrom != null; }

    public synchronized String takeClaimRequest() {
        String r = claimAcceptedFrom;
        claimAcceptedFrom = null;
        if (r != null) claimProcessingFrom = r;
        return r;
    }

    synchronized void rejectAcceptedClaim(String from, Sender out) {
        claimProcessingFrom = null;
        claimAccepted = false;
        claimAcceptedFrom = null;
        if (out != null && from != null) {
            out.send(CombatProtocol.msg(CombatProtocol.CB_CLAIM_NO, battleId)
                    .put("from", myPeerIdResolved()).put("ep", battleEpoch).put("seq", 0L).put("to", from));
        }
    }

    /** Marks the authority's single claimed-victory ending. Returns false if this battle already sent its end. */
    synchronized boolean markAuthorityClaimEnded() {
        if (!authority || isPvp() || claimEndSent) return false;
        claimAccepted = true;
        claimEndSent = true;
        claimAvailable = false;
        claimCompletedBy = claimProcessingFrom != null ? claimProcessingFrom : myPeerIdResolved();
        claimProcessingFrom = null;
        attribute(CombatAttribution.Action.CLAIM_VICTORY, claimCompletedBy, null, "", "claim");
        return true;
    }
    private boolean claimEndSent = false;
    private CombatProtocol.CommandState receivedCommandState = null;

    synchronized CombatProtocol.CommandState getReceivedCommandState() {
        if (authority || isPvp() || localSide != 0 || phase != Phase.IN_BATTLE) return null;
        return receivedCommandState;
    }

    synchronized String claimLocalPeer() { return myPeerIdResolved(); }

    private final Map<String, Long> retreatRequests = new LinkedHashMap<String, Long>();
    private final Map<String, Long> retreatRequestSeqByPeer = new LinkedHashMap<String, Long>();
    private long retreatRejectedSeq = 0L;

    synchronized boolean isActiveCoopParticipant(String peerId) {
        if (isPvp() || phase != Phase.IN_BATTLE || peerId == null || peerId.isEmpty()) return false;
        Participant p = participants.get(peerId);
        return p != null && p.side == 0 && p.isFighting() && !disconnectedPeers.contains(peerId);
    }

    synchronized Map<String, Long> takeRetreatRequests() {
        Map<String, Long> result = new LinkedHashMap<String, Long>(retreatRequests);
        retreatRequests.clear();
        return result;
    }

    synchronized long getRetreatRejectedSeq() { return retreatRejectedSeq; }

    synchronized String retreatAuthority() { return claimAuthority(); }

    /** Resolves a display name from the session or the battle roster, never from a retreat request. */
    synchronized String retreatPlayerName(String peerId) {
        String known = attributionName(peerId);
        if (known != null) {
            String clean = CombatAttribution.sanitize(known, CombatAttribution.MAX_NAME_LENGTH);
            return clean.isEmpty() ? "A player" : clean;
        }
        try {
            if (MultiplayerSession.get().isLinked()) return "A player";
        } catch (RuntimeException e) { log.warn("Multiplayer: could not read session link state for fallback attribution name", e); }
        Participant p = participants.get(peerId);
        String fallback = p != null && p.name != null && !p.name.trim().isEmpty() ? p.name : peerId;
        try {
            MultiplayerSession session = MultiplayerSession.get();
            if (session != null && session.isLinked()) {
                String name = session.displayNameForPeer(peerId);
                if (name != null && !name.trim().isEmpty() && !"Player".equals(name)) fallback = name;
            }
        } catch (RuntimeException e) {
            log.debug("Multiplayer: session display name unavailable for retreat attribution", e);
        }
        return CombatProtocol.cleanPlayerName(fallback, peerId);
    }

    private void clearRetreatRequests() {
        retreatRequests.clear();
        retreatRequestSeqByPeer.clear();
        retreatRejectedSeq = 0L;
    }

    private void claimAuthorityChanged() {
        clearRetreatRequests();
        receivedCommandState = null;
        claimAvailable = false;
        claimEnemyTaskRetreat = false;
        claimReceivedSeq = -1L;
        claimReceivedEpoch = -1L;
        if (!claimEndSent) {
            claimAccepted = false;
            claimAcceptedFrom = null;
        }
    }

    // ------------------------------------------------------------------ regular checks

    public synchronized void advance(int linkEndSerial, boolean linked, Sender out, long now) {
        if (linkEndSerial != seenLinkEndSerial) {
            seenLinkEndSerial = linkEndSerial;
            onLinkEnded();
        }
        if (phase != Phase.IDLE && !linked) onLinkEnded();
        if ((phase == Phase.CAN_JOIN || phase == Phase.PVP_RECEIVED || phase == Phase.PVP_SENT
                || phase == Phase.JOIN_REQUESTED) && now - phaseSinceMs > INVITE_TIMEOUT_MS) {
            reset(phase == Phase.PVP_SENT ? (peerName(pvpTargetPeerId) + " did not answer the challenge.") : "");
        }
        long newestRemoteShipsMs = battleEnteredMs;
        for (Long ts : lastShipsMsByPeer.values()) {
            if (ts != null && ts.longValue() > newestRemoteShipsMs) newestRemoteShipsMs = ts.longValue();
        }
        if (now - newestRemoteShipsMs > PARTNER_SILENT_MS) {
            boolean alreadyFinished = battleId != null && !battleId.isEmpty() && recentlyFinishedBattleIds.contains(battleId);
            String silentMsg = partnerSilentNotice(isPvp(), phase, partnerLeft, endMessage != null, alreadyFinished, localSpectatorObserver);
            if (!silentMsg.isEmpty()) {
                partnerLeft = true;
                note(silentMsg);
            }
        }
        // Keep re-advertising an active co-op battle while still in it (never after returning to the campaign map).
        if (linked && authority && !isPvp() && battleId != null && out != null
                && backOnMapSinceMs == 0L
                && (phase == Phase.HOSTING_COOP || phase == Phase.IN_BATTLE)
                && now - lastCoopReannounceMs >= COOP_REANNOUNCE_INTERVAL_MS) {
            lastCoopReannounceMs = now;
            sendCoopInviteMessage(out, true);
        }
    }

    /** Co-op battle ended (authority) or joiner left early: broadcast CB_LEAVE so peers clear invites or hand ships to AI. */
    public synchronized void coopBattleOver(Sender out, boolean linked) {
        if (isPvp() || battleId == null) return;
        if (authority && (phase == Phase.HOSTING_COOP || phase == Phase.IN_BATTLE || phase == Phase.ENDED)) {
            if (linked && out != null) {
                out.send(CombatProtocol.msg(CombatProtocol.CB_LEAVE, battleId)
                        .put("from", myPeerIdResolved()).put("why", "over"));
            }
            recordFinishedBattle(battleId);
            reset("");
        } else if (!authority && phase == Phase.IN_BATTLE) {
            if (linked && out != null) {
                out.send(CombatProtocol.msg(CombatProtocol.CB_LEAVE, battleId)
                        .put("from", myPeerIdResolved())
                        .put("name", localPlayerName == null ? "" : localPlayerName)
                        .put("why", "left"));
            }
            reset("");
        }
    }

    public synchronized void onLinkEnded() {
        lastBattleAftermath = null;
        if (phase == Phase.IDLE) return;
        if (phase == Phase.IN_BATTLE) {
            if (!partnerLeft) {
                partnerLeft = true;
                note(localSpectatorObserver
                        ? "The Multiplayer connection ended during the battle."
                        : "The Multiplayer connection ended during the battle. Your ships are back under your command.");
            }
            return;
        }
        reset("");
    }

    /**
     * Pure: returns the partner-silent warning text when a live combat peer goes silent mid-battle,
     * or "" when no warning should be emitted (already ended, already left, or battle concluded).
     */
    public static String partnerSilentNotice(boolean pvp, Phase phase, boolean partnerLeft,
                                             boolean hasEndMessage, boolean battleAlreadyFinished) {
        return partnerSilentNotice(pvp, phase, partnerLeft, hasEndMessage, battleAlreadyFinished, false);
    }

    public static String partnerSilentNotice(boolean pvp, Phase phase, boolean partnerLeft,
                                             boolean hasEndMessage, boolean battleAlreadyFinished,
                                             boolean spectatorObserver) {
        if (phase != Phase.IN_BATTLE || partnerLeft || hasEndMessage || battleAlreadyFinished) return "";
        if (spectatorObserver) return "Lost contact with the Host in battle.";
        if (pvp) return "Lost contact with your PvP opponent in battle.";
        return "Lost contact with your partner in battle. Your ships are back under your command.";
    }

    /** True when a co-op battle is still actively running (no CB_END received yet). */
    public synchronized boolean isCoopBattleStillOngoing() {
        return !isPvp() && phase == Phase.IN_BATTLE && endMessage == null;
    }

    /** Called when local combat exits back to the post-battle summary dialog so partner-silent timers stop firing. */
    public synchronized void markLocalBattleReturned() {
        markLocalBattleReturned(true);
    }

    /**
     * Called when local combat exits back to the post-battle summary dialog.
     * When markBattleFinished is false (e.g. a co-op joiner withdrew early), suppresses local
     * partner-silent timers without marking the shared battle finished so teammates continue undisturbed.
     */
    public synchronized void markLocalBattleReturned(boolean markBattleFinished) {
        if (markBattleFinished) {
            if (phase == Phase.IN_BATTLE) {
                phase = Phase.ENDED;
                phaseSinceMs = System.currentTimeMillis();
            }
            if (battleId != null && !battleId.isEmpty()) {
                recordFinishedBattle(battleId);
            }
        } else {
            // Suppress local partner-silent warnings while reading the summary screen without ending the battle for allies.
            partnerLeft = true;
        }
    }

    /** Back to idle after the battle screen closed and results were applied. */
    public synchronized void finishBattle() {
        if (authority || phase == Phase.ENDED) recordFinishedBattle(battleId);
        MultiplayerMessage replay = pendingSupersedingInvite;
        pendingSupersedingInvite = null;
        reset("");
        if (replay != null) {
            handle(replay, new Sender() { @Override public void send(MultiplayerMessage m) {} }, System.currentTimeMillis());
        }
    }

    /**
     * Clears a battle that got stuck, so later co-op invites and player battle challenges are not refused.
     *  - agreed battle that never reached the battle screen within BATTLE_START_TIMEOUT_MS;
     *  - battle screen was left but the battle never finished (still IN_BATTLE or ENDED) for BATTLE_RETURN_GRACE_MS.
     * Returns true when the battle was cleared.
     */
    public synchronized boolean checkBattleWatchdog(boolean inBattleScreen, boolean onCampaignMap, long now) {
        return checkBattleWatchdog(inBattleScreen, onCampaignMap, now, null, false);
    }

    public synchronized boolean checkBattleWatchdog(boolean inBattleScreen, boolean onCampaignMap, long now,
                                                    Sender out, boolean linked) {
        return checkBattleWatchdog(inBattleScreen, onCampaignMap, false, now, out, linked);
    }

    public synchronized boolean checkBattleWatchdog(boolean inBattleScreen, boolean onCampaignMap,
                                                    boolean spectatorDialogBlockingEntry, long now,
                                                    Sender out, boolean linked) {
        return checkBattleWatchdog(inBattleScreen, onCampaignMap, spectatorDialogBlockingEntry, false, now, out, linked);
    }

    public synchronized boolean checkBattleWatchdog(boolean inBattleScreen, boolean onCampaignMap,
                                                    boolean spectatorDialogBlockingEntry,
                                                    boolean inPostBattleDialog, long now,
                                                    Sender out, boolean linked) {
        if (phase != Phase.IN_BATTLE && phase != Phase.ENDED) {
            sawBattleScreen = false;
            backOnMapSinceMs = 0;
            return false;
        }
        if (inBattleScreen) {
            sawBattleScreen = true;
            backOnMapSinceMs = 0;
            return false;
        }
        // Protect real active post-battle dialogs (summary, ship recovery, salvage, respawn)
        // for Ride-Along/Spectator battles based on live CampaignUI + BattleAPI state.
        // Own-Fleet-only and PvP battles keep the existing BATTLE_RETURN_GRACE_MS watchdog unchanged.
        boolean riderOrSpectatorPostBattle = !isPvp()
                && (localRiderMode || localSpectatorObserver || hasActiveRiderOrSpectatorParticipants());
        if (sawBattleScreen && inPostBattleDialog && riderOrSpectatorPostBattle) {
            backOnMapSinceMs = 0;
            return false;
        }
        if (!onCampaignMap) return false;
        if (!sawBattleScreen) {
            if (localSpectatorObserver && spectatorDialogBlockingEntry && phase == Phase.IN_BATTLE) {
                phaseSinceMs = now;
                battleEnteredMs = now;
                return false;
            }
            if (phase == Phase.IN_BATTLE && now - phaseSinceMs > BATTLE_START_TIMEOUT_MS) {
                log.info("Multiplayer: battle watchdog reset (never entered battle screen after " + (now - phaseSinceMs) + "ms, battleId=" + battleId + ")");
                if (authority && !isPvp() && battleId != null && linked && out != null) {
                    out.send(CombatProtocol.msg(CombatProtocol.CB_LEAVE, battleId)
                            .put("from", myPeerIdResolved()).put("why", "over"));
                }
                recordFinishedBattle(battleId);
                reset("The battle did not start, so it was cancelled. You can try again.");
                sawBattleScreen = false;
                backOnMapSinceMs = 0;
                return true;
            }
            return false;
        }
        if (backOnMapSinceMs == 0) {
            backOnMapSinceMs = now;
            return false;
        }
        if (now - backOnMapSinceMs > BATTLE_RETURN_GRACE_MS) {
            log.info("Multiplayer: battle watchdog cleared lingering post-battle state after " + (now - backOnMapSinceMs) + "ms on campaign map (battleId=" + battleId + ")");
            if (authority && !isPvp() && battleId != null && linked && out != null) {
                if (markAuthorityEndSent(battleId)) {
                    out.send(CombatProtocol.endMessage(battleId, new CombatProtocol.Aftermath()));
                }
                out.send(CombatProtocol.msg(CombatProtocol.CB_LEAVE, battleId)
                        .put("from", myPeerIdResolved()).put("why", "over"));
            }
            recordFinishedBattle(battleId);
            reset("");
            sawBattleScreen = false;
            backOnMapSinceMs = 0;
            return true;
        }
        return false;
    }

    private void reset(String why) {
        note(why);
        clearClaimState();
        clearAttribution();
        claimEndSent = false;
        authorityEndSentForBattleId = "";
        authorityCombatOverBattleId = "";
        phase = Phase.IDLE;
        battleId = null;
        kind = CombatProtocol.KIND_COOP;
        locationId = "";
        enemyName = "";
        enemyFleetId = "";
        enemyMarketId = "";
        enemyInLiveCombat = false;
        lastCoopReannounceMs = 0L;
        mapResendNeeded = false;
        destroyedRemoteKeys.clear();
        deployedShipKeys.clear();
        side0ReservedDp = 0;
        side1ReservedDp = 0;
        syncedMapWidth = 0f;
        syncedMapHeight = 0f;
        syncedObjectives.clear();
        hasReceivedAuthorityShips = false;
        latestAuthorityEnemyKeys.clear();
        authority = false;
        partnerLeft = false;
        launchRequested = false;
        sawBattleScreen = false;
        backOnMapSinceMs = 0;
        localSide = 0;
        battleAuthorityPeerId = "";
        inviterPeerId = "";
        inviterName = "";
        localDpUsed = 0;
        battleEpoch = 0L;
        participants.clear();
        remoteRostersByPeer.clear();
        dpBudgets.clear();
        disconnectedPeers.clear();
        partnerRoster.clear();
        enemyRoster.clear();
        partnerShips.clear();
        RiderCombatParity.get().resetForBattle("");
        partnerShipSenderT.clear();
        partnerShipSender.clear();
        partnerShipRecvMs.clear();
        partnerDeploys.clear();
        partnerDeployShips.clear();
        endMessage = null;
    }

    /** For tests: forget everything. */
    public synchronized void resetForTests() {
        localBusyForPvp = false;
        lastNotifiedCoopBattleId = "";
        recentlyFinishedBattleIds.clear();
        reset("");
        notes.clear();
        localSpectatorObserver = false;
        seenLinkEndSerial = 0;
        pendingAftermath = null;
        lastBattleAftermath = null;
    }

    // ------------------------------------------------------------------ 0.7.4: N-player roster, DP & authority handoff

    /** Sets whether this client is currently riding in the Host's fleet (Ride-Along). */
    public synchronized void setLocalRiderMode(boolean rider) {
        this.localRiderMode = rider;
    }

    /** True when peerId is a Ride-Along member of the Host's shared fleet. */
    public synchronized boolean isRiderPeer(String peerId) {
        return peerId != null && !peerId.isEmpty() && riderPeerIds.contains(peerId);
    }

    /** Marks CB_END as sent by authority for the given battleId; returns true only on the first call per battle. */
    public synchronized boolean markAuthorityEndSent(String id) {
        if (id == null || id.isEmpty()) return false;
        if (id.equals(authorityEndSentForBattleId)) return false;
        authorityEndSentForBattleId = id;
        return true;
    }

    /** Records that the authority's CombatEngine reported isCombatOver() for battleId. */
    public synchronized void noteAuthorityCombatOver(String id) {
        if (id != null && !id.isEmpty()) authorityCombatOverBattleId = id;
    }

    /** True when the authority's CombatEngine reported isCombatOver() for battleId. */
    public synchronized boolean wasAuthorityCombatOver(String id) {
        return id != null && !id.isEmpty() && id.equals(authorityCombatOverBattleId);
    }

    /** True when CB_END has already been marked sent for battleId. */
    public synchronized boolean wasAuthorityEndSent(String id) {
        return id != null && !id.isEmpty() && id.equals(authorityEndSentForBattleId);
    }

    /** True when at least one fighting, non-disconnected side-0 participant is a Ride-Along or Spectator peer. */
    public synchronized boolean hasActiveRiderOrSpectatorParticipants() {
        if (isPvp()) return false;
        String me = myPeerIdResolved();
        for (Participant p : participants.values()) {
            if (p == null || p.peerId == null || p.peerId.isEmpty() || p.peerId.equals(me)) continue;
            if (p.side != 0 || !p.isFighting() || disconnectedPeers.contains(p.peerId)) continue;
            if (riderPeerIds.contains(p.peerId) || spectatorPeerIds.contains(p.peerId)) return true;
        }
        return !riderPeerIds.isEmpty() || !spectatorPeerIds.isEmpty();
    }

    /** True when at least one active, non-disconnected side-0 co-op guest is an Own-Fleet player (not a Rider or Spectator). */
    public synchronized boolean hasActiveOwnFleetCoopGuests() {
        if (isPvp()) return false;
        String me = myPeerIdResolved();
        for (Participant p : participants.values()) {
            if (p == null || p.peerId == null || p.peerId.isEmpty() || p.peerId.equals(me)) continue;
            if (p.side != 0 || !p.isFighting() || disconnectedPeers.contains(p.peerId)) continue;
            if (riderPeerIds.contains(p.peerId) || spectatorPeerIds.contains(p.peerId)) continue;
            return true;
        }
        return false;
    }

    /** True when peerId has sent no CB_SHIPS update for longer than PARTNER_SILENT_MS (vanished/hung peer). */
    public synchronized boolean isPeerSilent(String peerId, long now) {
        if (peerId == null || peerId.isEmpty()) return true;
        if (disconnectedPeers.contains(peerId)) return true;
        Long last = lastShipsMsByPeer.get(peerId);
        long ref = last != null ? last.longValue() : battleEnteredMs;
        return ref > 0L && now > ref && (now - ref) > PARTNER_SILENT_MS;
    }

    /** True when at least one fighting, non-disconnected, non-silent Ride-Along peer is active in this battle. */
    public synchronized boolean hasNonSilentRiderPeer(long now) {
        if (isPvp()) return false;
        String me = myPeerIdResolved();
        for (Participant p : participants.values()) {
            if (p == null || p.peerId == null || p.peerId.isEmpty() || p.peerId.equals(me)) continue;
            if (p.side != 0 || !p.isFighting() || !riderPeerIds.contains(p.peerId)) continue;
            if (!isPeerSilent(p.peerId, now)) return true;
        }
        return false;
    }

    /**
     * Pure: true when an authorized CB_LEAVE(why=over) from the Host/authority must end this client's
     * battle immediately instead of promoting a participant to authority. Ride-Along and Spectator players
     * share the Host's battle lifecycle; Own-Fleet guests keep existing mid-battle continuation rules.
     */
    public static boolean shouldEndLocalBattleOnHostLeave(boolean overAuthorized, boolean localIsRider,
                                                          boolean localIsSpectator) {
        return overAuthorized && (localIsRider || localIsSpectator);
    }

    /** Sets the current Ride-Along peer IDs so authority handoff prefers Host -> Own-Fleet -> Ride-Along. */
    public synchronized void setRiderPeerIds(java.util.Collection<String> ids) {
        riderPeerIds.clear();
        if (ids != null) {
            for (String id : ids) {
                if (id != null && !id.isEmpty()) riderPeerIds.add(id);
            }
        }
    }

    /** 1.1.0: Sets connected read-only Spectator peer IDs so combat authority rejects all Spectator mutations. */
    public synchronized void setSpectatorPeerIds(java.util.Collection<String> ids) {
        spectatorPeerIds.clear();
        if (ids != null) {
            for (String id : ids) {
                if (id != null && !id.isEmpty()) spectatorPeerIds.add(id);
            }
        }
    }

    /** 1.1.0: True when {@code peerId} is a read-only Spectator peer. */
    public synchronized boolean isSpectatorPeer(String peerId) {
        return peerId != null && !peerId.isEmpty() && spectatorPeerIds.contains(peerId);
    }

    /** 1.1.0: True when this authority is hosting a co-op battle with at least one connected read-only Spectator. */
    public synchronized boolean isHostingForSpectators() {
        return authority && !isPvp() && phase == Phase.HOSTING_COOP && !spectatorPeerIds.isEmpty();
    }

    /** 1.1.0: True when local client is watching the active battle as a read-only Spectator observer. */
    public synchronized boolean isLocalSpectatorObserver() {
        return localSpectatorObserver;
    }

    /**
     * 1.1.0: Enters an announced Host co-op battle as a local read-only Spectator observer.
     * Sends ZERO CB_JOIN, ZERO CB_DEPLOY, ZERO CB_CLAIM_REQ, and consumes ZERO DP budget.
     */
    public synchronized boolean enterSpectatorObservation(long now) {
        if (phase != Phase.CAN_JOIN || isPvp()) return false;
        localSpectatorObserver = true;
        authority = false;
        phase = Phase.IN_BATTLE;
        phaseSinceMs = now;
        battleEnteredMs = now;
        launchRequested = true;
        return true;
    }

    /**
     * Pure (M5.2): selects the next battle authority on leader disconnect.
     * Priority: Host (if participating & fighting) -> lowest-slot active Own-Fleet player -> Ride-Along player.
     */
    public static Participant selectNextAuthority(java.util.Collection<Participant> all, java.util.Set<String> riders) {
        if (all == null || all.isEmpty()) return null;
        Participant best = null;
        int bestTier = Integer.MAX_VALUE;
        for (Participant p : all) {
            if (p == null || !p.isFighting() || p.peerId == null || p.peerId.isEmpty()) continue;
            int tier;
            if (MultiplayerSession.HOST_PEER_ID.equals(p.peerId)) tier = 0;
            else if (riders == null || !riders.contains(p.peerId)) tier = 1;
            else tier = 2;
            if (best == null || tier < bestTier
                    || (tier == bestTier && (p.slot < best.slot
                            || (p.slot == best.slot && p.peerId.compareTo(best.peerId) < 0)))) {
                best = p;
                bestTier = tier;
            }
        }
        return best;
    }

    /**
     * Synchronized Host/authority deployment reservation (M5.2):
     * deduplicates by ship key, rejects already-destroyed ships, and guarantees deployed + reserved DP never exceeds budget.
     */
    public synchronized boolean tryReserveDeployment(String senderPeerId, String shipKey, int dpCost, int side) {
        if (shipKey == null || shipKey.isEmpty() || dpCost < 0) return false;
        if (destroyedRemoteKeys.contains(shipKey) || deployedShipKeys.contains(shipKey)) return false;
        if (senderPeerId != null && !senderPeerId.isEmpty() && !participants.isEmpty()) {
            Participant p = participants.get(senderPeerId);
            if (p == null || !p.isFighting() || disconnectedPeers.contains(senderPeerId)) return false;
        }
        int cur = (side == 1) ? side1ReservedDp : side0ReservedDp;
        if (cur + dpCost > totalSideDp) return false;
        if (side == 1) side1ReservedDp += dpCost;
        else side0ReservedDp += dpCost;
        deployedShipKeys.add(shipKey);
        if (senderPeerId != null && !senderPeerId.isEmpty()) {
            Participant p = participants.get(senderPeerId);
            if (p != null) p.dpUsed += dpCost;
        }
        return true;
    }

    public synchronized java.util.Set<String> getDeployedShipKeys() {
        return new java.util.LinkedHashSet<String>(deployedShipKeys);
    }

    public synchronized int getSideReservedDp(int side) {
        return side == 1 ? side1ReservedDp : side0ReservedDp;
    }

    /** Called by MultiplayerSession when a specific peer disconnects while a battle is active. */
    public synchronized void onPeerDisconnected(String peerId, Sender out, long now) {
        if (phase != Phase.IN_BATTLE || peerId == null || peerId.isEmpty()) return;
        if (!participants.containsKey(peerId) || disconnectedPeers.contains(peerId)) return;
        Participant p = participants.get(peerId);
        if (p == null || !p.isFighting()) return;
        if (participants.size() > 2) {
            handleParticipantDeparture(peerId, !p.name.isEmpty() ? p.name : "A player", false, out, now);
        } else {
            p.active = false;
            p.disconnected = true;
            disconnectedPeers.add(peerId);
            partnerLeft = true;
            if (peerId.equals(battleAuthorityPeerId)) {
                Participant next = selectNextAuthority(participants.values(), riderPeerIds);
                if (next != null) {
                    battleAuthorityPeerId = next.peerId;
                    battleEpoch++;
                    claimAuthorityChanged();
                    authority = SessionAuthorityPolicy.isBattleAuthority(localPeerId, battleAuthorityPeerId);
                    if (out != null && (authority || MultiplayerSession.HOST_PEER_ID.equals(localPeerId))) {
                        out.send(CombatProtocol.authHandoffMessage(battleId, battleAuthorityPeerId, battleEpoch, "leave"));
                    }
                }
            }
            note("Your partner left the battle. Your ships are back under your command.");
        }
    }

    /** N-player join request with explicit side (0 or 1) and fleet DP demand. */
    public synchronized boolean requestJoinAs(String peerId, String name, int side, int dpDemand, Sender out, long now) {
        setLocalIdentity(peerId, name);
        if (phase != Phase.CAN_JOIN && phase != Phase.PVP_RECEIVED) return false;
        localSide = isPvp() ? (side == 1 ? 1 : 0) : 0;
        phase = Phase.JOIN_REQUESTED;
        phaseSinceMs = now;
        out.send(CombatProtocol.msg(CombatProtocol.CB_JOIN, battleId)
                .put("from", localPeerId).put("name", localPlayerName)
                .put("side", localSide).put("dp", Math.max(0, dpDemand)));
        return true;
    }

    private void addOrUpdateParticipant(String peerId, String name, int side, int dpDemand) {
        if (peerId == null || peerId.isEmpty()) return;
        Participant existing = participants.get(peerId);
        if (existing != null) {
            existing.active = true;
            existing.conceded = false;
            existing.disconnected = false;
            if (dpDemand > 0) existing.dpDemand = dpDemand;
            return;
        }
        int slot = 0;
        for (Participant p : participants.values()) {
            if (p.side == side) slot = Math.max(slot, p.slot + 1);
        }
        participants.put(peerId, new Participant(peerId, name, side, slot, dpDemand));
    }

    private void rebuildFlatPartnerRoster() {
        partnerRoster.clear();
        for (List<RosterShip> list : remoteRostersByPeer.values()) {
            partnerRoster.addAll(list);
        }
    }

    private void recomputeDpBudgets(Sender out) {
        for (int side = 0; side <= 1; side++) {
            List<Participant> onSide = new ArrayList<Participant>();
            for (Participant p : participants.values()) {
                if (p.side == side && p.isFighting()) onSide.add(p);
            }
            if (onSide.isEmpty()) continue;
            Map<String, Integer> alloc = CombatProtocol.computeSharedDpBudgets(totalSideDp, onSide);
            for (Map.Entry<String, Integer> e : alloc.entrySet()) {
                dpBudgets.put(e.getKey(), e.getValue());
                Participant p = participants.get(e.getKey());
                if (p != null) p.dpBudget = e.getValue().intValue();
            }
            if (out != null && battleId != null) {
                out.send(CombatProtocol.dpBudgetMessage(battleId, side, totalSideDp, alloc));
            }
        }
    }

    private void broadcastParticipants(Sender out) {
        if (out == null || battleId == null) return;
        out.send(CombatProtocol.participantsMessage(battleId, battleAuthorityPeerId, battleEpoch,
                new ArrayList<Participant>(participants.values())));
    }

    private void handleParticipantDeparture(String peerId, String label, boolean conceded, Sender out, long now) {
        if (peerId == null || peerId.isEmpty()) return;
        Participant gone = participants.get(peerId);
        if (gone == null && participants.size() > 2) return;
        if (disconnectedPeers.contains(peerId) || (gone != null && !gone.isFighting())) return;
        if (gone != null) {
            gone.active = false;
            if (conceded) gone.conceded = true;
            else gone.disconnected = true;
        }
        disconnectedPeers.add(peerId);
        String who = (label == null || label.isEmpty()) ? "A player" : label;
        note(who + (conceded ? " conceded the battle." : " left the battle. Their ships are now controlled by the computer."));

        if (isPvp()) {
            int s0 = 0, s1 = 0;
            for (Participant p : participants.values()) {
                if (p.isFighting()) {
                    if (p.side == 0) s0++; else s1++;
                }
            }
            if (s0 == 0 || s1 == 0) {
                concededBy = who;
                phase = Phase.ENDED;
                phaseSinceMs = now;
                return;
            }
        }

        if (peerId.equals(battleAuthorityPeerId)) {
            Participant next = selectNextAuthority(participants.values(), riderPeerIds);
            if (next != null) {
                battleAuthorityPeerId = next.peerId;
                battleEpoch++;
                claimAuthorityChanged();
                authority = SessionAuthorityPolicy.isBattleAuthority(localPeerId, battleAuthorityPeerId);
                boolean localIsHost = MultiplayerSession.HOST_PEER_ID.equals(localPeerId);
                if ((localIsHost || authority) && out != null) {
                    out.send(CombatProtocol.authHandoffMessage(battleId, battleAuthorityPeerId, battleEpoch,
                            conceded ? "concede" : "leave"));
                }
                note("Battle command passed to " + (next.name.isEmpty() ? next.peerId : next.name) + ".");
            }
        }
        if (authority || MultiplayerSession.HOST_PEER_ID.equals(localPeerId)) {
            recomputeDpBudgets(out);
            broadcastParticipants(out);
        }
    }
}
