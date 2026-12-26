package com.makethefuture.multiplayer;

import java.util.List;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;

/**
 * 1.1.0: Host "New Game" flow. The room is prepared but held unpublished while the Host creates a new
 * campaign; once the campaign is loaded and the opening dialog has closed, the game is saved once and the
 * room is published with that fresh save. If the Host backs out of New Game to the main menu, the held
 * room is stopped.
 */
public final class HostNewGameFlow {
    private static final Logger log = Global.getLogger(HostNewGameFlow.class);

    public enum Phase { IDLE, WAITING_FOR_CAMPAIGN, IN_CAMPAIGN, SAVING, PUBLISHING, DONE, CANCELLED }

    /** Pure state machine (no game calls), so every transition can be unit tested. */
    public static final class Machine {
        public Phase phase = Phase.IDLE;
        boolean sawTitleDialog = false;
        boolean sawOpeningDialog = false;
        int idleCampaignFrames = 0;

        public void start() {
            phase = Phase.WAITING_FOR_CAMPAIGN;
            sawTitleDialog = false;
            sawOpeningDialog = false;
            idleCampaignFrames = 0;
        }

        public boolean isPending() {
            return phase == Phase.WAITING_FOR_CAMPAIGN || phase == Phase.IN_CAMPAIGN
                    || phase == Phase.SAVING || phase == Phase.PUBLISHING;
        }

        /**
         * Main-menu frame. Returns true when the Host cancelled New Game (the New Game dialog was seen and
         * closed again while still on the main menu, before any campaign loaded).
         */
        public boolean onTitleFrame(boolean titleDialogShowing) {
            if (phase != Phase.WAITING_FOR_CAMPAIGN) return false;
            if (titleDialogShowing) {
                sawTitleDialog = true;
                return false;
            }
            if (sawTitleDialog) {
                phase = Phase.CANCELLED;
                return true;
            }
            return false;
        }

        public void onCampaignLoaded() {
            if (phase == Phase.WAITING_FOR_CAMPAIGN) {
                phase = Phase.IN_CAMPAIGN;
                sawOpeningDialog = false;
                idleCampaignFrames = 0;
            }
        }

        /**
         * Campaign frame. Returns true exactly once, when the opening dialog has closed (true -> false) and
         * the new-game advance is finished, or when no opening dialog appeared for a while.
         */
        public boolean onCampaignFrame(boolean showingDialog, boolean newGameAdvance) {
            if (phase != Phase.IN_CAMPAIGN) return false;
            if (showingDialog || newGameAdvance) {
                if (showingDialog) sawOpeningDialog = true;
                idleCampaignFrames = 0;
                return false;
            }
            if (sawOpeningDialog) {
                phase = Phase.SAVING;
                return true;
            }
            // No opening dialog at all (for example a modded start): wait a few seconds of clear frames.
            if (++idleCampaignFrames >= 180) {
                phase = Phase.SAVING;
                return true;
            }
            return false;
        }

        /** afterGameSave(): returns true when this save is the one the held room was waiting for. */
        public boolean onGameSaved() {
            if (phase != Phase.SAVING) return false;
            phase = Phase.PUBLISHING;
            return true;
        }

        public void onPublished(boolean ok) {
            if (phase == Phase.PUBLISHING) phase = ok ? Phase.DONE : Phase.SAVING;
        }

        public void reset() {
            phase = Phase.IDLE;
        }
    }

    private static final Machine machine = new Machine();
    private static volatile boolean hostingRoom = false;

    private HostNewGameFlow() {}

    public static synchronized Machine machine() { return machine; }

    /** A room is hosted by this game (held or published). */
    public static boolean isHostingRoom() { return hostingRoom; }
    public static void setHostingRoom(boolean hosting) { hostingRoom = hosting; }

    /** Pure: newest selectable save name, or "" (New Game) when there is none. */
    public static String newestSaveName(List<MultiplayerHelperClient.Save> saves) {
        MultiplayerHelperClient.Save best = null;
        if (saves != null) {
            for (MultiplayerHelperClient.Save s : saves) {
                if (!MultiplayerMenuUI.isSelectableSave(s)) continue;
                if (best == null || savedAt(s) > savedAt(best)) best = s;
            }
        }
        return best == null ? "" : best.name;
    }

