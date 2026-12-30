package com.makethefuture.multiplayer;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorAPI;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.SharedFleetProtocol;

/**
 * Rider trade initiation + Host stationarity lock (RIDE_IN_HOST_FLEET_DESIGN.md Section 13, Trade UI).
 *
 * Rider: a left-click on an Own Fleet player's stand-in fleet opens the partner menu directly (the rider's
 * fleet never moves). Opening the partner menu or a trade takes the shared fleet's single-editor lock, so
 * only one member of the shared fleet trades or edits at a time. While the rider's trade is active the rider
 * tells the Host (RIDER_TRADE_HOLD); when it ends the rider pushes the shared fleet back to the Host.
 *
 * Host: trades and incoming trade requests use the same single-editor lock. While any rider's trade is
 * active the Host's fleet is held stationary with an on-screen notice.
 *
 * Incoming trade requests addressed to the Host's fleet stay with the Host.
 */
public final class RiderTradeLockController {
    private static final Logger log = Global.getLogger(RiderTradeLockController.class);
    private static final RiderTradeLockController INSTANCE = new RiderTradeLockController();
    public static RiderTradeLockController get() { return INSTANCE; }
    private RiderTradeLockController() {}

    /** Rider: stand-in fleet clicked, waiting for the trade lock before the partner menu opens. */
    private CampaignFleetAPI pendingOpenFleet = null;
    private String pendingOpenPeer = "";
    /** Local: the partner menu was opened / kept under the trade lock. */
    private boolean menuLockHeld = false;
    private boolean tradeWasActive = false;
    private String tradePartnerPeer = "";
    private String tradePartnerName = "";
    private String lastTradeResult = "";
    private boolean holdSent = false;

    /** Host: rider peer id -> partner name for riders whose trade is active. */
    private final Map<String, String> riderTrades = new LinkedHashMap<String, String>();
    private boolean hostHoldActive = false;

    public synchronized void reset() {
        pendingOpenFleet = null;
        pendingOpenPeer = "";
        menuLockHeld = false;
        tradeWasActive = false;
        holdSent = false;
        riderTrades.clear();
        hostHoldActive = false;
    }

    // ------------------------------------------------------------------ rider left-click

    /**
     * Rider input: a left-click in open flight. Returns true when the click landed on an Own Fleet player's
     * stand-in fleet and was taken over (the caller consumes it so the fleet never moves).
     */
    public boolean onRiderLeftClick(SectorAPI sector, float screenX, float screenY, boolean down) {
        if (MultiplayerSession.get().isLocalSpectator()) return false;
        if (sector == null || !RiderFleetController.get().isLocalRider()) return false;
        CampaignFleetAPI target = MultiplayerHotkeyListener.partnerFleetUnderCursor(sector, screenX, screenY);
        if (target == null) return false;
        String peer = PartnerFleetController.peerIdOf(target);
        MultiplayerSession session = MultiplayerSession.get();
        String riderOf = peer == null ? "" : session.getPeerRiderOf(peer);
        if (!SharedFleetProtocol.riderMayOpenPartnerMenu(peer, riderOf, RiderFleetController.get().getLocalRiderOf())) {
            return false;
        }
        if (!down) return true; // swallow the matching release too
        return beginRiderPartnerMenu(sector, target, peer);
    }

    /**
     * Rider input: clicking an Own Fleet player's name in the Players HUD opens the partner menu for trade
     * directly when they are in the same star system, under the same single-editor lock as a map click.
     */
    public boolean onRiderHudClick(SectorAPI sector, String targetPeerId, PartnerFleetRegistry registry) {
        if (MultiplayerSession.get().isLocalSpectator()) return false;
        if (sector == null || targetPeerId == null || targetPeerId.isEmpty()) return false;
        if (!RiderFleetController.get().isLocalRider()) return false;
        MultiplayerSession session = MultiplayerSession.get();
        String riderOf = session.getPeerRiderOf(targetPeerId);
        if (!SharedFleetProtocol.riderMayOpenPartnerMenu(targetPeerId, riderOf, RiderFleetController.get().getLocalRiderOf())) {
            return false;
        }
        CampaignFleetAPI target = registry == null ? null : registry.getFleetForPeer(targetPeerId);
        CampaignFleetAPI me = sector.getPlayerFleet();
        boolean sameLoc = target != null && target.isAlive() && target.getContainingLocation() != null
                && me != null && target.getContainingLocation() == me.getContainingLocation();
        if (!sameLoc) {
            String who = session.displayNameForPeer(targetPeerId);
            String msg = who + " must be in the same star system to trade.";
            try {
                CampaignUIAPI ui = sector.getCampaignUI();
                MultiplayerChatUI.recordSystemNotice(msg);
                if (ui != null) ui.addMessage("Multiplayer: " + msg, com.fs.starfarer.api.util.Misc.getHighlightColor());
            } catch (RuntimeException ignored) {}
            return true;
        }
        return beginRiderPartnerMenu(sector, target, targetPeerId);
    }

