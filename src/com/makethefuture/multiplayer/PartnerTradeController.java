package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.TradeProtocol;
import com.makethefuture.multiplayer.net.TradeProtocol.Bundle;
import com.makethefuture.multiplayer.net.TradeProtocol.Entry;

/**
 * 0.5.0+: trading with your partner (credits, cargo and ships), opened from the partner menu.
 *
 * The rules live in a small state machine that does not use game classes, so it can be tested
 * outside the game. Goods are only taken from a player when the trade is confirmed, and they
 * are set aside (removed from that player's fleet) until the other player confirms they
 * arrived. If anything goes wrong, including the connection ending, set-aside goods go back
 * to their owner and anything already handed over is taken back, so nothing is duplicated or lost.
 *
 * Live two-way trade flow:
 *   1. Both players open the trade window and exchange TRADE_INVENTORY_SNAPSHOT (full credits, cargo, ships).
 *   2. Either player moves items, Cash, or ships freely in either direction -> streams TRADE_DELTA.
 *   3. Any change immediately clears both players' Confirm locks (anti-scam).
 *   4. Both players click Confirm Trade -> TRADE_CONFIRM carries canonical state hash.
 *   5. When both confirm the exact same state hash -> atomic TRADE_COMMIT / TRADE_DONE exchange.
 *   6. Closing, cancelling, or disconnecting -> clean rollback and TRADE_ABORT / TRADE_INVITE_DECLINE.
 */
public final class PartnerTradeController {
    private static final PartnerTradeController INSTANCE = new PartnerTradeController();

    public static PartnerTradeController get() { return INSTANCE; }

    /** Unanswered offer timeout (60s) and in-flight commit timeout (120s). */
    public static final long OFFER_TIMEOUT_MS = 60000L;
    public static final long TRADE_TIMEOUT_MS = 120000L;

    /** The player's credits, cargo and ships. */
    public interface FleetAccess {
        boolean has(Bundle b);
        /** Removes the goods from the player (sets them aside). False if they are no longer there. */
        boolean take(Bundle b);
        void give(Bundle b);
        /** Takes back goods that were handed over earlier (undo). */
        void takeBack(Bundle b);
    }

    public interface Sender {
        void send(MultiplayerMessage m);
    }

    public enum Phase { IDLE, OFFER_SENT, OFFER_RECEIVED, SET_ASIDE, DELIVERED }

    private Phase phase = Phase.IDLE;
    private String tradeId = null;
    private String senderName = "";
    private String senderPeerId = "";
    /** Peer id of the other player in the current trade / invite (every trade message is addressed to them). */
    private String tradePartnerPeerId = "";
    private boolean starter = false;
    /** What this player gives. */
    private Bundle mine = new Bundle();
    /** What the partner gives. */
    private Bundle theirs = new Bundle();
    private boolean partnerCommitted = false;
    private boolean doneReceived = false;
    private boolean finalized = false;
    private boolean delivered = false;
    private long phaseSinceMs = 0;
    private int seenLinkEndSerial = 0;
    private String incomingInviteId = null;
    private String incomingInviteFrom = "";
    private String incomingInviteName = "";
    private boolean incomingInvitePopupPending = false;
    private boolean localTradeOpen = false;
    private boolean liveInitiator = false;
    private String liveTradeId = "";
    private Bundle liveMyOffer = new Bundle();
    private Bundle livePartnerOffer = new Bundle();
    private Bundle livePartnerInventory = new Bundle();
    private boolean livePartnerInventoryReceived = false;
    private boolean livePartnerInventoryDirty = false;
    private boolean liveNeedResendSnapshot = false;
    private boolean liveSnapshotResentOnce = false;
    private boolean liveRemoteDeltaDirty = false;
    private long liveDeltaSeq = 0L;
    private long liveLastRemoteSeq = 0L;
    private boolean liveMyConfirmed = false;
    private boolean livePartnerConfirmed = false;
    private String liveMyConfirmHash = "";
    private String livePartnerConfirmHash = "";
    private boolean liveRemoteClosed = false;
    private boolean liveBothConfirmedCommit = false;
    private String liveWarningMessage = "";
    private String earlyPartnerCommittedId = null;
    private int counter = 0;
    private String lastResult = "";
    private final List<String> notes = new ArrayList<String>();

    private PartnerTradeController() {}

    // ------------------------------------------------------------------ queries

    public synchronized Phase getPhase() { return phase; }
    public synchronized String getTradeId() { return tradeId; }
    public synchronized String getSenderName() { return senderName; }
    public synchronized String getSenderPeerId() { return senderPeerId; }
    public synchronized String getTradePartnerPeerId() { return tradePartnerPeerId == null ? "" : tradePartnerPeerId; }
    public synchronized void setTradePartnerPeerId(String peerId) { tradePartnerPeerId = peerId == null ? "" : peerId.trim(); }

    /** Sends a trade message addressed to the current trade partner (the Host relays it only to that peer). */
    private void emit(Sender out, MultiplayerMessage m) {
        if (out == null || m == null) return;
        if (m.get("to", "").isEmpty()) {
            String to = tradePartnerPeerId == null ? "" : tradePartnerPeerId;
            if (to.isEmpty()) to = soleRemotePeerId();
            if (!to.isEmpty()) m.put("to", to);
        }
        out.send(m);
    }

    /** With exactly one other player connected there is only one possible trade partner. */
    static String soleRemotePeerId() {
        try {
            java.util.List<MultiplayerSession.RemotePeer> peers = MultiplayerSession.get().getRemotePeers();
            if (peers.size() == 1 && peers.get(0).id != null) return peers.get(0).id;
        } catch (Throwable ignored) {}
        return "";
    }

    /** Peer id of the sender of a trade message ("peer" is stamped by the Host; a Guest sees the Host as "host"). */
    static String senderPeerOf(MultiplayerMessage m) {
        String peer = m.get("peer", "").trim();
        if (!peer.isEmpty()) return peer;
        if (TradeProtocol.TRADE_INVITE.equals(m.type)) {
            String from = m.get("from", "").trim();
            if (!from.isEmpty()) return from;
        }
        String fromId = m.get("fromId", "").trim();
        if (!fromId.isEmpty()) return fromId;
        try {
            if (!MultiplayerSession.get().isHostSide()) return MultiplayerSession.HOST_PEER_ID;
        } catch (Throwable ignored) {}
        return "";
    }

