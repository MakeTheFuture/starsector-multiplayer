package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.List;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.ConnectionQuality;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.TradeProtocol;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Main co-op loop on the campaign map. Runs every frame, including while
 * paused, so the Multiplayer connection stays alive in menus and while paused.
 * Registered as a transient script, so it is never written into saves.
 */
public final class MultiplayerCampaignScript implements EveryFrameScript {
    private static final Logger log = Global.getLogger(MultiplayerCampaignScript.class);

    private final PartnerFleetRegistry partnerRegistry = new PartnerFleetRegistry();
    private final NpcMirrorController npcMirror = NpcMirrorController.get();
    private long lastSentMs = 0;
    private String lastSentStatus = null;
    private boolean wasLinked = false;
    private String bannerText = null;
    private long lastSlowTickLogMs = 0L;
    public static final long SLOW_TICK_THRESHOLD_MS = 15L;
    private boolean done = false;

    // 0.5.0: always-visible connection quality line (only while linked).
    private String qualityText = null;
    private java.awt.Color qualityColor = null;
    private long lastHelperPollMs = 0;
    private volatile boolean helperPollRunning = false;
    private volatile int helperStatusSerial = 0;
    private int helperStatusSeen = 0;
    private volatile MultiplayerHelperClient.Status helperStatus = null;
    private volatile boolean helperStatusAnswered = false;
    private GuestFleetSetupDialogPlugin setupDialog = null;

    /** How often the Multiplayer Helper is asked about Direct/Relayed while linked. */
    static final long HELPER_POLL_MS = 2500L;

    public PartnerFleetController getPartnerController() { return partnerRegistry.primary(); }
    public PartnerFleetRegistry getPartnerRegistry() { return partnerRegistry; }
    public NpcMirrorController getNpcMirror() { return npcMirror; }

    public boolean isDone() { return done; }
    public boolean runWhilePaused() { return true; }

    public void beforeSave() {
        npcMirror.beforeSave();
        partnerRegistry.beforeSave();
        GuestFleetController.get().beforeSave();
        CustomEntitySyncController.get().beforeSave();
        NpcBattleController.get().beforeSave();
        HyperspaceSyncController.get().beforeSave();
        FactionRepSyncController.get().beforeSave();
        MarketEconomySyncController.get().beforeSave();
        WorldProgressSyncController.get().beforeSave();
        PlayerFactionSyncController.get().beforeSave();
        SpaceEntitiesSyncController.get().beforeSave();
        ContactsAndWorldManagersController.get().beforeSave();
        CampaignSpeedAndPauseController.get().beforeSave(Global.getSector());
        SharedMissionController.get().beforeSave(Global.getSector());
        MapPingController.get().beforeSave(Global.getSector());
        RiderFleetController.get().beforeSave();
        FollowPartnerController.get().beforeSave();
        MultiplayerHudPanel.get().hide();
        NativeTradeSession.cleanupAllLeaks(Global.getSector());
        LiveCombatGame.cleanupTempFleets();
    }
    public void afterSave() {
        partnerRegistry.afterSave();
        npcMirror.afterSave();
        CustomEntitySyncController.get().afterSave();
        NpcBattleController.get().afterSave();
        HyperspaceSyncController.get().afterSave();
        FactionRepSyncController.get().afterSave();
        MarketEconomySyncController.get().afterSave();
        WorldProgressSyncController.get().afterSave();
        PlayerFactionSyncController.get().afterSave();
        SpaceEntitiesSyncController.get().afterSave();
        ContactsAndWorldManagersController.get().afterSave();
        RiderFleetController.get().afterSave();
        SharedMissionController.get().afterSave();
    }