    private boolean beginRiderPartnerMenu(SectorAPI sector, CampaignFleetAPI target, String peer) {
        MultiplayerSession session = MultiplayerSession.get();
        String name = session.displayNameForPeer(peer);
        int lock = SharedFleetMirrorController.get().requestTradeLock(sector);
        if (lock < 0) {
            refuse(sector, SharedFleetMirrorController.get().tradeLockHolderName(session));
            SharedFleetMirrorController.get().endTradeLock(sector, false);
            return true;
        }
        if (lock == 0) {
            synchronized (this) { pendingOpenFleet = target; pendingOpenPeer = peer; }
            log.info("Multiplayer: rider trade menu waiting for shared fleet lock | partner=" + peer);
            return true;
        }
        openPartnerMenu(sector, target, peer, name);
        return true;
    }

    private void openPartnerMenu(SectorAPI sector, CampaignFleetAPI target, String peer, String name) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null || target == null || !target.isAlive()) {
                SharedFleetMirrorController.get().endTradeLock(sector, false);
                return;
            }
            if (ui.showInteractionDialog(new PartnerInteractionDialogPlugin(), target)) {
                synchronized (this) { menuLockHeld = true; }
                log.info("Multiplayer: rider opened partner menu for trade | partner=" + peer + " name=" + name);
            } else {
                SharedFleetMirrorController.get().endTradeLock(sector, false);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: rider partner menu failed to open", e);
            SharedFleetMirrorController.get().endTradeLock(sector, false);
        }
    }

    // ------------------------------------------------------------------ trade start gate

    /**
     * Called before the local player starts or accepts a trade. Returns true when the trade may proceed.
     * Members of a shared fleet (Host with riders, or a rider) must hold the single-editor lock.
     */
    public boolean allowTradeStart(String partnerName) {
        try {
            SectorAPI sector = Global.getSector();
            MultiplayerSession session = MultiplayerSession.get();
            if (session != null && session.isLinked() && session.isLocalSpectator()) {
                try {
                    String text = SessionAuthorityPolicy.spectatorReadOnlyNotice();
                    MultiplayerChatUI.recordSystemNotice(text);
                    CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
                    if (ui != null) ui.addMessage("Multiplayer: " + text, Misc_negative());
                } catch (RuntimeException ignored) {}
                return false;
            }
            SharedFleetMirrorController mirror = SharedFleetMirrorController.get();
            if (sector == null || !mirror.sharedFleetActive(session)) return true;
            boolean rider = !session.isHostSide();
            int lock = mirror.requestTradeLock(sector);
            if (lock == 1) {
                synchronized (this) { menuLockHeld = true; }
                return true;
            }
            String holder = mirror.tradeLockHolderName(session);
            refuse(sector, holder);
            if (lock < 0) mirror.endTradeLock(sector, false);
            log.info("Multiplayer: trade blocked, shared fleet is being managed by someone else | holder=" + holder
                    + " partner=" + partnerName + (lock == 0 ? " reason=lock-pending" : ""));
            return false;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: trade blocked because the shared fleet lock could not be verified | partner="
                    + partnerName + " error=" + e);
            try {
                SharedFleetMirrorController.get().endTradeLock(Global.getSector(), false);
            } catch (RuntimeException releaseError) {
                log.warn("Multiplayer: could not release shared fleet lock after blocked trade | error=" + releaseError);
            }
            return false;
        }
    }

    private void refuse(SectorAPI sector, String holder) {
        try {
            String text = SharedFleetProtocol.lockedByNotice(holder);
            MultiplayerChatUI.recordSystemNotice(text);
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null) ui.addMessage("Multiplayer: " + text, Misc_negative());
        } catch (RuntimeException ignored) {}
    }

    private static java.awt.Color Misc_negative() {
        return com.fs.starfarer.api.util.Misc.getNegativeHighlightColor();
    }

    // ------------------------------------------------------------------ tick

    public void advance(SectorAPI sector) {
        if (sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        if (!session.isLinked()) {
            if (holdSent || hostHoldActive || menuLockHeld || pendingOpenFleet != null) reset();
            return;
        }
        if (session.isHostSide()) advanceHost(sector, session);
        else if (RiderFleetController.get().isLocalRider()) advanceRider(sector, session);
    }

    private static boolean partnerMenuOpen(SectorAPI sector) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            InteractionDialogAPI d = ui == null ? null : ui.getCurrentInteractionDialog();
            return d != null && d.getPlugin() instanceof PartnerInteractionDialogPlugin;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean tradeActive() {
        return PartnerTradeController.get().isTradeSessionActive() || NativeTradeSession.isOpen();
    }

    private void advanceRider(SectorAPI sector, MultiplayerSession session) {
        SharedFleetMirrorController mirror = SharedFleetMirrorController.get();
        PartnerTradeController trade = PartnerTradeController.get();

        // Pending partner menu waiting for the lock.
        CampaignFleetAPI pending;
        String pendingPeer;
        synchronized (this) { pending = pendingOpenFleet; pendingPeer = pendingOpenPeer; }
        if (pending != null) {
            int lock = mirror.requestTradeLock(sector);
            if (lock != 0) {
                synchronized (this) { pendingOpenFleet = null; pendingOpenPeer = ""; }
                if (lock == 1) {
                    openPartnerMenu(sector, pending, pendingPeer, session.displayNameForPeer(pendingPeer));
                } else {
                    refuse(sector, mirror.tradeLockHolderName(session));
                    mirror.endTradeLock(sector, false);
                    log.info("Multiplayer: rider trade menu refused, shared fleet managed by someone else | partner=" + pendingPeer);
                }
            }
        }

        boolean active = tradeActive();
        boolean menu = partnerMenuOpen(sector);
        String partnerPeer = trade.getTradePartnerPeerId();
        if (active && partnerPeer != null && !partnerPeer.isEmpty()) {
            tradePartnerPeer = partnerPeer;
            tradePartnerName = session.displayNameForPeer(partnerPeer);
        }
        String lr = trade.getLastResult();
        if (lr != null && !lr.isEmpty()) lastTradeResult = lr;

        // Tell the Host while the trade itself is active (not merely the partner menu).
        boolean nativeOrLive = active && !trade.hasIncomingInvite() || NativeTradeSession.isOpen();
        if (nativeOrLive && !holdSent) {
            holdSent = true;
            lastTradeResult = ""; // ignore the result of an earlier trade
            sendHold(session, true, tradePartnerName);
            log.info("Multiplayer: rider trade started | partner=" + tradePartnerPeer + " name=" + tradePartnerName);
        }

        if (tradeWasActive && !active) {
            boolean completed = lastTradeResult.startsWith("Trade complete");
            if (holdSent) {
                holdSent = false;
                sendHold(session, false, tradePartnerName);
            }
            if (completed) {
                String summary = SharedFleetProtocol.riderTradeChatSummary(session.myDisplayName(), tradePartnerName, lastTradeResult);
                session.broadcastSystemChat(summary);
                log.info("Multiplayer: rider trade completed | partner=" + tradePartnerPeer + " result=" + lastTradeResult);
            } else {
                log.info("Multiplayer: rider trade ended without completion | partner=" + tradePartnerPeer);
            }
            lastTradeResult = "";
            if (!menu) {
                synchronized (this) { menuLockHeld = false; }
                mirror.endTradeLock(sector, true);
            }
        }
        tradeWasActive = active;

        // Partner menu closed without a trade: release the lock taken for it.
        boolean held;
        synchronized (this) { held = menuLockHeld; }
        boolean waiting;
        synchronized (this) { waiting = pendingOpenFleet != null; }
        if (held && !menu && !active && !waiting) {
            synchronized (this) { menuLockHeld = false; }
            mirror.endTradeLock(sector, true);
        }
    }

    private void sendHold(MultiplayerSession session, boolean active, String partnerName) {
        session.send(new MultiplayerMessage(SharedFleetProtocol.RIDER_TRADE_HOLD)
                .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", session.getMyPeerId())
                .put("active", active ? "1" : "0").put("partner", partnerName == null ? "" : partnerName));
    }

    /** Host: messages from riders (called by SharedFleetMirrorController for RIDER_TRADE_HOLD). */
    public void onRiderTradeHold(MultiplayerSession session, MultiplayerMessage m) {
        if (m == null || session == null || !session.isHostSide()) return;
        String from = m.get("peer", "").trim();
        if (from.isEmpty()) return;
        boolean active = "1".equals(m.get("active", "0"));
        String riderName = session.displayNameForPeer(from);
        String partner = m.get("partner", "");
        synchronized (this) {
            if (active) riderTrades.put(from, partner);
            else riderTrades.remove(from);
        }
        if (active) log.info("Multiplayer: rider trade hold received | rider=" + from + " name=" + riderName + " partner=" + partner);
        else log.info("Multiplayer: rider trade hold ended | rider=" + from);
    }

    /**
     * Host disconnect recovery: drops the rider trade lock state and the Host trade-stationarity hold so
     * neither side is left with a locked trade UI or an immobile fleet.
     */
    public void clearForDisconnect() {
        boolean had;
        synchronized (this) { had = holdSent || hostHoldActive || menuLockHeld || !riderTrades.isEmpty(); }
        reset();
        synchronized (this) { hostKeptLock = false; }
        if (had) log.info("Multiplayer: rider trade lock and stationarity hold cleared | reason=host-disconnect");
    }

    /** Host: a rider disconnected; drop any trade hold it had. */
    public void onPeerDisconnected(String peerId) {
        if (peerId == null) return;
        boolean removed;
        synchronized (this) { removed = riderTrades.remove(peerId) != null; }
        if (removed) log.info("Multiplayer: rider trade hold cleared | rider=" + peerId + " reason=disconnect");
    }

    private void advanceHost(SectorAPI sector, MultiplayerSession session) {
        SharedFleetMirrorController mirror = SharedFleetMirrorController.get();
        // Drop holds from riders that are no longer connected.
        String dropped = null;
        synchronized (this) {
            Iterator<Map.Entry<String, String>> it = riderTrades.entrySet().iterator();
            while (it.hasNext()) {
                String id = it.next().getKey();
                boolean live = false;
                for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                    if (rp != null && id.equals(rp.id)) { live = true; break; }
                }
                if (!live) { it.remove(); dropped = id; }
            }
        }
        if (dropped != null) log.info("Multiplayer: rider trade hold cleared | rider=" + dropped + " reason=disconnect");

        String holderId = "";
        String partner = "";
        synchronized (this) {
            if (!riderTrades.isEmpty()) {
                Map.Entry<String, String> e = riderTrades.entrySet().iterator().next();
                holderId = e.getKey();
                partner = e.getValue();
            }
        }
        if (!holderId.isEmpty()) {
            NativeTradeSession.holdFleetStationary(sector.getPlayerFleet());
            if (!hostHoldActive) {
                hostHoldActive = true;
                String notice = SharedFleetProtocol.riderTradeHoldNotice(session.displayNameForPeer(holderId), partner);
                try {
                    CampaignUIAPI ui = sector.getCampaignUI();
                    if (ui != null) ui.addMessage("Multiplayer: " + notice, com.fs.starfarer.api.util.Misc.getHighlightColor());
                } catch (RuntimeException ignored) {}
                log.info("Multiplayer: Host fleet held stationary for rider trade | rider=" + holderId);
            }
        } else if (hostHoldActive) {
            hostHoldActive = false;
            log.info("Multiplayer: Host fleet stationarity released after rider trade");
        }

        // Host side: keep the single-editor lock while the Host's own partner menu or trade is open.
        boolean active = tradeActive();
        boolean menu = partnerMenuOpen(sector);
        if (mirror.sharedFleetActive(session) && (active || menu)) {
            if (!mirror.isTradeLockWanted() && mirror.requestTradeLock(sector) < 0) {
                // Another member holds the lock: the trade start gate already refused; nothing to keep.
            }
            hostKeptLock = mirror.isTradeLockWanted();
        } else if (hostKeptLock) {
            hostKeptLock = false;
            mirror.endTradeLock(sector, false);
        }
    }
    private boolean hostKeptLock = false;

}