    private static String localPeerIdSafe() {
        try { return MultiplayerSession.get().localPeerId(); } catch (Throwable e) { return ""; }
    }
    public synchronized boolean isStarter() { return starter; }
    public synchronized Bundle getMyBundle() { return mine; }
    public synchronized Bundle getTheirBundle() { return theirs; }
    public synchronized String getLastResult() { return lastResult; }
    public synchronized boolean isBusy() { return phase != Phase.IDLE; }

    /** Player-facing notes produced since the last call, oldest first. */
    public synchronized List<String> drainNotes() {
        List<String> out = new ArrayList<String>(notes);
        notes.clear();
        return out;
    }

    private void note(String s) { notes.add(s); }

    // ------------------------------------------------------------------ local actions

    /** True while a trade is waiting for an answer and no goods have been set aside yet. */
    public synchronized boolean isPendingAnswer() {
        return phase == Phase.OFFER_SENT || phase == Phase.OFFER_RECEIVED;
    }

    /**
     * Offers goods to the partner. Returns false if a confirmed trade is being completed or the goods are missing.
     * 0.6.0: an earlier offer that nobody has answered yet (nothing set aside) is replaced by the new one.
     */
    public synchronized boolean startOffer(Bundle give, FleetAccess fleet, Sender out, long now) {
        if (give == null) return false;
        try {
            MultiplayerSession sess = MultiplayerSession.get();
            if (sess != null && sess.isLinked() && sess.isLocalSpectator()) {
                lastResult = SessionAuthorityPolicy.spectatorReadOnlyNotice();
                return false;
            }
        } catch (RuntimeException | LinkageError e) {
            lastResult = "The trade could not start. Try again in a moment.";
            org.apache.log4j.Logger.getLogger(PartnerTradeController.class).warn(
                    "Multiplayer: trade offer blocked because player permissions could not be verified | error=" + e);
            return false;
        }
        if (phase == Phase.SET_ASIDE || phase == Phase.DELIVERED) return false;
        if (!fleet.has(give)) {
            lastResult = "You no longer have everything you wanted to offer.";
            return false;
        }
        if (phase == Phase.OFFER_SENT || phase == Phase.OFFER_RECEIVED) {
            emit(out, TradeProtocol.decline(tradeId, phase == Phase.OFFER_SENT
                    ? TradeProtocol.WHY_CANCELLED : TradeProtocol.WHY_DECLINED));
            finish("");
        }
        counter++;
        tradeId = "t" + now + "_" + counter;
        starter = true;
        mine = give;
        theirs = new Bundle();
        resetFlags();
        phase = Phase.OFFER_SENT;
        phaseSinceMs = now;
        String myName = "";
        String myId = "";
        try {
            myName = MultiplayerSession.localPlayerDisplayName();
            myId = MultiplayerSession.get().getMyPeerId();
        } catch (Throwable ignored) {}
        emit(out, TradeProtocol.offer(tradeId, give, myName, myId));
        note("Trade offer sent to your partner. Click their fleet to change or cancel it.");
        return true;
    }

    /** The partner accepts the offer we sent, optionally giving something back. */
    public synchronized boolean acceptOffer(Bundle giveBack, FleetAccess fleet, Sender out, long now) {
        if (phase != Phase.OFFER_RECEIVED) return false;
        Bundle back = giveBack == null ? new Bundle() : giveBack;
        if (!fleet.has(back)) {
            lastResult = "You no longer have everything you wanted to give back.";
            return false;
        }
        mine = back;
        if (!mine.isEmpty() && !fleet.take(mine)) {
            lastResult = "You no longer have everything you wanted to give back.";
            return false;
        }
        emit(out, TradeProtocol.accept(tradeId, mine));
        emit(out, TradeProtocol.commit(tradeId));
        phase = Phase.SET_ASIDE;
        phaseSinceMs = now;
        if (partnerCommitted) deliver(fleet, out);
        return true;
    }

    /** Declines the partner's offer, or cancels our own offer. */
    public synchronized void declineOrCancel(Sender out) {
        if (phase == Phase.OFFER_RECEIVED) {
            emit(out, TradeProtocol.decline(tradeId, TradeProtocol.WHY_DECLINED));
            finish("You declined the trade.");
        } else if (phase == Phase.OFFER_SENT) {
            emit(out, TradeProtocol.decline(tradeId, TradeProtocol.WHY_CANCELLED));
            finish("Trade cancelled.");
        }
    }

    // ------------------------------------------------------------------ Live Two-Way Native Trade

    public synchronized String getLiveTradeId() { return liveTradeId; }
    public synchronized boolean isLiveInitiator() { return liveInitiator; }
    public synchronized Bundle getLiveMyOffer() { return liveMyOffer; }
    public synchronized Bundle getLivePartnerOffer() { return livePartnerOffer; }
    public synchronized Bundle getLivePartnerInventory() { return livePartnerInventory; }
    public synchronized boolean isLivePartnerInventoryReceived() { return livePartnerInventoryReceived; }
    public synchronized boolean consumeLivePartnerInventoryDirty() { boolean r = livePartnerInventoryDirty; livePartnerInventoryDirty = false; return r; }
    public synchronized boolean consumeLiveNeedResendSnapshot() { boolean r = liveNeedResendSnapshot; liveNeedResendSnapshot = false; return r; }
    public synchronized boolean consumeLiveRemoteDeltaDirty() { boolean r = liveRemoteDeltaDirty; liveRemoteDeltaDirty = false; return r; }
    public synchronized boolean isLiveMyConfirmed() { return liveMyConfirmed; }
    public synchronized boolean isLivePartnerConfirmed() { return livePartnerConfirmed; }
    public synchronized boolean consumeLiveRemoteClosed() { boolean r = liveRemoteClosed; liveRemoteClosed = false; return r; }
    public synchronized boolean isLiveBothConfirmed() { return liveMyConfirmed && livePartnerConfirmed && confirmHashesMatch(); }
    public synchronized boolean consumeLiveBothConfirmedCommit() { boolean r = liveBothConfirmedCommit; liveBothConfirmedCommit = false; return r; }
    public synchronized String getLiveWarningMessage() { return liveWarningMessage; }
    public synchronized void setLiveWarningMessage(String msg) { this.liveWarningMessage = msg == null ? "" : msg; }

