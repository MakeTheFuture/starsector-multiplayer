package com.makethefuture.multiplayer;

import java.util.List;

import org.lwjgl.input.Keyboard;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.listeners.CampaignInputListener;
import com.fs.starfarer.api.input.InputEventAPI;

/**
 * Input on the campaign map:
 *  Enter          - open the co-op chat bar (only in open campaign flight)
 *  Right-click    - follow a teammate's fleet in open space
 *  Space / Shift  - shared campaign time controls while linked in open flight
 *  Alt + P        - drop a tactical Ping at your fleet's location
 *  Alt + B        - send a Distress Beacon at your fleet's location
 */
public final class MultiplayerHotkeyListener implements CampaignInputListener {
    public static final String SHORTCUT_PING = "ping";
    public static final String SHORTCUT_DISTRESS = "distress";
    public static final int KEY_PING = Keyboard.KEY_P;
    public static final int KEY_DISTRESS = Keyboard.KEY_B;

    /**
     * Pure guard for conflict-free Multiplayer campaign shortcuts (Alt+P = Ping Location, Alt+B = Distress Beacon).
     * Never fires while typing in chat, while disconnected, while any dialog/menu/core tab is open, or with Ctrl/Shift held.
     */
    public static String shouldTriggerShortcut(boolean linked, boolean openFlight, boolean chatOpen,
                                               boolean altDown, boolean ctrlDown, boolean shiftDown, int keyCode) {
        if (!linked || !openFlight || chatOpen) return "";
        if (!altDown || ctrlDown || shiftDown) return "";
        if (keyCode == KEY_PING) return SHORTCUT_PING;
        if (keyCode == KEY_DISTRESS) return SHORTCUT_DISTRESS;
        return "";
    }
    public int getListenerInputPriority() { return 0; }

    public void processCampaignInputPreCore(List<InputEventAPI> events) {
        if (events == null) return;
        // Enter for the chat bar (Enter is only taken in open campaign flight).
        MultiplayerChatUI.handleHotkey(events);

        boolean linked = MultiplayerSession.get().isLinked();
        boolean openFlight = linked && isOpenCampaignFlight();

        if (linked) handleRiderDialogueEscape(events);

        // Rider input guards: ability hotbar keys and ability bar clicks must be consumed before
        // the vanilla screen UI handles them; also map course clicks and right-click course releases.
        if (linked) {
            trackDialogueRightPress(events);
            RiderInputGuards.processPreCore(events, openFlight);
        }
        long now = System.currentTimeMillis();

        // 0.10.1: open-space right-click on a partner stand-in fleet starts our own follow
        // (no vanilla "Laying in an intercept course" message). Right-clicks anywhere else are
        // left untouched so vanilla right-click free-look keeps working.
        if (openFlight) handleRightClickFollow(events);

        for (InputEventAPI e : events) {
            if (e.isConsumed() || !e.isKeyboardEvent()) continue;

            // 1.1.0: Conflict-free Ping Location (Alt+P) and Distress Beacon (Alt+B) shortcuts.
            if (e.isKeyDownEvent() && !e.isRepeat()) {
                boolean altDown = e.isAltDown()
                        || (Keyboard.isCreated() && (Keyboard.isKeyDown(Keyboard.KEY_LMENU) || Keyboard.isKeyDown(Keyboard.KEY_RMENU)));
                String action = shouldTriggerShortcut(linked, openFlight, MultiplayerChatUI.isOpen(),
                        altDown, e.isCtrlDown(), e.isShiftDown(), e.getEventValue());
                if (SHORTCUT_PING.equals(action)) {
                    MapPingController.get().sendLocalPing(Global.getSector(), MultiplayerSession.get(), false, "");
                    e.consume();
                    continue;
                } else if (SHORTCUT_DISTRESS.equals(action)) {
                    MapPingController.get().sendLocalPing(Global.getSector(), MultiplayerSession.get(), true, "Need assistance!");
                    e.consume();
                    continue;
                }
            }

            // 0.9.0: Shared Campaign Speed-Up (Shift) & Shared Campaign Pause (Space).
            if (openFlight && MultiplayerConfig.get().isKeepUnpausedWhileLinked() && !e.isCtrlDown() && !e.isAltDown()) {
                int key = e.getEventValue();
                if (key == Keyboard.KEY_SPACE && e.isKeyDownEvent() && !e.isRepeat() && !e.isShiftDown()) {
                    CampaignSpeedAndPauseController.get().onSpacePressed(Global.getSector(), MultiplayerSession.get(), now);
                    e.consume();
                    continue;
                }
                if (key == Keyboard.KEY_LSHIFT || key == Keyboard.KEY_RSHIFT) {
                    if (e.isKeyDownEvent() || e.isRepeat()) {
                        CampaignSpeedAndPauseController.get().onShiftKey(true);
                    } else if (e.isKeyUpEvent()) {
                        CampaignSpeedAndPauseController.get().onShiftKey(false);
                    }
                    if (!CampaignSpeedAndPauseController.get().isSpeedUpActive()) {
                        e.consume();
                    }
                    continue;
                }
            }

        }
    }

