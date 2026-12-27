package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.AtomicMarketTradeArbitrator;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogOption;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogSnapshot;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogueMirrorState;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.MarketTradeTxReq;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.MarketTradeTxResult;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.RestoreAction;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.RiderScreenStackGuard;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.SharedConflictArbitrator;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.SuggestResult;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.Surface;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.TabId;

/**
 * Runtime campaign controller for Real-Time Shared Screen Sync across Fleet, Officers, Refit,
 * Cargo, Colonies, Market Trade/Storage, Tier 2 surfaces, and 100% Vanilla Dialogue Mirroring.
 */
public final class SharedScreenSyncController {
    private static final Logger log = Logger.getLogger(SharedScreenSyncController.class);
    private static final long HOST_POLL_INTERVAL_MS = 250L;

    private static final SharedScreenSyncController INSTANCE = new SharedScreenSyncController();
    public static SharedScreenSyncController get() { return INSTANCE; }

    private final AtomicMarketTradeArbitrator marketArbitrator = new AtomicMarketTradeArbitrator(0L);
    private final SharedConflictArbitrator conflictArbitrator = new SharedConflictArbitrator();
    private final DialogueMirrorState dialogueState = new DialogueMirrorState();
    private final RiderScreenStackGuard screenGuard = new RiderScreenStackGuard();

    private RiderMirroredDialogPlugin activeRiderDialogPlugin = null;
    private CoreUITabId lastObservedRiderTab = null;
    private InteractionDialogAPI lastHostDialog = null;
    private long lastHostPollMs = 0L;
    private long lastDeltaRevision = 0L;

    private SharedScreenSyncController() {}

    public synchronized void reset() {
        activeRiderDialogPlugin = null;
        lastObservedRiderTab = null;
        lastHostDialog = null;
        lastHostPollMs = 0L;
        lastDeltaRevision = 0L;
        screenGuard.setHostInCampaignMap();
        screenGuard.setInMirroredDialogue(false);
        if (dialogueState.isActive()) dialogueState.closeDialog();
    }

    /** Clears rider dialogue mirror state when a live combat join/launch dismisses the mirrored dialog. */
    public synchronized void clearRiderMirroredDialogForCombat() {
        activeRiderDialogPlugin = null;
        screenGuard.setInMirroredDialogue(false);
    }

    public AtomicMarketTradeArbitrator getMarketArbitrator() { return marketArbitrator; }
    public SharedConflictArbitrator getConflictArbitrator() { return conflictArbitrator; }
    public DialogueMirrorState getDialogueState() { return dialogueState; }
    public RiderScreenStackGuard getScreenGuard() { return screenGuard; }