    public void advance(float amount) {
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        if (Global.getCurrentState() == com.fs.starfarer.api.GameState.CAMPAIGN) {
            session.markInCampaignActive();
        }
        try {
            boolean localBlocked = LocalFleetState.detectBlockingState(sector);
            if (session.isHostSide()) {
                session.setLocalBlockingState(localBlocked, localBlocked ? "host_ui_blocked" : "host_open_flight");
            }
            session.advance();
            try {
                HostNewGameFlow.tickCampaign(sector);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: host New Game flow error", e);
            }
            try {
                RiderFleetController.get().pollPreDownloadRiderApprovals(sector, session);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: rider approval polling error", e);
            }
            try {
                RiderHostDisconnectController.get().advance(sector);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: host disconnect recovery error", e);
            }

            boolean linked = session.isLinked();
            if (!wasLinked && linked) {
                maybePostFirstJoinTip(sector);
            }
            if (wasLinked && !linked) {
                partnerRegistry.reset();
                NativeTradeSession.cleanupAllLeaks(sector);
            }
            wasLinked = linked;

            keepRunningIfWanted(sector, linked);

            long now = System.currentTimeMillis();
            if (linked) {
                session.sendFleetRosterIfChanged(MultiplayerProtocol.encodeHulls(LocalFleetState.captureHulls()));
                if (session.isHostSide() && session.consumeNewPeerJoined()) {
                    MarketEconomySyncController.get().triggerSnapshotForNewPeer();
                    WorldProgressSyncController.get().triggerSnapshotForNewPeer();
                    PlayerFactionSyncController.get().triggerSnapshotForNewPeer();
                    SpaceEntitiesSyncController.get().triggerSnapshotForNewPeer();
                    ContactsAndWorldManagersController.get().triggerSnapshotForNewPeer();
                    FactionRepSyncController.get().triggerSnapshotForNewPeer();
                    OrbitAndClockSyncController.get().triggerImmediateSync();
                    SharedMissionController.get().triggerSnapshotForNewPeer();
                }
                partnerRegistry.applyRosters(session.getPeerHullsMap());
                String status = LocalFleetState.detectStatus();
                long interval = 1000L / Math.max(1, MultiplayerConfig.get().updatesPerSecond);
                if (now - lastSentMs >= interval || !status.equals(lastSentStatus)) {
                    MultiplayerMessage m = LocalFleetState.capture(status);
                    if (m != null) {
                        session.sendFleetState(m);
                        lastSentMs = now;
                        lastSentStatus = status;
                    }
                }
                partnerRegistry.receive(session.drainPartnerFleetUpdates());
            } else {
                session.drainPartnerFleetUpdates();
            }
            long tickStartNs = System.nanoTime();
            partnerRegistry.advance(session.getRemotePeers());
            long tPartnerMs = (System.nanoTime() - tickStartNs) / 1_000_000L;
            if (!linked) RiderFleetController.get().advance(partnerRegistry);
            if (!linked) SharedFleetMirrorController.get().advance(Global.getSector());
            if (!linked) {
                try {
                    FleetWarningPopupController.get().advance(sector, session);
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: fleet warning pop-up error", e);
                }
            }
            npcMirror.advance();
            try {
                OrbitAndClockSyncController.get().advance(sector, session, localBlocked);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: clock/orbit sync error", e);
            }
            try {
                LiveCombatGame.advanceCampaign();
            } catch (RuntimeException e) {
                log.warn("Multiplayer: live battle error", e);
            }
            try {
                if (!linked) FollowPartnerController.get().reset();
                FollowPartnerController.get().advance(partnerRegistry, linked);
                try {
                    if (linked) FollowLinesRenderer.get().ensureRegistered(partnerRegistry);
                    else FollowLinesRenderer.get().unregister();
                } catch (RuntimeException ignored) {}
                try {
                    if (linked) WorldDriftChecksumController.get().advance(sector, session, partnerRegistry);
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: world drift checksum error", e);
                }
            } catch (RuntimeException e) {
                log.warn("Multiplayer: follow partner error", e);
            }

            try {
                tickPartnerTrade(sector, session, linked, now);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: trade error", e);
            }
            if (PartnerInteractionDialogPlugin.takeChatRequest()) {
                try {
                    MultiplayerChatUI.openChatBar();
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: could not open the chat bar", e);
                }
            }
            try {
                pollHelperStatus(session, linked, now);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: connection quality check error", e);
            }
            try {
                tickGuestFleet(sector, session);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: Guest fleet error", e);
            }
            try {
                CustomEntitySyncController.get().advance();
            } catch (RuntimeException e) {
                log.warn("Multiplayer: object sync error", e);
            }
            try {
                NpcBattleController.get().advance();
            } catch (RuntimeException e) {
                log.warn("Multiplayer: NPC battle sync error", e);
            }
            try {
                HyperspaceSyncController.get().advance();
            } catch (RuntimeException e) {
                log.warn("Multiplayer: hyperspace sync error", e);
            }
            try {
                FactionRepSyncController.get().advance();
                MarketEconomySyncController.get().advance(amount, session);
                WorldProgressSyncController.get().advance(amount, session);
                PlayerFactionSyncController.get().advance(amount, session);
                SpaceEntitiesSyncController.get().advance(amount, session);
                ContactsAndWorldManagersController.get().advance(amount, session);
                SharedMissionController.get().advance(sector, session);
                SharedRadarController.get().advance(amount, session);
                WorldStateSyncController.get().advanceSystemDiscoveries(amount, session);
                partnerRegistry.reapplySensorStrength();
                for (MultiplayerMessage qm : session.drainQolUpdates()) {
                    if (com.makethefuture.multiplayer.net.MultiplayerQolProtocol.MAP_PING.equals(qm.type)) {
                        MapPingController.get().onRemotePing(sector, qm, now);
                    } else if (com.makethefuture.multiplayer.net.MultiplayerQolProtocol.SYSTEM_DISCOVERY.equals(qm.type)) {
                        WorldStateSyncController.get().onRemoteSystemDiscoveries(sector, session, qm);
                    } else if (com.makethefuture.multiplayer.net.MultiplayerQolProtocol.LOOT_SPLIT.equals(qm.type)) {
                        MultiplayerLootSplitController.get().onRemoteLootSplit(sector, session, qm);
                    } else if (com.makethefuture.multiplayer.net.MultiplayerQolProtocol.LOOT_CARGO_SPLIT.equals(qm.type)) {
                        MultiplayerLootSplitController.get().onRemoteCargoLootSplit(sector, session, qm);
                    }
                }
                for (MultiplayerMessage slm : session.drainSharedLootUpdates()) {
                    SharedLootController.get().onMessage(sector, session, slm, now);
                }
                MapPingController.get().advance(sector, session, now);
                MultiplayerLootSplitController.get().advance(sector, session, now);
                RiderLootPreviewController.get().advance(sector, session, now);
                RiderFleetController.get().advance(partnerRegistry);
                SharedFleetMirrorController.get().advance(sector);
                RiderTradeLockController.get().advance(sector);
                SharedScreenSyncController.get().advance(sector, session);
                try {
                    FleetWarningPopupController.get().advance(sector, session);
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: fleet warning pop-up error", e);
                }
            } catch (RuntimeException e) {
                log.warn("Multiplayer: faction standing sync error", e);
            }

            showNotices(sector, session);
            showChatLines(sector, session);
            showTradeAndFleetNotes(sector);
            updateQualityLine(sector, session);
            MultiplayerHudPanel.get().tick(sector, session, partnerRegistry);
            HumanPortraitBadgeController.advance(sector, session, partnerRegistry);
            MultiplayerMenuUI.tickInSession();
            // 0.9.0: Shared Campaign Speed-Up & Shared Campaign Pause
            long tBeforeHudNs = System.nanoTime();
            CampaignSpeedAndPauseController.get().advance(sector, session, localBlocked, amount);
            long totalTickMs = (System.nanoTime() - tickStartNs) / 1_000_000L;
            if (totalTickMs >= SLOW_TICK_THRESHOLD_MS && now - lastSlowTickLogMs >= 2000L) {
                lastSlowTickLogMs = now;
                long tHudSpeedMs = (System.nanoTime() - tBeforeHudNs) / 1_000_000L;
                log.info("Multiplayer: slow_tick | totalMs=" + totalTickMs
                        + " partnerMs=" + tPartnerMs + " speedMs=" + tHudSpeedMs
                        + " peers=" + session.getRemotePeers().size()
                        + " ff=" + CampaignSpeedAndPauseController.get().isSpeedUpActive());
            }
            MultiplayerChatUI.tick();
            updateBanner(sector, session);
        } catch (RuntimeException e) {
            log.error("Multiplayer: error in campaign loop", e);
        }
    }

