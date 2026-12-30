package com.makethefuture.multiplayer;

import java.util.List;

import org.lwjgl.input.Keyboard;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.MutableStat;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Combat rules for co-op, plus keeping the Multiplayer connection alive during combat
 * (campaign scripts do not run while a battle is on screen).
 *
 * When linked and "combatLockdown" is on:
 *  - combat cannot stay paused (a pause is lifted straight away)
 *  - combat speed is held at normal (no speeding up or slowing down)
 * Only applies to battles in the campaign, not missions or simulations.
 *
 * Added to every battle by data/scripts/plugins/MultiplayerCombatPlugin.java.
 */
public class CombatLockdownPlugin extends BaseEveryFrameCombatPlugin {
    private static final String SPEED_LOCK_ID = "multiplayer_speed_lock";

    private CombatEngineAPI engine;
    private boolean active = false;
    private long lastSentMs = 0;
    private boolean toldPlayer = false;
    private boolean pausedNoticeShown = false;
    private long lastPauseNoticeMs = 0L;
    private long lastSpeedNoticeMs = 0L;
    private boolean lastCombatSpeedActive = false;
    private String lastCombatPauseNotice = "";

    /**
     * Pure decision: lift a combat pause? Only while linked with lockdown on, the battle paused,
     * no combat dialog open (deployment, end-of-battle and similar screens), and the battle not over.
     */
    public static boolean shouldUnpauseCombat(boolean linked, boolean lockdown, boolean paused,
                                              boolean uiShowingDialog, boolean combatOver) {
        return linked && lockdown && paused && !uiShowingDialog && !combatOver;
    }

    /**
     * 0.7.6: Pure decision for blocking combat pauses in Multiplayer (including Escape menu),
     * while still allowing the initial ship-deployment screen and post-battle screen.
     */
    /**
     * 0.9.0: Only lock combat pause & speed-up when two or more human players are actually in the
     * same live battle (inLiveBattle == true). Solo battles allow normal pause and speed-up.
     */
    public static boolean shouldBlockCombatPause(boolean linked, boolean lockdown, boolean inLiveBattle,
                                                 boolean paused, boolean deploymentDialog, boolean combatOver) {
        return linked && inLiveBattle && paused && !deploymentDialog && !combatOver;
    }

    /**
     * Multiplier that brings a combat speed of {@code base} back to 1.0.
     * Returns 1 when no correction is needed.
     */
    public static float speedCorrection(float base) {
        if (base <= 0.0001f || Float.isNaN(base) || Float.isInfinite(base)) return 1f;
        if (Math.abs(base - 1f) <= 0.0001f) return 1f;
        return 1f / base;
    }

    @Override
    public void init(CombatEngineAPI engine) {
        this.engine = engine;
        this.active = engine != null && engine.isInCampaign() && !engine.isSimulation() && !engine.isMission();
        this.toldPlayer = false;
        this.pausedNoticeShown = false;
        // 0.6.0: live battles fought together run their sync inside the battle.
        try {
            // Always attach: the partner may join after this battle has already started, and the
            // plugin starts syncing as soon as both players are in the same live battle.
            if (engine != null && engine.isInCampaign() && !engine.isSimulation()) {
                engine.addPlugin(new LiveCombatPlugin());
                engine.addPlugin(new PvpFleetStrengthOverlay());
            }
        } catch (RuntimeException e) {
            Global.getLogger(CombatLockdownPlugin.class).warn("Multiplayer: could not start live battle sync", e);
        }
    }