    /** Computes the direction-sensitive canonical hash of the current live two-way trade state. */
    public synchronized String computeCurrentLiveHash() {
        return liveInitiator
                ? TradeProtocol.canonicalExchangeHash(liveMyOffer, livePartnerOffer)
                : TradeProtocol.canonicalExchangeHash(livePartnerOffer, liveMyOffer);
    }

    private boolean confirmHashesMatch() {
        return liveMyConfirmHash != null && !liveMyConfirmHash.isEmpty()
                && liveMyConfirmHash.equals(livePartnerConfirmHash);
    }

    private void clearBothConfirmations() {
        liveMyConfirmed = false;
        livePartnerConfirmed = false;
        liveMyConfirmHash = "";
        livePartnerConfirmHash = "";
        liveBothConfirmedCommit = false;
    }

    /** Sends our full live inventory (credits, cargo, ships) to the partner when the trade window opens. */
    public synchronized void sendLiveInventorySnapshot(Bundle fullInventory, Sender out) {
        if (out == null || liveTradeId.isEmpty()) return;
        emit(out, TradeProtocol.inventorySnapshot(liveTradeId, fullInventory == null ? new Bundle() : fullInventory));
    }

    /**
     * Updates our two-way live trade state (what we give partner + what we take from partner),
     * clears BOTH confirmations (anti-scam), and streams a sequenced TRADE_DELTA.
     */
    public synchronized void updateLiveTwoWayState(Bundle myGive, Bundle theirGive,
                                                   Set<String> changedKeys, boolean isHost, Sender out) {
        Bundle nextMine = normalizeAuthoritativeOffer(myGive);
        Bundle nextTheirs = normalizeAuthoritativeOffer(theirGive);
        String prevSig = TradeProtocol.canonicalBundleString(liveMyOffer) + "#" + TradeProtocol.canonicalBundleString(livePartnerOffer);
        String nextSig = TradeProtocol.canonicalBundleString(nextMine) + "#" + TradeProtocol.canonicalBundleString(nextTheirs);
        if (prevSig.equals(nextSig)) return;
        liveMyOffer = nextMine;
        livePartnerOffer = nextTheirs;
        clearBothConfirmations();
        liveDeltaSeq++;
        if (out != null && !liveTradeId.isEmpty()) {
            emit(out, TradeProtocol.delta(liveTradeId, liveDeltaSeq, isHost, liveMyOffer, livePartnerOffer, joinKeys(changedKeys)));
        }
    }

    /** Local player clicks "Confirm Trade" button on the Trade Summary panel. */
    public synchronized boolean setLocalLiveConfirmed(boolean confirmed, Sender out) {
        if (!localTradeOpen || liveTradeId.isEmpty()) return false;
        liveMyConfirmed = confirmed;
        liveMyConfirmHash = confirmed ? computeCurrentLiveHash() : "";
        logTradeTransition(confirmed ? "confirm" : "unconfirm", liveTradeId, tradePartnerPeerId, phase,
                liveMyOffer, livePartnerOffer);
        if (out != null) emit(out, TradeProtocol.confirm(liveTradeId, confirmed, liveMyConfirmHash));
        if (liveMyConfirmed && livePartnerConfirmed && confirmHashesMatch()) {
            liveBothConfirmedCommit = true;
            return true;
        }
        return false;
    }

    /**
     * Atomically commits a mutually-confirmed live trade on BOTH sides using the exact agreed
     * liveTradeId, myGive, and theirGive bundles. Handles out-of-order arrival of partner's TRADE_COMMIT.
     */
    public synchronized boolean commitLiveTrade(String liveId, Bundle myGive, Bundle theirGive,
                                                FleetAccess fleet, Sender out, long now) {
        String id = (liveId == null || liveId.isEmpty()) ? liveTradeId : liveId;
        Bundle give = myGive == null ? new Bundle() : myGive;
        Bundle receive = theirGive == null ? new Bundle() : theirGive;
        String savedPartnerPeer = tradePartnerPeerId;
        boolean alreadyCommitted = id != null && !id.isEmpty() && id.equals(earlyPartnerCommittedId);
        earlyPartnerCommittedId = null;
        clearLiveTradeState();
        tradePartnerPeerId = savedPartnerPeer == null ? "" : savedPartnerPeer;
        if (id == null || id.isEmpty()) {
            tradePartnerPeerId = "";
            return false;
        }
        if (phase == Phase.SET_ASIDE || phase == Phase.DELIVERED) return false;
        if (phase == Phase.OFFER_SENT || phase == Phase.OFFER_RECEIVED) {
            finish("");
        }
        if (!give.isEmpty() && !fleet.has(give)) {
            if (out != null) emit(out, TradeProtocol.abort(id, TradeProtocol.WHY_MISSING));
            finish("Trade cancelled: you no longer have everything you offered.");
            return false;
        }
        if (!give.isEmpty() && !fleet.take(give)) {
            if (out != null) emit(out, TradeProtocol.abort(id, TradeProtocol.WHY_MISSING));
            finish("Trade cancelled: you no longer have everything you offered.");
            return false;
        }
        tradeId = id;
        starter = false;
        mine = give;
        theirs = receive;
        resetFlags();
        partnerCommitted = alreadyCommitted;
        phase = Phase.SET_ASIDE;
        phaseSinceMs = now;
        logTradeTransition("commit", tradeId, tradePartnerPeerId, phase, mine, theirs);
        if (out != null) emit(out, TradeProtocol.commit(tradeId));
        if (partnerCommitted) deliver(fleet, out);
        return true;
    }

