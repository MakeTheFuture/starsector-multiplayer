package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.combat.ViewportAPI;

/**
 * Unified 30-second Host disconnect recovery for every linked guest, Own Fleet and Rider alike.
 *
 * 1. Grace window: when a linked guest loses the Host link, the campaign is paused once, the Player List
 *    shows "Host disconnected — reconnecting...", and the guest keeps retrying the Host for 30 seconds.
 *    A rider keeps its rider state during the window so a returning Host resumes riding seamlessly.
 *    The pause is never re-forced: the player can unpause with Space or save at any time.
 * 2. Session guard: the Host puts a fresh in-memory session id in its handshake. If the Host that answers
 *    during the window has a different session id (Host restarted, reloaded, or started a new room),
 *    auto-reconnect is refused and the guest returns to single-player immediately.
 * 3. Clean single-player: after 30 seconds without the same Host session, stop retrying, clear editor and
 *    trade locks, release a rider's local fleet, and leave the save playable.
 * 4. Main menu: only if releasing the rider fleet itself fails, save and exit to the main menu.
 *
 * Live Host migration (electing a new Host) is deferred to a later release; the election helpers below are
 * kept as pure functions for that future work and are not used by the runtime recovery.
 */
public final class RiderHostDisconnectController {
    private static final Logger log = Global.getLogger(RiderHostDisconnectController.class);
    private static final RiderHostDisconnectController INSTANCE = new RiderHostDisconnectController();

    public static RiderHostDisconnectController get() { return INSTANCE; }

    /** How long a guest keeps waiting for the Host to come back before returning to single-player. */
    public static final long GRACE_WINDOW_MS = 30_000L;

    public static final String MSG_LINK_LOST = "Disconnected from Host — paused while retrying...";
    public static final String MSG_TIMEOUT =
            "Lost connection to Host after 30s — returned to single-player. A local backup save was created automatically when on the campaign map. You can keep playing, save manually, or re-host from that backup.";
    public static final String MSG_SESSION_ENDED =
            "The Host's session ended — returned to single-player. A local backup save was created automatically when on the campaign map. You can keep playing, save manually, or re-host from that backup.";
    public static final String MSG_RELEASE_FAILED =
            "The Host disconnected and your fleet could not be restored. Saving and returning to the main menu.";
    /** Status row shown in the top-right Player List during the grace window. */
    public static final String PLAYER_LIST_STATUS = "Host disconnected — reconnecting...";

    /** Pure: reconnecting countdown text, e.g. "Host disconnected — reconnecting... 24s". */
    public static String countdownText(long elapsedMs, long windowMs) {
        long left = windowMs - Math.max(0L, elapsedMs);
        long secs = Math.max(0L, (left + 999L) / 1000L);
        return "Host disconnected — reconnecting... " + secs + "s";
    }

    /** Countdown text while a guest waits for the Host to come back, otherwise null. */
    public static String hostDisconnectCountdownText() {
        RiderHostDisconnectController d = get();
        if (!d.isInGrace()) return null;
        return countdownText(d.getGraceElapsedMs(), GRACE_WINDOW_MS);
    }

    public enum Phase { IDLE, GRACE, DONE }

    public enum Action { WAIT, RESUME, PROMOTE_LOCAL, SINGLE_PLAYER }

    /** Outcome of the Host session id check when a guest receives the Host handshake. */
    public enum SessionCheck { ACCEPT, SESSION_ENDED }

    /** One remaining player from the last roster before the Host link was lost. */
    public static final class Candidate {
        public final String id;
        public final boolean rider;
        public Candidate(String id, boolean rider) {
            this.id = id == null ? "" : id;
            this.rider = rider;
        }
    }

    public static final class Decision {
        public final Action action;
        public final String electedId;
        public final String method;
        public final int remaining;
        Decision(Action action, String electedId, String method, int remaining) {
            this.action = action;
            this.electedId = electedId == null ? "" : electedId;
            this.method = method == null ? "" : method;
            this.remaining = remaining;
        }
    }

    private Phase phase = Phase.IDLE;
    private long graceElapsedMs = 0L;
    private long lastTickMs = 0L;
    private boolean combatHeld = false;
    private String lostReason = "";
    private String selfId = "";
    private boolean localRider = false;
    private boolean pauseIssued = false;
    private final List<Candidate> remaining = new ArrayList<Candidate>();

    private RiderHostDisconnectController() {}

    // ------------------------------------------------------------------ pure decisions

    /**
     * Pure: remaining players after the Host left = the local player plus every roster entry that is
     * neither the Host nor the local player.
     */
    public static List<Candidate> remainingPlayers(String selfId, boolean selfRider, Collection<Candidate> roster) {
        List<Candidate> out = new ArrayList<Candidate>();
        String self = selfId == null || selfId.isEmpty() ? "self" : selfId;
        out.add(new Candidate(self, selfRider));
        if (roster != null) {
            for (Candidate c : roster) {
                if (c == null || c.id.isEmpty()) continue;
                if (MultiplayerSession.HOST_PEER_ID.equals(c.id) || self.equals(c.id)) continue;
                boolean dup = false;
                for (Candidate o : out) if (o.id.equals(c.id)) dup = true;
                if (!dup) out.add(c);
            }
        }
        return out;
    }