    public void advance(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null || !session.isLinked()) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null) return;

        List<MultiplayerMessage> msgs = session.drainSharedScreenMessages();
        boolean isHost = session.isHostSide();
        boolean isRider = !isHost && RiderFleetController.get().isLocalRider();

        if (isHost) {
            handleHostMessages(sector, session, ui, msgs);
            tickHostPolls(sector, session, ui);
        } else if (isRider) {
            handleRiderMessages(sector, session, ui, msgs);
            tickRiderScreenGuard(sector, ui);
        } else {
            // Own-Fleet players elsewhere are NEVER interrupted by Host dialogue mirrors;
            // still process relevant world/colony/market refresh deltas if their screen is open.
            for (MultiplayerMessage m : msgs) {
                if (SharedScreenSyncProtocol.SCREEN_SYNC_DELTA.equals(m.type)) {
                    Surface s = SharedScreenSyncProtocol.parseSurface(m.get("surface", ""));
                    if (s == Surface.COLONY || s == Surface.MARKET_TRADE
                            || s == Surface.PRODUCTION || s == Surface.BLUEPRINTS || s == Surface.INTEL) {
                        VanillaScreenRefreshBridge.refreshOpenSurface(ui, s);
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ Host Side

    private void handleHostMessages(SectorAPI sector, MultiplayerSession session, CampaignUIAPI ui,
            List<MultiplayerMessage> msgs) {
        Set<String> activeRiders = getActiveRiderPeerIds(session);
        marketArbitrator.setAuthorizedPeers(activeRiders);

        for (MultiplayerMessage m : msgs) {
            String peer = m.get("peer", "");
            if (SharedScreenSyncProtocol.MARKET_TRADE_TX_REQ.equals(m.type)) {
                MarketTradeTxReq req = MarketTradeTxReq.fromMessage(m);
                syncHostCreditsIntoArbitrator(sector);
                MarketTradeTxResult res = marketArbitrator.processTransaction(req, peer);
                session.sendTo(peer, res.toMessage());
                if (res.accepted) {
                    applyArbitratedCreditsToHost(sector, res.newCredits);
                    broadcastSurfaceDelta(session, Surface.MARKET_TRADE, req.marketId, req.submarketId);
                    broadcastSurfaceDelta(session, Surface.CARGO, "", "");
                    VanillaScreenRefreshBridge.refreshOpenSurface(ui, Surface.MARKET_TRADE);
                }
            } else if (SharedScreenSyncProtocol.DIALOG_SUGGEST.equals(m.type)) {
                int epoch = m.getInt("epoch", 0);
                String optId = m.get("optionId", "");
                String playerName = m.get("playerName", peer);
                boolean clear = m.getInt("clear", 0) != 0;
                SuggestResult sr = dialogueState.recordSuggestion(peer, playerName, epoch, optId, clear, activeRiders);
                if (sr.accepted) {
                    InteractionDialogAPI hostDialog = ui.getCurrentInteractionDialog();
                    if (hostDialog != null) {
                        String annotated = dialogueState.formatAnnotatedOptionLabel(optId);
                        List<String> suggesters = dialogueState.getSuggestersForOption(optId);
                        String tip = suggesters.isEmpty() ? "" : ("Suggested by: " + String.join(", ", suggesters));
                        VanillaScreenRefreshBridge.annotateNativeDialogOption(hostDialog, optId, annotated, tip);
                    }
                    sendToRidersOnly(session, activeRiders, dialogueState.buildSuggestSyncMessage());
                }
            }
        }
    }

    private void tickHostPolls(SectorAPI sector, MultiplayerSession session, CampaignUIAPI ui) {
        long now = System.currentTimeMillis();
        if (now - lastHostPollMs < HOST_POLL_INTERVAL_MS) return;
        lastHostPollMs = now;

        Set<String> activeRiders = getActiveRiderPeerIds(session);
        if (activeRiders.isEmpty()) return;

        // Track Host's active InteractionDialogAPI for Ride-Along dialogue mirroring
        InteractionDialogAPI dlg = ui.getCurrentInteractionDialog();
        if (dlg != null && dlg != lastHostDialog) {
            lastHostDialog = dlg;
            SectorEntityToken target = dlg.getInteractionTarget();
            String entityId = target != null ? target.getId() : "";
            String entityName = target != null && target.getName() != null ? target.getName() : "Station";
            String prompt = dlg.getPromptText() != null ? dlg.getPromptText() : "";
            boolean npcHold = NpcMirrorController.get().isLocalNpcDialogHoldActive();
            List<DialogOption> opts = Collections.emptyList();
            List<String> paras = Collections.singletonList("Host is speaking with " + entityName + ".");
            dialogueState.openOrAdvanceDialog(entityId, entityName, prompt, npcHold, paras, opts);
            DialogSnapshot snap = dialogueState.getSnapshot();
            if (snap != null) {
                sendToRidersOnly(session, activeRiders, snap.toMessage());
            }
        } else if (dlg == null && lastHostDialog != null) {
            lastHostDialog = null;
            dialogueState.closeDialog();
            DialogSnapshot closed = dialogueState.getSnapshot();
            if (closed != null) {
                sendToRidersOnly(session, activeRiders, closed.toMessage());
            }
        }

        // Notify riders of active sub-second screen updates when Host has a shared tab open
        CoreUITabId hostTab = ui.getCurrentCoreTab();
        if (hostTab == CoreUITabId.REFIT) {
            broadcastSurfaceDelta(session, Surface.REFIT, "", "");
        } else if (hostTab == CoreUITabId.FLEET) {
            broadcastSurfaceDelta(session, Surface.FLEET, "", "");
        } else if (hostTab == CoreUITabId.CARGO) {
            SubmarketAPI sub = VanillaScreenRefreshBridge.getActiveSubmarket(ui);
            broadcastSurfaceDelta(session, sub != null ? Surface.MARKET_TRADE : Surface.CARGO,
                    sub != null && sub.getMarket() != null ? sub.getMarket().getId() : "",
                    sub != null ? sub.getSpecId() : "");
        } else if (hostTab == CoreUITabId.OUTPOSTS) {
            broadcastSurfaceDelta(session, Surface.COLONY, "", "");
        }
    }

    public void broadcastSurfaceDelta(MultiplayerSession session, Surface surface, String entityId, String detail) {
        if (session == null || !session.isHostSide() || !session.isLinked()) return;
        lastDeltaRevision++;
        session.send(SharedScreenSyncProtocol.buildScreenDelta(surface, lastDeltaRevision, entityId, detail));
    }

    private void sendToRidersOnly(MultiplayerSession session, Set<String> activeRiders, MultiplayerMessage m) {
        for (String riderId : activeRiders) {
            if (DialogueMirrorState.shouldMirrorToPeer(riderId, true)) {
                session.sendTo(riderId, m);
            }
        }
    }

    private Set<String> getActiveRiderPeerIds(MultiplayerSession session) {
        Set<String> out = new LinkedHashSet<String>();
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && rp.id != null && !rp.id.isEmpty()
                    && MultiplayerSession.HOST_PEER_ID.equals(rp.riderOf)) {
                out.add(rp.id);
            }
        }
        return out;
    }

    private void syncHostCreditsIntoArbitrator(SectorAPI sector) {
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf != null && pf.getCargo() != null && pf.getCargo().getCredits() != null) {
            marketArbitrator.setCredits((long) pf.getCargo().getCredits().get());
        }
    }

    private void applyArbitratedCreditsToHost(SectorAPI sector, long credits) {
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf != null && pf.getCargo() != null && pf.getCargo().getCredits() != null) {
            pf.getCargo().getCredits().set((float) credits);
        }
    }

    // ------------------------------------------------------------------ Rider Side

    private void handleRiderMessages(SectorAPI sector, MultiplayerSession session, CampaignUIAPI ui,
            List<MultiplayerMessage> msgs) {
        for (MultiplayerMessage m : msgs) {
            if (SharedScreenSyncProtocol.SCREEN_SYNC_DELTA.equals(m.type)) {
                Surface s = SharedScreenSyncProtocol.parseSurface(m.get("surface", ""));
                if (s != null) {
                    VanillaScreenRefreshBridge.refreshOpenSurface(ui, s);
                }
            } else if (SharedScreenSyncProtocol.DIALOG_MIRROR_STATE.equals(m.type)) {
                DialogSnapshot snap = DialogSnapshot.fromMessage(m);
                if (snap == null) continue;
                if (snap.active && !LiveCombatGame.isLaunchOrCombatJoinActive()) {
                    screenGuard.setHostInDialogue(snap.epoch, snap.entityId);
                    if (activeRiderDialogPlugin == null || ui.getCurrentInteractionDialog() == null) {
                        if (ui.getCurrentCoreTab() == null) {
                            activeRiderDialogPlugin = new RiderMirroredDialogPlugin(snap);
                            SectorEntityToken target = snap.entityId.isEmpty() ? null : sector.getEntityById(snap.entityId);
                            if (target == null) target = sector.getPlayerFleet();
                            ui.showInteractionDialog(activeRiderDialogPlugin, target);
                            screenGuard.setInMirroredDialogue(true);
                        } else {
                            // Rider currently has a CoreUITab open; store plugin so closing the tab restores it
                            activeRiderDialogPlugin = new RiderMirroredDialogPlugin(snap);
                        }
                    } else {
                        activeRiderDialogPlugin.applySnapshot(snap);
                    }
                } else {
                    screenGuard.setHostInCampaignMap();
                    screenGuard.setInMirroredDialogue(false);
                    if (activeRiderDialogPlugin != null) {
                        activeRiderDialogPlugin.applySnapshot(snap);
                        activeRiderDialogPlugin = null;
                    }
                }
            } else if (SharedScreenSyncProtocol.DIALOG_SUGGEST_SYNC.equals(m.type)) {
                if (activeRiderDialogPlugin != null) {
                    int epoch = m.getInt("epoch", 0);
                    activeRiderDialogPlugin.applySuggestionTags(epoch, DialogueMirrorState.parseSuggestSyncTags(m));
                }
            }
        }
    }

    private void tickRiderScreenGuard(SectorAPI sector, CampaignUIAPI ui) {
        CoreUITabId nowTab = ui.getCurrentCoreTab();
        if (nowTab != lastObservedRiderTab) {
            if (nowTab != null) {
                TabId tid = VanillaScreenRefreshBridge.toProtocolTabId(nowTab);
                if (tid != null) screenGuard.onRiderOpenTab(tid);
            } else if (lastObservedRiderTab != null) {
                TabId closed = VanillaScreenRefreshBridge.toProtocolTabId(lastObservedRiderTab);
                RestoreAction action = screenGuard.onRiderCloseTab(closed);
                if (action == RestoreAction.RESTORE_DIALOGUE && activeRiderDialogPlugin != null
                        && !LiveCombatGame.isLaunchOrCombatJoinActive()
                        && ui.getCurrentInteractionDialog() == null) {
                    SectorEntityToken target = sector.getPlayerFleet();
                    ui.showInteractionDialog(activeRiderDialogPlugin, target);
                } else if (action == RestoreAction.RESTORE_MARKET_SUBMARKET) {
                    ui.showCoreUITab(CoreUITabId.CARGO);
                }
            }
            lastObservedRiderTab = nowTab;
        }
    }
}