    private boolean isShowingDeploymentDialog() {
        try {
            return engine != null && engine.getCombatUI() != null && engine.getCombatUI().isShowingDeploymentDialog();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void showPauseBlockedNotice() {
        long now = System.currentTimeMillis();
        if (now - lastPauseNoticeMs < 2500L) return;
        lastPauseNoticeMs = now;
        try {
            if (engine != null && engine.getCombatUI() != null) {
                engine.getCombatUI().addMessage(0, "Pausing is not available in Multiplayer.");
            }
        } catch (RuntimeException ignored) {}
    }

    @Override
    public void processInputPreCoreControls(float amount, List<InputEventAPI> events) {
        if (Global.getCurrentState() == com.fs.starfarer.api.GameState.COMBAT) {
            MultiplayerChatUI.handleHotkey(events);
            if (active && engine != null && events != null && !MultiplayerChatUI.isOpen() && !engine.isCombatOver()) {
                MultiplayerSession session = MultiplayerSession.get();
                // 0.9.0: Only enforce combat pause/speed lock when 2+ human players are in the same live battle.
                boolean enforce = session.isLinked() && LiveCombatController.get().isInLiveBattle();
                if (enforce && !isShowingDeploymentDialog()) {
                    for (InputEventAPI e : events) {
                        if (e == null || e.isConsumed() || !e.isKeyboardEvent() || !e.isKeyDownEvent()) continue;
                        if (e.getEventValue() == Keyboard.KEY_SPACE) {
                            // Read event data BEFORE consume(): Starsector throws RuntimeException if
                            // any getter (including isRepeat()) is called on a consumed InputEvent.
                            boolean repeat = e.isRepeat();
                            e.consume();
                            // 1.1.0 Time-Control Matrix: co-op combat pauses for anyone; PvP needs everyone.
                            // Read-only spectators never request shared combat pauses.
                            if (!repeat && !LiveCombatController.get().isLocalSpectatorObserver()) {
                                CombatPauseController.get().onSpacePressed(session, LiveCombatController.get(),
                                        System.currentTimeMillis());
                            }
                        }
                    }
                }
            }
        }
    }

    @Override
    public void advance(float amount, List<InputEventAPI> events) {
        // This plugin also runs on the title screen (main menu): keep the Multiplayer button there.
        MultiplayerMenuUI.tick();
        if (!active || engine == null) return;
        MultiplayerChatUI.tick();
        MultiplayerSession session = MultiplayerSession.get();
        try {
            if (session.isHostSide() && !engine.isCombatOver()) {
                session.setHostInCombat(true);
                if (session.isLinked()) {
                    SharedScreenSyncController.get().dismissHostDialogueForCombat(session);
                }
            }
            session.advance();
            for (String chatLine : session.drainChatLines()) {
                if (chatLine != null && !chatLine.trim().isEmpty()) {
                    try {
                        if (engine.getCombatUI() != null) engine.getCombatUI().addMessage(0, "[Chat] " + chatLine);
                    } catch (RuntimeException ignored) {}
                }
            }
            String kickMsg = session.consumeLastKickMessage();
            if (!kickMsg.isEmpty()) {
                try {
                    if (engine.getCombatUI() != null) {
                        engine.getCombatUI().addMessage(0, Misc.getHighlightColor(), "Multiplayer: " + kickMsg);
                    }
                    MultiplayerChatUI.recordSystemNotice(kickMsg);
                } catch (RuntimeException ignored) {}
            }
            try {
                // Combat-safe Host disconnect grace timer: held while in combat, resume is still detected.
                RiderHostDisconnectController.get().advanceDuringCombat();
            } catch (RuntimeException ignored) {}
            long now = System.currentTimeMillis();
            {
                // Campaign scripts do not run during combat: keep NPC mirroring alive here too
                // (also when the link just ended, so leftovers are cleaned up).
                try {
                    NpcMirrorController.get().advance();
                } catch (RuntimeException e) {
                    Global.getLogger(CombatLockdownPlugin.class).warn("Multiplayer: NPC mirroring error during combat", e);
                }
                // 0.3.0: keep object sync and Officer-vs-NPC battle reporting alive during combat too.
                try {
                    CustomEntitySyncController.get().advance();
                } catch (RuntimeException e) {
                    Global.getLogger(CombatLockdownPlugin.class).warn("Multiplayer: object sync error during combat", e);
                }
                try {
                    NpcBattleController.get().advance();
                } catch (RuntimeException e) {
                    Global.getLogger(CombatLockdownPlugin.class).warn("Multiplayer: NPC battle sync error during combat", e);
                }
                // 0.9.0: campaign scripts do not run during combat, so keep shared-world sync alive here too.
                // Otherwise market trades and colony/world changes made by a partner stay queued until the
                // battle ends (e.g. while this player is still on the deployment screen).
                SectorAPI combatSector = Global.getSector();
                try {
                    OrbitAndClockSyncController.get().advanceDuringCombat(combatSector, session);
                } catch (RuntimeException e) {
                    Global.getLogger(CombatLockdownPlugin.class).warn("Multiplayer: clock sync error during combat", e);
                }
                try {
                    FactionRepSyncController.get().advance();
                    MarketEconomySyncController.get().advance(amount, session);
                    WorldProgressSyncController.get().advance(amount, session);
                    PlayerFactionSyncController.get().advance(amount, session);
                    SpaceEntitiesSyncController.get().advance(amount, session);
                    ContactsAndWorldManagersController.get().advance(amount, session);
                    if (combatSector != null) SharedMissionController.get().advance(combatSector, session);
                } catch (RuntimeException e) {
                    Global.getLogger(CombatLockdownPlugin.class).warn("Multiplayer: shared-world sync error during combat", e);
                }
            }
            try {
                LiveCombatGame.tickMessages(session);
                LiveCombatController lc = LiveCombatController.get();
                LiveCombatGame.ensureCoopBattleAnnouncedInCombat(session, lc, engine);
            } catch (RuntimeException e) {
                Global.getLogger(CombatLockdownPlugin.class).warn("Multiplayer: live battle message error", e);
            }
            if (session.isLinked()) {
                long interval = 1000L / Math.max(1, MultiplayerConfig.get().updatesPerSecond);
                if (now - lastSentMs >= interval) {
                    MultiplayerMessage m = LocalFleetState.capture(LocalFleetState.IN_COMBAT);
                    if (m != null) {
                        session.sendFleetState(m);
                        lastSentMs = now;
                    }
                }
                session.drainPartnerFleetUpdates();
            }

            LiveCombatController lc = LiveCombatController.get();
            boolean inLive = lc.isInLiveBattle();
            if (!session.isLinked() || !inLive || engine.isCombatOver()) {
                lc.setLocalCombatSpeedVote(false);
                lastCombatSpeedActive = false;
                releaseSpeedLock();
                return;
            }

            boolean spectator = lc.isLocalSpectatorObserver();
            if (!toldPlayer) {
                toldPlayer = true;
                if (!spectator) {
                    engine.getCombatUI().addMessage(0, "Multiplayer: Live multiplayer battle active (hold Shift together to speed up).");
                }
            }

            boolean sharedCombatPaused = CombatPauseController.get().advance(session, lc, now);
            if (!isShowingDeploymentDialog() && !engine.isCombatOver()) {
                if (sharedCombatPaused) {
                    if (!engine.isPaused()) engine.setPaused(true);
                    String notice = CombatPauseController.get().currentNotice(lc.isPvp());
                    if (!notice.equals(lastCombatPauseNotice)) {
                        lastCombatPauseNotice = notice;
                        try { engine.getCombatUI().addMessage(0, "Multiplayer: " + notice); } catch (RuntimeException ignored) {}
                    }
                } else {
                    lastCombatPauseNotice = "";
                    // Not agreed/requested: lift any vanilla pause (Escape menu, focus loss) as before.
                    if (shouldBlockCombatPause(true, MultiplayerConfig.get().combatLockdown, inLive,
                            engine.isPaused(), isShowingDeploymentDialog(), false)) {
                        engine.setPaused(false);
                    }
                }
            }

            // Item 10: Multi-player combat unanimous speed-up consensus (read-only spectators never vote)
            boolean shiftDown = false;
            if (!spectator) {
                try {
                    shiftDown = !MultiplayerChatUI.isOpen() && !isShowingDeploymentDialog()
                            && (Keyboard.isKeyDown(Keyboard.KEY_LSHIFT) || Keyboard.isKeyDown(Keyboard.KEY_RSHIFT));
                } catch (Throwable ignored) {} // PARITY-SIGNED-OFF: 2026-12-30 shift-key poll is best-effort; a keyboard read failure leaves the speed vote off for that frame // THROWABLE-EXEMPT: shift-key polling must not abort the combat frame if keyboard state cannot be read
            }
            lc.setLocalCombatSpeedVote(shiftDown);

            // 1.1.0: combat speed-up is disabled in PvP (real or simulated).
            boolean speedAllowed = CombatPauseController.combatSpeedUpAllowed(lc.isPvp());
            if (!speedAllowed && shiftDown && now - lastSpeedNoticeMs >= 4000L) {
                lastSpeedNoticeMs = now;
                try { engine.getCombatUI().addMessage(0, "Multiplayer: Speed-up is off in PvP battles."); } catch (RuntimeException ignored) {}
            }
            if (speedAllowed && lc.isCombatSpeedUpConsensus()) {
                applyCombatSpeedTarget(2.0f);
                if (!lastCombatSpeedActive) {
                    lastCombatSpeedActive = true;
                    try { engine.getCombatUI().addMessage(0, "Multiplayer: Shared combat speed-up active (2x)."); } catch (RuntimeException ignored) {}
                }
            } else {
                lastCombatSpeedActive = false;
                lockSpeed();
                String requester = lc.firstRemoteCombatSpeedVoterName();
                if (!spectator && !requester.isEmpty() && !shiftDown && now - lastSpeedNoticeMs >= 4000L) {
                    lastSpeedNoticeMs = now;
                    try {
                        engine.getCombatUI().addMessage(0, "Multiplayer: " + requester + " wants to speed up — hold Shift to speed up together.");
                    } catch (RuntimeException ignored) {}
                }
            }
        } catch (RuntimeException e) {
            Global.getLogger(CombatLockdownPlugin.class).error("Multiplayer: error during combat", e);
        }
    }

    private void lockSpeed() {
        applyCombatSpeedTarget(1.0f);
    }

    private void applyCombatSpeedTarget(float targetSpeed) {
        MutableStat tm = engine.getTimeMult();
        if (tm == null) return;
        float current = tm.getModifiedValue();
        if (Math.abs(current - targetSpeed) < 0.001f) return;
        // Work out the speed without our own correction, then scale cleanly to targetSpeed.
        tm.unmodifyMult(SPEED_LOCK_ID);
        float base = tm.getModifiedValue();
        if (base > 0.0001f && Math.abs(base - targetSpeed) > 0.0001f) {
            tm.modifyMult(SPEED_LOCK_ID, targetSpeed / base);
        }
    }

    private void releaseSpeedLock() {
        MutableStat tm = engine.getTimeMult();
        if (tm != null && tm.getMultStatMod(SPEED_LOCK_ID) != null) tm.unmodifyMult(SPEED_LOCK_ID);
    }

    @Override
    public void renderInUICoords(ViewportAPI viewport) {
        if (!active || engine == null || engine.isCombatOver()) return;
        try {
            MultiplayerSession session = MultiplayerSession.get();
            LiveCombatController lc = LiveCombatController.get();
            if (shouldBlockCombatPause(session.isLinked(), MultiplayerConfig.get().combatLockdown,
                    lc.isInLiveBattle(), engine.isPaused(), isShowingDeploymentDialog(),
                    CombatPauseController.get().isPaused())) {
                engine.setPaused(false);
            }
        } catch (RuntimeException ignored) {}
    }
}