    /** Pure: deterministic next Host among the remaining players (reserved for future Host migration). */
    public static String electNextHost(List<Candidate> remaining) {
        if (remaining == null || remaining.size() < 2) return "";
        boolean anyRider = false;
        for (Candidate c : remaining) if (c.rider) anyRider = true;
        List<String> pool = new ArrayList<String>();
        for (Candidate c : remaining) {
            if (c.id.isEmpty()) continue;
            if (anyRider && !c.rider) continue;
            pool.add(c.id);
        }
        if (pool.isEmpty()) return "";
        Collections.sort(pool);
        return pool.get(0);
    }

    /** Pure: election method name for diagnostics (reserved for future Host migration). */
    public static String electionMethod(int remainingCount) {
        if (remainingCount <= 1) return "none";
        if (remainingCount == 2) return "tiebreaker";
        return "quorum-vote";
    }

    /**
     * Pure: unified grace decision for Own Fleet and Rider guests. While the Host is gone the guest waits
     * until the grace window has elapsed, then returns to single-player. No Host migration in 1.1.0.
     */
    public static Decision decide(boolean reconnected, long elapsedMs, long graceMs, String selfId,
                                  List<Candidate> remaining, boolean promotionSupported) {
        int n = remaining == null ? 0 : remaining.size();
        if (reconnected) return new Decision(Action.RESUME, "", "", n);
        if (elapsedMs < graceMs) return new Decision(Action.WAIT, "", "", n);
        return new Decision(Action.SINGLE_PLAYER, "", "none", n);
    }

    /**
     * Pure: session id guard. During the grace window, a Host answering with a different session id than
     * the one this guest was linked to means the Host's session ended. Outside the window, or when either
     * id is unknown, the handshake is accepted normally.
     */
    public static SessionCheck checkSession(boolean inGrace, String rememberedId, String answeredId) {
        if (!inGrace) return SessionCheck.ACCEPT;
        String a = rememberedId == null ? "" : rememberedId.trim();
        String b = answeredId == null ? "" : answeredId.trim();
        if (a.isEmpty() || b.isEmpty()) return SessionCheck.ACCEPT;
        return a.equals(b) ? SessionCheck.ACCEPT : SessionCheck.SESSION_ENDED;
    }

    /**
     * Pure: combat-safe grace clock. Returns the milliseconds to add to the grace timer for the interval
     * that just ended; zero while the local player is in combat or the interval ended in combat.
     */
    public static long graceClockDelta(long deltaMs, boolean inCombatNow, boolean heldForCombat) {
        if (inCombatNow || heldForCombat) return 0L;
        return Math.max(0L, deltaMs);
    }

    // ------------------------------------------------------------------ runtime

    /** Called from MultiplayerSession when a linked guest (Own Fleet or Rider) loses the Host link. */
    public synchronized void onHostLinkLost(long now, String reason, String localId, boolean rider,
                                            Collection<Candidate> rosterSnapshot) {
        if (phase == Phase.GRACE) return;
        phase = Phase.GRACE;
        graceElapsedMs = 0L;
        lastTickMs = now;
        combatHeld = false;
        pauseIssued = false;
        localRider = rider;
        lostReason = reason == null ? "" : reason;
        selfId = localId == null ? "" : localId;
        remaining.clear();
        remaining.addAll(remainingPlayers(selfId, rider, rosterSnapshot));
        log.info("Multiplayer: host disconnect detected | role=" + (rider ? "rider" : "own-fleet")
                + " reason=" + safe(lostReason) + " remaining=" + remaining.size());
        log.info("Multiplayer: host disconnect grace started | windowMs=" + GRACE_WINDOW_MS
                + " retrying=yes pause=once playerList=reconnecting");
    }

    /** True while a rider's state must be kept intact because the Host may still come back. */
    public synchronized boolean shouldHoldRiderState() {
        return phase == Phase.GRACE && localRider;
    }

    /** True while any guest is inside the 30-second reconnect grace window. */
    public synchronized boolean isInGrace() {
        return phase == Phase.GRACE;
    }

    /** True while the Player List should stay visible with the reconnecting status row. */
    public synchronized boolean shouldShowDisconnectStatus() {
        return phase == Phase.GRACE;
    }

    public synchronized boolean wasLocalRider() { return localRider; }

    public synchronized long getGraceElapsedMs() { return graceElapsedMs; }

    public synchronized boolean isPauseIssued() { return pauseIssued; }

    public synchronized Phase getPhase() { return phase; }

    public synchronized void reset() {
        phase = Phase.IDLE;
        remaining.clear();
        lostReason = "";
        selfId = "";
        localRider = false;
        graceElapsedMs = 0L;
        combatHeld = false;
        pauseIssued = false;
    }

    /** Campaign tick. Safe to call every frame. */
    public void advance(SectorAPI sector) {
        boolean combat = false;
        try {
            combat = Global.getCurrentState() == com.fs.starfarer.api.GameState.COMBAT;
        } catch (RuntimeException ignored) {}
        advanceAt(sector, System.currentTimeMillis(), combat);
    }