    /** Either player closes the window or clicks Cancel -> immediately cancels trade on BOTH sides. */
    public synchronized void cancelLiveTrade(Sender out) {
        String id = !liveTradeId.isEmpty() ? liveTradeId : incomingInviteId;
        String partner = tradePartnerPeerId;
        Bundle mySnap = liveMyOffer;
        Bundle theirSnap = livePartnerOffer;
        earlyPartnerCommittedId = null;
        clearLiveTradeState();
        tradePartnerPeerId = partner;
        if (id != null && !id.isEmpty()) {
            logTradeTransition("abort", id, partner, phase, mySnap, theirSnap);
        }
        if (id != null && !id.isEmpty() && out != null) {
            emit(out, TradeProtocol.inviteDecline(id, TradeProtocol.WHY_CANCELLED));
        }
        tradePartnerPeerId = "";
    }

    private void clearLiveTradeState() {
        tradePartnerPeerId = "";
        localTradeOpen = false;
        liveInitiator = false;
        incomingInviteId = null;
        incomingInvitePopupPending = false;
        liveTradeId = "";
        liveMyOffer = new Bundle();
        livePartnerOffer = new Bundle();
        livePartnerInventory = new Bundle();
        livePartnerInventoryReceived = false;
        livePartnerInventoryDirty = false;
        liveNeedResendSnapshot = false;
        liveSnapshotResentOnce = false;
        liveRemoteDeltaDirty = false;
        liveDeltaSeq = 0L;
        liveLastRemoteSeq = 0L;
        liveWarningMessage = "";
        clearBothConfirmations();
    }

    /** Sends a trade invite addressed to one specific player. */
    public synchronized boolean sendTradeInvite(String fromPeerId, String fromName, String targetPeerId, Sender out, long now) {
        if (phase == Phase.SET_ASIDE || phase == Phase.DELIVERED) return false;
        return sendTradeInvite(fromPeerId, fromName, out, now, targetPeerId);
    }

    public synchronized boolean sendTradeInvite(String fromPeerId, String fromName, Sender out, long now) {
        return sendTradeInvite(fromPeerId, fromName, out, now, null);
    }

    private boolean sendTradeInvite(String fromPeerId, String fromName, Sender out, long now, String targetPeerId) {
        if (phase == Phase.SET_ASIDE || phase == Phase.DELIVERED) return false;
        String keepTarget = targetPeerId == null ? "" : targetPeerId.trim();
        clearLiveTradeState();
        tradePartnerPeerId = keepTarget;
        localTradeOpen = true;
        liveInitiator = true;
        String invId = "inv" + now + "_" + (++counter);
        liveTradeId = invId;
        liveRemoteClosed = false;
        logTradeTransition("invite", invId, tradePartnerPeerId, phase, liveMyOffer, livePartnerOffer);
        if (out != null) emit(out, TradeProtocol.invite(invId, fromPeerId, fromName));
        return true;
    }

    public synchronized void setLocalTradeOpen(boolean open) {
        this.localTradeOpen = open;
    }

    /** True while an incoming trade invite is waiting to be shown (not consumed by checking). */
    public synchronized boolean hasIncomingInvitePopup() { return incomingInvitePopupPending; }

    public synchronized String getIncomingInviteFrom() { return incomingInviteFrom == null ? "" : incomingInviteFrom; }

    public synchronized boolean hasIncomingInvite() {
        return incomingInviteId != null && !incomingInviteId.isEmpty();
    }

    public synchronized String getIncomingInviteName() {
        return incomingInviteName == null || incomingInviteName.isEmpty() ? "Your partner" : incomingInviteName;
    }

    public synchronized boolean consumeIncomingInvitePopup() {
        boolean r = incomingInvitePopupPending;
        incomingInvitePopupPending = false;
        return r;
    }

    public synchronized void acceptTradeInvite() {
        String acceptedId = (incomingInviteId != null && !incomingInviteId.isEmpty()) ? incomingInviteId : liveTradeId;
        String savedPartnerPeer = !tradePartnerPeerId.isEmpty() ? tradePartnerPeerId
                : (incomingInviteFrom == null ? "" : incomingInviteFrom.trim());
        Bundle savedPartnerInv = livePartnerInventoryReceived ? livePartnerInventory.copy() : null;
        clearLiveTradeState();
        tradePartnerPeerId = savedPartnerPeer;
        liveTradeId = acceptedId == null ? "" : acceptedId;
        localTradeOpen = true;
        liveInitiator = false;
        liveRemoteClosed = false;
        logTradeTransition("accept", liveTradeId, tradePartnerPeerId, phase, liveMyOffer, livePartnerOffer);
        if (savedPartnerInv != null) {
            livePartnerInventory = savedPartnerInv;
            livePartnerInventoryReceived = true;
            livePartnerInventoryDirty = true;
        }
    }

    public synchronized void declineTradeInvite(Sender out) {
        String id = incomingInviteId;
        incomingInviteId = null;
        incomingInvitePopupPending = false;
        localTradeOpen = false;
        if (id != null && !id.isEmpty() && out != null) {
            emit(out, TradeProtocol.inviteDecline(id, TradeProtocol.WHY_DECLINED));
        }
        tradePartnerPeerId = "";
    }

    /** True while either player is actively packing, reviewing, or confirming a trade (holds both fleets in place). */
    public synchronized boolean isTradeSessionActive() {
        return localTradeOpen || hasIncomingInvite() || phase != Phase.IDLE;
    }

    // ------------------------------------------------------------------ incoming messages

