package com.makethefuture.multiplayer;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import org.apache.log4j.Logger;
import org.lwjgl.input.Keyboard;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;

/**
 * 0.9.0: Coordinated Shared Campaign Speed-Up (2x fast-forward) & Shared Campaign Pause.
 *
 * - Speed-Up:
 *   When ALL linked players request speed-up (either by holding Shift, or transitively by
 *   following a leader who is requesting speed-up) and nobody is blocked in combat/dialog/menu,
 *   the campaign smoothly runs at Starsector's normal 2x speed together. As soon as ANY player
 *   releases Shift, stops following, or enters combat/dialog, all players drop back to 1x.
 * - Shared Pause:
 *   Pressing Space toggles a local pause vote. Once ALL linked players vote to pause, the
 *   campaign pauses for everyone. Pressing Space by ANY single player immediately resumes for all.
 * - New Player Join Reset:
 *   Whenever a new player joins the session, any active or pending speed-up or shared pause is
 *   immediately canceled/reset back to 1x unpaused so everyone stays cleanly synchronized.
 */
public final class CampaignSpeedAndPauseController {
    private static final Logger log = Global.getLogger(CampaignSpeedAndPauseController.class);
    private static final CampaignSpeedAndPauseController INSTANCE = new CampaignSpeedAndPauseController();
    public static CampaignSpeedAndPauseController get() { return INSTANCE; }

    public static final String MSG_RESUME = "COOP_PAUSE_RESUME";
    public static final float DEFAULT_SPEEDUP_MULT = 2.0f;

    /** Pure per-peer vote & follow state used for transitive consensus evaluation. */
    public static final class PeerVote {
        public final String peerId;
        public final String name;
        public final boolean explicitSpeedUp;
        public final boolean pauseVote;
        public final boolean blocked;
        public final String followingPeerId; // null or "" if not following anyone
        /** 1.1.0: ride-along co-pilots follow the Host and never vote on campaign time. */
        public final boolean rider;

        public PeerVote(String peerId, String name, boolean explicitSpeedUp, boolean pauseVote,
                        boolean blocked, String followingPeerId) {
            this(peerId, name, explicitSpeedUp, pauseVote, blocked, followingPeerId, false);
        }

        public PeerVote(String peerId, String name, boolean explicitSpeedUp, boolean pauseVote,
                        boolean blocked, String followingPeerId, boolean rider) {
            this.rider = rider;
            this.peerId = peerId == null ? "" : peerId;
            this.name = (name == null || name.isEmpty()) ? "Player" : name;
            this.explicitSpeedUp = explicitSpeedUp;
            this.pauseVote = pauseVote;
            this.blocked = blocked;
            this.followingPeerId = (followingPeerId == null || followingPeerId.isEmpty()) ? null : followingPeerId;
        }
    }

    /** Pure consensus evaluation result. */
    public static final class Consensus {
        public final int totalPlayers;
        public final Set<String> effectiveSpeedUpVoters;
        public final int speedUpCount;
        public final boolean speedUpActive;
        public final String firstRemoteSpeedUpName;
        public final Set<String> pauseVoters;
        public final int pauseCount;
        public final boolean allVotedPause;
        public final String firstRemotePauseName;
        public final boolean anyBlocked;

        public Consensus(int totalPlayers, Set<String> effectiveSpeedUpVoters, boolean speedUpActive,
                         String firstRemoteSpeedUpName, Set<String> pauseVoters, boolean allVotedPause,
                         String firstRemotePauseName, boolean anyBlocked) {
            this.totalPlayers = totalPlayers;
            this.effectiveSpeedUpVoters = effectiveSpeedUpVoters;
            this.speedUpCount = effectiveSpeedUpVoters.size();
            this.speedUpActive = speedUpActive;
            this.firstRemoteSpeedUpName = firstRemoteSpeedUpName;
            this.pauseVoters = pauseVoters;
            this.pauseCount = pauseVoters.size();
            this.allVotedPause = allVotedPause;
            this.firstRemotePauseName = firstRemotePauseName;
            this.anyBlocked = anyBlocked;
        }
    }