    /** Returns the partner stand-in fleet under the cursor, or null when the cursor is over empty space. */
    static com.fs.starfarer.api.campaign.CampaignFleetAPI partnerFleetUnderCursor(SectorAPI sector, float screenX, float screenY) {
        try {
            if (sector == null || sector.getViewport() == null) return null;
            com.fs.starfarer.api.campaign.CampaignFleetAPI me = sector.getPlayerFleet();
            if (me == null) return null;
            float wx = sector.getViewport().convertScreenXToWorldX(screenX);
            float wy = sector.getViewport().convertScreenYToWorldY(screenY);
            java.util.List<com.fs.starfarer.api.campaign.CampaignFleetAPI> candidates =
                    new java.util.ArrayList<com.fs.starfarer.api.campaign.CampaignFleetAPI>();
            if (me.getContainingLocation() != null) {
                for (com.fs.starfarer.api.campaign.CampaignFleetAPI f : me.getContainingLocation().getFleets()) {
                    if (f != null && f != me && f.isAlive() && PartnerInteractionDialogPlugin.isPartnerFleet(f)) candidates.add(f);
                }
            }
            java.util.List<com.fs.starfarer.api.campaign.CampaignFleetAPI> visible =
                    new java.util.ArrayList<com.fs.starfarer.api.campaign.CampaignFleetAPI>();
            boolean localRider = RiderFleetController.get().isLocalRider();
            for (com.fs.starfarer.api.campaign.CampaignFleetAPI f : candidates) {
                if (f.getLocation() == null) continue;
                if (!localRider && !f.isVisibleToPlayerFleet()) continue;
                visible.add(f);
            }
            if (visible.isEmpty()) return null;
            float[] xs = new float[visible.size()];
            float[] ys = new float[visible.size()];
            float[] radii = new float[visible.size()];
            for (int i = 0; i < visible.size(); i++) {
                com.fs.starfarer.api.campaign.CampaignFleetAPI f = visible.get(i);
                xs[i] = f.getLocation().x;
                ys[i] = f.getLocation().y;
                radii[i] = f.getRadius();
            }
            int idx = pickClosestPartnerIndex(wx, wy, xs, ys, radii);
            return idx >= 0 ? visible.get(idx) : null;
        } catch (RuntimeException ignored) {}
        return null;
    }

