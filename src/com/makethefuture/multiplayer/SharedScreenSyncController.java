package com.makethefuture.multiplayer;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoAPI.CargoItemType;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;

import com.makethefuture.multiplayer.HostDialogMirrorBridge.ScrapedDialog;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.AtomicMarketTradeArbitrator;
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
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.TradeOp;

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
    private final HostDialogMirrorBridge hostDialogBridge = new HostDialogMirrorBridge();

    private RiderMirroredDialogPlugin activeRiderDialogPlugin = null;
    private DialogSnapshot latestRiderSnapshot = null;
    private boolean pendingRiderDialogRetry = false;
    private boolean riderOptedOutOfCurrentDialogue = false;
    private int optedOutDialogSessionId = 0;
    private String riderStandaloneMarketId = "";
    private String riderStandaloneMarketEntityId = "";

    public static final float RIDER_MARKET_DOCKING_MARGIN = 220f;

    /** Pure: true while the Host remains within docking range of the station whose market a Rider has open. */
    public static boolean isHostWithinMarketDockingRange(
            float hostX, float hostY, float stationX, float stationY, float stationRadius) {
        float maxDist = Math.max(0f, stationRadius) + RIDER_MARKET_DOCKING_MARGIN;
        float dx = hostX - stationX;
        float dy = hostY - stationY;
        return (dx * dx + dy * dy) <= (maxDist * maxDist);
    }
    private CoreUITabId lastObservedRiderTab = null;
    private InteractionDialogAPI lastHostDialog = null;
    private final Set<String> lastMirroredRiders = new LinkedHashSet<String>();
    private String lastHostMarketId = "";
    private String lastHostSubmarketId = "";
    private long lastHostPollMs = 0L;
    private long lastDeltaRevision = 0L;
    private volatile boolean pendingDisconnectCleanup = false;
    private int lastLinkSerial = -1;
    private int lastAcceptedRiderEpoch = 0;
    private int lastClosedRiderEpoch = 0;
    private int lastUnexpectedCloseLoggedEpoch = 0;

    private SharedScreenSyncController() {}

    public synchronized void reset() {
        activeRiderDialogPlugin = null;
        latestRiderSnapshot = null;
        pendingRiderDialogRetry = false;
        riderStandaloneMarketId = "";
        riderStandaloneMarketEntityId = "";
        clearRiderDialogueOptOut();
        lastObservedRiderTab = null;
        lastHostDialog = null;
        lastMirroredRiders.clear();
        lastHostMarketId = "";
        lastHostSubmarketId = "";
        lastHostPollMs = 0L;
        lastDeltaRevision = 0L;
        pendingDisconnectCleanup = false;
        lastLinkSerial = -1;
        lastAcceptedRiderEpoch = 0;
        lastClosedRiderEpoch = 0;
        lastUnexpectedCloseLoggedEpoch = 0;
        hostDialogBridge.reset();
        screenGuard.setHostInCampaignMap();
        screenGuard.setInMirroredDialogue(false);
        if (dialogueState.isActive()) dialogueState.closeDialog();
    }

    /**
     * Thread-safe session-shutdown hook (may run off the game thread). Marks pending UI teardown
     * so the next campaign game-thread tick cleanly dismisses any open mirrored Comm Directory and dialog.
     */
    public synchronized void onSessionDisconnect() {
        pendingDisconnectCleanup = true;
        latestRiderSnapshot = null;
        pendingRiderDialogRetry = false;
        clearRiderDialogueOptOut();
        lastAcceptedRiderEpoch = 0;
        lastClosedRiderEpoch = 0;
        lastUnexpectedCloseLoggedEpoch = 0;
        lastLinkSerial = -1;
        lastHostDialog = null;
        lastMirroredRiders.clear();
        hostDialogBridge.reset();
        screenGuard.setHostInCampaignMap();
        screenGuard.setInMirroredDialogue(false);
        if (dialogueState.isActive()) dialogueState.closeDialog();
    }

    /**
     * Game-thread disconnect cleanup: dismisses any open mirrored Comm Directory popup first,
     * then any open mirrored InteractionDialogAPI, and resets mirror & epoch state.
     */
    public synchronized void onCampaignDisconnect(SectorAPI sector) {
        RiderMirroredDialogPlugin plugin = activeRiderDialogPlugin;
        activeRiderDialogPlugin = null;
        if (plugin != null) {
            plugin.dismissForDisconnect();
        }
        if (sector != null && sector.getCampaignUI() != null) {
            try {
                InteractionDialogAPI cur = sector.getCampaignUI().getCurrentInteractionDialog();
                if (cur != null && cur.getPlugin() instanceof RiderMirroredDialogPlugin) {
                    RiderMirroredDialogPlugin curPlugin = (RiderMirroredDialogPlugin) cur.getPlugin();
                    if (curPlugin != plugin) {
                        curPlugin.dismissForDisconnect();
                    }
                    if (!cur.isBeingDismissed2()) {
                        cur.dismiss();
                    }
                }
            } catch (RuntimeException ex) {
                log.debug("Multiplayer: disconnect mirrored dialog teardown error: " + ex);
            }
        }
        latestRiderSnapshot = null;
        pendingRiderDialogRetry = false;
        riderStandaloneMarketId = "";
        riderStandaloneMarketEntityId = "";
        clearRiderDialogueOptOut();
        lastObservedRiderTab = null;
        lastHostDialog = null;
        lastMirroredRiders.clear();
        lastHostMarketId = "";
        lastHostSubmarketId = "";
        pendingDisconnectCleanup = false;
        lastLinkSerial = -1;
        lastAcceptedRiderEpoch = 0;
        lastClosedRiderEpoch = 0;
        lastUnexpectedCloseLoggedEpoch = 0;
        hostDialogBridge.reset();
        screenGuard.setHostInCampaignMap();
        screenGuard.setInMirroredDialogue(false);
        if (dialogueState.isActive()) dialogueState.closeDialog();
    }

    private boolean isMirroredDialogOpen(SectorAPI sector) {
        if (sector == null || sector.getCampaignUI() == null) return false;
        InteractionDialogAPI cur = sector.getCampaignUI().getCurrentInteractionDialog();
        return cur != null && !cur.isBeingDismissed2() && cur.getPlugin() instanceof RiderMirroredDialogPlugin;
    }

    /** Clears rider dialogue mirror state when a live combat join/launch dismisses the mirrored dialog. */
    public synchronized void clearRiderMirroredDialogForCombat() {
        activeRiderDialogPlugin = null;
        latestRiderSnapshot = null;
        riderStandaloneMarketId = "";
        riderStandaloneMarketEntityId = "";
        clearRiderDialogueOptOut();
        screenGuard.setInMirroredDialogue(false);
    }

    /**
     * Host side: called from CombatLockdownPlugin when the Host enters GameState.COMBAT
     * (where campaign scripts pause), immediately closing any active mirrored dialogue on Riders.
     */
    public synchronized void dismissHostDialogueForCombat(MultiplayerSession session) {
        if (session == null || !session.isLinked() || !session.isHostSide()) return;
        if (lastHostDialog == null && !dialogueState.isActive()) return;
        lastHostDialog = null;
        lastMirroredRiders.clear();
        hostDialogBridge.reset();
        dialogueState.closeDialog();
        DialogSnapshot closed = dialogueState.getSnapshot();
        if (closed != null) {
            Set<String> recipients = getMirrorRecipientPeerIds(session);
            sendToRidersOnly(session, recipients, closed.toMessage());
            log.info("Multiplayer: dismissed Host mirrored dialogue on combat entry | viewers=" + recipients.size());
        }
    }

    public AtomicMarketTradeArbitrator getMarketArbitrator() { return marketArbitrator; }
    public SharedConflictArbitrator getConflictArbitrator() { return conflictArbitrator; }
    public DialogueMirrorState getDialogueState() { return dialogueState; }
    public RiderScreenStackGuard getScreenGuard() { return screenGuard; }

    /** True only while the rider is viewing the Host's mirrored station Market inside its mirrored dialogue. */
    boolean isActiveRiderSharedMarket(CampaignUIAPI ui) {
        if (ui == null || ui.getCurrentCoreTab() != CoreUITabId.CARGO) return false;
        InteractionDialogAPI d = ui.getCurrentInteractionDialog();
        if (d == null || d.isBeingDismissed2()) return false;
        if (!(d.getPlugin() instanceof RiderMirroredDialogPlugin)) return false;
        RiderMirroredDialogPlugin plugin = (RiderMirroredDialogPlugin) d.getPlugin();
        DialogSnapshot snap = plugin.getCurrentSnapshot();
        SharedScreenSyncProtocol.HostReturnTargetKind kind = screenGuard.getHostTargetKind();
        return plugin.isSharedMarketCoreOpen() && snap != null && snap.active && snap.hasMarket()
                && (kind == SharedScreenSyncProtocol.HostReturnTargetKind.MARKET
                    || kind == SharedScreenSyncProtocol.HostReturnTargetKind.DIALOGUE);
    }
    public HostDialogMirrorBridge getHostDialogBridge() { return hostDialogBridge; }

    /** Submits a Rider market trade transaction to the Host's AtomicMarketTradeArbitrator. */
    public void submitRiderMarketTrade(MultiplayerSession session, MarketTradeTxReq req) {
        if (session == null || req == null || !session.isLinked() || session.isHostSide()) return;
        if (session.isLocalSpectator()) {
            log.warn("Multiplayer [SECURITY]: blocked submitRiderMarketTrade in read-only Spectator Mode");
            return;
        }
        session.send(req.toMessage());
    }

    public void advance(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null) return;
        if (!session.isLinked()) {
            session.drainSharedScreenMessages();
            if (pendingDisconnectCleanup || activeRiderDialogPlugin != null || isMirroredDialogOpen(sector)) {
                onCampaignDisconnect(sector);
            }
            return;
        }
        int linkSerial = session.getLinkEndSerial();
        if (pendingDisconnectCleanup || (lastLinkSerial != -1 && linkSerial != lastLinkSerial)) {
            onCampaignDisconnect(sector);
        }
        if (lastLinkSerial != linkSerial) {
            lastLinkSerial = linkSerial;
            lastAcceptedRiderEpoch = 0;
            lastClosedRiderEpoch = 0;
        }
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null) return;

        List<MultiplayerMessage> msgs = session.drainSharedScreenMessages();
        boolean isHost = session.isHostSide();
        boolean isSpectator = !isHost && session.isLocalSpectator();
        boolean isRider = !isHost && !isSpectator && RiderFleetController.get().isLocalRider();

        if (isHost) {
            handleHostMessages(sector, session, ui, msgs);
            tickHostPolls(sector, session, ui);
        } else if (isRider || isSpectator) {
            handleRiderMessages(sector, session, ui, msgs, isSpectator);
            tickRiderScreenGuard(sector, ui, isSpectator);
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
        Set<String> mirrorRecipients = getMirrorRecipientPeerIds(session);
        marketArbitrator.setAuthorizedPeers(activeRiders);

        for (MultiplayerMessage m : msgs) {
            String peer = m.get("peer", "");
            if (SharedScreenSyncProtocol.MARKET_TRADE_TX_REQ.equals(m.type)) {
                MarketTradeTxReq req = MarketTradeTxReq.fromMessage(m);
                if (req == null) continue;
                if (session.isPeerSpectator(peer)) {
                    log.warn("Multiplayer [SECURITY]: rejected MARKET_TRADE_TX_REQ from read-only Spectator peer=" + peer);
                    MarketTradeTxResult rej = new MarketTradeTxResult(req.txId, false, 0,
                            "Spectators are read-only.", marketArbitrator.getCredits(), 0, 0);
                    session.sendTo(peer, rej.toMessage());
                    continue;
                }
                if (!activeRiders.contains(peer) || !hostAllowsMarketTrade(ui, req.marketId)) {
                    log.warn("Multiplayer [SECURITY]: rejected MARKET_TRADE_TX_REQ outside Host market dialogue | peer=" + peer);
                    MarketTradeTxResult rej = new MarketTradeTxResult(req.txId, false, 0,
                            "The Host's current dialogue does not offer this market.",
                            marketArbitrator.getCredits(), 0, 0);
                    session.sendTo(peer, rej.toMessage());
                    continue;
                }
                MarketTradeTxReq validatedReq = validateLiveMarketPriceOnHost(sector, req);
                if (validatedReq == null) {
                    MarketTradeTxResult rej = new MarketTradeTxResult(req.txId, false, 0,
                            "Rejected forged or mismatched market price.",
                            marketArbitrator.getCredits(), 0, 0);
                    session.sendTo(peer, rej.toMessage());
                    continue;
                }
                syncHostMarketStateIntoArbitrator(sector, validatedReq);
                MarketTradeTxResult res = marketArbitrator.processTransaction(validatedReq, peer);
                session.sendTo(peer, res.toMessage());
                if (res.accepted) {
                    applyArbitratedMarketResultToHost(sector, validatedReq, res);
                    MarketEconomySyncController.get().hostStockChanged(sector, session,
                            validatedReq.marketId, validatedReq.submarketId);
                    SharedFleetMirrorController.get().syncSharedFleetAfterMarketTrade(sector, session);
                    broadcastSurfaceDelta(session, Surface.MARKET_TRADE, req.marketId, req.submarketId);
                    broadcastSurfaceDelta(session, Surface.CARGO, "", "");
                    VanillaScreenRefreshBridge.refreshOpenSurface(ui, Surface.MARKET_TRADE);
                }
            } else if (SharedScreenSyncProtocol.DIALOG_SUGGEST.equals(m.type)) {
                if (session.isPeerSpectator(peer)) {
                    log.warn("Multiplayer [SECURITY]: rejected DIALOG_SUGGEST from read-only Spectator peer=" + peer);
                    continue;
                }
                int epoch = m.getInt("epoch", 0);
                String optId = m.get("optionId", "");
                String playerName = m.get("playerName", peer);
                boolean clear = m.getInt("clear", 0) != 0;
                // A rider suggestion can arrive before the next Host poll notices a Multiplayer dialogue.
                if (HostDialogMirrorBridge.isModInternalDialog(ui.getCurrentInteractionDialog())) continue;
                SuggestResult sr = dialogueState.recordSuggestion(peer, playerName, epoch, optId, clear, activeRiders);
                if (sr.accepted) {
                    InteractionDialogAPI hostDialog = ui.getCurrentInteractionDialog();
                    if (hostDialog != null) {
                        hostDialogBridge.applyVoteTagsToHostDialog(hostDialog, dialogueState);
                    }
                    sendToRidersOnly(session, mirrorRecipients, dialogueState.buildSuggestSyncMessage());
                }
            }
        }
    }

    private void tickHostPolls(SectorAPI sector, MultiplayerSession session, CampaignUIAPI ui) {
        long now = System.currentTimeMillis();
        if (now - lastHostPollMs < HOST_POLL_INTERVAL_MS) return;
        lastHostPollMs = now;

        Set<String> activeRiders = getMirrorRecipientPeerIds(session);
        if (activeRiders.isEmpty()) {
            lastMirroredRiders.clear();
            return;
        }

        // Remove vote tags from any rider who disconnected mid-dialogue
        boolean riderDisconnected = false;
        for (String prev : new LinkedHashSet<String>(lastMirroredRiders)) {
            if (!activeRiders.contains(prev)) {
                if (dialogueState.removePeerSuggestions(prev)) {
                    riderDisconnected = true;
                }
                lastMirroredRiders.remove(prev);
            }
        }

        // Determine if Host currently has a docked station Market trade screen open
        CoreUITabId hostTab = ui.getCurrentCoreTab();
        SubmarketAPI activeSub = (hostTab == CoreUITabId.CARGO)
                ? VanillaScreenRefreshBridge.getActiveSubmarket(ui) : null;
        String openMarketId = (activeSub != null && activeSub.getMarket() != null && activeSub.getMarket().getId() != null)
                ? activeSub.getMarket().getId() : "";
        String openSubmarketId = (activeSub != null && activeSub.getSpecId() != null)
                ? activeSub.getSpecId() : "";

        // Track Host's active InteractionDialogAPI for Ride-Along dialogue mirroring
        InteractionDialogAPI dlg = ui.getCurrentInteractionDialog();
        if (HostDialogMirrorBridge.isModInternalDialog(dlg)) {
            // Treat a Multiplayer dialogue as closed for riders, including its Comm Directory.
            if (lastHostDialog != null) {
                log.info("Multiplayer: closed rider dialogue mirror for Host Multiplayer dialog | plugin="
                        + dlg.getPlugin().getClass().getSimpleName());
            }
            dlg = null;
        }
        if (dlg != null && !LiveCombatGame.isLaunchOrCombatJoinActive()) {
            ScrapedDialog scraped = hostDialogBridge.scrape(dlg);
            boolean dialogChanged = (dlg != lastHostDialog)
                    || (scraped != null && !scraped.fingerprint.equals(hostDialogBridge.getLastFingerprint()));

            if (dialogChanged && scraped != null) {
                if (dlg != lastHostDialog && lastHostDialog != null) {
                    dialogueState.markNewDialogSession();
                }
                lastHostDialog = dlg;
                hostDialogBridge.commitScrapedDialog(scraped);
                boolean npcHold = NpcMirrorController.get().isLocalNpcDialogHoldActive();
                String effectiveMarketId = !scraped.marketId.isEmpty() ? scraped.marketId : openMarketId;
                dialogueState.openOrAdvanceDialog(
                        scraped.entityId,
                        scraped.entityName,
                        scraped.prompt,
                        npcHold,
                        scraped.paragraphs,
                        scraped.toProtocolOptions(),
                        effectiveMarketId,
                        openSubmarketId,
                        scraped.activePersonId,
                        scraped.activePersonName,
                        scraped.activePersonPortrait,
                        scraped.commDirOpen,
                        scraped.commDirEntries);
                hostDialogBridge.applyVoteTagsToHostDialog(dlg, dialogueState);
                DialogSnapshot snap = dialogueState.getSnapshot();
                if (snap != null) {
                    snap.setVisualMetadata(scraped.visualKind, scraped.paragraphColors);
                    snap.setParagraphHighlights(scraped.paragraphHighlights);
                    snap.setActivePersonMeta(scraped.activePersonRank, scraped.activePersonPost, scraped.activePersonFactionId);
                    snap.setActivePersonRel(scraped.hasActivePersonRel, scraped.activePersonRel);
                    snap.setPersonDisplayFlags(scraped.personMinimalMode, scraped.personWithRelBar);
                    if (snap.commDirOpen) {
                        log.info("Multiplayer: Host Comm Directory mirrored | epoch=" + snap.epoch
                                + " contacts=" + snap.commDirEntries.size());
                    }
                    sendToRidersOnly(session, activeRiders, snap.toMessage());
                    lastMirroredRiders.clear();
                    lastMirroredRiders.addAll(activeRiders);
                }
            } else {
                // Same dialogue page: check if Host opened/switched/closed the Market screen inside it
                String effectiveMarketId = (dialogueState.getSnapshot() != null && !dialogueState.getSnapshot().marketId.isEmpty())
                        ? dialogueState.getSnapshot().marketId : openMarketId;
                boolean marketUpdated = dialogueState.updateMarketState(effectiveMarketId, openSubmarketId);
                boolean commDirUpdated = scraped != null
                        && dialogueState.updateCommDirState(scraped.commDirOpen, scraped.commDirEntries);
                if (marketUpdated || commDirUpdated) {
                    DialogSnapshot updatedSnap = dialogueState.getSnapshot();
                    if (updatedSnap != null) {
                        sendToRidersOnly(session, activeRiders, updatedSnap.toMessage());
                    }
                    if (commDirUpdated) {
                        log.info("Multiplayer: Host Comm Directory state changed | open=" + scraped.commDirOpen
                                + " contacts=" + scraped.commDirEntries.size());
                        hostDialogBridge.applyVoteTagsToHostDialog(dlg, dialogueState);
                        sendToRidersOnly(session, activeRiders, dialogueState.buildSuggestSyncMessage());
                    }
                }
                // If a rider disconnected, refresh Host vote tags and notify remaining riders
                if (riderDisconnected) {
                    hostDialogBridge.applyVoteTagsToHostDialog(dlg, dialogueState);
                    sendToRidersOnly(session, activeRiders, dialogueState.buildSuggestSyncMessage());
                }
                // If a new rider joined while dialogue is already open, bring them straight in
                for (String riderId : activeRiders) {
                    if (!lastMirroredRiders.contains(riderId)) {
                        DialogSnapshot cur = dialogueState.getSnapshot();
                        if (cur != null && DialogueMirrorState.shouldMirrorToPeer(riderId, true)) {
                            session.sendTo(riderId, cur.toMessage());
                            session.sendTo(riderId, dialogueState.buildSuggestSyncMessage());
                        }
                        lastMirroredRiders.add(riderId);
                    }
                }
            }
        } else if (lastHostDialog != null) {
            lastHostDialog = null;
            lastMirroredRiders.clear();
            hostDialogBridge.reset();
            dialogueState.closeDialog();
            DialogSnapshot closed = dialogueState.getSnapshot();
            if (closed != null) {
                sendToRidersOnly(session, activeRiders, closed.toMessage());
            }
            CrashForensicsRecorder.get().recordScreenTransition("DIALOGUE_CLOSED",
                    closed != null ? closed.epoch : 0, "NONE", "host");
        }

        // Notify riders of active sub-second screen updates when Host has a shared tab open
        if (hostTab == CoreUITabId.REFIT) {
            broadcastSurfaceDelta(session, Surface.REFIT, "", "");
        } else if (hostTab == CoreUITabId.FLEET) {
            broadcastSurfaceDelta(session, Surface.FLEET, "", "");
        } else if (hostTab == CoreUITabId.CARGO) {
            boolean marketChanged = !openMarketId.equals(lastHostMarketId)
                    || !openSubmarketId.equals(lastHostSubmarketId);
            lastHostMarketId = openMarketId;
            lastHostSubmarketId = openSubmarketId;
            broadcastSurfaceDelta(session, activeSub != null ? Surface.MARKET_TRADE : Surface.CARGO,
                    openMarketId, openSubmarketId);
            if (marketChanged && activeSub != null) {
                log.debug("Multiplayer: Host active shared market -> " + openMarketId + "/" + openSubmarketId);
                CrashForensicsRecorder.get().recordScreenTransition("MARKET", 0, "SUBMARKET",
                        openMarketId + "/" + openSubmarketId);
            }
        } else if (hostTab == CoreUITabId.OUTPOSTS) {
            broadcastSurfaceDelta(session, Surface.COLONY, "", "");
        } else {
            lastHostMarketId = "";
            lastHostSubmarketId = "";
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
                    && !rp.spectator
                    && MultiplayerSession.HOST_PEER_ID.equals(rp.riderOf)) {
                out.add(rp.id);
            }
        }
        return out;
    }

    /** 1.1.0: Both active Riders and read-only Spectators receive mirrored dialogue snapshots. */
    private Set<String> getMirrorRecipientPeerIds(MultiplayerSession session) {
        Set<String> out = getActiveRiderPeerIds(session);
        out.addAll(session.getActiveSpectatorPeerIds());
        return out;
    }

    /** Checks the Host's live dialogue rather than trusting a rider's market identifier. */
    boolean hostAllowsMarketTrade(CampaignUIAPI ui, String marketId) {
        if (ui == null || marketId == null || marketId.isEmpty()) return false;
        try {
            CoreUITabId tab = ui.getCurrentCoreTab();
            if (tab == CoreUITabId.CARGO) {
                SubmarketAPI sub = VanillaScreenRefreshBridge.getActiveSubmarket(ui);
                if (sub != null && sub.getMarket() != null && marketId.equals(sub.getMarket().getId())) return true;
            }
            InteractionDialogAPI dlg = ui.getCurrentInteractionDialog();
            if (dlg == null || HostDialogMirrorBridge.isModInternalDialog(dlg)) return false;
            HostDialogMirrorBridge.ScrapedDialog live = hostDialogBridge.scrape(dlg);
            if (live == null || !marketId.equals(live.marketId)) return false;
            DialogSnapshot current = new DialogSnapshot(1, true, live.entityId, live.entityName, live.prompt,
                    false, live.paragraphs, live.toProtocolOptions(), live.marketId, "",
                    live.activePersonId, live.activePersonName, live.activePersonPortrait,
                    live.commDirOpen, live.commDirEntries);
            if (current.offersMarketInteraction()) return true;
            // Opening a core tab can clear the underlying dialogue options until the Host returns.
            if (tab != null && live.options.isEmpty() && dlg == lastHostDialog) {
                DialogSnapshot previous = dialogueState.getSnapshot();
                return previous != null && marketId.equals(previous.marketId) && previous.offersMarketInteraction();
            }
            return false;
        } catch (RuntimeException ex) {
            log.warn("Multiplayer [SECURITY]: could not verify Host market dialogue", ex);
            return false;
        }
    }

    /**
     * Authoritative Host price check for live Market Trade requests: prevents a malicious Rider
     * from forging unitPrice=0 on BUY or inflated unitPrice on SELL.
     */
    private static MarketTradeTxReq validateLiveMarketPriceOnHost(SectorAPI sector, MarketTradeTxReq req) {
        if (req == null) return null;
        if (req.op != TradeOp.BUY && req.op != TradeOp.SELL) return req;
        if (sector == null || sector.getEconomy() == null || req.marketId.isEmpty() || req.submarketId.isEmpty()) {
            return req;
        }
        MarketAPI market = sector.getEconomy().getMarket(req.marketId);
        SubmarketAPI sub = market != null ? market.getSubmarket(req.submarketId) : null;
        if (market == null || sub == null) return req;
        if (sub.getPlugin() != null && sub.getPlugin().isFreeTransfer()) {
            TradeOp freeOp = (req.op == TradeOp.BUY) ? TradeOp.STORAGE_OUT : TradeOp.STORAGE_IN;
            return new MarketTradeTxReq(req.txId, req.marketId, req.submarketId, freeOp,
                    req.itemType, req.itemId, req.itemData, req.qty, 0, req.allowClamp);
        }
        if (MarketTradeTxReq.ITEM_TYPE_RESOURCES.equals(req.itemType)) {
            try {
                float tariff = Math.max(0f, sub.getTariff());
                float base = (req.op == TradeOp.BUY)
                        ? market.getSupplyPrice(req.itemId, 1, true)
                        : market.getDemandPrice(req.itemId, 1, true);
                if (base > 0f) {
                    long hostPrice = (req.op == TradeOp.BUY)
                            ? Math.max(1L, Math.round(base * (1f + tariff)))
                            : Math.max(1L, Math.round(base * Math.max(0f, 1f - tariff)));
                    if (req.op == TradeOp.BUY && req.unitPrice < hostPrice / 2L) return null;
                    if (req.op == TradeOp.SELL && req.unitPrice > Math.max(hostPrice * 2L, hostPrice + 10L)) return null;
                    int clampedHostPrice = (int) Math.max(0L, Math.min(Integer.MAX_VALUE, hostPrice));
                    return new MarketTradeTxReq(req.txId, req.marketId, req.submarketId, req.op,
                            req.itemType, req.itemId, req.itemData, req.qty, clampedHostPrice, req.allowClamp);
                }
            } catch (RuntimeException e) {
                MpTestMode.onCaughtError("market-price-validate", e);
            }
        }
        return req;
    }

    static int queryCargoItemQuantity(CargoAPI cargo, FleetDataAPI fleetData, MarketTradeTxReq req) {
        if (req == null || req.itemId.isEmpty()) return 0;
        if (MarketTradeTxReq.ITEM_TYPE_SHIP.equals(req.itemType)) {
            if (fleetData == null) return 0;
            int count = 0;
            for (FleetMemberAPI m : fleetData.getMembersListCopy()) {
                if (matchesShipReq(m, req)) count++;
            }
            return count;
        }
        if (cargo == null) return 0;
        if (MarketTradeTxReq.ITEM_TYPE_WEAPONS.equals(req.itemType)) {
            return cargo.getNumWeapons(req.itemId);
        }
        if (MarketTradeTxReq.ITEM_TYPE_FIGHTER_CHIP.equals(req.itemType)) {
            return cargo.getNumFighters(req.itemId);
        }
        if (MarketTradeTxReq.ITEM_TYPE_SPECIAL.equals(req.itemType)) {
            SpecialItemData sd = new SpecialItemData(req.itemId, req.itemData.isEmpty() ? null : req.itemData);
            return Math.round(cargo.getQuantity(CargoItemType.SPECIAL, sd));
        }
        return Math.round(cargo.getCommodityQuantity(req.itemId));
    }

    private static boolean matchesShipReq(FleetMemberAPI m, MarketTradeTxReq req) {
        if (m == null || req == null) return false;
        if (!req.itemData.isEmpty() && req.itemData.equals(m.getId())) return true;
        String hull = m.getHullId() != null ? m.getHullId() : "";
        String baseHull = (m.getHullSpec() != null && m.getHullSpec().getBaseHullId() != null)
                ? m.getHullSpec().getBaseHullId() : hull;
        return req.itemId.equals(hull) || req.itemId.equals(baseHull);
    }

    static void transferGenericCargoItem(CargoAPI fromCargo, FleetDataAPI fromShips,
            CargoAPI toCargo, FleetDataAPI toShips, MarketTradeTxReq req, int qty) {
        if (req == null || qty <= 0 || req.itemId.isEmpty()) return;
        if (MarketTradeTxReq.ITEM_TYPE_SHIP.equals(req.itemType)) {
            int moved = 0;
            if (fromShips != null) {
                for (FleetMemberAPI m : fromShips.getMembersListCopy()) {
                    if (moved >= qty) break;
                    if (!matchesShipReq(m, req)) continue;
                    fromShips.removeFleetMember(m);
                    if (toShips != null) toShips.addFleetMember(m);
                    moved++;
                }
            }
            return;
        }
        if (MarketTradeTxReq.ITEM_TYPE_WEAPONS.equals(req.itemType)) {
            if (fromCargo != null) fromCargo.removeWeapons(req.itemId, qty);
            if (toCargo != null) toCargo.addWeapons(req.itemId, qty);
            return;
        }
        if (MarketTradeTxReq.ITEM_TYPE_FIGHTER_CHIP.equals(req.itemType)) {
            if (fromCargo != null) fromCargo.removeFighters(req.itemId, qty);
            if (toCargo != null) toCargo.addFighters(req.itemId, qty);
            return;
        }
        if (MarketTradeTxReq.ITEM_TYPE_SPECIAL.equals(req.itemType)) {
            SpecialItemData sd = new SpecialItemData(req.itemId, req.itemData.isEmpty() ? null : req.itemData);
            if (fromCargo != null) fromCargo.removeItems(CargoItemType.SPECIAL, sd, qty);
            if (toCargo != null) toCargo.addSpecial(sd, qty);
            return;
        }
        if (fromCargo != null) fromCargo.removeCommodity(req.itemId, qty);
        if (toCargo != null) toCargo.addCommodity(req.itemId, qty);
    }

    private void syncHostMarketStateIntoArbitrator(SectorAPI sector, MarketTradeTxReq req) {
        CampaignFleetAPI pf = sector.getPlayerFleet();
        String key = req != null ? req.arbitratorKey() : "";
        if (pf != null && pf.getCargo() != null) {
            if (pf.getCargo().getCredits() != null) {
                marketArbitrator.setCredits((long) pf.getCargo().getCredits().get());
            }
            if (req != null && !key.isEmpty()) {
                int fleetQty = queryCargoItemQuantity(pf.getCargo(), pf.getFleetData(), req);
                marketArbitrator.setFleetCargo(key, fleetQty);
            }
        }
        if (req != null && !req.marketId.isEmpty() && !req.submarketId.isEmpty() && !key.isEmpty()
                && sector.getEconomy() != null) {
            MarketAPI market = sector.getEconomy().getMarket(req.marketId);
            SubmarketAPI sub = market != null ? market.getSubmarket(req.submarketId) : null;
            if (sub != null && sub.getCargo() != null) {
                int subQty = queryCargoItemQuantity(sub.getCargo(), sub.getCargo().getMothballedShips(), req);
                marketArbitrator.setSubmarketStock(req.marketId, req.submarketId, key, subQty);
            }
        }
    }

    private void applyArbitratedMarketResultToHost(SectorAPI sector, MarketTradeTxReq req, MarketTradeTxResult res) {
        CampaignFleetAPI pf = sector.getPlayerFleet();
        CargoAPI fleetCargo = pf != null ? pf.getCargo() : null;
        FleetDataAPI fleetShips = pf != null ? pf.getFleetData() : null;
        if (fleetCargo != null && fleetCargo.getCredits() != null) {
            fleetCargo.getCredits().set((float) res.newCredits);
        }
        if (req == null || res.appliedQty <= 0 || req.itemId.isEmpty()) return;

        SubmarketAPI sub = null;
        if (sector.getEconomy() != null && !req.marketId.isEmpty() && !req.submarketId.isEmpty()) {
            MarketAPI market = sector.getEconomy().getMarket(req.marketId);
            if (market != null) sub = market.getSubmarket(req.submarketId);
        }
        CargoAPI subCargo = sub != null ? sub.getCargo() : null;
        FleetDataAPI subShips = subCargo != null ? subCargo.getMothballedShips() : null;

        if (req.op == TradeOp.BUY || req.op == TradeOp.STORAGE_OUT) {
            transferGenericCargoItem(subCargo, subShips, fleetCargo, fleetShips, req, res.appliedQty);
        } else if (req.op == TradeOp.SELL || req.op == TradeOp.STORAGE_IN) {
            transferGenericCargoItem(fleetCargo, fleetShips, subCargo, subShips, req, res.appliedQty);
        }
    }

    // ------------------------------------------------------------------ Rider Side

    private void handleRiderMessages(SectorAPI sector, MultiplayerSession session, CampaignUIAPI ui,
            List<MultiplayerMessage> msgs) {
        handleRiderMessages(sector, session, ui, msgs, false);
    }

    private void handleRiderMessages(SectorAPI sector, MultiplayerSession session, CampaignUIAPI ui,
            List<MultiplayerMessage> msgs, boolean readOnlySpectator) {
        for (MultiplayerMessage m : msgs) {
            if (SharedScreenSyncProtocol.SCREEN_SYNC_DELTA.equals(m.type)) {
                Surface s = SharedScreenSyncProtocol.parseSurface(m.get("surface", ""));
                String entityId = m.get("entityId", "");
                String detail = m.get("detail", "");
                if (s == Surface.MARKET_TRADE && !entityId.isEmpty()
                        && !LiveCombatGame.isLaunchOrCombatJoinActive()) {
                    screenGuard.setHostInMarket(entityId, detail);
                    if (ui.getCurrentCoreTab() == CoreUITabId.CARGO) {
                        VanillaScreenRefreshBridge.refreshOpenSurface(ui, Surface.MARKET_TRADE);
                    }
                } else if (s != null) {
                    VanillaScreenRefreshBridge.refreshOpenSurface(ui, s);
                }
            } else if (SharedScreenSyncProtocol.MARKET_TRADE_TX_ACK.equals(m.type)) {
                MarketTradeTxResult res = MarketTradeTxResult.fromMessage(m);
                if (res != null) {
                    if (res.accepted) {
                        CampaignFleetAPI pf = sector.getPlayerFleet();
                        if (pf != null && pf.getCargo() != null && pf.getCargo().getCredits() != null) {
                            pf.getCargo().getCredits().set((float) res.newCredits);
                        }
                    }
                    SharedFleetMirrorController.get().onRiderMarketTradeAck(sector, res);
                    VanillaScreenRefreshBridge.refreshOpenSurface(ui, Surface.MARKET_TRADE);
                    VanillaScreenRefreshBridge.refreshOpenSurface(ui, Surface.CARGO);
                }
            } else if (SharedScreenSyncProtocol.DIALOG_MIRROR_STATE.equals(m.type)) {
                DialogSnapshot snap = DialogSnapshot.fromMessage(m);
                if (snap == null) continue;
                if (snap.epoch <= 0 || snap.epoch < lastAcceptedRiderEpoch) {
                    log.debug("Multiplayer: ignored stale DIALOG_MIRROR_STATE epoch=" + snap.epoch
                            + " (lastAccepted=" + lastAcceptedRiderEpoch + ")");
                    continue;
                }
                if (snap.active && snap.epoch <= lastClosedRiderEpoch) {
                    log.debug("Multiplayer: ignored active DIALOG_MIRROR_STATE for closed epoch=" + snap.epoch
                            + " (lastClosed=" + lastClosedRiderEpoch + ")");
                    continue;
                }
                lastAcceptedRiderEpoch = snap.epoch;
                if (!snap.active) {
                    lastClosedRiderEpoch = Math.max(lastClosedRiderEpoch, snap.epoch);
                }
                if (snap.active && !LiveCombatGame.isLaunchOrCombatJoinActive()) {
                    latestRiderSnapshot = snap;
                    if (riderOptedOutOfCurrentDialogue) {
                        if (snap.getDialogSessionId() == optedOutDialogSessionId) {
                            if (snap.isMarketScreenOpen()) {
                                screenGuard.setHostInMarket(snap.marketId, snap.activeSubmarketId);
                            } else {
                                screenGuard.setHostInDialogue(snap.epoch, snap.entityId);
                            }
                            if (activeRiderDialogPlugin != null) {
                                activeRiderDialogPlugin.storeHiddenSnapshot(snap);
                            } else {
                                activeRiderDialogPlugin = new RiderMirroredDialogPlugin(snap, readOnlySpectator);
                            }
                            continue;
                        }
                        clearRiderDialogueOptOut();
                        activeRiderDialogPlugin = null;
                        log.info("Multiplayer: new Host dialogue cleared rider step-out | session="
                                + snap.getDialogSessionId());
                    }
                    if (snap.isMarketScreenOpen()) {
                        screenGuard.setHostInMarket(snap.marketId, snap.activeSubmarketId);
                    } else {
                        screenGuard.setHostInDialogue(snap.epoch, snap.entityId);
                    }
                    InteractionDialogAPI curDlg = ui.getCurrentInteractionDialog();
                    boolean foreignLocalPopup = curDlg != null
                            && curDlg.getPlugin() != activeRiderDialogPlugin
                            && !HostDialogMirrorBridge.isModInternalDialog(curDlg);
                    if (foreignLocalPopup) {
                        if (!FleetWarningPopupController.get().dismissActiveLocalPopup(ui)) {
                            try { curDlg.dismiss(); } catch (RuntimeException e) { MpTestMode.onCaughtError("rider-popup-preempt", e); }
                            log.info("Multiplayer: preempted local Rider popup for incoming Host dialogue | entity=" + snap.entityId);
                        }
                        curDlg = ui.getCurrentInteractionDialog();
                    }
                    if (activeRiderDialogPlugin == null || curDlg == null || foreignLocalPopup) {
                        if (ui.getCurrentCoreTab() == null) {
                            activeRiderDialogPlugin = new RiderMirroredDialogPlugin(snap, readOnlySpectator);
                            SectorEntityToken target = resolveDialogTarget(sector, snap);
                            boolean shown = ui.showInteractionDialog(activeRiderDialogPlugin, target);
            if (shown && latestRiderSnapshot != null) {
                CrashForensicsRecorder.get().recordScreenTransition("RIDER_DIALOGUE",
                        latestRiderSnapshot.epoch,
                        latestRiderSnapshot.getVisualKind(),
                        "market=" + (latestRiderSnapshot.marketId != null ? latestRiderSnapshot.marketId : ""));
            }
                            if (shown) {
                                pendingRiderDialogRetry = false;
                                screenGuard.setInMirroredDialogue(true);
                                log.info("Multiplayer: opened Rider mirrored dialogue | epoch=" + snap.epoch
                                        + " entity=" + snap.entityId + " visual=" + snap.getVisualKind());
                            } else {
                                pendingRiderDialogRetry = true;
                                screenGuard.setInMirroredDialogue(false);
                                log.warn("Multiplayer: showInteractionDialog returned false; scheduling retry | epoch="
                                        + snap.epoch + " entity=" + snap.entityId);
                            }
                        } else {
                            // Rider currently has a CoreUITab open; store plugin so closing the tab restores it
                            activeRiderDialogPlugin = new RiderMirroredDialogPlugin(snap, readOnlySpectator);
                            pendingRiderDialogRetry = false;
                        }
                    } else {
                        activeRiderDialogPlugin.applySnapshot(snap);
                    }
                } else {
                    boolean keepRiderMarketOpen = !readOnlySpectator
                            && ui.getCurrentCoreTab() == CoreUITabId.CARGO
                            && !LiveCombatGame.isLaunchOrCombatJoinActive()
                            && activeRiderDialogPlugin != null
                            && activeRiderDialogPlugin.getCurrentSnapshot() != null
                            && activeRiderDialogPlugin.getCurrentSnapshot().hasMarket()
                            && isLocalRiderWithinStationDockingRange(sector,
                                    activeRiderDialogPlugin.getCurrentSnapshot().marketId,
                                    activeRiderDialogPlugin.getCurrentSnapshot().entityId);
                    if (keepRiderMarketOpen) {
                        DialogSnapshot prev = activeRiderDialogPlugin.getCurrentSnapshot();
                        riderStandaloneMarketId = prev.marketId;
                        riderStandaloneMarketEntityId = prev.entityId;
                        latestRiderSnapshot = null;
                        pendingRiderDialogRetry = false;
                        screenGuard.setHostInCampaignMap();
                        screenGuard.setInMirroredDialogue(false);
                        log.info("Multiplayer: keeping Rider station market open after Host left dialogue | market="
                                + riderStandaloneMarketId);
                    } else {
                        boolean wasSteppedOut = riderOptedOutOfCurrentDialogue;
                        clearRiderDialogueOptOut();
                        riderStandaloneMarketId = "";
                        riderStandaloneMarketEntityId = "";
                        latestRiderSnapshot = null;
                        pendingRiderDialogRetry = false;
                        screenGuard.setHostInCampaignMap();
                        screenGuard.setInMirroredDialogue(false);
                        if (activeRiderDialogPlugin != null) {
                            if (!wasSteppedOut) activeRiderDialogPlugin.applySnapshot(snap);
                            activeRiderDialogPlugin = null;
                        }
                    }
                }
            } else if (SharedScreenSyncProtocol.DIALOG_SUGGEST_SYNC.equals(m.type)) {
                if (activeRiderDialogPlugin != null) {
                    int epoch = m.getInt("epoch", 0);
                    activeRiderDialogPlugin.applySuggestionVoters(
                            epoch,
                            DialogueMirrorState.parseSuggestSyncTags(m),
                            DialogueMirrorState.parseSuggestSyncVoters(m));
                }
            }
        }
    }

    private static SectorEntityToken resolveDialogTarget(SectorAPI sector, DialogSnapshot snap) {
        if (sector == null) return null;
        SectorEntityToken target = null;
        if (snap != null && !snap.entityId.isEmpty()) {
            CampaignFleetAPI mirrored = NpcMirrorController.get().findMirror(snap.entityId);
            if (mirrored != null && mirrored.isAlive() && !mirrored.isExpired()
                    && mirrored.getContainingLocation() == sector.getCurrentLocation()
                    && !mirrored.isHidden()) {
                target = mirrored;
            }
            if (target == null) {
                SectorEntityToken direct = sector.getEntityById(snap.entityId);
                if (isSafeDialogTarget(sector, direct)) {
                    target = direct;
                }
            }
        }
        if (target == null && snap != null && snap.hasMarket() && sector.getEconomy() != null) {
            MarketAPI mkt = sector.getEconomy().getMarket(snap.marketId);
            if (mkt != null && isSafeDialogTarget(sector, mkt.getPrimaryEntity())) {
                target = mkt.getPrimaryEntity();
            }
        }
        return target == null ? sector.getPlayerFleet() : target;
    }

    private static boolean isSafeDialogTarget(SectorAPI sector, SectorEntityToken ent) {
        if (ent == null || !ent.isAlive() || ent.isExpired()) return false;
        if (sector.getCurrentLocation() != null && ent.getContainingLocation() != sector.getCurrentLocation()) {
            return false;
        }
        if (ent instanceof CampaignFleetAPI && ((CampaignFleetAPI) ent).isHidden()) {
            return false;
        }
        return true;
    }

    synchronized void onRiderStepOut(RiderMirroredDialogPlugin plugin) {
        if (plugin == null || plugin != activeRiderDialogPlugin) return;
        DialogSnapshot snap = plugin.getCurrentSnapshot();
        if (snap == null || !snap.active) return;
        riderOptedOutOfCurrentDialogue = true;
        optedOutDialogSessionId = snap.getDialogSessionId();
        latestRiderSnapshot = snap;
        screenGuard.setInMirroredDialogue(false);
        log.info("Multiplayer: rider stepped out of mirrored dialogue | session=" + optedOutDialogSessionId
                + " entity=" + snap.entityId);
    }

    private void clearRiderDialogueOptOut() {
        riderOptedOutOfCurrentDialogue = false;
        optedOutDialogSessionId = 0;
    }

    public synchronized boolean hasSteppedOutActiveDialogue() {
        return riderOptedOutOfCurrentDialogue && latestRiderSnapshot != null && latestRiderSnapshot.active
                && !LiveCombatGame.isLaunchOrCombatJoinActive();
    }

    /** Returns the Host's active dialogue entity under the cursor, or null. */
    public synchronized SectorEntityToken steppedOutDialogueEntityAt(SectorAPI sector, float screenX, float screenY) {
        if (!hasSteppedOutActiveDialogue() || sector == null || sector.getViewport() == null) return null;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null || ui.getCurrentCoreTab() != null || ui.getCurrentInteractionDialog() != null
                || ui.isShowingDialog() || ui.isShowingMenu()) return null;
        DialogSnapshot snap = latestRiderSnapshot;
        float wx = sector.getViewport().convertScreenXToWorldX(screenX);
        float wy = sector.getViewport().convertScreenYToWorldY(screenY);
        SectorEntityToken mirrored = snap.entityId.isEmpty() ? null : NpcMirrorController.get().findMirror(snap.entityId);
        SectorEntityToken direct = snap.entityId.isEmpty() ? null : sector.getEntityById(snap.entityId);
        SectorEntityToken primary = null;
        if (snap.hasMarket() && sector.getEconomy() != null) {
            MarketAPI market = sector.getEconomy().getMarket(snap.marketId);
            if (market != null) primary = market.getPrimaryEntity();
        }
        SectorEntityToken hit = null;
        float best = Float.MAX_VALUE;
        for (SectorEntityToken ent : new SectorEntityToken[] { mirrored, direct, primary }) {
            if (ent == null || ent.getLocation() == null) continue;
            if (sector.getCurrentLocation() != null && ent.getContainingLocation() != null
                    && sector.getCurrentLocation() != ent.getContainingLocation()) continue;
            float dx = wx - ent.getLocation().x;
            float dy = wy - ent.getLocation().y;
            float d2 = dx * dx + dy * dy;
            float minRadius = (ent instanceof CampaignFleetAPI) ? 65f : 45f;
            float radius = Math.max(ent.getRadius() * 1.35f, minRadius);
            if (d2 <= radius * radius && d2 < best) {
                best = d2;
                hit = ent;
            }
        }
        if (hit == null) return null;

        // A click directly on a different, nearer entity remains an ordinary blocked rider click.
        if (hit.getContainingLocation() != null && hit.getContainingLocation().getAllEntities() != null) {
            for (SectorEntityToken other : hit.getContainingLocation().getAllEntities()) {
                if (other == null || other == mirrored || other == direct || other == primary || other == sector.getPlayerFleet()
                        || other.getLocation() == null || !other.isAlive() || !other.isVisibleToPlayerFleet()) continue;
                float dx = wx - other.getLocation().x;
                float dy = wy - other.getLocation().y;
                float d2 = dx * dx + dy * dy;
                float r = other.getRadius();
                if (r > 0f && d2 < r * r && d2 < best && best > hit.getRadius() * hit.getRadius()) {
                    return null;
                }
            }
        }
        return hit;
    }

    public synchronized boolean reopenSteppedOutDialogueAt(SectorAPI sector, float screenX, float screenY) {
        if (steppedOutDialogueEntityAt(sector, screenX, screenY) == null) return false;
        CampaignUIAPI ui = sector.getCampaignUI();
        DialogSnapshot snap = latestRiderSnapshot;
        RiderMirroredDialogPlugin plugin = new RiderMirroredDialogPlugin(snap, MultiplayerSession.get().isLocalSpectator());
        if (activeRiderDialogPlugin != null) activeRiderDialogPlugin.transferSuggestionTagsTo(plugin);
        if (!ui.showInteractionDialog(plugin, resolveDialogTarget(sector, snap))) {
            log.warn("Multiplayer: could not reopen mirrored dialogue | session=" + snap.getDialogSessionId());
            return false;
        }
        activeRiderDialogPlugin = plugin;
        clearRiderDialogueOptOut();
        screenGuard.setInMirroredDialogue(true);
        log.info("Multiplayer: rider reopened mirrored dialogue from map | session=" + snap.getDialogSessionId()
                + " entity=" + snap.entityId);
        return true;
    }

    private boolean isLocalRiderWithinStationDockingRange(SectorAPI sector, String marketId, String entityId) {
        if (sector == null || sector.getPlayerFleet() == null || sector.getPlayerFleet().getLocation() == null) return false;
        SectorEntityToken station = null;
        if (entityId != null && !entityId.isEmpty()) station = sector.getEntityById(entityId);
        if (station == null && marketId != null && !marketId.isEmpty() && sector.getEconomy() != null) {
            MarketAPI m = sector.getEconomy().getMarket(marketId);
            if (m != null) station = m.getPrimaryEntity();
        }
        if (station == null || station.getLocation() == null) return false;
        if (station.getContainingLocation() != sector.getPlayerFleet().getContainingLocation()) return false;
        return isHostWithinMarketDockingRange(
                sector.getPlayerFleet().getLocation().x, sector.getPlayerFleet().getLocation().y,
                station.getLocation().x, station.getLocation().y, station.getRadius());
    }

    private void tickRiderScreenGuard(SectorAPI sector, CampaignUIAPI ui) {
        tickRiderScreenGuard(sector, ui, false);
    }

    private void tickRiderScreenGuard(SectorAPI sector, CampaignUIAPI ui, boolean readOnlySpectator) {
        if (readOnlySpectator) {
            SpectatorReadOnlyGuard.get().advance(sector, MultiplayerSession.get());
        } else {
            SpectatorReadOnlyGuard.get().restoreAll();
        }
        if (riderOptedOutOfCurrentDialogue && LiveCombatGame.isLaunchOrCombatJoinActive()) {
            clearRiderMirroredDialogForCombat();
        }
        if (!riderStandaloneMarketId.isEmpty()) {
            boolean inCombatOrJoining = LiveCombatGame.isLaunchOrCombatJoinActive();
            boolean inRange = !inCombatOrJoining
                    && isLocalRiderWithinStationDockingRange(sector, riderStandaloneMarketId, riderStandaloneMarketEntityId);
            if (ui.getCurrentCoreTab() != CoreUITabId.CARGO) {
                riderStandaloneMarketId = "";
                riderStandaloneMarketEntityId = "";
                if (activeRiderDialogPlugin != null) {
                    activeRiderDialogPlugin.applySnapshot(null);
                    activeRiderDialogPlugin = null;
                }
            } else if (!inRange) {
                String closedReason = inCombatOrJoining
                        ? "Host entered combat - station market closed."
                        : "Host left docking range - station market closed.";
                riderStandaloneMarketId = "";
                riderStandaloneMarketEntityId = "";
                try {
                    InteractionDialogAPI cur = ui.getCurrentInteractionDialog();
                    if (cur != null && cur.getVisualPanel() != null) cur.getVisualPanel().closeCoreUI();
                    if (cur != null && cur.getPlugin() instanceof RiderMirroredDialogPlugin) cur.dismiss();
                } catch (RuntimeException ex) {
                    log.debug("Multiplayer: close standalone Rider market UI failed: " + ex);
                }
                activeRiderDialogPlugin = null;
                MultiplayerChatUI.recordSystemNotice(closedReason);
                ui.addMessage("Multiplayer: " + closedReason, com.fs.starfarer.api.util.Misc.getHighlightColor());
                log.info("Multiplayer: auto-closed Rider standalone market | reason=" + closedReason);
            }
        }
        if (pendingRiderDialogRetry && latestRiderSnapshot != null && latestRiderSnapshot.active
                && !riderOptedOutOfCurrentDialogue && ui.getCurrentCoreTab() == null
                && ui.getCurrentInteractionDialog() == null && !LiveCombatGame.isLaunchOrCombatJoinActive()) {
            activeRiderDialogPlugin = new RiderMirroredDialogPlugin(latestRiderSnapshot, readOnlySpectator);
            if (ui.showInteractionDialog(activeRiderDialogPlugin, resolveDialogTarget(sector, latestRiderSnapshot))) {
                pendingRiderDialogRetry = false;
                screenGuard.setInMirroredDialogue(true);
                log.info("Multiplayer: Rider mirrored dialogue retry succeeded | epoch=" + latestRiderSnapshot.epoch);
            }
        }
        if (activeRiderDialogPlugin != null && latestRiderSnapshot != null && latestRiderSnapshot.active
                && !riderOptedOutOfCurrentDialogue && riderStandaloneMarketId.isEmpty()
                && !pendingRiderDialogRetry && ui.getCurrentCoreTab() == null
                && !LiveCombatGame.isLaunchOrCombatJoinActive()) {
            InteractionDialogAPI curNow = ui.getCurrentInteractionDialog();
            if (curNow == null || curNow.getPlugin() != activeRiderDialogPlugin) {
                if (latestRiderSnapshot.epoch != lastUnexpectedCloseLoggedEpoch) {
                    lastUnexpectedCloseLoggedEpoch = latestRiderSnapshot.epoch;
                    log.warn("Multiplayer: mirrored dialog closed unexpectedly | epoch=" + latestRiderSnapshot.epoch
                            + " entity=" + latestRiderSnapshot.entityId
                            + " role=" + (readOnlySpectator ? "spectator" : "rider"));
                }
            }
        }
        CoreUITabId nowTab = ui.getCurrentCoreTab();
        if (nowTab != lastObservedRiderTab) {
            if (nowTab != null) {
                TabId tid = VanillaScreenRefreshBridge.toProtocolTabId(nowTab);
                if (tid != null) screenGuard.onRiderOpenTab(tid);
            } else if (lastObservedRiderTab != null) {
                TabId closed = VanillaScreenRefreshBridge.toProtocolTabId(lastObservedRiderTab);
                RestoreAction action = screenGuard.onRiderCloseTab(closed);
                if (riderOptedOutOfCurrentDialogue) {
                    // Closing a local screen returns a stepped-out rider to the campaign view.
                    screenGuard.setInMirroredDialogue(false);
                    lastObservedRiderTab = nowTab;
                    return;
                }
                if (action == RestoreAction.RESTORE_DIALOGUE && activeRiderDialogPlugin != null
                        && !LiveCombatGame.isLaunchOrCombatJoinActive()
                        && ui.getCurrentInteractionDialog() == null) {
                    SectorEntityToken target = sector.getPlayerFleet();
                    DialogSnapshot snap = activeRiderDialogPlugin.getCurrentSnapshot();
                    if (snap != null && !snap.entityId.isEmpty()) {
                        SectorEntityToken ent = sector.getEntityById(snap.entityId);
                        if (ent != null) target = ent;
                    }
                    ui.showInteractionDialog(activeRiderDialogPlugin, target);
                } else if (action == RestoreAction.RESTORE_MARKET_SUBMARKET
                        && activeRiderDialogPlugin != null
                        && !LiveCombatGame.isLaunchOrCombatJoinActive()) {
                    DialogSnapshot snap = activeRiderDialogPlugin.getCurrentSnapshot();
                    if (snap != null && snap.hasMarket() && ui.getCurrentInteractionDialog() != null) {
                        activeRiderDialogPlugin.openSharedMarketScreen(sector, snap.marketId, snap.activeSubmarketId);
                    } else {
                        log.debug("Multiplayer: Rider returned to Host market submarket "
                                + screenGuard.getHostMarketId() + "/" + screenGuard.getHostSubmarketId());
                    }
                }
            }
            lastObservedRiderTab = nowTab;
        }
    }
}