    public synchronized void handle(MultiplayerMessage m, FleetAccess fleet, Sender out, long now) {
        if (m == null) return;
        String type = m.type;
        String id = m.get("id", "");
        String senderPeer = senderPeerOf(m);
        String to = m.get("to", "").trim();
        String me = localPeerIdSafe();
        // Addressed to another player: not ours.
        if (!to.isEmpty() && !me.isEmpty() && !to.equals(me) && !"local".equals(to)) return;
        if (TradeProtocol.TRADE_INVITE.equals(type)) {
            // A new invite from someone else while we already trade with a partner is answered busy,
            // but only when it is addressed to us; it never disturbs the running trade.
            if (isTradeSessionActive() && !tradePartnerPeerId.isEmpty() && !senderPeer.isEmpty()
                    && !senderPeer.equals(tradePartnerPeerId)) {
                if (!to.isEmpty() && out != null) {
                    out.send(TradeProtocol.inviteDecline(id, TradeProtocol.WHY_BUSY).put("to", senderPeer));
                }
                return;
            }
            if (phase == Phase.SET_ASIDE || phase == Phase.DELIVERED || isLocalPlayerBusyForTrade()) {
                MultiplayerMessage busy = TradeProtocol.inviteDecline(id, TradeProtocol.WHY_BUSY);
                if (!senderPeer.isEmpty()) busy.put("to", senderPeer);
                if (out != null) out.send(busy);
                return;
            }
            incomingInviteId = id;
            if (!senderPeer.isEmpty()) tradePartnerPeerId = senderPeer;
            incomingInviteFrom = m.get("from", "");
            incomingInviteName = m.get("name", "Your partner");
            incomingInvitePopupPending = !localTradeOpen;
            return;
        }
        // While a trade is active, ignore messages from anyone who is not our trade partner.
        if (!tradePartnerPeerId.isEmpty() && !senderPeer.isEmpty() && !senderPeer.equals(tradePartnerPeerId)
                && (isTradeSessionActive() || phase != Phase.IDLE)) {
            return;
        }
        if (TradeProtocol.TRADE_INVITE_DECLINE.equals(type)) {
            if (!isTradeSessionActive() && incomingInviteId == null && phase == Phase.IDLE) return;
            boolean wasOpen = localTradeOpen;
            clearLiveTradeState();
            if (wasOpen) liveRemoteClosed = true;
            String why = m.get("why", "");
            if (TradeProtocol.WHY_BUSY.equals(why)) {
                String who = LiveCombatController.peerName(m.get("peer", m.get("fromId", "")));
                lastResult = who + " is currently busy.";
                notes.add(lastResult);
            } else {
                lastResult = TradeProtocol.WHY_CANCELLED.equals(why) ? "Trade cancelled." : "Trade declined.";
            }
            return;
        }
        if (TradeProtocol.TRADE_INVENTORY_SNAPSHOT.equals(type)) {
            // Buffer snapshot even if invite hasn't been accepted yet so it's ready the instant the window opens!
            if (liveTradeId.isEmpty() && (incomingInviteId != null && incomingInviteId.equals(id))) {
                livePartnerInventory = TradeProtocol.decodeBundle(m.get("g", ""));
                livePartnerInventoryReceived = true;
                livePartnerInventoryDirty = true;
                return;
            }
            if (liveTradeId.isEmpty() && localTradeOpen && !id.isEmpty()) {
                liveTradeId = id;
            }
            if (liveTradeId.equals(id)) {
                livePartnerInventory = TradeProtocol.decodeBundle(m.get("g", ""));
                livePartnerInventoryReceived = true;
                livePartnerInventoryDirty = true;
                if (localTradeOpen && liveInitiator && !liveSnapshotResentOnce) {
                    liveSnapshotResentOnce = true;
                    liveNeedResendSnapshot = true;
                }
            }
            return;
        }
        if (TradeProtocol.TRADE_DELTA.equals(type)) {
            if (liveTradeId.isEmpty() && localTradeOpen && !id.isEmpty()) liveTradeId = id;
            if (!liveTradeId.equals(id)) return;
            long seq = m.getLong("seq", 0L);
            if (seq > 0L && seq <= liveLastRemoteSeq) return; // drop duplicate/out-of-order delta
            if (seq > 0L) liveLastRemoteSeq = seq;

            Bundle remoteGive = normalizeAuthoritativeOffer(TradeProtocol.decodeBundle(m.get("give", "")));
            Bundle remoteTake = normalizeAuthoritativeOffer(TradeProtocol.decodeBundle(m.get("take", "")));
            String prevSig = TradeProtocol.canonicalBundleString(liveMyOffer) + "#"
                    + TradeProtocol.canonicalBundleString(livePartnerOffer);
            String ch = m.get("ch", "");
            Bundle nextPartnerOffer;
            Bundle nextMyOffer;
            if (ch == null || ch.isEmpty()) {
                // Full authoritative update from partner (strictly idempotent replacement, never additive):
                // Partner's "give" is what partner gives me (livePartnerOffer).
                // Partner's "take" is what partner takes from me (liveMyOffer).
                nextPartnerOffer = remoteGive;
                nextMyOffer = remoteTake;
            } else {
                Set<String> keys = splitKeys(ch);
                nextPartnerOffer = normalizeAuthoritativeOffer(mergeKeys(livePartnerOffer, remoteGive, keys));
                nextMyOffer = normalizeAuthoritativeOffer(mergeKeys(liveMyOffer, remoteTake, keys));
            }
            livePartnerOffer = nextPartnerOffer;
            liveMyOffer = nextMyOffer;
            String nextSig = TradeProtocol.canonicalBundleString(liveMyOffer) + "#"
                    + TradeProtocol.canonicalBundleString(livePartnerOffer);
            if (!prevSig.equals(nextSig)) {
                // Anti-scam: ANY real remote change clears BOTH confirmations immediately!
                clearBothConfirmations();
                liveRemoteDeltaDirty = true;
            }
            return;
        }
        if (TradeProtocol.TRADE_LIVE_OFFER.equals(type)) {
            if (liveTradeId.isEmpty()) liveTradeId = id;
            if (liveTradeId.equals(id)) {
                String prevSig = TradeProtocol.canonicalBundleString(livePartnerOffer);
                livePartnerOffer = normalizeAuthoritativeOffer(TradeProtocol.decodeBundle(m.get("g", "")));
                String nextSig = TradeProtocol.canonicalBundleString(livePartnerOffer);
                if (!prevSig.equals(nextSig)) {
                    clearBothConfirmations();
                    liveRemoteDeltaDirty = true;
                }
            }
            return;
        }
        if (TradeProtocol.TRADE_CONFIRM.equals(type)) {
            if (liveTradeId.equals(id)) {
                livePartnerConfirmed = "1".equals(m.get("ok", "0"));
                livePartnerConfirmHash = livePartnerConfirmed ? m.get("hash", "") : "";
                if (liveMyConfirmed && livePartnerConfirmed && confirmHashesMatch()) {
                    liveBothConfirmedCommit = true;
                }
            }
            return;
        }
        if (TradeProtocol.TRADE_OFFER.equals(type)) {
            incomingInviteId = null;
            incomingInvitePopupPending = false;
            if (phase == Phase.SET_ASIDE || phase == Phase.DELIVERED || isLocalPlayerBusyForTrade()) {
                MultiplayerMessage busy = TradeProtocol.decline(id, TradeProtocol.WHY_BUSY);
                if (!senderPeer.isEmpty()) busy.put("to", senderPeer);
                if (out != null) out.send(busy);
                return;
            }
            if (phase == Phase.OFFER_SENT) {
                if (starter && tradeId != null && compareTradeIds(tradeId, id) > 0) {
                    MultiplayerMessage busy = TradeProtocol.decline(id, TradeProtocol.WHY_BUSY);
                    if (!senderPeer.isEmpty()) busy.put("to", senderPeer);
                    else if (!tradePartnerPeerId.isEmpty()) busy.put("to", tradePartnerPeerId);
                    if (out != null) out.send(busy);
                    return;
                }
                finish("");
                note("Your earlier trade offer was replaced by your partner's new offer.");
            } else if (phase == Phase.OFFER_RECEIVED) {
                finish("");
            }
            tradeId = id;
            starter = false;
            String fromName = m.get("from", "").trim();
            if (fromName.isEmpty()) fromName = "A player";
            senderName = fromName;
            senderPeerId = m.get("fromId", m.get("peer", ""));
            if (!senderPeer.isEmpty()) tradePartnerPeerId = senderPeer;
            theirs = TradeProtocol.decodeBundle(m.get("g", ""));
            mine = new Bundle();
            resetFlags();
            phase = Phase.OFFER_RECEIVED;
            phaseSinceMs = now;
            note(senderName + " has sent you a trade offer — approach their fleet and select Trade to review.");
            return;
        }
        if (tradeId == null || !tradeId.equals(id)) {
            if (TradeProtocol.TRADE_COMMIT.equals(type) && !liveTradeId.isEmpty() && liveTradeId.equals(id)) {
                earlyPartnerCommittedId = id;
                if (localTradeOpen && liveMyConfirmed && !liveMyConfirmHash.isEmpty()) {
                    livePartnerConfirmed = true;
                    livePartnerConfirmHash = liveMyConfirmHash;
                    liveBothConfirmedCommit = true;
                }
                return;
            }
            if (TradeProtocol.TRADE_COMMIT.equals(type) || TradeProtocol.TRADE_ACCEPT.equals(type)) {
                boolean addressedToMe = !to.isEmpty() || me.isEmpty()
                        || (!tradePartnerPeerId.isEmpty() && tradePartnerPeerId.equals(senderPeer))
                        || (!senderPeer.isEmpty() && senderPeer.equals(soleRemotePeerId()));
                if (addressedToMe) {
                    MultiplayerMessage ab = TradeProtocol.abort(id, TradeProtocol.WHY_CANCELLED);
                    if (!senderPeer.isEmpty()) ab.put("to", senderPeer);
                    else if (!tradePartnerPeerId.isEmpty()) ab.put("to", tradePartnerPeerId);
                    if (out != null) out.send(ab);
                }
            }
            return;
        }
        if (TradeProtocol.TRADE_ACCEPT.equals(type)) {
            if (phase != Phase.OFFER_SENT || !starter) return;
            theirs = TradeProtocol.decodeBundle(m.get("g", ""));
            if (!mine.isEmpty() && !fleet.take(mine)) {
                emit(out, TradeProtocol.abort(tradeId, TradeProtocol.WHY_MISSING));
                finish("Trade cancelled: you no longer have everything you offered.");
                return;
            }
            emit(out, TradeProtocol.commit(tradeId));
            phase = Phase.SET_ASIDE;
            phaseSinceMs = now;
            if (partnerCommitted) deliver(fleet, out);
        } else if (TradeProtocol.TRADE_COMMIT.equals(type)) {
            partnerCommitted = true;
            if (phase == Phase.SET_ASIDE) deliver(fleet, out);
        } else if (TradeProtocol.TRADE_DONE.equals(type)) {
            doneReceived = true;
            if (phase == Phase.DELIVERED) complete();
        } else if (TradeProtocol.TRADE_DECLINE.equals(type)) {
            if (phase == Phase.OFFER_SENT || phase == Phase.OFFER_RECEIVED) {
                String why = m.get("why", "");
                if (TradeProtocol.WHY_BUSY.equals(why)) finish(LiveCombatController.peerName(senderPeerId.isEmpty() ? m.get("peer", "") : senderPeerId) + " is currently busy.");
                else if (TradeProtocol.WHY_CANCELLED.equals(why)) finish("Your partner cancelled the trade.");
                else finish("Your partner declined the trade.");
            }
        } else if (TradeProtocol.TRADE_ABORT.equals(type)) {
            if (phase == Phase.DELIVERED && !finalized) {
                // Both sides already committed and goods were delivered — never undo on late ABORT.
                complete();
            } else if (phase != Phase.IDLE && !finalized) {
                undo(fleet);
                finish("Trade cancelled: " + friendlyWhy(m.get("why", "")) + ". Everything was returned.");
            }
        }
    }