    /** 0.5.0: partner trading - incoming messages, undo when the connection ends, and messages to the player. */
    private void tickPartnerTrade(SectorAPI sector, MultiplayerSession session, boolean linked, long now) {
        PartnerTradeController trade = PartnerTradeController.get();
        PartnerTradeController.Sender out = PartnerInteractionDialogPlugin.sender();
        for (MultiplayerMessage m : session.drainTradeUpdates()) {
            if (m != null && TradeProtocol.isTradeMessage(m.type)) {
                trade.handle(m, PlayerGoods.INSTANCE, out, now);
            }
        }
        trade.advance(session.getLinkEndSerial(), linked, PlayerGoods.INSTANCE, out, now);
        // 0.7.4: Hold both fleets in position while a trade session is active so neither fleet drifts apart.
        if (linked && NativeTradeSession.isOpen()) {
            NativeTradeSession.tickOpenTrade(sector);
        }
        if (linked && (trade.isTradeSessionActive() || NativeTradeSession.isOpen())) {
            NativeTradeSession.holdFleetStationary(sector.getPlayerFleet());
        }
        // 0.7.4: Auto-open immediate "<Name> wants to trade" popup on partner screen when TRADE_INVITE arrives.
        // 0.7.5: Keep the invite pending until the trade window can actually open.
        if (linked && trade.hasIncomingInvitePopup()) {
            try {
                CampaignUIAPI ui = sector.getCampaignUI();
                com.fs.starfarer.api.campaign.CampaignFleetAPI pfTarget = tradeInviteFleet(trade);
                if (ui != null && pfTarget != null && !ui.isShowingDialog()
                        && ui.getCurrentInteractionDialog() == null && ui.getCurrentCoreTab() == null) {
                    if (ui.showInteractionDialog(new PartnerInteractionDialogPlugin(true), pfTarget)) {
                        trade.consumeIncomingInvitePopup();
                    }
                }
            } catch (RuntimeException ignored) {}
        }
    }