    /**
     * Pure transitive speed-up & pause consensus calculation.
     * Speed-up votes propagate transitively along follow chains (e.g., P3 -> P2 -> P1)
     * as long as the follower is not blocked in combat/dialog/menu.
     */
    public static Consensus evaluate(Map<String, PeerVote> peers, String localPeerId, boolean sharedPaused) {
        if (peers == null || peers.isEmpty()) {
            return new Consensus(0, Collections.<String>emptySet(), false, "",
                    Collections.<String>emptySet(), false, "", false);
        }
        // 1.1.0 Time-Control Matrix: only fleet captains (Host + Own-Fleet players) vote on campaign time.
        Map<String, PeerVote> captains = new LinkedHashMap<String, PeerVote>();
        for (PeerVote pv : peers.values()) {
            if (pv != null && !pv.rider) captains.put(pv.peerId, pv);
        }
        int total = captains.size();
        boolean anyBlocked = false;
        Set<String> speedVoters = new HashSet<String>();
        Set<String> pauseVoters = new HashSet<String>();
        String firstRemoteSpeed = "";
        String firstRemotePause = "";

        for (PeerVote pv : captains.values()) {
            if (pv.blocked) anyBlocked = true;
            if (pv.explicitSpeedUp && !pv.blocked) {
                speedVoters.add(pv.peerId);
                if (!pv.peerId.equals(localPeerId) && firstRemoteSpeed.isEmpty()) {
                    firstRemoteSpeed = pv.name;
                }
            }
            if (pv.pauseVote && !pv.blocked) {
                pauseVoters.add(pv.peerId);
                if (!pv.peerId.equals(localPeerId) && firstRemotePause.isEmpty()) {
                    firstRemotePause = pv.name;
                }
            }
        }

        // Transitive leader -> follower auto-voting (bounded by total captains for cycle safety).
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ <= total) {
            changed = false;
            for (PeerVote pv : captains.values()) {
                if (pv.blocked || speedVoters.contains(pv.peerId)) continue;
                if (pv.followingPeerId != null && speedVoters.contains(pv.followingPeerId)) {
                    speedVoters.add(pv.peerId);
                    changed = true;
                }
            }
        }