    /** Merges only the entries matching keys from 'incoming' into 'current', leaving unrelated entries untouched. */
    /**
     * Pure: normalizes an authoritative offer bundle so each canonical key appears at most once
     * (idempotent replacement — prevents duplicate entries in a packet or replay from doubling stacks).
     */
    public static Bundle normalizeAuthoritativeOffer(Bundle in) {
        Bundle out = new Bundle();
        if (in == null || in.entries.isEmpty()) return out;
        java.util.LinkedHashMap<String, Entry> byKey = new java.util.LinkedHashMap<String, Entry>();
        for (Entry e : in.entries) {
            if (e == null || e.count <= 0 || Double.isNaN(e.count) || Double.isInfinite(e.count)) continue;
            byKey.put(e.canonicalKey(), new Entry(e.kind, e.type, e.id, e.data, e.count));
        }
        out.entries.addAll(byKey.values());
        return out;
    }

    static Bundle mergeKeys(Bundle current, Bundle incoming, Set<String> keys) {
        Bundle out = new Bundle();
        if (current != null) {
            for (Entry e : current.entries) {
                if (e != null && !keys.contains(e.canonicalKey())) {
                    out.entries.add(e);
                }
            }
        }
        if (incoming != null) {
            Bundle norm = normalizeAuthoritativeOffer(incoming);
            for (Entry e : norm.entries) {
                if (e != null && keys.contains(e.canonicalKey()) && e.count > 0) {
                    out.entries.add(e);
                }
            }
        }
        return normalizeAuthoritativeOffer(out);
    }