    /** Stand-in fleet of the player who sent the trade invite (or the Host fleet they ride in), or the main partner fleet if unknown. */
    private com.fs.starfarer.api.campaign.CampaignFleetAPI tradeInviteFleet(PartnerTradeController trade) {
        String from = trade.getIncomingInviteFrom();
        if (from != null && !from.isEmpty() && partnerRegistry != null) {
            com.fs.starfarer.api.campaign.CampaignFleetAPI f = partnerRegistry.getFleetForPeer(from);
            if (f != null) return f;
            String riderOf = MultiplayerSession.get().getPeerRiderOf(from);
            if (riderOf != null && !riderOf.isEmpty()) {
                f = partnerRegistry.getFleetForPeer(riderOf);
                if (f != null) return f;
            }
        }
        return getPartnerController() != null ? getPartnerController().getFleet() : null;
    }

    private void showTradeAndFleetNotes(SectorAPI sector) {
        CampaignUIAPI ui = sector.getCampaignUI();
        for (String n : PartnerTradeController.get().drainNotes()) {
            if (ui == null || n == null || n.isEmpty()) continue;
            Color c = n.startsWith("Trade complete") ? Misc.getPositiveHighlightColor()
                    : n.startsWith("Trade cancelled") || n.contains("declined") ? Misc.getNegativeHighlightColor()
                    : Misc.getHighlightColor();
            MultiplayerChatUI.recordSystemNotice(n);
            ui.addMessage("Multiplayer: " + n, c);
        }
        for (String n : GuestFleetController.get().drainNotes()) {
            if (ui == null || n == null || n.isEmpty()) continue;
            MultiplayerChatUI.recordSystemNotice(n);
            ui.addMessage("Multiplayer: " + n, n.startsWith("Could not") ? Misc.getNegativeHighlightColor()
                    : Misc.getPositiveHighlightColor());
        }
    }