    /** Combat tick (campaign scripts do not run during combat): holds the grace timer and detects resume. */
    public void advanceDuringCombat() {
        advanceAt(null, System.currentTimeMillis(), true);
    }

    /** Test hook: run one combat tick at a chosen time. */
    public void advanceDuringCombatAt(long now) {
        advanceAt(null, now, true);
    }

    /** Test hook: run one recovery tick at a chosen time and combat state. */
    public void advanceAt(SectorAPI sector, long now, boolean inCombat) {
        MultiplayerSession session = MultiplayerSession.get();
        Action action;
        boolean doPause = false;
        synchronized (this) {
            if (phase != Phase.GRACE) return;
            long delta = now - lastTickMs;
            graceElapsedMs += graceClockDelta(delta, inCombat, combatHeld);
            combatHeld = inCombat;
            lastTickMs = now;
            boolean linked = session.isLinked() && !session.isHostSide();
            action = decide(linked, graceElapsedMs, GRACE_WINDOW_MS, selfId, remaining, false).action;
            if (!inCombat && !pauseIssued && action == Action.WAIT) {
                pauseIssued = true;
                doPause = true;
            }
            if (action == Action.WAIT) {
                if (doPause) pauseOnce(sector);
                return;
            }
            phase = Action.RESUME == action ? Phase.IDLE : Phase.DONE;
        }
        if (action == Action.RESUME) {
            log.info("Multiplayer: host disconnect grace ended | reconnected=yes role="
                    + (localRider ? "rider" : "own-fleet") + " elapsedMs=" + graceElapsedMs);
            return;
        }
        finishToSinglePlayer(sector, false);
    }

    /**
     * Called from MultiplayerSession when the Host answered during the grace window with a different
     * session id. Ends the grace window immediately and returns the guest to single-player.
     */
    public void onHostSessionEnded(SectorAPI sector) {
        synchronized (this) {
            if (phase != Phase.GRACE) return;
            phase = Phase.DONE;
        }
        log.info("Multiplayer: host disconnect grace ended | reconnected=no reason=host-session-changed");
        finishToSinglePlayer(sector, true);
    }

    private void finishToSinglePlayer(SectorAPI sector, boolean sessionEnded) {
        boolean rider = localRider;
        boolean released = true;
        try {
            MultiplayerSession.get().stopReconnectingAfterHostLoss();
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not stop reconnecting after Host loss: " + e);
        }
        clearLocks(sector);
        if (rider && sector != null) {
            try {
                released = RiderFleetController.get().releaseRiderToSinglePlayer(sector);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: single-player recovery error: " + e);
                released = false;
            }
        }
        synchronized (this) { phase = Phase.IDLE; }
        if (released) {
            try {
                RollingExitBackupController.get().triggerOnHostDisconnect(sector, sessionEnded);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: host disconnect local backup error: " + e);
            }
            log.info("Multiplayer: single-player recovery | result=ok role=" + (rider ? "rider" : "own-fleet")
                    + " fleet=" + (rider ? "released" : "unchanged") + " locks=cleared playerList=hidden");
            notify(sector, sessionEnded ? MSG_SESSION_ENDED : MSG_TIMEOUT);
            return;
        }
        log.warn("Multiplayer: single-player recovery | result=failed action=return-to-main-menu");
        try {
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null) {
                ui.addMessage(MSG_RELEASE_FAILED);
                if (!ui.cmdSaveAndExit()) ui.cmdExitWithoutSaving();
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: return to main menu failed: " + e);
        }
    }

    /** Clears the single-editor lock, rider trade lock, and Host trade-stationarity hold. */
    public static void clearLocks(SectorAPI sector) {
        try {
            SharedFleetMirrorController.get().clearLocksForDisconnect();
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not clear shared fleet lock after Host loss: " + e);
        }
        try {
            RiderTradeLockController.get().clearForDisconnect();
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not clear rider trade lock after Host loss: " + e);
        }
    }

    private static void pauseOnce(SectorAPI sector) {
        try {
            if (sector != null && !sector.isPaused()) sector.setPaused(true);
            log.info("Multiplayer: host disconnect pause | applied=once relock=no");
        } catch (RuntimeException ignored) {}
    }

    private static void notify(SectorAPI sector, String text) {
        try {
            MultiplayerChatUI.recordSystemNotice(text);
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null) ui.addMessage(text, com.fs.starfarer.api.util.Misc.getHighlightColor());
        } catch (RuntimeException ignored) {}
    }

    private static String safe(String v) {
        return v == null || v.trim().isEmpty() ? "-" : v.trim();
    }

    /** Restores the camera to normal player control, centered on the local fleet. */
    static void restoreCamera(SectorAPI sector, CampaignFleetAPI pf) {
        try {
            ViewportAPI vp = sector == null ? null : sector.getViewport();
            if (vp == null) return;
            vp.setExternalControl(false);
            if (pf != null && pf.getLocation() != null) vp.setCenter(pf.getLocation());
        } catch (RuntimeException ignored) {}
    }
}