    /** Pure: returns the index of the closest partner fleet whose follow click radius covers (wx, wy), or -1. */
    public static int pickClosestPartnerIndex(float wx, float wy, float[] xs, float[] ys, float[] radii) {
        if (xs == null || ys == null || radii == null) return -1;
        int n = Math.min(xs.length, Math.min(ys.length, radii.length));
        int bestIdx = -1;
        float bestD2 = Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (!FollowPartnerController.isCursorOverPartner(wx, wy, xs[i], ys[i], radii[i])) continue;
            float dx = wx - xs[i];
            float dy = wy - ys[i];
            float d2 = dx * dx + dy * dy;
            if (d2 < bestD2) {
                bestD2 = d2;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private static void handleRightClickFollow(List<InputEventAPI> events) {
        for (InputEventAPI e : events) {
            if (e == null || e.isConsumed() || !e.isRMBDownEvent()) continue;
            SectorAPI sector = Global.getSector();
            com.fs.starfarer.api.campaign.CampaignFleetAPI pf = partnerFleetUnderCursor(sector, e.getX(), e.getY());
            if (pf == null) continue; // empty space: vanilla right-click free-look stays untouched
            e.consume();
            FollowPartnerController.get().startFollowing(pf);
        }
    }

    private static boolean isOpenCampaignFlight() {
        try {
            if (MultiplayerChatUI.isOpen()) return false;
            SectorAPI sector = Global.getSector();
            if (sector == null) return false;
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null) return true;
            return !ui.isShowingDialog() && ui.getCurrentInteractionDialog() == null
                    && !ui.isShowingMenu() && ui.getCurrentCoreTab() == null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Vanilla binds Escape to some dialogue options, such as Cut the comm link and Leave.
     * For a rider, Escape hides the mirrored dialogue instead of voting for that option.
     */
    private static void handleRiderDialogueEscape(List<InputEventAPI> events) {
        if (MultiplayerChatUI.isOpen() || MultiplayerMenuUI.isMenuOpen()
                || !RiderFleetController.get().isLocalRider()) return;
        SectorAPI sector = Global.getSector();
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        if (ui == null || ui.getCurrentCoreTab() != null || ui.isShowingMenu()) return;
        com.fs.starfarer.api.campaign.InteractionDialogAPI dialog = ui.getCurrentInteractionDialog();
        if (dialog == null || !(dialog.getPlugin() instanceof RiderMirroredDialogPlugin)) return;
        RiderMirroredDialogPlugin plugin = (RiderMirroredDialogPlugin) dialog.getPlugin();
        if (plugin.isCommDirectoryOpen() || plugin.isSharedMarketCoreOpen()) return;
        for (InputEventAPI e : events) {
            if (e == null || e.isConsumed() || !e.isKeyboardEvent() || !e.isKeyDownEvent()
                    || e.getEventValue() != Keyboard.KEY_ESCAPE) continue;
            boolean repeat = e.isRepeat();
            e.consume();
            if (!repeat && !dialog.isBeingDismissed2()) {
                plugin.stepOutTemporarily();
            }
        }
    }

    private static boolean rightPressTracked = false;
    private static int rightPressX = 0;
    private static int rightPressY = 0;
    private static boolean consumeDialogueLeftRelease = false;
    private static boolean consumeDialogueRightRelease = false;

    /** Records right-button presses so a right-drag camera pan does not reopen a dialogue. */
    private static void trackDialogueRightPress(List<InputEventAPI> events) {
        for (InputEventAPI e : events) {
            if (e == null || e.isConsumed()) continue;
            if (e.isMouseEvent() && e.isRMBDownEvent()) {
                rightPressTracked = true;
                rightPressX = e.getX();
                rightPressY = e.getY();
            }
        }
    }

    static boolean deferDialogueRightClick(InputEventAPI e) {
        if (e == null || e.isConsumed() || !rightPressTracked) return false;
        rightPressTracked = false;
        int dx = e.getX() - rightPressX;
        int dy = e.getY() - rightPressY;
        if (dx * dx + dy * dy > 100) return false;
        SharedScreenSyncController sync = SharedScreenSyncController.get();
        if (!sync.hasSteppedOutActiveDialogue()) return false;
        if (sync.steppedOutDialogueEntityAt(Global.getSector(), e.getX(), e.getY()) == null) return false;
        consumeDialogueRightRelease = true;
        return true;
    }

    public void processCampaignInputPreFleetControl(List<InputEventAPI> events) {
        if (events == null || events.isEmpty()) return;
        // 0.9.0: Full foreground keyboard authority while chat box is open — never leak keys to Starsector.
        if (MultiplayerChatUI.isOpen()) {
            for (InputEventAPI e : events) {
                if (e != null && !e.isConsumed() && e.isKeyboardEvent()) {
                    e.consume();
                }
            }
            return;
        }
        boolean rider = RiderFleetController.get().isLocalRider();
        if (!rider) {
            consumeDialogueLeftRelease = false;
            consumeDialogueRightRelease = false;
            return;
        }
        for (InputEventAPI e : events) {
            if (e == null || e.isConsumed() || !e.isMouseEvent()) continue;
            if (consumeDialogueLeftRelease && e.isLMBUpEvent()) {
                consumeDialogueLeftRelease = false;
                e.consume();
            }
            if (consumeDialogueRightRelease && e.isRMBUpEvent()) {
                consumeDialogueRightRelease = false;
                if (!e.isConsumed() && isOpenCampaignFlight()) {
                    SharedScreenSyncController.get().reopenSteppedOutDialogueAt(Global.getSector(), e.getX(), e.getY());
                }
                e.consume();
            }
        }
        boolean openFlight = isOpenCampaignFlight();
        if (!openFlight) return;
        for (InputEventAPI e : events) {
            if (e == null || e.isConsumed()) continue;
            boolean isLeftMouse = (e.isMouseDownEvent() || e.isMouseUpEvent()) && e.getEventValue() == 0;
            if (isLeftMouse && e.isMouseDownEvent()) {
                consumeDialogueLeftRelease = false;
                SharedScreenSyncController sync = SharedScreenSyncController.get();
                if (sync.hasSteppedOutActiveDialogue()
                        && sync.reopenSteppedOutDialogueAt(Global.getSector(), e.getX(), e.getY())) {
                    e.consume();
                    consumeDialogueLeftRelease = true;
                    continue;
                }
            }
            // Rider trade initiation: left-clicking an Own Fleet player's stand-in opens the partner menu
            // directly, without moving the rider's fleet.
            if (isLeftMouse && RiderTradeLockController.get().onRiderLeftClick(Global.getSector(), e.getX(), e.getY(),
                    e.isMouseDownEvent())) {
                e.consume();
                continue;
            }
            boolean isMoveKey = false;
            if (e.isKeyboardEvent()) {
                int k = e.getEventValue();
                isMoveKey = (k == Keyboard.KEY_W || k == Keyboard.KEY_A || k == Keyboard.KEY_S || k == Keyboard.KEY_D
                        || k == Keyboard.KEY_UP || k == Keyboard.KEY_DOWN || k == Keyboard.KEY_LEFT || k == Keyboard.KEY_RIGHT);
            }
            if (RiderFleetController.shouldBlockRiderMovementInput(rider, openFlight, isLeftMouse, isMoveKey)) {
                e.consume();
            }
        }
    }
    public void processCampaignInputPostCore(List<InputEventAPI> events) {}
}