    private static String joinKeys(Set<String> keys) {
        if (keys == null || keys.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String k : keys) {
            if (k == null || k.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(k.replace(',', '_'));
        }
        return sb.toString();
    }

    private static Set<String> splitKeys(String csv) {
        return TradeProtocol.decodeKeyCsv(csv);
    }

    /** Compares trade numbers "t<time>_<counter>" by time, then counter. */
    static int compareTradeIds(String a, String b) {
        long[] x = tradeNumbers(a);
        long[] y = tradeNumbers(b);
        if (x[0] != y[0]) return x[0] < y[0] ? -1 : 1;
        if (x[1] != y[1]) return x[1] < y[1] ? -1 : 1;
        return String.valueOf(a).compareTo(String.valueOf(b));
    }

    private static long[] tradeNumbers(String id) {
        long[] out = {0L, 0L};
        if (id == null || !id.startsWith("t")) return out;
        int u = id.indexOf('_');
        try {
            if (u < 0) {
                out[0] = Long.parseLong(id.substring(1));
            } else {
                out[0] = Long.parseLong(id.substring(1, u));
                out[1] = Long.parseLong(id.substring(u + 1));
            }
        } catch (NumberFormatException e) {
            // keep zeros
        }
        return out;
    }

    private static String friendlyWhy(String why) {
        if (TradeProtocol.WHY_MISSING.equals(why)) return "some goods were no longer available";
        if (TradeProtocol.WHY_LEFT.equals(why)) return "your partner left";
        return "it was stopped";
    }

    private void deliver(FleetAccess fleet, Sender out) {
        if (delivered) return;
        if (!theirs.isEmpty()) fleet.give(theirs);
        delivered = true;
        phase = Phase.DELIVERED;
        logTradeTransition("deliver", tradeId, tradePartnerPeerId, phase, mine, theirs);
        emit(out, TradeProtocol.done(tradeId));
        if (doneReceived) complete();
    }

    private void complete() {
        finalized = true;
        finish("Trade complete. " + describeExchange());
    }

    private String describeExchange() {
        String a = describe(mine);
        String b = describe(theirs);
        if (a.isEmpty() && b.isEmpty()) return "";
        if (a.isEmpty()) return "You received " + b + ".";
        if (b.isEmpty()) return "You gave " + a + ".";
        return "You gave " + a + " and received " + b + ".";
    }

    /** Undoes a trade that did not finish: returns set-aside goods and takes back delivered goods. */
    private void undo(FleetAccess fleet) {
        if (finalized) return;
        if (delivered && !theirs.isEmpty()) fleet.takeBack(theirs);
        boolean setAside = phase == Phase.SET_ASIDE || phase == Phase.DELIVERED;
        if (setAside && !mine.isEmpty()) fleet.give(mine);
    }

    private void finish(String result) {
        lastResult = result == null ? "" : result;
        if (result != null && !result.isEmpty()) note(result);
        phase = Phase.IDLE;
        tradeId = null;
        tradePartnerPeerId = "";
        localTradeOpen = false;
        incomingInviteId = null;
        incomingInvitePopupPending = false;
        mine = new Bundle();
        theirs = new Bundle();
        resetFlags();
    }

    private void resetFlags() {
        partnerCommitted = false;
        doneReceived = false;
        finalized = false;
        delivered = false;
    }

    // ------------------------------------------------------------------ regular checks

    /** Called every frame: handles the connection ending and trades that wait too long. */
    public synchronized void advance(int linkEndSerial, boolean linked, FleetAccess fleet, Sender out, long now) {
        if (linkEndSerial != seenLinkEndSerial) {
            seenLinkEndSerial = linkEndSerial;
            onLinkEnded(fleet);
        }
        if ((phase != Phase.IDLE || localTradeOpen) && !linked) {
            onLinkEnded(fleet);
        }
        if (phase != Phase.IDLE && now - phaseSinceMs > TRADE_TIMEOUT_MS) {
            if (phase == Phase.DELIVERED) {
                // Both sides already committed and delivered — never undo on timeout; finalize idempotently.
                if (linked && tradeId != null && !tradeId.isEmpty()) {
                    emit(out, TradeProtocol.done(tradeId));
                }
                complete();
            } else if (phase == Phase.SET_ASIDE) {
                // Local side already committed — never undo on timeout (partner may have finalized).
                // Re-emit TRADE_COMMIT to reconcile while linked and wait for commit/abort.
                if (linked && tradeId != null && !tradeId.isEmpty()) {
                    emit(out, TradeProtocol.commit(tradeId));
                    phaseSinceMs = now;
                }
            } else {
                logTradeTransition("timeout", tradeId, tradePartnerPeerId, phase, mine, theirs);
                if (linked && tradeId != null && !tradeId.isEmpty()) {
                    emit(out, TradeProtocol.abort(tradeId, TradeProtocol.WHY_CANCELLED));
                }
                finish("Trade cancelled: your partner did not answer in time.");
            }
        }
    }

    /** The connection ended: undo any trade that was not finished and close any live trade window. */
    public synchronized void onLinkEnded(FleetAccess fleet) {
        if (localTradeOpen) {
            clearLiveTradeState();
            liveRemoteClosed = true;
        }
        if (phase == Phase.IDLE) return;
        boolean undone = phase == Phase.SET_ASIDE || phase == Phase.DELIVERED;
        if (!finalized) undo(fleet);
        finish(undone ? "Trade cancelled: the Multiplayer connection ended. Everything was returned."
                : "Trade cancelled: the Multiplayer connection ended.");
    }

    // ------------------------------------------------------------------ descriptions

    static final int DESCRIBE_MAX_ITEMS = 4;

    /** Plain description of goods, e.g. "5,000 credits, 20 supplies and ISS Midnight (Wolf-class)". Capped at 4 items plus "and N more". */
    public static String describe(Bundle b) {
        if (b == null || b.isEmpty()) return "";
        List<String> allParts = new ArrayList<String>();
        long c = b.credits();
        if (c > 0) allParts.add(String.format(java.util.Locale.US, "%,d", c) + " credits");
        for (Entry e : b.entries) {
            if (e.kind == 'i' && e.count > 0) {
                allParts.add(numText(e.count) + " " + itemName(e));
            }
        }
        for (Entry e : b.entries) {
            if (e.kind == 's') allParts.add(ShipTradeLabel.format(e));
        }
        List<String> parts;
        if (allParts.size() > DESCRIBE_MAX_ITEMS) {
            parts = new ArrayList<String>(DESCRIBE_MAX_ITEMS + 1);
            for (int i = 0; i < DESCRIBE_MAX_ITEMS; i++) parts.add(allParts.get(i));
            parts.add((allParts.size() - DESCRIBE_MAX_ITEMS) + " more");
        } else {
            parts = allParts;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(i == parts.size() - 1 ? " and " : ", ");
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    static String numText(double d) {
        return com.makethefuture.multiplayer.net.WireCodec.quantity(d);
    }

    private static boolean isLocalPlayerBusyForTrade() {
        try {
            com.fs.starfarer.api.campaign.SectorAPI sector = com.fs.starfarer.api.Global.getSector();
            if (sector == null) return false;
            String st = LocalFleetState.detectStatus();
            if (LocalFleetState.IN_COMBAT.equalsIgnoreCase(st)
                    || LocalFleetState.IN_MENU.equalsIgnoreCase(st)
                    || LocalFleetState.REFITTING.equalsIgnoreCase(st)) {
                return true;
            }
            com.fs.starfarer.api.campaign.CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                if (ui.getCurrentCoreTab() != null || ui.isShowingMenu()) return true;
                com.fs.starfarer.api.campaign.InteractionDialogAPI dlg = ui.getCurrentInteractionDialog();
                if (dlg != null && !(dlg.getPlugin() instanceof PartnerInteractionDialogPlugin)) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    static String itemName(Entry e) {
        String raw = e.id == null ? "" : e.id;
        String id = raw;
        int colon = id.indexOf(':');
        if (colon > 0) id = id.substring(0, colon);
        try {
            com.fs.starfarer.api.SettingsAPI settings = com.fs.starfarer.api.Global.getSettings();
            if (settings != null) {
                String t = e.type == null ? "" : e.type;
                if ("RESOURCES".equals(t)) {
                    com.fs.starfarer.api.campaign.econ.CommoditySpecAPI cs = settings.getCommoditySpec(id);
                    if (cs != null && cs.getName() != null && !cs.getName().isEmpty()) return cs.getName();
                } else if ("WEAPONS".equals(t)) {
                    com.fs.starfarer.api.loading.WeaponSpecAPI ws = settings.getWeaponSpec(id);
                    if (ws != null && ws.getWeaponName() != null && !ws.getWeaponName().isEmpty()) return ws.getWeaponName();
                } else if ("FIGHTER_CHIP".equals(t)) {
                    com.fs.starfarer.api.loading.FighterWingSpecAPI fs = settings.getFighterWingSpec(id);
                    if (fs != null && fs.getWingName() != null && !fs.getWingName().isEmpty()) return fs.getWingName();
                } else if ("SPECIAL".equals(t)) {
                    com.fs.starfarer.api.campaign.SpecialItemSpecAPI ss = settings.getSpecialItemSpec(id);
                    if (ss != null && ss.getName() != null && !ss.getName().isEmpty()) return ss.getName();
                }
            }
        } catch (RuntimeException ignored) {}
        return id.replace('_', ' ');
    }

    /** For tests: clears all trade & invite state. */
    public synchronized void resetForTests() {
        phase = Phase.IDLE;
        tradeId = null;
        clearLiveTradeState();
        liveRemoteClosed = false;
        lastResult = "";
        notes.clear();
    }

    /** Pure: compact one-line trade state transition summary for starsector.log post-mortem diagnostics. */
    public static String formatTradeTransition(String event, String tradeId, String targetPeer,
                                               Phase phase, Bundle myOffer, Bundle partnerOffer) {
        return "Multiplayer: trade event=" + (event == null ? "" : event)
                + " tradeId=" + (tradeId == null || tradeId.isEmpty() ? "-" : tradeId)
                + " target=" + (targetPeer == null || targetPeer.isEmpty() ? "-" : targetPeer)
                + " phase=" + (phase == null ? "IDLE" : phase.name())
                + " my(" + compactBundleCounts(myOffer) + ")"
                + " partner(" + compactBundleCounts(partnerOffer) + ")";
    }

    private static String compactBundleCounts(Bundle b) {
        if (b == null || b.isEmpty()) return "i=0,c=0,s=0";
        int items = 0;
        for (Entry e : b.entries) {
            if (e != null && e.kind == 'i' && e.count > 0) items += e.count;
        }
        return "i=" + items + ",c=" + b.credits() + ",s=" + b.shipCount();
    }

    private static void logTradeTransition(String event, String tradeId, String targetPeer,
                                           Phase phase, Bundle myOffer, Bundle partnerOffer) {
        try {
            org.apache.log4j.Logger.getLogger(PartnerTradeController.class).info(
                    formatTradeTransition(event, tradeId, targetPeer, phase, myOffer, partnerOffer));
        } catch (Throwable ignored) {}
    }
}