        // Several captains: everyone must agree. One captain (solo, or Host with riders only): Host decides alone.
        boolean speedActive = total >= 1 && !anyBlocked && !sharedPaused && speedVoters.size() == total;
        boolean allPause = total >= 1 && !anyBlocked && pauseVoters.size() == total;
        return new Consensus(total, speedVoters, speedActive, firstRemoteSpeed,
                pauseVoters, allPause, firstRemotePause, anyBlocked);
    }

    /**
     * Pure: while the shared campaign pause is active, it ends only once every fleet captain has
     * cleared their pause vote (consensus to unpause). With one captain, that captain resumes alone.
     */
    public static boolean allCaptainsReadyToResume(Consensus c) {
        return c != null && c.totalPlayers >= 1 && !c.anyBlocked && c.pauseCount == 0;
    }

    private boolean localShiftHeld = false;
    /** Ride-Along Space signal: display only, never a campaign pause vote. */
    private boolean localRiderPauseSignal = false;
    private boolean riderSignalPausedState = false;
    private int lastRiderSignalSent = -1;
    private Boolean programmaticSpeedUp = null; // non-null when overridden by headless test harness
    private boolean localPauseVote = false;
    private boolean sharedPaused = false;
    private boolean pendingSharedPauseRelease = false;
    private boolean speedUpActive = false;
    private int lastSpeedUpCount = 0;
    private int lastPauseCount = 0;
    private int lastTotalPlayers = 1;
    private Set<String> effectiveSpeedVoters = Collections.emptySet();
    private final Set<String> knownRemotePeerIds = new HashSet<String>();
    private float savedSpeedupMult = -1f;
    private boolean forcedSpeedMultDown = false;
    private long lastResumeSentMs = 0L;
    private long suppressPauseUntilMs = 0L;
    private long bannerHoldUntilMs = 0L;
    private String lastBannerText = "";
    private String lastFedBannerText = "";

    private CampaignSpeedAndPauseController() {}

    public synchronized boolean isLocalSpeedUpRequested() {
        if (programmaticSpeedUp != null) return programmaticSpeedUp.booleanValue();
        return localShiftHeld;
    }

    public synchronized boolean isLocalPauseVoted() {
        return localPauseVote || FleetWarningPopupController.get().isPopupPauseVote();
    }
    public synchronized boolean isSharedPaused() { return sharedPaused; }
    public synchronized boolean isSpeedUpActive() { return speedUpActive; }
    public synchronized int getSpeedUpCount() { return lastSpeedUpCount; }
    public synchronized int getPauseCount() { return lastPauseCount; }
    public synchronized int getTotalPlayers() { return lastTotalPlayers; }
    public synchronized boolean isPeerSpeedingUp(String peerId) {
        return peerId != null && effectiveSpeedVoters.contains(peerId);
    }
    public synchronized String getLastBannerText() { return lastBannerText; }

    /** Called by MultiplayerHotkeyListener when Shift is pressed/released in open campaign flight. */
    public synchronized void onShiftKey(boolean down) {
        boolean changed = localShiftHeld != down;
        localShiftHeld = down;
        if (changed && localIsRider()) {
            try {
                MultiplayerSession session = MultiplayerSession.get();
                if (session != null && session.isLinked()) {
                    log.info("Multiplayer: Ride-Along non-voting speed-up signal=" + down);
                    sendRiderSignal(session);
                }
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not send Ride-Along speed-up signal", e);
            }
        }
    }

    /** Pause/resume signal shown for the local Ride-Along player; never counted as a vote. */
    public synchronized boolean isLocalRiderPauseSignal() {
        return localRiderPauseSignal;
    }

    private void sendRiderSignal(MultiplayerSession session) {
        try {
            String status = LocalFleetState.detectStatus();
            MultiplayerMessage st = LocalFleetState.capture(status);
            if (st != null) {
                session.sendFleetState(st);
                lastRiderSignalSent = riderSignalBits();
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not send Ride-Along time-control signal", e);
        }
    }

    private int riderSignalBits() {
        return (isLocalSpeedUpRequested() ? 1 : 0) | (localRiderPauseSignal ? 2 : 0);
    }

    /** Headless test harness hook: programmatically hold/release Shift speed-up request. */
    public synchronized void setProgrammaticSpeedUp(Boolean requested) {
        programmaticSpeedUp = requested;
    }

    /** Called by MultiplayerHotkeyListener (or test harness) when the local player presses Space in open campaign flight. */
    /** True when the local player is a ride-along co-pilot (exempt from campaign time votes). */
    public static boolean localIsRider() {
        try {
            String r = RiderFleetController.get().getLocalRiderOf();
            return r != null && !r.isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    public synchronized void onSpacePressed(SectorAPI sector, MultiplayerSession session, long nowMs) {
        if (session == null || !session.isLinked()) return;
        // Ride-along co-pilots follow the Host's campaign pause automatically and never vote.
        // Space only toggles a gray signal on the Player List.
        if (localIsRider()) {
            localRiderPauseSignal = !localRiderPauseSignal;
            riderSignalPausedState = sharedPaused;
            log.info("Multiplayer: Ride-Along non-voting pause signal=" + localRiderPauseSignal
                    + " paused=" + sharedPaused);
            sendRiderSignal(session);
            return;
        }
        if (sharedPaused) {
            // Consensus to unpause: Space marks this fleet captain ready to resume (pressing again
            // takes it back). The campaign resumes only once every fleet captain is ready.
            localPauseVote = !localPauseVote;
            try {
                MultiplayerMessage st = LocalFleetState.capture(LocalFleetState.FLYING);
                if (st != null) session.sendFleetState(st);
            } catch (RuntimeException ignored) {}
            return;
        }
        // Toggle local pause vote
        localPauseVote = !localPauseVote;
        // An explicit Space press to pause is never held back by the post-resume suppression window or the
        // held "Everyone is ready - resuming" notice: clear both so the pause vote counts on the next tick
        // and the resuming banner is replaced immediately.
        if (localPauseVote && (nowMs < suppressPauseUntilMs || isResumeNoticeHeld(lastBannerText, bannerHoldUntilMs, nowMs))) {
            suppressPauseUntilMs = 0L;
            if (isResumeNoticeHeld(lastBannerText, bannerHoldUntilMs, nowMs)) {
                bannerHoldUntilMs = 0L;
                lastBannerText = "";
        lastFedBannerText = "";
                lastFedBannerText = "";
            }
        }
        // Send immediate fleet state so peers see our vote without waiting 100ms
        try {
            MultiplayerMessage st = LocalFleetState.capture(LocalFleetState.FLYING);
            if (st != null) session.sendFleetState(st);
        } catch (RuntimeException ignored) {}
    }

    /**
     * Single guarded unpause path for shared-pause releases.
     * Refuses while a menu, dialog, core tab, or combat is open, deferring the release until
     * the local block clears so closing a dialog that captured wasPaused=true cannot strand the player.
     */
    private boolean releaseSharedPause(SectorAPI sector, String reason) {
        if (sector == null) return false;
        if (isHardBlocked(sector)) {
            pendingSharedPauseRelease = true;
            log.info("Multiplayer: skipped shared-pause release while blocked | reason=" + reason);
            return false;
        }
        pendingSharedPauseRelease = false;
        try {
            sector.setPaused(false);
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to release shared pause | reason=" + reason, e);
            return false;
        }
    }

    /** Called when a remote peer sends COOP_PAUSE_RESUME. */
    public synchronized void handleRemoteResume(String who, SectorAPI sector, long nowMs) {
        // 1.1.0: campaign unpause is fleet-captain consensus, carried by each captain's pause vote.
        // A legacy resume message no longer forces everyone out of the shared pause or unpauses local UI.
        if (sharedPaused) return;
        boolean wasPausedOrVoted = localPauseVote;
        sharedPaused = false;
        localPauseVote = false;
        suppressPauseUntilMs = nowMs + 1500L;
        if (wasPausedOrVoted) {
            String name = (who == null || who.trim().isEmpty()) ? "Your partner" : who.trim();
            showNotice(name + " resumed the game", 3000L, nowMs);
        }
    }

    /** Immediately cancels/resets speed-up and shared pause when a new player joins. */
    public synchronized void onNewPlayerJoined(String joinerName, SectorAPI sector, long nowMs) {
        boolean wasSharedPaused = sharedPaused;
        localRiderPauseSignal = false;
        boolean wasSpeed = speedUpActive || isLocalSpeedUpRequested() || lastSpeedUpCount > 0;
        boolean wasPause = sharedPaused || localPauseVote || lastPauseCount > 0;
        localShiftHeld = false;
        programmaticSpeedUp = null;
        localPauseVote = false;
        sharedPaused = false;
        speedUpActive = false;
        effectiveSpeedVoters = Collections.emptySet();
        lastSpeedUpCount = 0;
        lastPauseCount = 0;
        suppressPauseUntilMs = nowMs + 1500L;
        applyCampaignSpeed(sector, false);
        if (wasSharedPaused) {
            releaseSharedPause(sector, "player-joined");
        }
        String who = (joinerName == null || joinerName.trim().isEmpty()) ? "a player" : joinerName.trim();
        if (wasSpeed) {
            showNotice("Speed-up canceled — " + who + " joined", 3500L, nowMs);
        } else if (wasPause) {
            showNotice("Pause canceled — " + who + " joined", 3500L, nowMs);
        }
    }

    private static MethodHandle mhFleetAdvance;
    private static MethodHandle mhClockAdvance;
    private static boolean fleetAdvanceAttempted = false;
    private boolean inExtraAdvance = false;

    /** Pure helper: how many extra fleet/clock advance iterations a non-Shift follower needs to match 2x speed. */
    public static int extraFastForwardIterations(boolean speedUpActive, boolean localUiFastForward,
                                                 boolean paused, float speedupMult) {
        if (!speedUpActive || localUiFastForward || paused) return 0;
        int targetIters = Math.max(1, Math.round(speedupMult > 1.05f ? speedupMult : DEFAULT_SPEEDUP_MULT));
        return Math.max(0, targetIters - 1);
    }

    private static void advanceFleetExtra(CampaignFleetAPI fleet, float amount) {
        if (fleet == null || amount <= 0f) return;
        if (!fleetAdvanceAttempted) {
            fleetAdvanceAttempted = true;
            try {
                Class<?> cls = Class.forName("com.fs.starfarer.campaign.fleet.CampaignFleet");
                mhFleetAdvance = MethodHandles.publicLookup().findVirtual(
                        cls, "advance", MethodType.methodType(void.class, float.class));
            } catch (Throwable t) {
                log.debug("Multiplayer: CampaignFleet.advance(float) handle unavailable: " + t.getClass().getSimpleName());
                mhFleetAdvance = null;
            }
            try {
                Class<?> ccls = Class.forName("com.fs.starfarer.campaign.CampaignClock");
                mhClockAdvance = MethodHandles.publicLookup().findVirtual(
                        ccls, "advance", MethodType.methodType(void.class, float.class));
            } catch (Throwable t) {
                mhClockAdvance = null;
            }
        }
        if (mhFleetAdvance != null) {
            try {
                mhFleetAdvance.invoke(fleet, amount);
            } catch (Throwable ignored) {}
        }
    }

    /** Main per-frame campaign tick (legacy 3-arg overload). */
    public synchronized void advance(SectorAPI sector, MultiplayerSession session, boolean localBlocked) {
        advance(sector, session, localBlocked, 0f);
    }

    /** Pure snapshot for solo Host (no remote peers connected yet): mirrors vanilla pause and fast-forward. */
    public static final class SoloSnapshot {
        public final PeerVote vote;
        public final boolean paused;
        public final boolean speedUp;
        public final String footer;
        public SoloSnapshot(PeerVote vote, boolean paused, boolean speedUp, String footer) {
            this.vote = vote;
            this.paused = paused;
            this.speedUp = speedUp;
            this.footer = footer;
        }
    }

    /** Pure: builds the solo Host time-control snapshot from vanilla sector pause/fast-forward state. */
    public static SoloSnapshot evaluateSoloState(String peerId, String name,
                                                 boolean vanillaPaused, boolean vanillaFastForward,
                                                 boolean hardBlocked, boolean localRider) {
        boolean paused = vanillaPaused;
        boolean speedUp = !paused && vanillaFastForward;
        PeerVote vote = new PeerVote(peerId, name, speedUp, paused, hardBlocked && !localRider, null, localRider);
        String footer = footerText(paused, speedUp, paused ? 1 : 0, speedUp ? 1 : 0, 1);
        return new SoloSnapshot(vote, paused, speedUp, footer);
    }

    /** Main per-frame campaign tick with frame delta for true 2x follower fast-forward. */
    public synchronized void advance(SectorAPI sector, MultiplayerSession session, boolean localBlocked, float amount) {
        advanceTimeControls(sector, session, localBlocked, amount);
        if (sector != null && session != null && session.isLinked() && localIsRider()) {
            if (riderSignalPausedState != sharedPaused && localRiderPauseSignal) {
                localRiderPauseSignal = false;
            }
            int bits = riderSignalBits();
            if (bits != lastRiderSignalSent) {
                if (lastRiderSignalSent != -1 || bits != 0) sendRiderSignal(session);
                lastRiderSignalSent = bits;
            }
        } else {
            lastRiderSignalSent = -1;
        }
        clearMisleadingRiderSpeedText(sector, session);
        // 1.1.0 Row 4: Ride-Along / Spectator follow the Host. If the Host is paused or blocked in a
        // dialog, hold their campaign paused even when an Own-Fleet captain keeps time running.
        if (sector != null && OrbitAndClockSyncController.localFollowerLockedToHost(session)) {
            try { if (!sector.isPaused()) sector.setPaused(true); } catch (RuntimeException e) {
                log.warn("Multiplayer: could not hold follower paused with Host", e);
            }
        }
    }

    /** Pure: a Ride-Along/Spectator locked to a paused Host must not run its local campaign clock. */
    public static boolean followerMayRunLocally(boolean followerLockedToHost) {
        return !followerLockedToHost;
    }

    private static MethodHandle mhIsSticky;
    private static MethodHandle mhClearSticky;
    private static boolean stickyLookupAttempted = false;
    private static Class<?> stickyDisplayClass;

    /** Removes vanilla's local "Speeding up time" banner on a Rider when shared time is not sped up. */
    public synchronized void clearMisleadingRiderSpeedText(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null || !session.isLinked() || !localIsRider()) return;
        try {
            if (speedUpActive && !sharedPaused && !sector.isPaused()) return;
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null) return;
            com.fs.starfarer.api.campaign.MessageDisplayAPI display = ui.getMessageDisplay();
            if (display == null) return;
            Class<?> cls = display.getClass();
            if (!GameDiscovery.isStickyMessageDisplay(cls)) return;
            if (!stickyLookupAttempted || stickyDisplayClass != cls) {
                stickyLookupAttempted = true;
                stickyDisplayClass = cls;
                mhIsSticky = MethodHandles.publicLookup().findVirtual(cls, "isSticky",
                        MethodType.methodType(boolean.class, String.class));
                mhClearSticky = MethodHandles.publicLookup().findVirtual(cls, "clearSticky",
                        MethodType.methodType(void.class));
            }
            if (mhIsSticky == null || mhClearSticky == null) return;
            if ((boolean) mhIsSticky.invoke(display, "Speeding up time")) {
                mhClearSticky.invoke(display);
            }
        } catch (Throwable e) {
            if (e instanceof Error && !(e instanceof LinkageError)) throw (Error) e;
            mhIsSticky = null;
            mhClearSticky = null;
            log.warn("Multiplayer: could not clear the Ride-Along speed-up message: " + e.getClass().getSimpleName());
        }
    }

    private synchronized void advanceTimeControls(SectorAPI sector, MultiplayerSession session, boolean localBlocked, float amount) {
        long nowMs = System.currentTimeMillis();
        if (sector == null || session == null || !(session.isLinked() || session.isHosting())) {
            reset(sector);
            return;
        }

        // Check keyboard shift live in case key-up happened while unfocused
        if (programmaticSpeedUp == null) {
            try {
                boolean shiftDown = Keyboard.isKeyDown(Keyboard.KEY_LSHIFT) || Keyboard.isKeyDown(Keyboard.KEY_RSHIFT);
                if (!shiftDown) localShiftHeld = false;
                else if (!localBlocked && !MultiplayerChatUI.isOpen()) localShiftHeld = true;
            } catch (Throwable ignored) {}
        }

        // Drain any remote resume messages
        for (MultiplayerMessage m : session.drainSpeedPauseUpdates()) {
            if (MSG_RESUME.equals(m.type)) {
                handleRemoteResume(m.get("name", ""), sector, nowMs);
            }
        }

        // Detect new player joining -> immediately cancel/reset speed-up & pause
        List<MultiplayerSession.RemotePeer> peers = session.getRemotePeers();
        String newlyJoinedName = null;
        Set<String> currentIds = new HashSet<String>();
        for (MultiplayerSession.RemotePeer rp : peers) {
            currentIds.add(rp.id);
            if (!knownRemotePeerIds.contains(rp.id)) {
                if (!knownRemotePeerIds.isEmpty()) {
                    newlyJoinedName = rp.name;
                }
            }
        }
        knownRemotePeerIds.clear();
        knownRemotePeerIds.addAll(currentIds);
        if (newlyJoinedName != null) {
            onNewPlayerJoined(newlyJoinedName, sector, nowMs);
            return;
        }

        // If local is blocked (combat, dialog, menu, core tab — NOT our own shared pause), drop local requests
        boolean localHardBlocked = isHardBlocked(sector);
        if (localHardBlocked) {
            localShiftHeld = false;
            if (programmaticSpeedUp != null && Boolean.TRUE.equals(programmaticSpeedUp)) {
                // Keep programmaticSpeedUp only if not hard-blocked; if hard-blocked, it does not count
            }
            localPauseVote = false;
        } else if (pendingSharedPauseRelease && !sharedPaused
                && !OrbitAndClockSyncController.localFollowerLockedToHost(session)) {
            releaseSharedPause(sector, "deferred-after-block");
        }

        // Build peer vote table
        Map<String, PeerVote> votes = new LinkedHashMap<String, PeerVote>();
        String myId = session.getMyPeerId();
        String myName = MultiplayerSession.localPlayerDisplayName();
        String myFollowTarget = FollowPartnerController.get().isFollowing()
                ? FollowPartnerController.get().getFollowingPeerId(session) : null;
        boolean localRider = localIsRider();

        // Solo Host (nobody else connected yet): never fight vanilla Space/Shift; mirror vanilla
        // pause and fast-forward state directly into the Players HUD icons and footer.
        if (peers.isEmpty()) {
            boolean vanillaFf = false;
            boolean vanillaPaused = false;
            try {
                vanillaPaused = sector.isPaused();
                vanillaFf = !vanillaPaused && ((sector.getCampaignUI() != null && sector.getCampaignUI().isFastForward())
                        || isLocalSpeedUpRequested());
            } catch (RuntimeException ignored) {}
            SoloSnapshot solo = evaluateSoloState(myId, myName, vanillaPaused, vanillaFf, localHardBlocked, localRider);
            votes.put(myId, solo.vote);
            sharedPaused = solo.paused;
            speedUpActive = solo.speedUp;
            localPauseVote = solo.paused;
            lastTotalPlayers = 1;
            lastCaptainCount = 1;
            lastPauseCount = solo.paused ? 1 : 0;
            lastSpeedUpCount = solo.speedUp ? 1 : 0;
            if (solo.speedUp) {
                Set<String> soloSpeed = new HashSet<String>();
                soloSpeed.add(myId);
                effectiveSpeedVoters = soloSpeed;
            } else {
                effectiveSpeedVoters = Collections.emptySet();
            }
            lastVotes = votes;
            restoreSpeedMult();
            return;
        }

        if (localRider) {
            if (localHardBlocked || MultiplayerChatUI.isOpen() || riderSignalPausedState != sharedPaused) {
                localRiderPauseSignal = false;
            }
            if (MultiplayerChatUI.isOpen()) localShiftHeld = false;
        } else {
            localRiderPauseSignal = false;
        }
        votes.put(myId, new PeerVote(myId, myName, isLocalSpeedUpRequested() && !localHardBlocked,
                localRider ? localRiderPauseSignal : (isLocalPauseVoted() && !localHardBlocked),
                localHardBlocked && !localRider, myFollowTarget, localRider));

        for (MultiplayerSession.RemotePeer rp : peers) {
            MultiplayerMessage st = rp.lastState;
            boolean rFf = st != null && st.getBool("ff", false);
            boolean rPv = st != null && st.getBool("pv", false);
            boolean rBlocked = st != null && st.getBool("busy", false);
            if (!rBlocked && LocalFleetState.IN_COMBAT.equalsIgnoreCase(rp.status)) rBlocked = true;
            boolean rFol = st != null && st.getBool("fol", false);
            String rFolTo = (rFol && st != null) ? st.get("folTo", "") : "";
            if (rFol && rFolTo.isEmpty()) rFolTo = MultiplayerSession.HOST_PEER_ID;
            boolean rRider = com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(rp.riderOf);
            votes.put(rp.id, new PeerVote(rp.id, rp.name, rFf, rPv, rBlocked && !rRider, rFol ? rFolTo : null, rRider));
        }

        Consensus c = evaluate(votes, myId, sharedPaused);
        lastTotalPlayers = c.totalPlayers;
        lastSpeedUpCount = c.speedUpCount;
        lastPauseCount = c.pauseCount;
        effectiveSpeedVoters = c.effectiveSpeedUpVoters;

        // Shared Pause state machine
        if (sharedPaused) {
            if (c.anyBlocked) {
                // Someone entered combat/menu -> drop shared pause cleanly
                sharedPaused = false;
                localPauseVote = false;
                releaseSharedPause(sector, "peer-blocked");
            } else if (allCaptainsReadyToResume(c)) {
                sharedPaused = false;
                localPauseVote = false;
                suppressPauseUntilMs = nowMs + 1500L;
                releaseSharedPause(sector, "consensus-resume");
                showNotice(RESUME_NOTICE, 2500L, nowMs);
            } else {
                try { if (!sector.isPaused()) sector.setPaused(true); } catch (RuntimeException ignored) {}
                showPersistentBanner(pausedBannerText(c, localRider), nowMs);
            }
        } else if (c.allVotedPause && nowMs >= suppressPauseUntilMs) {
            sharedPaused = true;
            pendingSharedPauseRelease = false;
            speedUpActive = false;
            applyCampaignSpeed(sector, false);
            try { sector.setPaused(true); } catch (RuntimeException ignored) {}
            showPersistentBanner(pausedBannerText(c, localRider), nowMs);
            lastVotes = votes;
            lastCaptainCount = c.totalPlayers;
            return;
        }

        // Shared Speed-Up state machine
        {
            speedUpActive = c.speedUpActive && !sharedPaused;
            applyCampaignSpeed(sector, speedUpActive);
            // Item 4: When consensus speed-up is active but local Shift isn't physically held
            // (e.g. Follower on Follow), Starsector's CampaignState only ran 1 advance iteration.
            // Run the missing extra iteration(s) on the player fleet & campaign clock so Leader
            // and Follower move at the exact same 2x speed without pulling apart.
            if (speedUpActive && amount > 0f && !inExtraAdvance && !sector.isPaused()) {
                boolean localUiFf = false;
                try {
                    localUiFf = sector.getCampaignUI() != null && sector.getCampaignUI().isFastForward();
                } catch (RuntimeException ignored) {}
                float mult = savedSpeedupMult > 1.05f ? savedSpeedupMult : DEFAULT_SPEEDUP_MULT;
                int extra = extraFastForwardIterations(speedUpActive, localUiFf, sector.isPaused(), mult);
                if (extra > 0) {
                    inExtraAdvance = true;
                    try {
                        CampaignFleetAPI me = sector.getPlayerFleet();
                        for (int i = 0; i < extra; i++) {
                            if (me != null) advanceFleetExtra(me, amount);
                            if (sector.getClock() != null && mhClockAdvance != null) {
                                try { mhClockAdvance.invoke(sector.getClock(), amount); } catch (Throwable ignored) {}
                            }
                        }
                    } catch (RuntimeException ignored) {
                    } finally {
                        inExtraAdvance = false;
                    }
                }
            }
        }

        // Post state-change notices to vanilla CampaignUIAPI.addMessage (deduplicated, never spamming)
        if (!sharedPaused && nowMs >= bannerHoldUntilMs) {
            if (speedUpActive) {
                showPersistentBanner("2x speed active", nowMs);
            } else if (c.pauseCount > 0 && c.totalPlayers >= 2) {
                showPersistentBanner(c.pauseCount + " of " + c.totalPlayers + " want to pause — press Space", nowMs);
            } else if (c.speedUpCount > 0 && c.totalPlayers >= 2) {
                showPersistentBanner(c.speedUpCount + " of " + c.totalPlayers + " holding Shift for 2x", nowMs);
            } else {
                lastFedBannerText = "";
            }
        }
        lastVotes = votes;
        lastCaptainCount = c.totalPlayers;
    }

    /** Text of the short notice shown when the shared pause ends by consensus. */
    public static final String RESUME_NOTICE = "Everyone is ready — resuming";

    /** Pure: is the "Everyone is ready - resuming" notice still being held on screen? */
    public static boolean isResumeNoticeHeld(String bannerText, long bannerHoldUntilMs, long nowMs) {
        return bannerText != null && RESUME_NOTICE.equals(bannerText) && nowMs < bannerHoldUntilMs;
    }

    /** Pure: banner while the shared campaign pause is active. */
    public static String pausedBannerText(Consensus c, boolean localRider) {
        if (c == null || c.totalPlayers <= 1) return "Game paused — press Space to resume";
        int ready = Math.max(0, c.totalPlayers - c.pauseCount);
        String t = "Paused — " + ready + " of " + c.totalPlayers + " ready to resume";
        return localRider ? t : t + " — press Space";
    }

    private Map<String, PeerVote> lastVotes = Collections.emptyMap();
    private int lastCaptainCount = 1;

    /** Snapshot of the latest campaign time-control votes (for the Player List columns and footer). */
    public synchronized Map<String, PeerVote> getLastVotes() { return lastVotes; }
    public synchronized int getCaptainCount() { return lastCaptainCount; }

    /** Pure: one-line Player List footer summarising the campaign time-control state. */
    public static String footerText(boolean sharedPaused, boolean speedUpActive, int pauseCount,
                                    int speedUpCount, int captains) {
        if (sharedPaused) {
            if (captains <= 1) return "Paused";
            int ready = Math.max(0, captains - pauseCount);
            return "Paused — " + ready + "/" + captains + " ready to resume";
        }
        if (speedUpActive) return "2x Speed active";
        if (pauseCount > 0 && captains >= 2) return pauseCount + "/" + captains + " want to pause";
        if (speedUpCount > 0 && captains >= 2) return speedUpCount + "/" + captains + " holding Shift for 2x";
        return "1x Normal";
    }

    public synchronized String currentFooterText() {
        return footerText(sharedPaused, speedUpActive, lastPauseCount, lastSpeedUpCount, lastCaptainCount);
    }

    private boolean isHardBlocked(SectorAPI sector) {
        try {
            com.fs.starfarer.api.SettingsAPI settings = Global.getSettings();
            if (settings != null && settings.getCurrentState() == GameState.COMBAT) return true;
            // An open fleet warning pop-up votes to pause instead of blocking shared pause.
            if (FleetWarningPopupController.get().isWarningPopupOpenOnly(sector)) return false;
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui == null) return false;
            return ui.isShowingDialog() || ui.getCurrentInteractionDialog() != null
                    || ui.getCurrentCoreTab() != null || ui.isShowingMenu();
        } catch (RuntimeException e) {
            log.warn("Multiplayer: hard-blocked check failed", e);
            return false;
        }
    }

    private void applyCampaignSpeed(SectorAPI sector, boolean fast2x) {
        try {
            if (savedSpeedupMult < 0f) {
                float base = Global.getSettings().optFloat("campaignSpeedupMult", DEFAULT_SPEEDUP_MULT);
                savedSpeedupMult = (base > 1.05f && base <= 8.0f) ? base : DEFAULT_SPEEDUP_MULT;
            }
            if (fast2x) {
                Global.getSettings().setFloat("campaignSpeedupMult", savedSpeedupMult);
                forcedSpeedMultDown = false;
            } else {
                Global.getSettings().setFloat("campaignSpeedupMult", 1.0f);
                forcedSpeedMultDown = true;
            }
        } catch (RuntimeException e) {
            log.debug("Multiplayer: speed-up mult adjust skipped", e);
        }
    }

    private void showPersistentBanner(String text, long nowMs) {
        lastBannerText = text;
        postCampaignMessageIfChanged(text);
    }

    private void showNotice(String text, long durationMs, long nowMs) {
        lastBannerText = text;
        bannerHoldUntilMs = nowMs + durationMs;
        postCampaignMessageIfChanged(text);
    }

    private void postCampaignMessageIfChanged(String text) {
        if (text == null || text.isEmpty() || text.equals(lastFedBannerText)) return;
        lastFedBannerText = text;
        try {
            SectorAPI s = Global.getSector();
            if (s != null && s.getCampaignUI() != null) {
                s.getCampaignUI().addMessage(text, com.fs.starfarer.api.util.Misc.getHighlightColor());
            }
        } catch (RuntimeException ignored) {}
    }

    public synchronized void beforeSave(SectorAPI sector) {
        boolean wasSharedPaused = sharedPaused;
        restoreSpeedMult();
        sharedPaused = false;
        speedUpActive = false;
        if (wasSharedPaused) {
            releaseSharedPause(sector, "before-save");
        }
        if (sector != null) {
            try { if (sector.isInFastAdvance()) sector.setInFastAdvance(false); } catch (RuntimeException ignored) {}
        }
    }

    public synchronized void reset(SectorAPI sector) {
        localRiderPauseSignal = false;
        localShiftHeld = false;
        programmaticSpeedUp = null;
        localPauseVote = false;
        sharedPaused = false;
        pendingSharedPauseRelease = false;
        speedUpActive = false;
        lastSpeedUpCount = 0;
        lastPauseCount = 0;
        lastTotalPlayers = 1;
        lastCaptainCount = 1;
        lastVotes = Collections.emptyMap();
        effectiveSpeedVoters = Collections.emptySet();
        knownRemotePeerIds.clear();
        bannerHoldUntilMs = 0L;
        lastBannerText = "";
        if (sector != null) {
            try { if (sector.isInFastAdvance()) sector.setInFastAdvance(false); } catch (RuntimeException ignored) {}
        }
        restoreSpeedMult();
    }

    private void restoreSpeedMult() {
        if (forcedSpeedMultDown && savedSpeedupMult > 1.05f) {
            try { Global.getSettings().setFloat("campaignSpeedupMult", savedSpeedupMult); } catch (RuntimeException ignored) {}
            forcedSpeedMultDown = false;
        }
    }
}