    private static long savedAt(MultiplayerHelperClient.Save s) {
        return s.lastModified;
    }

    public static synchronized void beginHeldNewGame() {
        machine.start();
        hostingRoom = true;
        log.info("Multiplayer: host New Game flow started; room held unpublished until the new campaign is saved");
    }

    /** Called every frame on the main menu. */
    public static void tickTitle() {
        boolean cancel;
        synchronized (HostNewGameFlow.class) {
            if (machine.phase != Phase.WAITING_FOR_CAMPAIGN) return;
            boolean title;
            try { title = Global.getCurrentState() == GameState.TITLE; } catch (RuntimeException e) { return; }
            if (!title) return;
            Boolean dlg = DirectSaveLoader.titleScreenShowingDialog();
            if (dlg == null) return; // cannot tell; never cancel blindly
            cancel = machine.onTitleFrame(dlg.booleanValue());
        }
        if (cancel) {
            log.info("Multiplayer: host New Game cancelled on the main menu; stopping the held room");
            hostingRoom = false;
            MultiplayerHelperClient.stopHostingAsync();
            synchronized (HostNewGameFlow.class) { machine.reset(); }
        }
    }

    public static synchronized void onCampaignLoaded() {
        machine.onCampaignLoaded();
    }

    /** Called every campaign frame. */
    public static void tickCampaign(SectorAPI sector) {
        if (sector == null) return;
        boolean save = false;
        synchronized (HostNewGameFlow.class) {
            if (machine.phase == Phase.WAITING_FOR_CAMPAIGN) machine.onCampaignLoaded();
            if (machine.phase != Phase.IN_CAMPAIGN) return;
            CampaignUIAPI ui = sector.getCampaignUI();
            boolean dialog = ui != null && (ui.isShowingDialog() || ui.getCurrentInteractionDialog() != null);
            boolean nga = false;
            try { nga = sector.isInNewGameAdvance(); } catch (RuntimeException ignored) {}
            save = machine.onCampaignFrame(dialog, nga);
        }
        if (save) {
            try {
                CampaignUIAPI ui = sector.getCampaignUI();
                if (ui != null) {
                    log.info("Multiplayer: host New Game opening finished; saving the new campaign before publishing the room");
                    ui.cmdSave();
                } else {
                    synchronized (HostNewGameFlow.class) { machine.phase = Phase.IN_CAMPAIGN; }
                }
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not save the new campaign for the held room", e);
                synchronized (HostNewGameFlow.class) { machine.phase = Phase.IN_CAMPAIGN; machine.sawOpeningDialog = true; }
            }
        }
    }

    /** Called from ModPlugin.afterGameSave(). */
    public static void onAfterGameSave() {
        boolean publish;
        synchronized (HostNewGameFlow.class) {
            publish = machine.onGameSaved();
        }
        if (publish) {
            log.info("Multiplayer: new campaign saved; publishing the held room");
            MultiplayerHelperClient.publishHeldRoomAsync(new MultiplayerHelperClient.SimpleCallback() {
                public void done(boolean ok) {
                    synchronized (HostNewGameFlow.class) { machine.onPublished(ok); }
                    log.info("Multiplayer: held room publish " + (ok ? "succeeded" : "failed, will retry on the next save"));
                }
            });
            return;
        }
        boolean hosting = hostingRoom;
        try {
            MultiplayerSession session = MultiplayerSession.get();
            if (session != null && session.isHostSide() && (session.isHosting() || session.isLinked())) hosting = true;
        } catch (RuntimeException ignored) {}
        if (hosting) {
            MultiplayerHelperClient.refreshHostedSaveAsync();
        }
    }

    public static synchronized void onGameSaveFailed() {
        if (machine.phase == Phase.SAVING) {
            machine.phase = Phase.IN_CAMPAIGN;
            machine.sawOpeningDialog = true;
            machine.idleCampaignFrames = 180;
        }
    }
}