    /** 0.5.0: asks the Multiplayer Helper every few seconds whether the online link is Direct or Relayed. */
    private void pollHelperStatus(MultiplayerSession session, boolean linked, long now) {
        int serial = helperStatusSerial;
        if (serial != helperStatusSeen) {
            helperStatusSeen = serial;
            // If the helper did not answer, keep the last known connection type.
            if (helperStatusAnswered && helperStatus != null) session.applyHelperStatus(helperStatus);
        }
        if (!linked) return;
        if (helperPollRunning || now - lastHelperPollMs < HELPER_POLL_MS) return;
        lastHelperPollMs = now;
        helperPollRunning = true;
        MultiplayerHelperClient.fetchStatus(new MultiplayerHelperClient.StatusCallback() {
            public void done(MultiplayerHelperClient.Status status) {
                helperStatus = status;
                helperStatusAnswered = true;
                helperStatusSerial++;
                helperPollRunning = false;
            }
        });
    }

    /** 0.5.0: the Guest's fleet setup on first join, and keeping the Guest's fleet while linked. */
    private void tickGuestFleet(SectorAPI sector, MultiplayerSession session) {
        GuestFleetController g = GuestFleetController.get();
        g.advance();
        CampaignUIAPI ui = sector.getCampaignUI();
        if (setupDialog != null && ui != null && ui.getCurrentInteractionDialog() == null) {
            // Closed without choosing: keep the current fleet.
            if (!setupDialog.wasDecided()) g.chooseLaterAsClone();
            setupDialog = null;
        }
        if (!g.takeSetupDialogRequest()) return;
        if (ui == null || ui.isShowingDialog() || ui.isShowingMenu() || sector.getPlayerFleet() == null) {
            g.requestSetupDialogAgain(); // try again once nothing else is open
            return;
        }
        GuestFleetSetupDialogPlugin d = new GuestFleetSetupDialogPlugin();
        if (ui.showInteractionDialog(d, sector.getPlayerFleet())) setupDialog = d;
        else g.requestSetupDialogAgain();
    }

    /**
     * 0.5.0: compact connection quality line, shown under the Multiplayer status line while linked and
     * hidden when playing alone. Muted when healthy, amber when Relayed, red when the connection is slow.
     */
    private void updateQualityLine(SectorAPI sector, MultiplayerSession session) {
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null || ui.getMessageDisplay() == null) return;
        String want = null;
        Color color = Misc.getGrayColor();
        if (session.isLinked() && !MultiplayerConfig.get().isShowHudPanel()) {
            ConnectionQuality q = session.getQuality();
            want = qualityLineText(q);
            color = qualityLineColor(q.level());
        }
        boolean changed = want == null ? qualityText != null
                : !want.equals(qualityText) || qualityColor == null || !qualityColor.equals(color);
        if (!changed) return;
        if (qualityText != null) {
            ui.getMessageDisplay().removeMessage(qualityText);
            qualityText = null;
            qualityColor = null;
        }
        if (want != null) {
            ui.getMessageDisplay().addMessage(want, color);
            qualityText = want;
            qualityColor = color;
        }
    }

    /** Pure: e.g. "Connection: Direct - 12 ms". */
    public static String qualityLineText(ConnectionQuality q) {
        return "Connection: " + q.compactText();
    }

    /** Pure: muted grey when healthy, amber when Relayed, red when slow. */
    public static Color qualityLineColor(ConnectionQuality.Level level) {
        if (level == ConnectionQuality.Level.SLOW) return new Color(250, 90, 80);
        if (level == ConnectionQuality.Level.RELAY) return new Color(255, 180, 70);
        return new Color(150, 150, 150);
    }

    private void showChatLines(SectorAPI sector, MultiplayerSession session) {
        List<String> lines = session.drainChatLines();
        if (lines.isEmpty()) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null) return;
        Color chatColor = new Color(135, 230, 255);
        for (String line : lines) {
            if (line == null || line.trim().isEmpty()) continue;
            try {
                ui.addMessage("[Chat] " + line, chatColor);
            } catch (RuntimeException ignored) {}
        }
    }

    private void showNotices(SectorAPI sector, MultiplayerSession session) {
        List<MultiplayerSession.Notice> notices = session.drainNotices();
        if (notices.isEmpty()) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        for (MultiplayerSession.Notice n : notices) {
            if (ui == null) continue;
            Color c = n.kind == 1 ? Misc.getPositiveHighlightColor()
                    : n.kind == 2 ? Misc.getNegativeHighlightColor()
                    : n.kind == 3 ? Misc.getHighlightColor() : Misc.getTextColor();
            MultiplayerChatUI.recordSystemNotice(n.text);
            ui.addMessage("Multiplayer: " + n.text, c);
        }
    }

    /** 0.10.0: Pure helper — never draw the yellow status banner over Core UI tabs, dialogs, or menus. */
    public static boolean shouldShowStatusBanner(boolean showSetting, boolean wantedOrLinked,
                                                 boolean coreTabOpen, boolean showingDialog, boolean showingMenu) {
        return showSetting && wantedOrLinked && !coreTabOpen && !showingDialog && !showingMenu;
    }

    private void updateBanner(SectorAPI sector, MultiplayerSession session) {
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null || ui.getMessageDisplay() == null) return;
        boolean coreTabOpen = false;
        boolean showingDialog = false;
        boolean showingMenu = false;
        try {
            coreTabOpen = ui.getCurrentCoreTab() != null;
            showingDialog = ui.isShowingDialog();
            showingMenu = ui.isShowingMenu();
        } catch (RuntimeException ignored) {}
        String want = null;
        if (shouldShowStatusBanner(MultiplayerConfig.get().showStatusBanner,
                session.isWanted() || session.isLinked(), coreTabOpen, showingDialog, showingMenu)) {
            want = session.statusText();
        }
        if (bannerText != null && !bannerText.equals(want)) {
            ui.getMessageDisplay().removeMessage(bannerText);
            bannerText = null;
        }
        if (want != null && !want.equals(bannerText)) {
            ui.getMessageDisplay().addMessage(want, Misc.getHighlightColor());
            bannerText = want;
        }
    }

    /**
     * Optional testing help: while linked and the option is on, lift the automatic pause
     * that happens when this game's window loses focus. Never while a dialog, menu or battle is open.
     */
    /**
     * While linked, campaign time keeps running: a pause (Space, or the automatic pause when this
     * window loses focus) is lifted straight away, so both players share one continuous real-time clock.
     * Never while a dialog, menu or battle is open, so menus and dialogs still work normally.
     * The keepUnpausedWhileLinked setting can turn this off.
     */
    private void keepRunningIfWanted(SectorAPI sector, boolean linked) {
        if (!linked) return;
        MultiplayerConfig cfg = MultiplayerConfig.get();
        if (!cfg.isKeepUnpausedWhileLinked()) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        boolean dialog = ui != null && ui.isShowingDialog();
        if (dialog && FleetWarningPopupController.get().isWarningPopupOpenOnly(sector)) dialog = false;
        boolean menu = ui != null && ui.isShowingMenu();
        boolean combat = Global.getSettings().getCurrentState() == GameState.COMBAT;
        if (!CampaignSpeedAndPauseController.get().isSharedPaused()
                && MultiplayerConfig.shouldKeepUnpaused(true, true, sector.isPaused(), dialog, menu, combat)) {
            sector.setPaused(false);
        }
    }

    public static final String MEM_FIRST_JOIN_TIP = "$multiplayerFirstJoinTipShown";

    /** Plain-English one-time onboarding tip posted on first campaign join. */
    public static String firstJoinTipText(String chatKeyLabel) {
        String key = (chatKeyLabel == null || chatKeyLabel.trim().isEmpty()) ? "Enter" : chatKeyLabel.trim();
        return "Press " + key + " to chat | Right-click a teammate's fleet to follow";
    }

    private void maybePostFirstJoinTip(SectorAPI sector) {
        if (sector == null) return;
        try {
            com.fs.starfarer.api.campaign.rules.MemoryAPI mem = sector.getMemoryWithoutUpdate();
            if (mem != null && mem.getBoolean(MEM_FIRST_JOIN_TIP)) return;
            if (mem != null) mem.set(MEM_FIRST_JOIN_TIP, true);
            String tip = firstJoinTipText(MultiplayerConfig.get().chatHotkeyLabel());
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) ui.addMessage(tip, Misc.getHighlightColor());
            MultiplayerChatUI.recordSystemNotice(tip);
        } catch (RuntimeException ignored) {}
    }
}
