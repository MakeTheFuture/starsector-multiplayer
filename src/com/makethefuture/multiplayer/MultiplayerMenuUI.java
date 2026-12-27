package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

import org.apache.log4j.Logger;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GL11;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.CutStyle;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TextFieldAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.ui.UIComponentAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Main menu "Multiplayer" button and the Multiplayer Lobby Browser window.
 *
 * Driven every frame by the co-op combat plugin, which the game also runs on the title screen.
 * Everything here runs on the game thread. Calls to the Multiplayer Helper run on background threads in
 * {@link MultiplayerHelperClient}; this window only reads the latest snapshot each frame.
 */
public final class MultiplayerMenuUI {
    private static final Logger log = Global.getLogger(MultiplayerMenuUI.class);

    /** Local port the Multiplayer Helper listens on. */
    public static final int HELPER_PORT = MultiplayerHelperClient.DEFAULT_PORT;

    /** Same size as Starsector's main menu buttons (menu box 250 wide, 15 px padding each side, 30 tall). */
    private static final float BUTTON_W = 220f;
    private static final float BUTTON_H = 30f;

    /**
     * Title-screen placement of the Multiplayer button: top-left, in the same column as LunaLib's
     * "Mod Settings" and "Version Checker" buttons, directly below them. The bottom of the screen is
     * avoided because an operating system taskbar can cover it in windowed or borderless mode.
     *
     * LunaLib draws its buttons at x = 5, 130 x 50 each: "Mod Settings" starts 2.5% of the screen height
     * below the top, and "Version Checker" sits 5 below it. The space for both is always kept free, so the
     * Multiplayer button never overlaps them whether or not LunaLib is installed.
     */
    static final float TITLE_BUTTON_LEFT = 5f;
    static final float LUNA_TOP_FRACTION = 0.025f;
    static final float LUNA_BUTTON_H = 50f;
    static final float LUNA_BUTTON_GAP = 5f;
    static final float BELOW_LUNA_GAP = 8f;

    /** Distance from the top of the screen to the top of the Multiplayer button, in UI units. */
    /**
     * Title screen layout, from the game's own title screen: a fixed 1024 x 768 title area centered on the
     * screen holds the main menu box (250 x 400) against its right edge, centered vertically. Menu buttons are
     * 220 x 30, 15 in from the box sides. Continue is 15 below the top, Tutorials is 15 below Continue, and the
     * other buttons are 4 apart down to Quit. Multiplayer goes below Quit with the same 15 gap used between
     * Continue and Tutorials.
     */
    static final float TITLE_AREA_W = 1024f;
    static final float TITLE_AREA_H = 768f;
    static final float MENU_BOX_W = 250f;
    static final float MENU_BOX_H = 400f;
    static final float MENU_PAD = 15f;
    static final float MENU_BUTTON_H = 30f;
    static final float MENU_BUTTON_GAP = 4f;
    static final float MENU_GROUP_GAP = 15f;

    /** Distance from the left of the screen to the left of the Multiplayer button. */
    /**
     * The title area is a fixed 1024 x 768. When the screen is smaller than that in UI units (for example
     * 1280 x 720 at 150% UI scaling gives about 853 x 480), it is shrunk evenly to fit, so the menu stays on screen.
     */
    static float titleAreaScale(float screenWidth, float screenHeight) {
        float s = Math.min(1f, Math.min(screenWidth / TITLE_AREA_W, screenHeight / TITLE_AREA_H));
        return s > 0.05f ? s : 1f;
    }

    static float menuButtonLeft(float screenWidth, float screenHeight) {
        float k = titleAreaScale(screenWidth, screenHeight);
        float areaLeft = (screenWidth - TITLE_AREA_W * k) / 2f;
        return areaLeft + (TITLE_AREA_W - MENU_BOX_W + MENU_PAD) * k;
    }

    static float menuButtonWidth(float screenWidth, float screenHeight) {
        return BUTTON_W * titleAreaScale(screenWidth, screenHeight);
    }

    static float menuButtonHeight(float screenWidth, float screenHeight) {
        return BUTTON_H * titleAreaScale(screenWidth, screenHeight);
    }

    /** Distance from the top of the screen to the top of the Multiplayer button, just below Quit. */
    static float menuButtonTop(float screenWidth, float screenHeight) {
        float k = titleAreaScale(screenWidth, screenHeight);
        float areaTop = (screenHeight - TITLE_AREA_H * k) / 2f;
        float boxTop = areaTop + (TITLE_AREA_H - MENU_BOX_H) * k / 2f;
        float quitBottom = MENU_PAD + MENU_BUTTON_H + MENU_GROUP_GAP + MENU_BUTTON_H
                + 7f * (MENU_BUTTON_GAP + MENU_BUTTON_H);
        return boxTop + (quitBottom + MENU_GROUP_GAP) * k;
    }

    static float titleButtonTop(float screenHeight) {
        return screenHeight * LUNA_TOP_FRACTION + 2f * LUNA_BUTTON_H + LUNA_BUTTON_GAP + BELOW_LUNA_GAP;
    }

    static final float PANEL_W = 1620f;
    static final float PANEL_H = 920f;
    private static final float MARGIN = 16f;
    private static final float INNER_W = PANEL_W - 2f * MARGIN;
    public static final String EMBLEM_SPRITE = "graphics/ui/multiplayer_emblem.png";

    /** Pure helper: generous window width (~86% of screen width, safely clamped for 100%/125%/150% UI scaling). */
    public static float computePanelW(float screenW) {
        float desired = Math.min(PANEL_W, Math.round(screenW * 0.86f));
        return Math.max(560f, Math.min(desired, screenW - 48f));
    }

    /** Pure helper: generous window height (~86% of screen height, safely clamped for 100%/125%/150% UI scaling). */
    public static float computePanelH(float screenH) {
        float desired = Math.min(PANEL_H, Math.round(screenH * 0.86f));
        return Math.max(400f, Math.min(desired, screenH - 48f));
    }

    static float panelW() {
        return computePanelW(Global.getSettings().getScreenWidth());
    }

    static float panelH() {
        return computePanelH(Global.getSettings().getScreenHeight());
    }

    private float curW = PANEL_W, curH = PANEL_H;

    /** Pure two-pane layout bounds for Join (Lobbies) and Host (Save Picker) tabs. */
    public static final class TwoPaneBounds {
        public final float leftX, leftY, leftW, rightX, rightY, rightW, paneH;
        public TwoPaneBounds(float leftX, float leftY, float leftW, float rightX, float rightY, float rightW, float paneH) {
            this.leftX = leftX; this.leftY = leftY; this.leftW = leftW;
            this.rightX = rightX; this.rightY = rightY; this.rightW = rightW; this.paneH = paneH;
        }
    }

    public static TwoPaneBounds computeTwoPaneBounds(float panelW, float panelH, float margin, float bodyTop) {
        float innerW = panelW - margin * 2f;
        float gap = 24f;
        float leftW = Math.round(innerW * 0.54f);
        float rightW = innerW - leftW - gap;
        float paneH = Math.max(120f, panelH - bodyTop - 44f);
        return new TwoPaneBounds(margin, bodyTop, leftW, margin + leftW + gap, bodyTop, rightW, paneH);
    }

    private static final float BODY_TOP = 106f;
    private static final float REFRESH_LIST_W = 110f;

    static final int TAB_JOIN = 0;
    static final int TAB_HOST = 1;
    static final int TAB_LAN = 2;

    /** Shown on the Join Game and Host Game tabs while Multiplayer Helper is not running. */
    public static final String OFFLINE_NOTE =
            "Start Multiplayer Helper (start-multiplayer-helper.bat in mods/Multiplayer/helper/windows, or start-multiplayer-helper.sh in mods/Multiplayer/helper/linux) to host or join online.";
    static final String OFFLINE_HOST_NOTE = OFFLINE_NOTE;
    public static final String SAVE_READY = "Save ready! Click Close, then click Load Game (or Continue) to join your friend.";
    /** Shown after the room code was copied. */
    public static final String COPIED = "Copied to clipboard!";
    /** Shown if the room code could not be copied. */
    public static final String COPY_FAILED =
            "Could not copy the room code. Select it and press Ctrl+C to copy it instead.";

    // 0.5.0: result of copying the room code (set from the background, shown by the window).
    private volatile int copySerial = 0;
    /** M4.4: result of the last Save Debug Bundle click, shown next to the button. */
    private volatile String debugBundleNote = "";
    private volatile boolean debugBundleNoteError = false;
    private volatile boolean debugBundleBusy = false;
    private volatile int debugBundleSerial = 0;
    private int debugBundleSeen = 0;
    private int copySeen = 0;
    private volatile boolean copyOk = false;
    private String copyNote = "";
    private boolean copyNoteError = false;

    /** Shown under the room code once hosting has started. */
    public static final String ROOM_READY = "Room ready! Click Close, then click Continue or Load Game to enter your game.";
    static final String NEW_GAME = "";

    private static final int SAVE_ROWS = 3;

    /** How often the window asks the Multiplayer Helper for fresh information while it is open. */
    static final float REFRESH_SECONDS = 2f;

    private static final Object BTN_OPEN = "open";
    private static final Object BTN_CLOSE = "close";
    private static final Object BTN_REFRESH = "refresh";
    private static final Object BTN_TAB_JOIN = "tab_join";
    private static final Object BTN_TAB_HOST = "tab_host";
    private static final Object BTN_TAB_LAN = "tab_lan";
    private static final Object BTN_REFRESH_LIST = "refresh_list";
    private static final Object BTN_COPY_CODE = "copy_code";
    private static final Object BTN_JOIN = "join";
    private static final Object BTN_LEAVE = "leave";
    private static final Object BTN_CANCEL_JOIN = "cancel_join";
    private static final Object BTN_SAVE_PREV = "save_prev";
    private static final Object BTN_SAVE_NEXT = "save_next";
    private static final Object BTN_VISIBILITY = "visibility";
    private static final Object BTN_PVP_MODE = "pvp_mode";
    private static final Object BTN_HOST_SHARED_RADAR = "host_shared_radar";
    private static final Object BTN_HOST_SHARED_SURVEYS = "host_shared_surveys";
    private static final Object BTN_HOST_LOOT_SPLIT = "host_loot_split";
    private static final Object BTN_PING_WAYPOINT = "ping_waypoint";
    private static final Object BTN_PING_DISTRESS = "ping_distress";
    private static final Object BTN_MAX_PLAYERS = "max_players";
    private static final Object BTN_CHAT_HOTKEY = "chat_hotkey";
    private static final Object BTN_FLEET_FRESH = "fleet_fresh";
    private static final Object BTN_FLEET_IMPORT = "fleet_import";
    private static final Object BTN_FLEET_CLONE = "fleet_clone";
    private static final Object BTN_FLEET_RIDER = "fleet_rider";
    private static final Object BTN_JOIN_MODE_OWN = "join_mode_own";
    static final String OWN_FLEET_SUMMARY = "Command your own fleet alongside the Host.";
    static final String RIDE_FLEET_SUMMARY = "Pilot a ship inside the Host's fleet.";
    private static final Object BTN_JOIN_MODE_RIDE = "join_mode_ride";
    private static final Object BTN_FLEET_RIDER_SHIP_CYCLE = "fleet_rider_ship_cycle";
    private static final Object BTN_FLEET_IMPORT_CYCLE = "fleet_import_cycle";
    private static final Object BTN_HOST = "host";

    // Native Starsector teal/cyan UI palette
    private static final Color BTN_ACTIVE_TEXT = new Color(235, 255, 255);
    private static final Color HEAD_BG = new Color(22, 66, 96);
    private static final Color COL_HEAD_TEXT = new Color(130, 210, 235);
    private static final Color ROW_ALT_TEXT = new Color(205, 225, 238);
    private static final Color PVP_BADGE_COLOR = new Color(255, 165, 100);
    private static final Color PVE_BADGE_COLOR = new Color(125, 230, 170);
    private static final Object BTN_ROLE = "role";
    private static final Object BTN_SAVE = "save";
    private static final Object BTN_CANCEL = "cancel";
    private static final Object BTN_DEBUG_BUNDLE = "debug_bundle";
    static final float DEBUG_BUNDLE_BUTTON_W = 170f;
    private static final String LOBBY_PREFIX = "lobby:";
    private static final String SAVE_PREFIX = "save:";

    private static MultiplayerMenuUI instance;

    private UIPanelAPI attachedTo;
    private UIPanelAPI nativeMenuPanel;
    private CustomPanelAPI nativeButtonPanel;
    private final List<ButtonAPI> nativeShiftedButtons = new ArrayList<ButtonAPI>();
    private float nativeShiftAmount = 0f;
    private boolean nativeInsertionWorked = false;
    private CustomPanelAPI buttonPanel;
    private CustomPanelAPI backdrop;
    private CustomPanelAPI overlay;
    private static volatile boolean menuOpenFlag = false;
    public static boolean isMenuOpen() { return menuOpenFlag; }
    private boolean failed = false;

    private int tab = TAB_JOIN;
    private MultiplayerHelperClient.Session helper;

    // Join Game tab
    private String joinCode = "";
    private String joinPassword = "";
    private String joinFleetChoice = "clone"; // "fresh", "import", "clone", or "rider"
    /** Last Own Fleet sub-choice, restored when the player switches back from Ride in Host's Fleet. */
    private String lastOwnFleetChoice = "clone";
    private String joinImportSave = "";
    private String joinRiderShipPref = "";
    private String joinNote = "";
    private boolean joinNoteError = false;
    private boolean joinedReady = false;
    private String lastShownHelperMismatchSig = "";

    // Host Game tab
    private String roomName = "";
    private String hostPassword = "";
    private boolean hostPublic = true;
    private boolean hostPvp = true;
    private int hostMaxPlayers = 4;
    private String selectedSave = NEW_GAME;
    /** 1.1.0: once the Host picks a save by hand, the newest-save default no longer overrides it. */
    private boolean hostSaveChosenByUser = false;
    private boolean hostSaveDefaultApplied = false;
    private boolean pendingHostNewGame = false;
    private int savePage = 0;
    private String hostNote = "";
    private boolean hostNoteError = false;
    private String hostedRoomCode = "";

    // Direct LAN tab
    private String formRole = MultiplayerConfig.ROLE_AUTO;
    private String lanHost = null;
    private String lanPort = null;
    private String lanPassword = null;

    // Shared across tabs
    private String playerName = "";
    private String profilePortrait = PlayerProfileConfig.DEFAULT_PORTRAIT;
    private java.util.List<String> profilePortraits = java.util.Collections.emptyList();
    private boolean profilePortraitChanged = false;
    private String profileNote = "";

    // live widgets (null when not on the current tab)
    private TextFieldAPI playerNameField;
    private TextFieldAPI joinCodeField;
    private TextFieldAPI joinPasswordField;
    private TextFieldAPI roomNameField;
    private TextFieldAPI hostPasswordField;
    private TextFieldAPI hostField;
    private TextFieldAPI portField;
    private TextFieldAPI passwordField;
    private TextFieldAPI helperPortField;
    private TextFieldAPI roomCodeField;
    private String helperPortText = null;
    private ButtonAPI roleButton;
    private LabelAPI helperLabel;

    private long shownVersion = -1;
    private int shownActionSerial = 0;
    private boolean shownChecked = false;
    private boolean shownOnline = false;
    private float sinceRefresh = 0f;

    private MultiplayerMenuUI() {}

    /** Called every frame from the co-op plugin. Safe to call in any game state. */
    public static void tick() {
        try {
            if (instance == null) instance = new MultiplayerMenuUI();
            HostNewGameFlow.tickTitle();
            instance.update();
            ModMismatchDialog.tick();
        } catch (RuntimeException e) {
            if (instance != null && !instance.failed) {
                instance.failed = true;
                log.warn("Multiplayer: could not show the Multiplayer button on the main menu", e);
            }
        }
    }

    private void update() {
        boolean title = Global.getCurrentState() == GameState.TITLE;
        if (title && MultiplayerSession.get().wasInCampaignSession()) {
            MultiplayerSession.get().leaveToMainMenu();
            if (helper != null) helper.leave();
            joinedReady = false;
        }
        UIPanelAPI screen = Global.getSettings().getScreenPanel();
        if (!title || screen == null) {
            if (attachedTo != null) detach();
            return;
        }
        if (failed) return;
        if (attachedTo != screen) {
            detach();
            minTitleChildren = Integer.MAX_VALUE;
            attachedTo = screen;
        }
        // Prefer inserting a native-styled Multiplayer button inside Starsector's main menu stack
        // directly below Load Game. Fall back to the floating button only if native insertion fails.
        boolean nativeOk = ensureNativeMenuButton(screen);
        if (nativeOk) {
            if (buttonPanel != null) {
                screen.removeComponent(buttonPanel);
                buttonPanel = null;
            }
            return;
        }
        boolean show = overlay == null && mainMenuShowing(screen);
        if (show) {
            if (buttonPanel == null || !screen.getChildrenCopy2().contains(buttonPanel)) {
                if (buttonPanel != null) screen.removeComponent(buttonPanel);
                attachButton(screen);
            }
        } else if (buttonPanel != null) {
            screen.removeComponent(buttonPanel);
            buttonPanel = null;
        }
    }

    private boolean ensureNativeMenuButton(UIPanelAPI screen) {
        UIPanelAPI menuPanel = DirectSaveLoader.findMainMenuButtonPanel(screen);
        if (menuPanel == null) {
            // Not on the top-level main menu (Tutorials submenu, Load Game, Settings, ...): the menu panel is
            // reused for those screens, so take our inserted button out until the main menu is back.
            removeNativeMenuButton();
            // Once native insertion has worked, a missing main menu panel means a submenu or another
            // title screen is open, not that native insertion is unavailable: never show the fallback there.
            return nativeInsertionWorked;
        }
        boolean ok = attachNativeMenuButton(menuPanel);
        if (ok) nativeInsertionWorked = true;
        return ok;
    }

    /** Removes the inserted Multiplayer button and moves the buttons it pushed down back into place. */
    private void removeNativeMenuButton() {
        if (nativeButtonPanel == null) {
            nativeShiftedButtons.clear();
            nativeMenuPanel = null;
            return;
        }
        try {
            if (nativeMenuPanel != null) nativeMenuPanel.removeComponent(nativeButtonPanel);
        } catch (RuntimeException ignored) {}
        float shift = nativeShiftAmount;
        if (shift > 0f) {
            for (ButtonAPI b : nativeShiftedButtons) {
                try {
                    if (b != null && b.getPosition() != null) {
                        b.getPosition().setLocation(b.getPosition().getX(), b.getPosition().getY() + shift);
                    }
                } catch (RuntimeException ignored) {}
            }
        }
        nativeShiftedButtons.clear();
        nativeShiftAmount = 0f;
        nativeButtonPanel = null;
        nativeMenuPanel = null;
    }

    /**
     * Inserts a native-styled Multiplayer button inside Starsector's main menu button panel
     * directly below "Load Game" (shifting the buttons below it down cleanly). Strictly idempotent:
     * never adds a duplicate button when called repeatedly or when returning to the title screen.
     */
    boolean attachNativeMenuButton(UIPanelAPI menuPanel) {
        if (menuPanel == null) return false;
        List<UIComponentAPI> children;
        try {
            children = menuPanel.getChildrenCopy2();
        } catch (RuntimeException e) {
            return false;
        }
        if (children == null || children.isEmpty()) return false;

        // Idempotency guard: if our Multiplayer button is already in this menu panel, do nothing.
        for (UIComponentAPI c : children) {
            if (c == nativeButtonPanel) {
                nativeMenuPanel = menuPanel;
                return true;
            }
            if (c instanceof ButtonAPI && "Multiplayer".equalsIgnoreCase(DirectSaveLoader.safeButtonText((ButtonAPI) c))) {
                nativeMenuPanel = menuPanel;
                return true;
            }
            if (c instanceof UIPanelAPI) {
                try {
                    for (UIComponentAPI sub : ((UIPanelAPI) c).getChildrenCopy2()) {
                        if (sub instanceof ButtonAPI
                                && "Multiplayer".equalsIgnoreCase(DirectSaveLoader.safeButtonText((ButtonAPI) sub))) {
                            nativeMenuPanel = menuPanel;
                            return true;
                        }
                    }
                } catch (RuntimeException ignored) {}
            }
        }

        // Collect all ButtonAPI children sorted top-to-bottom (highest Y first in Starsector UI coords).
        List<ButtonAPI> buttons = new ArrayList<ButtonAPI>();
        for (UIComponentAPI c : children) {
            if (c instanceof ButtonAPI) buttons.add((ButtonAPI) c);
        }
        if (buttons.isEmpty()) return false;
        buttons.sort(new java.util.Comparator<ButtonAPI>() {
            public int compare(ButtonAPI a, ButtonAPI b) {
                float ay = a.getPosition() != null ? a.getPosition().getY() : 0f;
                float by = b.getPosition() != null ? b.getPosition().getY() : 0f;
                return Float.compare(by, ay);
            }
        });

        // Match anchor button by label: prefer "Load Game", fallback to "New Game" or "Continue".
        int anchorIdx = findButtonByLabel(buttons, "Load Game");
        if (anchorIdx < 0) anchorIdx = findButtonByLabel(buttons, "New Game");
        if (anchorIdx < 0) anchorIdx = findButtonByLabel(buttons, "Continue");
        if (anchorIdx < 0) return false;

        ButtonAPI anchorBtn = buttons.get(anchorIdx);
        ButtonAPI nextBtn = (anchorIdx + 1 < buttons.size()) ? buttons.get(anchorIdx + 1) : null;

        float bw = BUTTON_W;
        float bh = BUTTON_H;
        float gap = MENU_BUTTON_GAP;
        if (anchorBtn.getPosition() != null) {
            if (anchorBtn.getPosition().getWidth() >= 60f) bw = anchorBtn.getPosition().getWidth();
            if (anchorBtn.getPosition().getHeight() >= 16f) bh = anchorBtn.getPosition().getHeight();
            if (nextBtn != null && nextBtn.getPosition() != null) {
                float measured = anchorBtn.getPosition().getY()
                        - (nextBtn.getPosition().getY() + nextBtn.getPosition().getHeight());
                if (measured >= 1f && measured <= 20f) gap = measured;
            }
        }

        CustomPanelAPI p = Global.getSettings().createCustom(bw, bh, new ButtonPlugin());
        TooltipMakerAPI t = p.createUIElement(bw, bh, false);
        t.setButtonFontOrbitron24Bold();
        Color bg = menuColor("buttonBgDark", new Color(31, 94, 112, 175));
        Color fg = menuColor("buttonText", new Color(170, 222, 255, 255));
        ButtonAPI b = t.addButton("Multiplayer", BTN_OPEN, fg, bg, Alignment.RMID, CutStyle.TL_BR, bw, bh, 0f);
        b.setShortcut(Keyboard.KEY_NONE, false);
        b.getPosition().inTL(0f, 0f);
        p.addUIElement(t).inTL(0f, 0f);

        menuPanel.addComponent(p);
        p.getPosition().setSize(bw, bh);
        p.getPosition().belowMid(anchorBtn, gap);
        UIComponentAPI prev = p;
        nativeShiftedButtons.clear();
        for (int i = anchorIdx + 1; i < buttons.size(); i++) {
            ButtonAPI bNext = buttons.get(i);
            if (bNext.getPosition() != null) {
                bNext.getPosition().belowMid(prev, gap);
                nativeShiftedButtons.add(bNext);
                prev = bNext;
            }
        }
        nativeShiftAmount = bh + gap;

        nativeMenuPanel = menuPanel;
        nativeButtonPanel = p;
        return true;
    }

    private static int findButtonByLabel(List<ButtonAPI> buttons, String label) {
        for (int i = 0; i < buttons.size(); i++) {
            if (label.equalsIgnoreCase(DirectSaveLoader.safeButtonText(buttons.get(i)))) return i;
        }
        return -1;
    }

    private int minTitleChildren = Integer.MAX_VALUE;

    /**
     * The game hides the main menu box while Load Game, Settings, New Game, Missions and similar screens are
     * open; those add their own windows to the title screen. While the menu is showing, the screen holds only
     * the game's own title pieces, so the fewest children seen is the "menu showing" count.
     */
    private boolean mainMenuShowing(UIPanelAPI screen) {
        try {
            int n = 0;
            for (UIComponentAPI c : screen.getChildrenCopy2()) {
                if (c != buttonPanel && c != overlay && c != backdrop) n++;
            }
            if (n < minTitleChildren) minTitleChildren = n;
            return n <= minTitleChildren;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private void detach() {
        if (attachedTo != null) {
            if (overlay != null) attachedTo.removeComponent(overlay);
            if (buttonPanel != null) attachedTo.removeComponent(buttonPanel);
        }
        attachedTo = null;
        nativeMenuPanel = null;
        nativeButtonPanel = null;
        nativeShiftedButtons.clear();
        nativeShiftAmount = 0f;
        nativeInsertionWorked = false;
        buttonPanel = null;
        backdrop = null;
        overlay = null;
        clearFields();
    }

    private void clearFields() {
        playerNameField = null;
        joinCodeField = null;
        joinPasswordField = null;
        roomNameField = null;
        hostPasswordField = null;
        hostField = null;
        portField = null;
        passwordField = null;
        helperPortField = null;
        roomCodeField = null;
        roleButton = null;
        helperLabel = null;
    }

    /** Remembers what the player typed before the window contents are rebuilt. */
    private void captureFields() {
        if (playerNameField != null) playerName = PlayerProfileConfig.cleanDisplayName(playerNameField.getText());
        if (joinCodeField != null) joinCode = joinCodeField.getText();
        if (joinPasswordField != null) joinPassword = joinPasswordField.getText();
        if (roomNameField != null) roomName = roomNameField.getText();
        if (hostPasswordField != null) hostPassword = hostPasswordField.getText();
        if (hostField != null) lanHost = hostField.getText();
        if (portField != null) lanPort = portField.getText();
        if (passwordField != null && tab == TAB_LAN) lanPassword = passwordField.getText();
        if (helperPortField != null) helperPortText = helperPortField.getText();
        clearFields();
    }

    private static Color menuColor(String key, Color fallback) {
        try {
            Color c = Global.getSettings().getColor(key);
            return c == null ? fallback : c;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private void attachButton(UIPanelAPI screen) {
        SettingsAPI s = Global.getSettings();
        float bw = menuButtonWidth(s.getScreenWidth(), s.getScreenHeight());
        float bh = menuButtonHeight(s.getScreenWidth(), s.getScreenHeight());
        CustomPanelAPI p = s.createCustom(bw, bh, new ButtonPlugin());
        TooltipMakerAPI t = p.createUIElement(bw, bh, false);
        // Match the native main menu buttons: Orbitron 24 bold, right-aligned text, TL_BR cut corners,
        // dark teal fill and the standard button text color.
        t.setButtonFontOrbitron24Bold();
        Color bg = menuColor("buttonBgDark", new Color(31, 94, 112, 175));
        Color fg = menuColor("buttonText", new Color(170, 222, 255, 255));
        ButtonAPI b = t.addButton("Multiplayer", BTN_OPEN, fg, bg, Alignment.RMID, CutStyle.TL_BR, bw, bh, 0f);
        b.setShortcut(Keyboard.KEY_NONE, false);
        p.addUIElement(t).inTL(0f, 0f);
        // Inside the main menu box, directly below Quit.
        p.getPosition().inTL(menuButtonLeft(s.getScreenWidth(), s.getScreenHeight()),
                menuButtonTop(s.getScreenWidth(), s.getScreenHeight()));
        screen.addComponent(p);
        attachedTo = screen;
        buttonPanel = p;
    }

    private final class ButtonPlugin extends BaseCustomUIPanelPlugin {
        @Override
        public void buttonPressed(Object buttonId) {
            if (BTN_OPEN.equals(buttonId) && overlay == null) openOverlay();
        }
    }

    private void openOverlay() {
        if (attachedTo == null) return;
        MultiplayerConfig cfg = MultiplayerConfig.reload();
        formRole = MultiplayerConfig.normalizeRole(cfg.effectiveRoleSetting());
        playerName = MultiplayerConfig.sanitizePlayerName(cfg.callsign);
        PlayerProfileConfig.Profile savedProfile = PlayerProfileConfig.get();
        profilePortraits = PlayerProfileConfig.portraits();
        profilePortrait = savedProfile != null ? savedProfile.portraitPath
                : (profilePortraits.isEmpty() ? PlayerProfileConfig.DEFAULT_PORTRAIT : profilePortraits.get(0));
        if (savedProfile != null) playerName = savedProfile.displayName;
        profilePortraitChanged = false;
        profileNote = "";
        lanHost = null;
        lanPort = null;
        lanPassword = null;
        tab = TAB_JOIN;
        joinNote = "";
        hostNote = "";

        float sw = Global.getSettings().getScreenWidth();
        float sh = Global.getSettings().getScreenHeight();
        CustomPanelAPI bgPanel = Global.getSettings().createCustom(sw, sh, new BackdropPlugin());
        bgPanel.getPosition().inTL(0f, 0f);
        backdrop = bgPanel;

        OverlayPlugin plugin = new OverlayPlugin();
        CustomPanelAPI panel = Global.getSettings().createCustom(panelW(), panelH(), plugin);
        overlay = panel;
        plugin.ownerPanel = panel;
        MultiplayerHelperClient.setDefaultPortFromConfig(cfg.helperPort);
        helper = MultiplayerHelperClient.session();
        shownActionSerial = helper.snapshot().actionSerial;
        helper.refresh();
        sinceRefresh = 0f;
        buildOverlayContents();
        attachedTo.addComponent(bgPanel);
        attachedTo.addComponent(panel);
        attachedTo.bringComponentToTop(bgPanel);
        attachedTo.bringComponentToTop(panel);
    }

    /** Full-screen modal backdrop behind the Lobby Browser: dims the title screen and blocks hover/click-through. */
    private final class BackdropPlugin extends BaseCustomUIPanelPlugin {
        @Override
        public void processInput(List<InputEventAPI> events) {
            if (overlay == null || events == null) return;
            for (InputEventAPI e : events) {
                if (e != null && !e.isConsumed() && e.isMouseEvent()) {
                    e.consume();
                }
            }
        }

        @Override
        public void renderBelow(float alphaMult) {
            if (overlay == null) return;
            float sw = Global.getSettings().getScreenWidth();
            float sh = Global.getSettings().getScreenHeight();
            org.lwjgl.opengl.GL11.glDisable(org.lwjgl.opengl.GL11.GL_TEXTURE_2D);
            org.lwjgl.opengl.GL11.glEnable(org.lwjgl.opengl.GL11.GL_BLEND);
            org.lwjgl.opengl.GL11.glBlendFunc(org.lwjgl.opengl.GL11.GL_SRC_ALPHA, org.lwjgl.opengl.GL11.GL_ONE_MINUS_SRC_ALPHA);
            org.lwjgl.opengl.GL11.glColor4f(0.01f, 0.03f, 0.06f, 0.58f * alphaMult);
            org.lwjgl.opengl.GL11.glBegin(org.lwjgl.opengl.GL11.GL_QUADS);
            org.lwjgl.opengl.GL11.glVertex2f(0f, 0f);
            org.lwjgl.opengl.GL11.glVertex2f(sw, 0f);
            org.lwjgl.opengl.GL11.glVertex2f(sw, sh);
            org.lwjgl.opengl.GL11.glVertex2f(0f, sh);
            org.lwjgl.opengl.GL11.glEnd();
            org.lwjgl.opengl.GL11.glEnable(org.lwjgl.opengl.GL11.GL_TEXTURE_2D);
        }
    }

    /** M4.4: short plain summary saved inside the debug bundle. Never includes passwords or keys. */
    public static String debugBundleSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("Multiplayer version: ").append(MultiplayerModPlugin.MOD_VERSION).append('\n');
        String game = "";
        try { game = Global.getSettings().getGameVersion(); } catch (RuntimeException e) {
            org.apache.log4j.Logger.getLogger(MultiplayerMenuUI.class).warn("Multiplayer: could not read the game version for the debug bundle", e);
        }
        sb.append("Starsector version: ").append(game == null ? "" : game).append('\n');
        String os = System.getProperty("os.name", "Unknown") + " " + System.getProperty("os.version", "")
                + " (" + System.getProperty("os.arch", "") + ")";
        sb.append("Operating system: ").append(os.trim()).append('\n');
        float scale = 1f;
        try { scale = Global.getSettings().getScreenScaleMult(); } catch (RuntimeException e) {
            org.apache.log4j.Logger.getLogger(MultiplayerMenuUI.class).warn("Multiplayer: could not read the UI scale for the debug bundle", e);
        }
        sb.append("UI scale: ").append(Math.round(scale * 100f)).append('%').append('\n');
        sb.append("Play mode: ").append(debugBundlePlayMode()).append('\n');
        return sb.toString();
    }

    static String debugBundlePlayMode() {
        try {
            MultiplayerSession session = MultiplayerSession.get();
            if (session == null || session.getState() == MultiplayerSession.State.OFF) return "Not in a multiplayer game";
            if (session.isHostSide()) return "Host";
            if (CampaignSpeedAndPauseController.localIsRider()) return "Guest riding in the Host's fleet";
            return "Guest with own fleet";
        } catch (RuntimeException e) {
            org.apache.log4j.Logger.getLogger(MultiplayerMenuUI.class).warn("Multiplayer: could not read the play mode for the debug bundle", e);
            return "Unknown";
        }
    }

    private void saveDebugBundleFromMenu() {
        if (debugBundleBusy) return;
        debugBundleBusy = true;
        debugBundleNote = "Saving debug bundle...";
        debugBundleNoteError = false;
        debugBundleSerial++;
        final MultiplayerMenuUI self = this;
        MultiplayerHelperClient.saveDebugBundleAsync(debugBundleSummary(), new MultiplayerHelperClient.DebugBundleCallback() {
            public void done(boolean ok, String pathOrMessage) {
                if (ok) {
                    self.debugBundleNote = "Debug bundle saved to " + pathOrMessage;
                    self.debugBundleNoteError = false;
                } else {
                    self.debugBundleNote = pathOrMessage == null || pathOrMessage.isEmpty()
                            ? "Could not save the debug bundle. Please try again." : pathOrMessage;
                    self.debugBundleNoteError = true;
                }
                self.debugBundleBusy = false;
                self.debugBundleSerial++;
            }
        });
        buildOverlayContents();
    }

    private void closeOverlay() {
        if (overlay != null && attachedTo != null) attachedTo.removeComponent(overlay);
        if (backdrop != null && attachedTo != null) attachedTo.removeComponent(backdrop);
        overlay = null;
        backdrop = null;
        clearFields();
        // Bring the fallback Multiplayer button back right away if native menu insertion is not active.
        try {
            if (attachedTo != null && Global.getCurrentState() == GameState.TITLE && nativeButtonPanel == null
                    && buttonPanel == null && mainMenuShowing(attachedTo)) {
                attachButton(attachedTo);
            }
        } catch (RuntimeException ignored) {}
    }

    // ------------------------------------------------------------------ building

    private static String clean(String s) {
        return s == null ? "" : s;
    }

    private static String shorten(String s, int max) {
        if (s == null) return "";
        s = s.replace('[', '(').replace(']', ')');
        if (s.length() <= max) return s;
        return s.substring(0, Math.max(1, max - 3)) + "...";
    }

    private TextFieldAPI addField(TooltipMakerAPI t, String text, int maxChars, float w) {
        TextFieldAPI f = Global.getSettings().createTextField(clean(text), Fonts.DEFAULT_SMALL);
        f.setMaxChars(maxChars);
        t.addCustom(f, 3f).getPosition().setSize(w, 24f);
        f.getPosition().setSize(w, 24f);
        return f;
    }

    private void buildOverlayContents() {
        CustomPanelAPI panel = overlay;
        if (panel == null) return;
        curW = panelW();
        curH = panelH();
        final float innerW = curW - 2f * MARGIN;
        panel.getPosition().setSize(curW, curH);
        captureFields();
        panel.clearChildren();
        MultiplayerHelperClient.Snapshot snap = helper == null ? null : helper.snapshot();

        // Header: tactical HUD emblem + Orbitron title on the left, Player Profile beside it.
        // Wide windows keep the status strip in the header; narrower windows move it to the tab row.
        boolean statusInHeader = innerW >= 960f;
        float headerStatusW = 280f;
        float profileW;
        float titleW;
        if (statusInHeader) {
            profileW = Math.min(560f, innerW - 250f - headerStatusW - 24f);
            titleW = innerW - profileW - headerStatusW - 24f;
        } else {
            titleW = innerW >= 680f ? 250f : 236f;
            profileW = innerW - titleW - 10f;
        }
        CustomPanelAPI headerBanner = Global.getSettings().createCustom(titleW, 54f,
                new HeaderAccentPlugin());
        TooltipMakerAPI icon = headerBanner.createUIElement(52f, 52f, false);
        safeImage(icon, EMBLEM_SPRITE, 48f, 48f, 0f);
        headerBanner.addUIElement(icon).inTL(4f, 3f);

        TooltipMakerAPI head = headerBanner.createUIElement(titleW - 60f, 52f, false);
        head.setParaFont(Fonts.ORBITRON_20AABOLD);
        head.addPara("MULTIPLAYER", new Color(210, 248, 255), 3f);
        head.setParaFontDefault();
        head.addPara("Lobby Browser  -  v" + MultiplayerModPlugin.MOD_VERSION, new Color(110, 210, 232), 2f);
        headerBanner.addUIElement(head).inTL(60f, 2f);
        panel.addComponent(headerBanner).inTL(MARGIN, 10f);

        buildProfileSection(panel, MARGIN + titleW + (statusInHeader ? 12f : 10f), profileW);

        boolean compactTabs = !statusInHeader && innerW < 780f;
        float tabW = compactTabs ? 68f : 96f;
        float hostTabW = compactTabs ? 52f : 96f;
        float lanW = compactTabs ? 76f : 90f;
        float tabsW = tabW + 6f + hostTabW + 6f + lanW + 12f;
        TooltipMakerAPI tabs = panel.createUIElement(tabsW, 28f, false);
        tabs.setButtonFontDefault();
        ButtonAPI joinTab = styledButton(tabs, "Lobbies", BTN_TAB_JOIN, tabW, 26f, 0f, tab == TAB_JOIN, false);
        ButtonAPI hostTab = styledButton(tabs, "Host", BTN_TAB_HOST, hostTabW, 26f, 0f, tab == TAB_HOST, false);
        // Advanced is the subtle third tab: normal players never need it, since Join Game and Host Game set everything up.
        ButtonAPI lanTab = styledButton(tabs, "Advanced", BTN_TAB_LAN, lanW, 26f, 0f, tab == TAB_LAN, false);
        hostTab.getPosition().rightOfMid(joinTab, 6f);
        lanTab.getPosition().rightOfMid(hostTab, 6f);
        joinTab.setChecked(tab == TAB_JOIN);
        hostTab.setChecked(tab == TAB_HOST);
        lanTab.setChecked(tab == TAB_LAN);
        panel.addUIElement(tabs).inTL(MARGIN, 72f);

        if (statusInHeader) {
            TooltipMakerAPI strip = panel.createUIElement(headerStatusW, 56f, false);
            strip.setButtonFontDefault();
            helperLabel = strip.addPara(helperText(snap), helperColor(snap), 0f);
            strip.addPara("Local Network: Ready", Misc.getPositiveHighlightColor(), 3f);
            ButtonAPI refresh = styledButton(strip, "Refresh", BTN_REFRESH, 90f, 22f, 4f, false, false);
            refresh.getPosition().inTR(0f, 0f);
            panel.addUIElement(strip).inTL(curW - MARGIN - headerStatusW, 12f);
        } else {
            float helperW = 228f;
            float lanStatusW = 150f;
            float refreshW = 80f;
            float total = helperW + lanStatusW + refreshW;
            if (innerW - tabsW >= total) {
                float sx = curW - MARGIN - total;
                TooltipMakerAPI helper = panel.createUIElement(helperW, 24f, false);
                helperLabel = helper.addPara(helperText(snap), helperColor(snap), 3f);
                panel.addUIElement(helper).inTL(sx, 72f);
                TooltipMakerAPI lan = panel.createUIElement(lanStatusW, 24f, false);
                lan.addPara("Local Network: Ready", Misc.getPositiveHighlightColor(), 3f);
                panel.addUIElement(lan).inTL(sx + helperW, 72f);
                TooltipMakerAPI ref = panel.createUIElement(refreshW, 26f, false);
                ref.setButtonFontDefault();
                ButtonAPI refresh = styledButton(ref, "Refresh", BTN_REFRESH, refreshW, 24f, 0f, false, false);
                refresh.getPosition().inTR(0f, 0f);
                panel.addUIElement(ref).inTL(sx + helperW + lanStatusW, 72f);
            } else {
                // Very narrow windows: keep both status lines in the footer.
                String[] js = tab == TAB_JOIN ? joinStatusText(snap) : null;
                boolean downloading = snap != null && snap.status != null && "downloading_save".equals(snap.status.state);
                if (js == null && !(tab == TAB_JOIN && downloading)) {
                    float fw = Math.max(200f, innerW - Math.min(innerW, 290f) - 10f);
                    TooltipMakerAPI helper = panel.createUIElement(fw - 76f, 20f, false);
                    helperLabel = helper.addPara(helperText(snap), helperColor(snap), 0f);
                    panel.addUIElement(helper).inTL(MARGIN, curH - 42f);
                    TooltipMakerAPI lan = panel.createUIElement(fw - 76f, 20f, false);
                    lan.addPara("Local Network: Ready", Misc.getPositiveHighlightColor(), 0f);
                    panel.addUIElement(lan).inTL(MARGIN, curH - 22f);
                    TooltipMakerAPI ref = panel.createUIElement(72f, 26f, false);
                    ref.setButtonFontDefault();
                    ButtonAPI refresh = styledButton(ref, "Refresh", BTN_REFRESH, 72f, 24f, 0f, false, false);
                    refresh.getPosition().inTR(0f, 0f);
                    panel.addUIElement(ref).inTL(MARGIN + fw - 72f, curH - 36f);
                }
            }
        }

        TwoPaneBounds tp = computeTwoPaneBounds(curW, curH, MARGIN, BODY_TOP);
        String hostSt = snap == null || snap.status == null ? "" : snap.status.state;
        boolean isHostingNow = online(snap) && ("hosting".equals(hostSt) || !hostedRoomCode.isEmpty());

        if (tab == TAB_JOIN) {
            TooltipMakerAPI left = panel.createUIElement(tp.leftW, tp.paneH, true);
            left.setButtonFontDefault();
            TooltipMakerAPI right = panel.createUIElement(tp.rightW, tp.paneH, true);
            right.setButtonFontDefault();
            buildJoinTabTwoPane(left, right, tp.leftW, tp.rightW, snap);
            panel.addUIElement(left).inTL(tp.leftX, tp.leftY);
            panel.addUIElement(right).inTL(tp.rightX, tp.rightY);
        } else if (tab == TAB_HOST && !isHostingNow) {
            TooltipMakerAPI left = panel.createUIElement(tp.leftW, tp.paneH, true);
            left.setButtonFontDefault();
            TooltipMakerAPI right = panel.createUIElement(tp.rightW, tp.paneH, true);
            right.setButtonFontDefault();
            buildHostTabTwoPane(left, right, tp.leftW, tp.rightW, snap);
            panel.addUIElement(left).inTL(tp.leftX, tp.leftY);
            panel.addUIElement(right).inTL(tp.rightX, tp.rightY);
        } else {
            TooltipMakerAPI body = panel.createUIElement(innerW, curH - BODY_TOP - 44f, true);
            body.setButtonFontDefault();
            if (tab == TAB_HOST) buildHostTab(body, snap);
            else buildLanTab(body);
            panel.addUIElement(body).inTL(MARGIN, BODY_TOP);
        }

        float footBtnW = Math.min(innerW, 290f);
        TooltipMakerAPI foot = panel.createUIElement(footBtnW, 30f, false);
        foot.setButtonFontDefault();
        ButtonAPI closeBtn = styledButton(foot, "Close", BTN_CLOSE, 120f, 26f, 0f, false, false);
        closeBtn.getPosition().inTR(0f, 0f);
        boolean on = online(snap);
        boolean busy = snap != null && !snap.busyAction.isEmpty();
        if (tab == TAB_JOIN) {
            boolean pendingJoin = isPendingJoin(snap);
            boolean cancelling = snap != null && "cancel".equals(snap.busyAction);
            boolean connectedGame = isJoinedConnected(snap, joinedReady);
            ButtonAPI primary;
            if (pendingJoin) {
                primary = styledButton(foot, "Cancel", BTN_CANCEL_JOIN, 148f, 26f, 0f, false, false);
                primary.setEnabled(!cancelling);
                addHoverTooltip(foot, primary, "Stop trying to join this game and return to the lobby list.");
            } else if (connectedGame) {
                primary = styledButton(foot, "Leave", BTN_LEAVE, 148f, 26f, 0f, false, false);
                primary.setEnabled(!busy);
            } else {
                primary = styledButton(foot, "Join Game", BTN_JOIN, 148f, 26f, 0f, false, true);
                primary.setEnabled(on && !busy);
            }
            primary.getPosition().leftOfMid(closeBtn, 10f);
            String[] joinSt = joinStatusText(snap);
            String joinState = snap == null || snap.status == null ? "" : snap.status.state;
            boolean showBar = "downloading_save".equals(joinState) && snap != null && snap.status != null;
            float statusW = Math.max(160f, innerW - footBtnW - 10f);
            if (joinSt != null || showBar) {
                TooltipMakerAPI footStatus = panel.createUIElement(statusW, 40f, false);
                if (joinSt != null) {
                    Color stColor = "bad".equals(joinSt[1]) ? Misc.getNegativeHighlightColor()
                            : "good".equals(joinSt[1]) ? Misc.getPositiveHighlightColor() : Misc.getHighlightColor();
                    footStatus.addPara(joinSt[0], stColor, 0f);
                }
                if (showBar) {
                    float barW = Math.min(360f, statusW);
                    CustomPanelAPI bar = Global.getSettings().createCustom(barW, 8f,
                            new ProgressBarPlugin(downloadFraction(snap.status)));
                    footStatus.addCustom(bar, 2f).getPosition().setSize(barW, 8f);
                }
                panel.addUIElement(footStatus).inTL(MARGIN, curH - 42f);
            }
        } else if (tab == TAB_HOST) {
            ButtonAPI primary;
            if (isHostingNow) {
                primary = styledButton(foot, "Stop Hosting", BTN_HOST, 148f, 26f, 0f, false, false);
                primary.setEnabled(!busy);
            } else {
                primary = styledButton(foot, snap != null && "host".equals(snap.busyAction) ? "Starting..." : "Host Game",
                        BTN_HOST, 148f, 26f, 0f, false, true);
                primary.setEnabled(on && !busy);
            }
            primary.getPosition().leftOfMid(closeBtn, 10f);
        }
        panel.addUIElement(foot).inTL(MARGIN + innerW - footBtnW, curH - 38f);

        // M4.4: one-click Save Debug Bundle at the bottom-left, with its saved-path message beside it.
        TooltipMakerAPI dbg = panel.createUIElement(DEBUG_BUNDLE_BUTTON_W + 10f, 30f, false);
        dbg.setButtonFontDefault();
        ButtonAPI dbgBtn = styledButton(dbg, debugBundleBusy ? "Saving..." : "Save Debug Bundle", BTN_DEBUG_BUNDLE,
                DEBUG_BUNDLE_BUTTON_W, 26f, 0f, false, false);
        dbgBtn.setEnabled(!debugBundleBusy);
        addHoverTooltip(dbg, dbgBtn, "Save a zip file with the game and Multiplayer logs for a bug report. "
                + "Room passwords, private keys and your Starsector serial key are removed automatically.");
        panel.addUIElement(dbg).inTL(MARGIN, curH - 38f);
        String dbgNote = debugBundleNote;
        if (dbgNote != null && !dbgNote.isEmpty()) {
            float noteX = MARGIN + DEBUG_BUNDLE_BUTTON_W + 10f;
            float noteRight = MARGIN + innerW - footBtnW - 10f;
            if (tab == TAB_JOIN) {
                // Join status text sits at the bottom-left on the Lobbies tab; keep the note clear of it.
                noteRight = Math.min(noteRight, MARGIN + Math.max(160f, innerW - footBtnW - 10f) + innerW);
            }
            float noteW = noteRight - noteX;
            if (noteW >= 120f) {
                TooltipMakerAPI note = panel.createUIElement(noteW, 40f, false);
                note.addPara(dbgNote, debugBundleNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 0f);
                panel.addUIElement(note).inTL(noteX, curH - 40f);
            }
        }

        if (snap != null) {
            shownVersion = snap.version;
            shownChecked = snap.checked;
            shownOnline = snap.online;
        }
        center(panel, curW, curH);
    }

    private static boolean online(MultiplayerHelperClient.Snapshot s) {
        return s != null && s.checked && s.online;
    }

    private static boolean isPendingJoin(MultiplayerHelperClient.Snapshot snap) {
        if (snap == null) return false;
        if ("join".equals(snap.busyAction) || "cancel".equals(snap.busyAction)) return true;
        String st = snap.status == null ? "" : snap.status.state;
        return "joining".equals(st) || "downloading_save".equals(st);
    }

    private static boolean isJoinedConnected(MultiplayerHelperClient.Snapshot snap, boolean joinedReady) {
        if (isPendingJoin(snap)) return false;
        String st = snap == null || snap.status == null ? "" : snap.status.state;
        return joinedReady || "connected".equals(st);
    }


    /** Adds a vanilla Starsector icon if it can be loaded; never fails in tests or when art is missing. */
    private static void safeImage(TooltipMakerAPI t, String path, float w, float h, float pad) {
        if (t == null || path == null || path.isEmpty()) return;
        try {
            t.addImage(path, w, h, pad);
        } catch (Throwable ignored) {
            // missing art is fine
        }
    }

    /** Attaches a concise Starsector hover tooltip to a button or control (safe in headless/UI tests). */
    private static void addHoverTooltip(TooltipMakerAPI parent, com.fs.starfarer.api.ui.UIComponentAPI comp, final String text) {
        if (parent == null || comp == null || text == null || text.isEmpty()) return;
        try {
            parent.addTooltipTo(new com.fs.starfarer.api.ui.TooltipMakerAPI.TooltipCreator() {
                public boolean isTooltipExpandable(Object tooltipParam) { return false; }
                public float getTooltipWidth(Object tooltipParam) { return 280f; }
                public void createTooltip(TooltipMakerAPI tooltip, boolean expanded, Object tooltipParam) {
                    tooltip.addPara(text, 0f);
                }
            }, comp, TooltipMakerAPI.TooltipLocation.BELOW);
        } catch (Throwable ignored) {}
    }

    /** Vanilla Starsector cyan button per VANILLA_BUTTON_SPEC.md; active tabs use native highlight. */
    private static ButtonAPI styledButton(TooltipMakerAPI t, String text, Object id,
                                          float w, float h, float pad, boolean active, boolean primary) {
        return MpUiPrimitives.addVanillaButton(t, text, id, w, h, pad, active);
    }

    /** Native vanilla Starsector section heading. */
    private static void heading(TooltipMakerAPI t, String text, float pad) {
        try {
            t.addSectionHeading(text, Misc.getButtonTextColor(), HEAD_BG, Alignment.LMID, pad);
        } catch (Throwable e) {
            t.addPara(text, Misc.getHighlightColor(), pad);
        }
    }

    /** Native vanilla Starsector section heading (keeps signature for callers). */
    private static void headingWithIcon(TooltipMakerAPI t, String iconPath, String text, float pad, float rowW) {
        heading(t, text, pad);
    }

    /** Aligned Label | Value row inside a CustomPanelAPI so right-pane details line up cleanly. */
    private static void detailRow(TooltipMakerAPI t, String label, String value, Color valueColor) {
        detailRow(t, label, value, valueColor, 260f);
    }

    /** Pure helper: label column width in detailRow, wide enough that labels like "Shared Surveys" never wrap. */
    public static float detailRowLabelWidth(float rowW) {
        float w = Math.max(140f, rowW);
        return Math.min(132f, Math.max(118f, Math.round(w * 0.44f)));
    }

    /** Pure layout split for Join tab right pane: scrollable upper details/fleet picker + pinned Connect footer. */
    public static final class JoinRightSplit {
        public final float topH;
        public final float gap;
        public final float footerH;
        public JoinRightSplit(float topH, float gap, float footerH) {
            this.topH = topH;
            this.gap = gap;
            this.footerH = footerH;
        }
    }

    public static JoinRightSplit computeJoinRightSplit(float paneH) {
        float gap = 6f;
        float footerH = Math.min(176f, Math.max(158f, Math.round(paneH * 0.40f)));
        if (footerH > paneH - 110f) footerH = Math.max(144f, paneH - 110f);
        float topH = Math.max(100f, paneH - footerH - gap);
        return new JoinRightSplit(topH, gap, footerH);
    }

    private static void detailRow(TooltipMakerAPI t, String label, String value, Color valueColor, float rowW) {
        if (value == null || value.isEmpty()) return;
        float w = Math.max(140f, rowW);
        float labelW = detailRowLabelWidth(w);
        CustomPanelAPI row = Global.getSettings().createCustom(w, 18f, null);
        TooltipMakerAPI lc = row.createUIElement(labelW, 18f, false);
        lc.addPara(label, Misc.getHighlightColor(), 0f);
        row.addUIElement(lc).inTL(0f, 0f);
        TooltipMakerAPI vc = row.createUIElement(w - labelW - 4f, 18f, false);
        vc.addPara(value, valueColor == null ? Misc.getTextColor() : valueColor, 0f);
        row.addUIElement(vc).inTL(labelW + 4f, 0f);
        t.addCustom(row, 2f).getPosition().setSize(w, 18f);
    }

    /** Tactical cyan accent framing & bottom divider for the Multiplayer Lobby Browser header. */
    private static final class HeaderAccentPlugin extends BaseCustomUIPanelPlugin {
        private PositionAPI pos;
        @Override public void positionChanged(PositionAPI position) { this.pos = position; }
        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            MpUiPrimitives.drawHeaderPlate(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(), alphaMult);
        }
    }

    /** Draws a column header bar for a table inside a scrollable pane. */
    private static void addTableHeader(TooltipMakerAPI parent, float rowW, String[] headers, float[] widths, float pad) {
        CustomPanelAPI hdr = Global.getSettings().createCustom(rowW, 20f, new TableHeaderBgPlugin());
        float x = 4f;
        for (int i = 0; i < headers.length; i++) {
            float cw = widths[i];
            TooltipMakerAPI c = hdr.createUIElement(cw, 18f, false);
            c.addPara(headers[i], COL_HEAD_TEXT, 0f);
            hdr.addUIElement(c).inTL(x, 2f);
            x += cw;
        }
        parent.addCustom(hdr, pad).getPosition().setSize(rowW, 20f);
    }

    /** Draws one clickable, highlightable multi-column table row. */
    private void addTableRow(TooltipMakerAPI parent, float rowW, Object buttonId, boolean selected,
                             String[] cells, Color[] colors, float[] widths, float pad) {
        CustomPanelAPI row = Global.getSettings().createCustom(rowW, 24f, new RowActionPlugin());
        TooltipMakerAPI btnHost = row.createUIElement(rowW, 24f, false);
        ButtonAPI btn = btnHost.addAreaCheckbox("", buttonId,
                Misc.getButtonTextColor(), new Color(22, 62, 78, 160), Misc.getHighlightColor(),
                rowW, 24f, 0f);
        if (btn != null) btn.setChecked(selected);
        row.addUIElement(btnHost).inTL(0f, 0f);

        float x = 4f;
        for (int i = 0; i < cells.length; i++) {
            float cw = widths[i];
            TooltipMakerAPI c = row.createUIElement(cw, 20f, false);
            Color col = (colors != null && i < colors.length && colors[i] != null)
                    ? colors[i] : (selected ? BTN_ACTIVE_TEXT : ROW_ALT_TEXT);
            c.addPara(cells[i] == null ? "" : cells[i], col, 0f);
            row.addUIElement(c).inTL(x, 4f);
            x += cw;
        }
        parent.addCustom(row, pad).getPosition().setSize(rowW, 24f);
    }

    /** Short in-game cycle label for table cells, e.g. "c+206" or "--". */
    static String shortCycleText(long ts) {
        if (ts == Long.MIN_VALUE) return "--";
        try {
            java.util.GregorianCalendar cal = new java.util.GregorianCalendar();
            cal.setTimeInMillis(ts);
            return "c+" + cal.get(java.util.Calendar.YEAR);
        } catch (RuntimeException e) {
            return "--";
        }
    }

    /** Short lobby ping text for table cells, e.g. "18 ms" or "--". */
    static String lobbyPingText(MultiplayerHelperClient.Lobby l) {
        if (l == null || l.pingMs < 0) return "--";
        return l.pingMs + " ms";
    }

    static String lobbyDisplayName(MultiplayerHelperClient.Lobby l) {
        String name = l.roomName == null ? "" : l.roomName.trim();
        String host = l.hostName == null ? "" : l.hostName.trim();
        if (name.isEmpty() || "Multiplayer Game".equalsIgnoreCase(name)) {
            name = host.isEmpty() ? "Multiplayer Game" : host + "'s Game";
        }
        return name;
    }

    /** Short button text for rows, fitted to the button width (about 7.5 px per character plus padding). */
    static int charsFor(float buttonW) {
        return Math.max(10, (int) Math.floor((buttonW - 22f) / 7.5f));
    }

    /** Row summary for a public lobby, using ASCII separators only. */
    public static String lobbyRowLabel(MultiplayerHelperClient.Lobby l, float buttonW) {
        String host = l.hostName == null ? "" : l.hostName.trim();
        String mode = l.pvpEnabled ? "PvP" : "PvE";
        String tail = "  -  " + l.playerCount + "/" + Math.max(l.maxPlayers, l.playerCount) + "  [" + mode + "]" + (l.hasPassword ? "  [Password]" : "");
        String mid = host.isEmpty() ? "" : "  -  " + host;
        int budget = charsFor(buttonW) - tail.length();
        String name = lobbyDisplayName(l);
        if (mid.length() + name.length() <= budget) return name + mid + tail;
        if (name.length() + 3 <= budget && budget - name.length() >= 8) {
            return name + middleShorten(mid, budget - name.length()) + tail;
        }
        return middleShorten(name, Math.max(6, budget)) + tail;
    }

    /** "Dec 23, 1:05 PM" in this computer's local time. */
    public static String localTimeText(long epochMs) {
        if (epochMs <= 0L) return "";
        try {
            return new java.text.SimpleDateFormat("MMM d, h:mm a", java.util.Locale.US).format(new java.util.Date(epochMs));
        } catch (RuntimeException e) {
            return "";
        }
    }

    static long parseUtcSaveDate(String s) {
        if (s == null || s.trim().isEmpty()) return 0L;
        String v = s.trim();
        if (v.endsWith(" UTC")) v = v.substring(0, v.length() - 4).trim();
        String[] patterns = {"yyyy-MM-dd HH:mm:ss.SSS", "yyyy-MM-dd HH:mm:ss"};
        for (String p : patterns) {
            try {
                java.text.SimpleDateFormat f = new java.text.SimpleDateFormat(p, java.util.Locale.US);
                f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                f.setLenient(false);
                return f.parse(v).getTime();
            } catch (Exception ignored) {
                // try the next pattern
            }
        }
        return 0L;
    }

    /** When the save was last written, local time. */
    public static String savedAtText(MultiplayerHelperClient.Save s) {
        if (s == null) return "";
        long ms = parseUtcSaveDate(s.saveDateUtc);
        if (ms <= 0L) ms = s.lastModified;
        return localTimeText(ms);
    }

    /** In-game date, e.g. "March 6, c+206", using the game's own calendar (cycle 206 starts at timestamp 0). */
    public static String gameDateText(long ts) {
        if (ts == Long.MIN_VALUE) return "";
        try {
            java.util.GregorianCalendar cal = new java.util.GregorianCalendar();
            cal.setTimeInMillis(ts);
            String[] months = {"January", "February", "March", "April", "May", "June", "July",
                    "August", "September", "October", "November", "December"};
            int m = cal.get(java.util.Calendar.MONTH);
            return months[Math.max(0, Math.min(11, m))] + " " + cal.get(java.util.Calendar.DAY_OF_MONTH)
                    + ", c+" + cal.get(java.util.Calendar.YEAR);
        } catch (RuntimeException e) {
            return "";
        }
    }

    static String captainOf(MultiplayerHelperClient.Save s) {
        if (s == null) return "";
        if (s.characterName != null && !s.characterName.trim().isEmpty()) return s.characterName.trim();
        return saveDisplayName(s.name);
    }

    /** Save row summary, using ASCII separators only. */
    public static String saveRowLabel(MultiplayerHelperClient.Save s, float buttonW, String disambiguator) {
        String size = "  (" + sizeText(s.sizeBytes) + ")";
        String when = savedAtText(s);
        String tail = (when.isEmpty() ? "" : "  -  " + when) + size + (disambiguator == null ? "" : disambiguator);
        String name = captainOf(s);
        int budget = charsFor(buttonW) - tail.length();
        if (budget < 8) {
            tail = size;
            budget = charsFor(buttonW) - tail.length();
        }
        return middleShorten(name, Math.max(6, budget)) + tail;
    }

    /** Old signature kept for the simple save list. */
    public static String saveRowLabel(String folder, long sizeBytes) {
        String size = "  (" + sizeText(sizeBytes) + ")";
        return middleShorten(saveDisplayName(folder), Math.max(8, 38 - size.length())) + size;
    }

    /** 0.7.0: Two-pane lobby browser (left: 6-column Lobby table, right: scrollable details + fleet picker + Connect; Join Game is in the fixed bottom footer). */
    private void buildJoinTabTwoPane(TooltipMakerAPI left, TooltipMakerAPI right, float leftW, float rightW, MultiplayerHelperClient.Snapshot snap) {
        boolean on = online(snap);
        float rowW = leftW - 14f;
        headingWithIcon(left, "graphics/icons/intel/channels.png", "Public Games", 0f, rowW);
        styledButton(left, "Refresh List", BTN_REFRESH_LIST, Math.min(REFRESH_LIST_W, rowW), 22f, 5f, false, false);

        List<MultiplayerHelperClient.Lobby> lobbies = snap == null ? new ArrayList<MultiplayerHelperClient.Lobby>() : snap.lobbies;
        MultiplayerHelperClient.Lobby selected = null;
        String currentCode = clean(joinCode).trim();
        if (!on) {
            String note = snap == null || !snap.checked ? "Looking for Multiplayer Helper..." : OFFLINE_NOTE;
            left.addPara(note, snap == null || !snap.checked ? Misc.getGrayColor() : Misc.getNegativeHighlightColor(), 6f);
        } else if (lobbies.isEmpty()) {
            left.addPara("No public games right now. You can still join with a room code.", Misc.getGrayColor(), 6f);
        } else {
            // 6 aligned columns: Lobby | Host | Players | Mode | Access | Ping
            float c0 = Math.round(rowW * 0.25f);
            float c1 = Math.round(rowW * 0.21f);
            float c2 = Math.round(rowW * 0.15f);
            float c3 = Math.round(rowW * 0.11f);
            float c4 = Math.round(rowW * 0.14f);
            float c5 = Math.max(34f, rowW - 8f - c0 - c1 - c2 - c3 - c4);
            float[] cols = {c0, c1, c2, c3, c4, c5};
            addTableHeader(left, rowW, new String[] {"Lobby", "Host", "Players", "Mode", "Access", "Ping"}, cols, 5f);
            for (int i = 0; i < lobbies.size(); i++) {
                MultiplayerHelperClient.Lobby l = lobbies.get(i);
                boolean isSel = !l.roomCode.isEmpty() && l.roomCode.equals(currentCode);
                if (isSel) selected = l;
                String hname = (l.hostName == null || l.hostName.trim().isEmpty()) ? "Player" : l.hostName.trim();
                String players = l.playerCount + "/" + Math.max(l.maxPlayers, l.playerCount);
                String mode = l.pvpEnabled ? "PvP" : "PvE";
                String access = l.hasPassword ? "Pass" : "Open";
                String ping = lobbyPingText(l);
                String[] cells = {
                    shorten(lobbyDisplayName(l), Math.max(8, (int) (c0 / 7.2f))),
                    shorten(hname, Math.max(6, (int) (c1 / 7.2f))),
                    players,
                    mode,
                    access,
                    ping
                };
                Color[] colors = {
                    isSel ? BTN_ACTIVE_TEXT : ROW_ALT_TEXT,
                    isSel ? BTN_ACTIVE_TEXT : Misc.getTextColor(),
                    isSel ? BTN_ACTIVE_TEXT : ROW_ALT_TEXT,
                    l.pvpEnabled ? PVP_BADGE_COLOR : PVE_BADGE_COLOR,
                    l.hasPassword ? Misc.getHighlightColor() : Misc.getPositiveHighlightColor(),
                    Color.WHITE
                };
                addTableRow(left, rowW, LOBBY_PREFIX + i, isSel, cells, colors, cols, 3f);
            }
        }

        float fw = Math.max(140f, rightW - 16f);
        String st = snap == null || snap.status == null ? "" : snap.status.state;
        boolean connectedGame = isJoinedConnected(snap, joinedReady);

        if (!connectedGame) {
            headingWithIcon(right, "graphics/icons/intel/discovered_entity.png", "Selected Game", 0f, fw);
            if (selected != null) {
                detailRow(right, "Lobby", shorten(lobbyDisplayName(selected), 30), Misc.getTextColor(), fw);
                String hname = (selected.hostName == null || selected.hostName.trim().isEmpty()) ? "Player" : selected.hostName.trim();
                detailRow(right, "Host", shorten(hname, 26), Misc.getTextColor(), fw);
                detailRow(right, "Players", selected.playerCount + " / " + Math.max(2, selected.maxPlayers), Misc.getTextColor(), fw);
                detailRow(right, "Mode", selected.pvpEnabled ? "PvP (Challenges On)" : "PvE (No PvP)",
                        selected.pvpEnabled ? PVP_BADGE_COLOR : PVE_BADGE_COLOR, fw);
                detailRow(right, "Access", selected.hasPassword ? "Password Protected" : "Open",
                        selected.hasPassword ? Misc.getHighlightColor() : Misc.getPositiveHighlightColor(), fw);
                detailRow(right, "Shared Radar", selected.sharedRadar ? "On" : "Off",
                        selected.sharedRadar ? Misc.getPositiveHighlightColor() : Misc.getGrayColor(), fw);
                detailRow(right, "Shared Surveys", selected.sharedSurveys ? "On" : "Off",
                        selected.sharedSurveys ? Misc.getPositiveHighlightColor() : Misc.getGrayColor(), fw);
                detailRow(right, "Loot Split", selected.lootSplit ? "Shared" : "Finder's Keepers",
                        selected.lootSplit ? Misc.getPositiveHighlightColor() : Misc.getGrayColor(), fw);
            } else {
                right.addPara("Pick a game on the left, or enter a Room Code below.", Misc.getGrayColor(), 4f);
            }

            // Two-step Join Mode picker: step 1 picks the Join Mode, step 2 shows only that mode's sub-options.
            boolean rideMode = com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equals(joinFleetChoice);
            headingWithIcon(right, "graphics/icons/intel/log_ships.png", "Join Mode", 6f, fw);
            float modeW = (float) Math.floor((fw - 6f) / 2f);
            CustomPanelAPI modeRow = Global.getSettings().createCustom(fw, 24f, new RowActionPlugin());
            TooltipMakerAPI mb = modeRow.createUIElement(fw, 24f, false);
            ButtonAPI bOwn = styledButton(mb, "Own Fleet", BTN_JOIN_MODE_OWN, modeW, 22f, 0f, !rideMode, false);
            ButtonAPI bRide = styledButton(mb, "Ride in Host's Fleet", BTN_JOIN_MODE_RIDE, fw - 6f - modeW, 22f, 0f, rideMode, false);
            addHoverTooltip(mb, bOwn, OWN_FLEET_SUMMARY);
            addHoverTooltip(mb, bRide, RIDE_FLEET_SUMMARY);
            bRide.getPosition().rightOfMid(bOwn, 6f);
            modeRow.addUIElement(mb).inTL(0f, 0f);
            right.addCustom(modeRow, 4f).getPosition().setSize(fw, 24f);
            right.addPara("Own Fleet: " + OWN_FLEET_SUMMARY, rideMode ? Misc.getGrayColor() : Misc.getHighlightColor(), 3f);
            right.addPara("Ride in Host's Fleet: " + RIDE_FLEET_SUMMARY, rideMode ? Misc.getHighlightColor() : Misc.getGrayColor(), 1f);

            if (!rideMode) {
                right.addPara("Starting Fleet", Misc.getHighlightColor(), 5f);
                float btnW = (float) Math.floor((fw - 12f) / 3f);
                CustomPanelAPI fleetRow = Global.getSettings().createCustom(fw, 24f, new RowActionPlugin());
                TooltipMakerAPI fb = fleetRow.createUIElement(fw, 24f, false);
                ButtonAPI bFresh = styledButton(fb, "Fresh", BTN_FLEET_FRESH, btnW, 22f, 0f, "fresh".equals(joinFleetChoice), false);
                ButtonAPI bImport = styledButton(fb, "Import", BTN_FLEET_IMPORT, btnW, 22f, 0f, "import".equals(joinFleetChoice), false);
                ButtonAPI bClone = styledButton(fb, "Clone", BTN_FLEET_CLONE, btnW, 22f, 0f, "clone".equals(joinFleetChoice), false);
                addHoverTooltip(fb, bFresh, "Start fresh with a " + StarterShipCatalog.defaultStarterDisplayName() + ", starter supplies, fuel, and credits.");
                addHoverTooltip(fb, bImport, "Bring your own fleet, crew, and cargo from one of your local saves.");
                addHoverTooltip(fb, bClone, "Start with a copy of the Host's current fleet.");
                bImport.getPosition().rightOfMid(bFresh, 6f);
                bClone.getPosition().rightOfMid(bImport, 6f);
                fleetRow.addUIElement(fb).inTL(0f, 0f);
                right.addCustom(fleetRow, 3f).getPosition().setSize(fw, 24f);

                if ("fresh".equals(joinFleetChoice)) {
                    right.addPara("Start with a small new fleet (" + StarterShipCatalog.defaultStarterDisplayName() + ", supplies, fuel, credits).", Misc.getGrayColor(), 2f);
                } else if ("import".equals(joinFleetChoice)) {
                    List<MultiplayerHelperClient.Save> localSaves = selectableSaves(snap);
                    if (localSaves.isEmpty()) {
                        right.addPara("No local saves found to import.", Misc.getNegativeHighlightColor(), 2f);
                    } else {
                        MultiplayerHelperClient.Save chosen = findSaveByName(localSaves, joinImportSave);
                        if (chosen == null) {
                            chosen = localSaves.get(0);
                            joinImportSave = chosen.name;
                        }
                        String saveLabel = "Import Save: " + shorten(captainOf(chosen), 20)
                                + (localSaves.size() > 1 ? "  (" + (localSaves.indexOf(chosen) + 1) + "/" + localSaves.size() + ")" : "");
                        styledButton(right, saveLabel, BTN_FLEET_IMPORT_CYCLE, fw, 22f, 3f, false, false);
                    }
                } else {
                    right.addPara("Keep a copy of the Host's starting fleet.", Color.WHITE, 2f);
                }
            } else {
                right.addPara("Your Ship", Misc.getHighlightColor(), 5f);
                right.addPara("Pilot one ship inside the Host's fleet with no separate fleet upkeep.", Misc.getPositiveHighlightColor(), 2f);
                String shipLabel = "Rider Ship: " + com.makethefuture.multiplayer.net.RiderProtocol.shipPreferenceLabel(joinRiderShipPref);
                ButtonAPI bShip = styledButton(right, shipLabel, BTN_FLEET_RIDER_SHIP_CYCLE, fw, 22f, 3f, false, false);
                addHoverTooltip(right, bShip, "Choose which ship class you prefer to pilot inside the Host's fleet. Auto picks the smallest available non-flagship.");
            }
        }

        headingWithIcon(right, "graphics/icons/intel/comms.png", "Connect", 6f, fw);
        right.addPara("Room Code", Misc.getHighlightColor(), 3f);
        joinCodeField = addField(right, joinCode, 1024, Math.min(220f, fw));

        right.addPara("Password (Optional)", Misc.getHighlightColor(), 3f);
        joinPasswordField = addField(right, joinPassword, MultiplayerConfig.MAX_PASSWORD_CHARS, Math.min(220f, fw));

        if (connectedGame) {
            addConnectionDetails(right);
        }


    }

    /** 0.7.0: Two-pane host setup (left: 4-column Saves table, right: Selected Save + aligned Host Settings with PvE/PvP toggle). */
    /** 1.1.0: default the Host tab to the newest save; New Game only when there are no saves. */
    public static String defaultHostSave(List<MultiplayerHelperClient.Save> saves) {
        String newest = HostNewGameFlow.newestSaveName(saves);
        return newest.isEmpty() ? NEW_GAME : newest;
    }

    private void applyHostSaveDefault(MultiplayerHelperClient.Snapshot snap) {
        if (hostSaveChosenByUser || snap == null || !snap.checked) return;
        List<MultiplayerHelperClient.Save> saves = selectableSaves(snap);
        if (!hostSaveDefaultApplied || (NEW_GAME.equals(selectedSave) && !saves.isEmpty())) {
            selectedSave = defaultHostSave(saves);
            hostSaveDefaultApplied = true;
        }
    }

    private void buildHostTabTwoPane(TooltipMakerAPI left, TooltipMakerAPI right, float leftW, float rightW, MultiplayerHelperClient.Snapshot snap) {
        applyHostSaveDefault(snap);
        boolean on = online(snap);
        float rowW = leftW - 14f;
        headingWithIcon(left, "graphics/icons/intel/fleet_log.png", "Choose a Save to Share", 0f, rowW);
        if (!on) {
            String note = snap == null || !snap.checked ? "Looking for Multiplayer Helper..." : OFFLINE_HOST_NOTE;
            left.addPara(note, snap == null || !snap.checked ? Misc.getGrayColor() : Misc.getNegativeHighlightColor(), 4f);
        }
        styledButton(left, "New Game (start from main menu)", SAVE_PREFIX + NEW_GAME, rowW, 24f, 5f,
                NEW_GAME.equals(selectedSave), false);

        MultiplayerHelperClient.Save chosenSave = null;
        if (on && snap != null) {
            List<MultiplayerHelperClient.Save> saves = selectableSaves(snap);
            if (!saves.isEmpty()) {
                // 4 aligned columns: Captain | Ships | Cycle | Saved
                float c0 = Math.round(rowW * 0.34f);
                float c1 = Math.round(rowW * 0.14f);
                float c2 = Math.round(rowW * 0.19f);
                float c3 = Math.max(70f, rowW - 8f - c0 - c1 - c2);
                float[] cols = {c0, c1, c2, c3};
                addTableHeader(left, rowW, new String[] {"Captain", "Ships", "Cycle", "Saved"}, cols, 5f);
                for (int i = 0; i < saves.size(); i++) {
                    MultiplayerHelperClient.Save sv = saves.get(i);
                    boolean isSel = sv.name.equals(selectedSave);
                    if (isSel) chosenSave = sv;
                    String ships = sv.shipCount > 0 ? Integer.toString(sv.shipCount) : "--";
                    String cycle = shortCycleText(sv.gameDateTimestamp);
                    String when = savedAtText(sv);
                    if (when.isEmpty()) when = sizeText(sv.sizeBytes);
                    String[] cells = {
                        shorten(captainOf(sv), Math.max(8, (int) (c0 / 7.2f))),
                        ships,
                        cycle,
                        shorten(when, Math.max(10, (int) (c3 / 7.0f)))
                    };
                    Color[] colors = {
                        isSel ? BTN_ACTIVE_TEXT : ROW_ALT_TEXT,
                        isSel ? BTN_ACTIVE_TEXT : Misc.getHighlightColor(),
                        isSel ? BTN_ACTIVE_TEXT : Misc.getTextColor(),
                        isSel ? BTN_ACTIVE_TEXT : Color.WHITE
                    };
                    addTableRow(left, rowW, SAVE_PREFIX + sv.name, isSel, cells, colors, cols, 3f);
                }
            }
        }

        float fw = Math.max(140f, rightW - 16f);
        headingWithIcon(right, "graphics/icons/intel/important.png", "Selected Save", 0f, fw);
        if (chosenSave != null) {
            String portrait = chosenSave.portrait == null ? "" : chosenSave.portrait.trim();
            if (!portrait.isEmpty() && portrait.startsWith("graphics/") && !portrait.contains("..")) {
                safeImage(right, portrait, 48f, 48f, 4f);
            }
            detailRow(right, "Captain", shorten(captainOf(chosenSave), 28), Misc.getTextColor(), fw);
            if (chosenSave.shipCount > 0) detailRow(right, "Ships", Integer.toString(chosenSave.shipCount), Misc.getHighlightColor(), fw);
            detailRow(right, "In-Game Date", gameDateText(chosenSave.gameDateTimestamp), Misc.getTextColor(), fw);
            detailRow(right, "Last Saved", savedAtText(chosenSave), Misc.getTextColor(), fw);
            detailRow(right, "Size", sizeText(chosenSave.sizeBytes), Misc.getTextColor(), fw);
        } else {
            right.addPara("New Game (start from main menu)", Misc.getTextColor(), 4f);
        }

        headingWithIcon(right, "graphics/icons/intel/events.png", "Host Settings", 10f, fw);
        right.addPara("Room Name", Misc.getHighlightColor(), 6f);
        roomNameField = addField(right, roomName, 40, fw);

        float wVis = Math.round(fw * 0.44f);
        float wPvp = Math.round(fw * 0.28f);
        float wMax = Math.max(54f, fw - wVis - wPvp - 12f);
        CustomPanelAPI toggles = Global.getSettings().createCustom(fw, 22f, new RowActionPlugin());
        TooltipMakerAPI tb = toggles.createUIElement(fw, 22f, false);
        ButtonAPI vis = styledButton(tb, "Visibility: " + (hostPublic ? "Public" : "Private"), BTN_VISIBILITY,
                wVis, 22f, 0f, hostPublic, false);
        ButtonAPI pvp = styledButton(tb, "Mode: " + (hostPvp ? "PvP" : "PvE"), BTN_PVP_MODE,
                wPvp, 22f, 0f, hostPvp, false);
        ButtonAPI maxBtn = styledButton(tb, "Max: " + hostMaxPlayers, BTN_MAX_PLAYERS,
                wMax, 22f, 0f, false, false);
        addHoverTooltip(tb, vis, "Public games appear in the Lobbies list. Private games can only be joined with your Room Code.");
        addHoverTooltip(tb, pvp, "PvP allows players to challenge each other to live fleet battles. PvE is cooperative only.");
        addHoverTooltip(tb, maxBtn, "Maximum number of players allowed in this session (2 to 8). Sessions above 4 players are experimental and untested.");
        pvp.getPosition().rightOfMid(vis, 6f);
        maxBtn.getPosition().rightOfMid(pvp, 6f);
        toggles.addUIElement(tb).inTL(0f, 0f);
        right.addCustom(toggles, 6f).getPosition().setSize(fw, 22f);
        if (hostMaxPlayers > 4) {
            right.addPara("Sessions above 4 players are experimental and untested.", Misc.getHighlightColor(), 4f);
        }

        boolean hostRadar = MultiplayerConfig.get().hostSharedRadar;
        boolean hostSurveys = MultiplayerConfig.get().hostSharedSurveys;
        boolean hostLoot = MultiplayerConfig.get().hostLootSplit;
        float halfW = Math.max(120f, (float) Math.floor((fw - 6f) * 0.5f));
        CustomPanelAPI qolRow1 = Global.getSettings().createCustom(fw, 22f, new RowActionPlugin());
        TooltipMakerAPI q1 = qolRow1.createUIElement(fw, 22f, false);
        ButtonAPI radar = q1.addCheckbox(halfW, 22f, hostSharedRadarLabel(hostRadar), BTN_HOST_SHARED_RADAR,
                ButtonAPI.UICheckboxSize.SMALL, 0f);
        if (radar != null) radar.setChecked(hostRadar);
        addHoverTooltip(q1, radar, "Share sensor contacts and fleet detections across all players in the same star system.");
        ButtonAPI surv = q1.addCheckbox(Math.max(120f, fw - halfW - 6f), 22f, hostSharedSurveysLabel(hostSurveys),
                BTN_HOST_SHARED_SURVEYS, ButtonAPI.UICheckboxSize.SMALL, 0f);
        if (surv != null) surv.setChecked(hostSurveys);
        addHoverTooltip(q1, surv, "Share discovered planets and survey data automatically with everyone in the session.");
        if (surv != null && radar != null) surv.getPosition().rightOfMid(radar, 6f);
        qolRow1.addUIElement(q1).inTL(0f, 0f);
        right.addCustom(qolRow1, 5f).getPosition().setSize(fw, 22f);

        ButtonAPI loot = right.addCheckbox(fw, 22f, hostLootSplitLabel(hostLoot), BTN_HOST_LOOT_SPLIT,
                ButtonAPI.UICheckboxSize.SMALL, 5f);
        if (loot != null) loot.setChecked(hostLoot);
        addHoverTooltip(right, loot, "Shared splits post-battle salvage evenly among players in the fight. Finder's Keepers lets each player keep what they collect.");

        right.addPara("Room Password (Optional)", Misc.getHighlightColor(), 6f);
        hostPasswordField = addField(right, hostPassword, MultiplayerConfig.MAX_PASSWORD_CHARS, fw);

        // Primary Host Game button is anchored in the fixed bottom footer next to Close.

        String[] status = hostStatusText(snap, false);
        if (status != null) {
            right.addPara(status[0], "bad".equals(status[1]) ? Misc.getNegativeHighlightColor()
                    : "good".equals(status[1]) ? Misc.getPositiveHighlightColor() : Misc.getHighlightColor(), 5f);
        }
    }

    private static List<MultiplayerHelperClient.Save> selectableSaves(MultiplayerHelperClient.Snapshot snap) {
        List<MultiplayerHelperClient.Save> out = new ArrayList<MultiplayerHelperClient.Save>();
        if (snap == null || snap.saves == null) return out;
        for (MultiplayerHelperClient.Save sv : snap.saves) {
            if (isSelectableSave(sv)) out.add(sv);
        }
        return out;
    }

    static final String MISSING_SAVE_NOTE = "That save is no longer on this computer. Choose another save.";

    /** True when the named save folder is still listed by the Multiplayer Helper (fresh read). */
    private boolean saveExistsNow(String saveName) {
        String n = clean(saveName).trim();
        if (n.isEmpty()) return false;
        if (helper == null) return true; // cannot check; DirectSaveLoader still fails cleanly on a missing save
        boolean[] fresh = new boolean[1];
        List<MultiplayerHelperClient.Save> live = helper.refreshSavesNow(fresh);
        if (!fresh[0]) return true; // helper did not answer; do not block a save that may well exist
        return findSaveByName(selectableSaveList(live), n) != null;
    }

    /** Pure: true when the Host's selected save is New Game or still present in the given save list. */
    public static boolean hostSelectionAvailable(List<MultiplayerHelperClient.Save> saves, String selected) {
        if (selected == null || selected.trim().isEmpty() || NEW_GAME.equals(selected)) return true;
        if (saves == null) return false;
        for (MultiplayerHelperClient.Save sv : saves) {
            if (sv != null && selected.equals(sv.name) && isSelectableSave(sv)) return true;
        }
        return false;
    }

    private static List<MultiplayerHelperClient.Save> selectableSaveList(List<MultiplayerHelperClient.Save> saves) {
        List<MultiplayerHelperClient.Save> out = new ArrayList<MultiplayerHelperClient.Save>();
        if (saves == null) return out;
        for (MultiplayerHelperClient.Save sv : saves) {
            if (isSelectableSave(sv)) out.add(sv);
        }
        return out;
    }

    private static MultiplayerHelperClient.Save findSaveByName(List<MultiplayerHelperClient.Save> saves, String name) {
        if (saves == null || name == null || name.isEmpty()) return null;
        for (MultiplayerHelperClient.Save s : saves) {
            if (name.equals(s.name)) return s;
        }
        return null;
    }


    /** 0.5.0: full connection readout while linked, e.g. "Direct (12 ms) - Up 4 KB/s - Down 3 KB/s". */
    private void addConnectionDetails(TooltipMakerAPI t) {
        MultiplayerSession session = MultiplayerSession.get();
        if (!session.isLinked()) return;
        com.makethefuture.multiplayer.net.ConnectionQuality q = session.getQuality();
        java.awt.Color c = q.level() == com.makethefuture.multiplayer.net.ConnectionQuality.Level.SLOW ? Misc.getNegativeHighlightColor()
                : q.level() == com.makethefuture.multiplayer.net.ConnectionQuality.Level.RELAY ? Misc.getHighlightColor()
                : Misc.getPositiveHighlightColor();
        t.addPara("Connection: " + q.detailText(), c, 8f);
    }

    /** Copies the room code to the system clipboard (AWT first, Multiplayer Helper backup). */
    private void copyRoomCode() {
        MultiplayerHelperClient.Snapshot snap = helper == null ? null : helper.snapshot();
        String code = !hostedRoomCode.isEmpty() ? hostedRoomCode
                : snap == null || snap.status == null ? "" : snap.status.roomCode;
        code = displayRoomCode(code);
        if (code.isEmpty()) return;
        copyNote = "";
        copyNoteError = false;
        try {
            java.awt.datatransfer.StringSelection sel = new java.awt.datatransfer.StringSelection(code);
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(sel, null);
            copyNote = "Copied!";
            copyNoteError = false;
            buildOverlayContents();
            return;
        } catch (Throwable ignored) {
            // Headless or sandboxed clipboard: ask Multiplayer Helper to copy it instead.
        }
        MultiplayerHelperClient.copyToClipboard(code, new MultiplayerHelperClient.CopyCallback() {
            public void done(boolean ok) {
                copyOk = ok;
                copySerial++;
            }
        });
    }

    /** Lobby row text for a standard-width list. */
    public static String lobbyRowLabel(MultiplayerHelperClient.Lobby l) {
        return lobbyRowLabel(l, 456f);
    }

    /** Shortens in the middle, keeping the start and the distinguishing end: "PheonixTest_...97139_1". */
    public static String middleShorten(String s, int max) {
        if (s == null) return "";
        s = s.replace('[', '(').replace(']', ')');
        if (s.length() <= max) return s;
        if (max <= 3) return s.substring(0, Math.max(0, max));
        int keep = max - 3;
        int headLen = (keep + 1) / 2;
        int tailLen = keep - headLen;
        return s.substring(0, headLen) + "..." + (tailLen > 0 ? s.substring(s.length() - tailLen) : "");
    }

    /** Save folder name for display without the leading "save_". */
    public static String saveDisplayName(String folder) {
        if (folder == null) return "";
        String n = folder.trim();
        if (n.regionMatches(true, 0, "save_", 0, 5)) n = n.substring(5);
        return n.isEmpty() ? folder : n;
    }

    /** {text, "good" | "bad" | "info"} or null. */
    private String[] joinStatusText(MultiplayerHelperClient.Snapshot snap) {
        if (!joinNote.isEmpty()) return new String[] {joinNote, joinNoteError ? "bad" : "info"};
        if (snap == null || !online(snap)) return null;
        if ("cancel".equals(snap.busyAction)) {
            return new String[] {"Cancelling...", "info"};
        }
        if ("join".equals(snap.busyAction)) {
            String st = snap.status == null ? "" : snap.status.state;
            if ("downloading_save".equals(st)) return new String[] {copyProgress(snap.status), "info"};
            return new String[] {"Connecting to host...", "info"};
        }
        if (joinedReady) return new String[] {SAVE_READY, "good"};
        if (snap.status != null && "mod_mismatch".equals(snap.status.state)) {
            maybeShowPreJoinModMismatch(snap.status);
            String msg = (snap.status.message != null && !snap.status.message.isEmpty())
                    ? snap.status.message
                    : "Your mods do not match the host's mods. Match your enabled mods and try again.";
            return new String[] {msg, "bad"};
        }
        if (snap.status != null && "error".equals(snap.status.state) && !snap.status.message.isEmpty()
                && "join".equals(snap.lastAction)) {
            return new String[] {snap.status.message, "bad"};
        }
        return null;
    }

    public static String copyProgress(MultiplayerHelperClient.Status s) {
        if (s != null && s.totalBytes > 0) {
            int pct = (int) Math.min(100L, Math.max(0L, s.bytesTransferred * 100L / s.totalBytes));
            return "Downloading save from host... " + pct + "% ("
                    + formatMegabytes(s.bytesTransferred) + " / " + formatMegabytes(s.totalBytes) + " MB)";
        }
        return "Downloading save from host...";
    }

    public static String formatMegabytes(long bytes) {
        long clamped = Math.max(0L, bytes);
        long tenths = (clamped * 10L + (512L * 1024L)) / (1024L * 1024L);
        return (tenths / 10L) + "." + (tenths % 10L);
    }

    public static float downloadFraction(MultiplayerHelperClient.Status s) {
        if (s == null || s.totalBytes <= 0L) return 0f;
        return Math.max(0f, Math.min(1f, (float) s.bytesTransferred / (float) s.totalBytes));
    }

    private void buildHostTab(TooltipMakerAPI t, MultiplayerHelperClient.Snapshot snap) {
        boolean on = online(snap);
        String st = snap == null || snap.status == null ? "" : snap.status.state;
        boolean hosting = on && ("hosting".equals(st) || !hostedRoomCode.isEmpty());

        if (hosting) {
            // While hosting, the room is ready: show only the room code to share and what to do next.
            buildHostingView(t, snap);
            return;
        }

        t.addPara("Choose a Save to Share", Misc.getHighlightColor(), 0f);
        if (!on) {
            String note = snap == null || !snap.checked ? "Looking for Multiplayer Helper..." : OFFLINE_HOST_NOTE;
            t.addPara(note, snap == null || !snap.checked ? Misc.getGrayColor() : Misc.getNegativeHighlightColor(), 4f);
        }
        ButtonAPI newGame = t.addButton("New Game (start from main menu)", SAVE_PREFIX + NEW_GAME, INNER_W - 10f, 22f, 4f);
        newGame.setChecked(NEW_GAME.equals(selectedSave));
        ButtonAPI pagerLeft = null;
        List<MultiplayerHelperClient.Save> saves = new ArrayList<MultiplayerHelperClient.Save>();
        if (on && snap != null) {
            // Only real save folders (valid == true); skips Starsector's internal "common" folder etc.
            for (MultiplayerHelperClient.Save s : snap.saves) if (isSelectableSave(s)) saves.add(s);
        }
        int pages = Math.max(1, (saves.size() + SAVE_ROWS - 1) / SAVE_ROWS);
        if (savePage >= pages) savePage = pages - 1;
        if (savePage < 0) savePage = 0;
        int from = savePage * SAVE_ROWS;
        int to = Math.min(saves.size(), from + SAVE_ROWS);
        for (int i = from; i < to; i++) {
            MultiplayerHelperClient.Save s = saves.get(i);
            ButtonAPI row = t.addButton(saveRowLabel(s.name, s.sizeBytes), SAVE_PREFIX + s.name,
                    INNER_W - 10f, 22f, 3f);
            row.setChecked(s.name.equals(selectedSave));
        }
        if (pages > 1) {
            ButtonAPI prev = t.addButton("Previous", BTN_SAVE_PREV, 100f, 20f, 4f);
            ButtonAPI next = t.addButton("Next", BTN_SAVE_NEXT, 100f, 20f, 4f);
            next.getPosition().rightOfMid(prev, 8f);
            pagerLeft = prev;
            prev.setEnabled(savePage > 0);
            next.setEnabled(savePage < pages - 1);
        }

        LabelAPI roomNameLabel = t.addPara("Room Name", Misc.getHighlightColor(), 8f);
        // "Next" is the last added component, so continue below the left-hand "Previous" button instead.
        if (pagerLeft != null) roomNameLabel.getPosition().belowLeft(pagerLeft, 8f);
        roomNameField = addField(t, roomName, 40, 300f);

        ButtonAPI vis = t.addCheckbox(200f, 24f, "Public Lobby (listed in Lobbies)", BTN_VISIBILITY,
                ButtonAPI.UICheckboxSize.SMALL, 8f);
        if (vis != null) vis.setChecked(hostPublic);

        t.addPara("Room Password (Optional)", Misc.getHighlightColor(), 6f);
        hostPasswordField = addField(t, hostPassword, MultiplayerConfig.MAX_PASSWORD_CHARS, 240f);

        boolean busy = snap != null && !snap.busyAction.isEmpty();
        ButtonAPI host = t.addButton(snap != null && "host".equals(snap.busyAction) ? "Starting..." : "Host Game",
                BTN_HOST, 160f, 26f, 8f);
        host.setEnabled(on && !busy);

        String[] status = hostStatusText(snap, hosting);
        if (status != null) {
            t.addPara(status[0], "bad".equals(status[1]) ? Misc.getNegativeHighlightColor()
                    : "good".equals(status[1]) ? Misc.getPositiveHighlightColor() : Misc.getHighlightColor(), 6f);
        }
    }

    public static String hostSharedRadarLabel(boolean on) {
        return "Shared Radar: " + (on ? "On" : "Off");
    }

    public static String hostSharedSurveysLabel(boolean on) {
        return "Shared Surveys: " + (on ? "On" : "Off");
    }

    public static String hostLootSplitLabel(boolean shared) {
        return "Loot Split: " + (shared ? "Shared" : "Finder's Keepers");
    }

    /** Host Game tab once the room is open: room code in a selectable box, the next step, and Stop Hosting. */
    private void buildHostingView(TooltipMakerAPI t, MultiplayerHelperClient.Snapshot snap) {
        boolean busy = snap != null && !snap.busyAction.isEmpty();
        String code = !hostedRoomCode.isEmpty() ? hostedRoomCode
                : snap == null || snap.status == null ? "" : snap.status.roomCode;
        code = displayRoomCode(code);
        if (!code.isEmpty()) {
            t.addPara("Room Code (share this with your friend):", Misc.getHighlightColor(), 0f);
            // A text field so the player can select the code and copy it with Ctrl+C. Edits are never read back.
            CustomPanelAPI codeRow = Global.getSettings().createCustom(300f, 26f, new RowActionPlugin());
            TooltipMakerAPI cr = codeRow.createUIElement(300f, 26f, false);
            roomCodeField = addField(cr, code, 32, 160f);
            roomCodeField.setMidAlignment();
            roomCodeField.setColor(Misc.getPositiveHighlightColor());
            ButtonAPI copyBtn = styledButton(cr, "Copy Code", BTN_COPY_CODE, 120f, 24f, 0f, false, false);
            copyBtn.getPosition().rightOfMid(roomCodeField, 8f);
            codeRow.addUIElement(cr).inTL(0f, 0f);
            t.addCustom(codeRow, 4f).getPosition().setSize(300f, 26f);
            if (!copyNote.isEmpty()) {
                t.addPara(copyNote, copyNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 4f);
            }
            t.addPara(ROOM_READY, Misc.getPositiveHighlightColor(), 8f);
            addConnectionDetails(t);
        }
        boolean hostRadarNow = MultiplayerConfig.get().hostSharedRadar;
        boolean hostSurveysNow = MultiplayerConfig.get().hostSharedSurveys;
        boolean hostLootNow = MultiplayerConfig.get().hostLootSplit;
        ButtonAPI radarNow = t.addCheckbox(220f, 24f, hostSharedRadarLabel(hostRadarNow), BTN_HOST_SHARED_RADAR,
                ButtonAPI.UICheckboxSize.SMALL, 8f);
        if (radarNow != null) radarNow.setChecked(hostRadarNow);
        ButtonAPI survNow = t.addCheckbox(220f, 24f, hostSharedSurveysLabel(hostSurveysNow), BTN_HOST_SHARED_SURVEYS,
                ButtonAPI.UICheckboxSize.SMALL, 6f);
        if (survNow != null) survNow.setChecked(hostSurveysNow);
        ButtonAPI lootNow = t.addCheckbox(240f, 24f, hostLootSplitLabel(hostLootNow), BTN_HOST_LOOT_SPLIT,
                ButtonAPI.UICheckboxSize.SMALL, 6f);
        if (lootNow != null) lootNow.setChecked(hostLootNow);
        if (MultiplayerSession.get().isLinked()) {
            CustomPanelAPI pingRow = Global.getSettings().createCustom(360f, 26f, new RowActionPlugin());
            TooltipMakerAPI pr = pingRow.createUIElement(360f, 26f, false);
            ButtonAPI pingBtn = styledButton(pr, "Ping Location", BTN_PING_WAYPOINT, 160f, 24f, 0f, false, false);
            ButtonAPI sosBtn = styledButton(pr, "Send Distress Ping", BTN_PING_DISTRESS, 180f, 24f, 0f, false, false);
            sosBtn.getPosition().rightOfMid(pingBtn, 8f);
            pingRow.addUIElement(pr).inTL(0f, 0f);
            t.addCustom(pingRow, 8f).getPosition().setSize(360f, 26f);
        }
        String[] status = hostStatusText(snap, true);
        if (status != null) {
            t.addPara(status[0], "bad".equals(status[1]) ? Misc.getNegativeHighlightColor()
                    : "good".equals(status[1]) ? Misc.getPositiveHighlightColor() : Misc.getHighlightColor(), 6f);
        }
        // Stop Hosting button is anchored in the fixed bottom footer next to Close.
    }

    private String[] hostStatusText(MultiplayerHelperClient.Snapshot snap, boolean hosting) {
        if (!hostNote.isEmpty()) return new String[] {hostNote, hostNoteError ? "bad" : "info"};
        if (hosting && snap != null && snap.status != null) {
            int guests = snap.status.peerCount;
            if (guests <= 0) return new String[] {"Waiting for a guest to join", "info"};
            return new String[] {guests == 1 ? "1 guest connected" : guests + " guests connected", "good"};
        }
        return null;
    }

    /** A save the host can share: the helper marked it valid and it is not Starsector's internal "common" folder. */
    public static boolean isSelectableSave(MultiplayerHelperClient.Save s) {
        if (s == null || !s.valid) return false;
        String n = s.name == null ? "" : s.name.trim();
        return !n.isEmpty() && !"common".equalsIgnoreCase(n) && !n.startsWith(".") && !n.contains(".backup-");
    }

    /** Room code as shown to players: trimmed, inner spaces removed, upper case (short codes look like XXXX-XXXX). */
    public static String displayRoomCode(String code) {
        if (code == null) return "";
        return code.replaceAll("\s+", "").toUpperCase(java.util.Locale.ROOT);
    }

    static String sizeText(long bytes) {
        if (bytes < 1024L * 1024L) return Math.max(1L, bytes / 1024L) + " KB";
        long tenths = bytes * 10L / (1024L * 1024L);
        return (tenths / 10L) + "." + (tenths % 10L) + " MB";
    }

    private void buildLanTab(TooltipMakerAPI t) {
        MultiplayerConfig cfg = MultiplayerConfig.get();
        if (curH >= 470f) {
            t.addPara("Play with someone on the same network or by address, without Multiplayer Helper.",
                    Misc.getGrayColor(), 0f);
        }

        t.addPara("Role", Misc.getHighlightColor(), 2f);
        roleButton = t.addButton("Role: " + MultiplayerConfig.menuRoleLabel(formRole), BTN_ROLE, 180f, 24f, 3f);

        float fw = 240f;
        t.addPara("Host Address", Misc.getHighlightColor(), 2f);
        hostField = addField(t, lanHost != null ? lanHost : cfg.hostAddress, 64, fw);

        t.addPara("Port", Misc.getHighlightColor(), 2f);
        portField = addField(t, lanPort != null ? lanPort : Integer.toString(cfg.port), 5, 100f);

        t.addPara("Room Password (Optional)", Misc.getHighlightColor(), 2f);
        passwordField = addField(t, lanPassword != null ? lanPassword : cfg.roomPassword, MultiplayerConfig.MAX_PASSWORD_CHARS, fw);

        t.addPara("Helper Port", Misc.getHighlightColor(), 2f);
        helperPortField = addField(t, helperPortText != null ? helperPortText : Integer.toString(MultiplayerHelperClient.configuredPort()), 5, 100f);
        ButtonAPI chatKeyBtn = styledButton(t, "Chat Key: " + cfg.chatHotkeyLabel(), BTN_CHAT_HOTKEY, 170f, 24f, 0f, false, false);
        chatKeyBtn.getPosition().rightOfMid(helperPortField, 14f);
        addHoverTooltip(t, chatKeyBtn, "Choose which key opens Multiplayer Chat during open flight.");
        t.addPara("Auto-claims ports 19421-19424 across multiple windows. Active port: " + MultiplayerHelperClient.activePort(), Color.WHITE, 2f);

        ButtonAPI saveBtn = t.addButton("Save & Close", BTN_SAVE, 160f, 26f, 3f);
        ButtonAPI cancel = t.addButton("Cancel", BTN_CANCEL, 120f, 26f, 6f);
        cancel.getPosition().rightOfMid(saveBtn, 10f);
    }

    static void center(CustomPanelAPI panel, float w, float h) {
        SettingsAPI s = Global.getSettings();
        float x = Math.max(0f, (s.getScreenWidth() - w) / 2f);
        float y = Math.max(0f, (s.getScreenHeight() - h) / 2f);
        panel.getPosition().inBL(x, y);
    }

    private String helperText(MultiplayerHelperClient.Snapshot s) {
        if (s == null || !s.checked) return "Multiplayer Helper: Checking...";
        return s.online ? "Multiplayer Helper: Online" : "Multiplayer Helper: Offline";
    }

    private Color helperColor(MultiplayerHelperClient.Snapshot s) {
        if (s == null || !s.checked) return Misc.getGrayColor();
        return s.online ? Misc.getPositiveHighlightColor() : Misc.getNegativeHighlightColor();
    }

    // ------------------------------------------------------------------ actions

    private void buildProfileSection(CustomPanelAPI panel, float x, float width) {
        CustomPanelAPI section = Global.getSettings().createCustom(width, 54f, new BaseCustomUIPanelPlugin() {
            @Override public void buttonPressed(Object buttonId) {
                if (overlay != null) onButton(buttonId);
            }
        });
        panel.addComponent(section).inTL(x, 10f);
        PlayerPortraitPicker.addPreview(section, profilePortrait, 2f, 2f, 50f);

        float leftX = 60f;
        boolean roomy = width >= 410f;
        float prevW = roomy ? 72f : 28f;
        float nextW = roomy ? 50f : 28f;
        float saveW = roomy ? 96f : 50f;
        float controlsW = prevW + 4f + nextW + 4f + saveW;
        float controlsX = width - controlsW - 2f;

        TooltipMakerAPI title = section.createUIElement(108f, 24f, false);
        title.addPara("Player Profile", Misc.getHighlightColor(), 2f);
        section.addUIElement(title).inTL(leftX, 1f);

        int index = profilePortraits.indexOf(profilePortrait);
        String portraitTip = index >= 0
                ? "Portrait " + (index + 1) + " of " + profilePortraits.size() + "."
                : "Choose a captain portrait.";

        TooltipMakerAPI controls = section.createUIElement(controlsW, 26f, false);
        controls.setButtonFontDefault();
        ButtonAPI prev = MpUiPrimitives.addVanillaButton(controls, roomy ? "Previous" : "<", PlayerPortraitPicker.BTN_PREV,
                prevW, 24f, 0f, false);
        ButtonAPI next = MpUiPrimitives.addVanillaButton(controls, roomy ? "Next" : ">", PlayerPortraitPicker.BTN_NEXT,
                nextW, 24f, 0f, false);
        ButtonAPI saveBtn = MpUiPrimitives.addVanillaButton(controls, roomy ? "Save Profile" : "Save",
                PlayerPortraitPicker.BTN_SAVE, saveW, 24f, 0f, false);
        prev.getPosition().inTL(0f, 0f);
        next.getPosition().inTL(prevW + 4f, 0f);
        saveBtn.getPosition().inTL(prevW + 4f + nextW + 4f, 0f);
        MpUiPrimitives.addHoverTooltip(controls, prev, "Previous portrait. " + portraitTip, 240f);
        MpUiPrimitives.addHoverTooltip(controls, next, "Next portrait. " + portraitTip, 240f);
        String tip = profileNote.isEmpty()
                ? "Remember your name and portrait for future games."
                : profileNote;
        MpUiPrimitives.addHoverTooltip(controls, saveBtn, tip + " " + portraitTip, 280f);
        section.addUIElement(controls).inTL(controlsX, 1f);

        float labelW = 88f;
        TooltipMakerAPI nameLbl = section.createUIElement(labelW, 26f, false);
        nameLbl.addPara("Player Name", Misc.getTextColor(), 3f);
        section.addUIElement(nameLbl).inTL(leftX, 27f);

        float nameFieldW = Math.max(60f, Math.min(280f, width - leftX - labelW - 2f));
        TooltipMakerAPI nameBox = section.createUIElement(nameFieldW, 28f, false);
        playerNameField = addField(nameBox, playerName, PlayerProfileConfig.MAX_NAME_CHARS, nameFieldW);
        section.addUIElement(nameBox).inTL(leftX + labelW, 26f);

        if (!profileNote.isEmpty()) {
            float noteX = leftX + 112f;
            float noteW = controlsX - noteX - 6f;
            if (noteW >= 80f) {
                TooltipMakerAPI note = section.createUIElement(noteW, 24f, false);
                note.addPara(profileNote, Misc.getHighlightColor(), 2f);
                section.addUIElement(note).inTL(noteX, 1f);
            }
        }
    }

    private void saveProfileFromMenu(boolean explicit) {
        if (!explicit && PlayerProfileConfig.get() == null && !profilePortraitChanged
                && PlayerProfileConfig.cleanDisplayName(playerName).isEmpty()) {
            // Preserve the existing choice to use the captain name when joining with a blank name.
            MultiplayerConfig.savePlayerName("");
            return;
        }
        PlayerProfileConfig.Profile saved = PlayerProfileConfig.save(playerName, profilePortrait);
        PlayerProfileConfig.Profile expected = new PlayerProfileConfig.Profile(
                PlayerProfileConfig.sanitizeDisplayName(playerName, PlayerProfileConfig.localCaptainName(), null),
                PlayerProfileConfig.safePortrait(profilePortrait));
        boolean ok = saved != null && saved.displayName.equals(expected.displayName)
                && saved.portraitPath.equals(expected.portraitPath);
        if (!ok) {
            profileNote = "Could not save profile.";
            return;
        }
        playerName = saved.displayName;
        profilePortraitChanged = false;
        profileNote = explicit ? "Profile saved." : "";
        MultiplayerConfig.savePlayerName(saved.displayName);
        MultiplayerSession session = MultiplayerSession.get();
        session.publishLocalProfile();
        if (Global.getCurrentState() == GameState.CAMPAIGN && (session.isLinked() || session.isHosting())) {
            try {
                PlayerProfileConfig.applyLocal(Global.getSector(), session.myDisplayName());
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not apply saved player profile", e);
            }
        }
    }

    private void onButton(Object buttonId) {
        if (buttonId == null) return;
        captureFields();
        if (PlayerPortraitPicker.BTN_PREV.equals(buttonId) || PlayerPortraitPicker.BTN_NEXT.equals(buttonId)) {
            profilePortrait = PlayerProfileConfig.cycle(profilePortraits, profilePortrait,
                    PlayerPortraitPicker.BTN_PREV.equals(buttonId) ? -1 : 1);
            profilePortraitChanged = true;
            profileNote = "";
            buildOverlayContents();
            return;
        }
        if (PlayerPortraitPicker.BTN_SAVE.equals(buttonId)) {
            saveProfileFromMenu(true);
            buildOverlayContents();
            return;
        }
        String id = buttonId instanceof String ? (String) buttonId : null;
        if (id != null && id.startsWith(LOBBY_PREFIX)) {
            selectLobby(id.substring(LOBBY_PREFIX.length()));
            buildOverlayContents();
            return;
        }
        if (id != null && id.startsWith(SAVE_PREFIX)) {
            selectedSave = id.substring(SAVE_PREFIX.length());
            hostSaveChosenByUser = true;
            buildOverlayContents();
            return;
        }
        if (BTN_DEBUG_BUNDLE.equals(buttonId)) {
            saveDebugBundleFromMenu();
            return;
        }
        if (BTN_CLOSE.equals(buttonId)) {
            closeOverlay();
        } else if (BTN_REFRESH.equals(buttonId) || BTN_REFRESH_LIST.equals(buttonId)) {
            helper = MultiplayerHelperClient.session();
            if (helper != null) {
                if (!online(helper.snapshot())) MultiplayerHelperClient.rediscoverPortAsync();
                helper.refresh();
            }
            buildOverlayContents();
        } else if (BTN_TAB_JOIN.equals(buttonId)) {
            tab = TAB_JOIN;
            buildOverlayContents();
        } else if (BTN_TAB_HOST.equals(buttonId)) {
            tab = TAB_HOST;
            buildOverlayContents();
        } else if (BTN_TAB_LAN.equals(buttonId)) {
            tab = TAB_LAN;
            buildOverlayContents();
        } else if (BTN_SAVE_PREV.equals(buttonId)) {
            savePage--;
            buildOverlayContents();
        } else if (BTN_SAVE_NEXT.equals(buttonId)) {
            savePage++;
            buildOverlayContents();
        } else if (BTN_JOIN.equals(buttonId)) {
            startJoin();
        } else if (BTN_CANCEL_JOIN.equals(buttonId)) {
            if (helper != null) helper.cancelJoin();
            joinedReady = false;
            joinNote = "Cancelling...";
            joinNoteError = false;
            buildOverlayContents();
        } else if (BTN_LEAVE.equals(buttonId)) {
            if (helper != null) helper.leave();
            joinedReady = false;
            joinNote = "Leaving...";
            joinNoteError = false;
            buildOverlayContents();
        } else if (BTN_COPY_CODE.equals(buttonId)) {
            copyRoomCode();
        } else if (BTN_VISIBILITY.equals(buttonId)) {
            hostPublic = !hostPublic;
            buildOverlayContents();
        } else if (BTN_HOST_SHARED_RADAR.equals(buttonId)) {
            MultiplayerConfig.setHostSharedRadar(!MultiplayerConfig.get().hostSharedRadar);
            buildOverlayContents();
        } else if (BTN_HOST_SHARED_SURVEYS.equals(buttonId)) {
            MultiplayerConfig.setHostSharedSurveys(!MultiplayerConfig.get().hostSharedSurveys);
            buildOverlayContents();
        } else if (BTN_HOST_LOOT_SPLIT.equals(buttonId)) {
            MultiplayerConfig.setHostLootSplit(!MultiplayerConfig.get().hostLootSplit);
            buildOverlayContents();
        } else if (BTN_PING_WAYPOINT.equals(buttonId)) {
            MapPingController.get().sendLocalPing(Global.getSector(), MultiplayerSession.get(), false, "");
            closeOverlay();
        } else if (BTN_PING_DISTRESS.equals(buttonId)) {
            MapPingController.get().sendLocalPing(Global.getSector(), MultiplayerSession.get(), true, "");
            closeOverlay();
        } else if (BTN_PVP_MODE.equals(buttonId)) {
            hostPvp = !hostPvp;
            MultiplayerConfig.setHostSharedSurveys(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.defaultSharedSurveysForMode(hostPvp));
            MultiplayerConfig.setHostLootSplit(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.defaultLootSplitForMode(hostPvp));
            buildOverlayContents();
        } else if (BTN_CHAT_HOTKEY.equals(buttonId)) {
            MultiplayerConfig.cycleChatHotkey();
            buildOverlayContents();
        } else if (BTN_MAX_PLAYERS.equals(buttonId)) {
            hostMaxPlayers = (hostMaxPlayers >= 8 || hostMaxPlayers < 2) ? 2 : (hostMaxPlayers + 1);
            buildOverlayContents();
        } else if (BTN_JOIN_MODE_OWN.equals(buttonId)) {
            if (com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equals(joinFleetChoice)) {
                joinFleetChoice = lastOwnFleetChoice;
            }
            buildOverlayContents();
        } else if (BTN_JOIN_MODE_RIDE.equals(buttonId) || BTN_FLEET_RIDER.equals(buttonId)) {
            if (!com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equals(joinFleetChoice)) {
                lastOwnFleetChoice = joinFleetChoice;
            }
            joinFleetChoice = com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER;
            buildOverlayContents();
        } else if (BTN_FLEET_FRESH.equals(buttonId)) {
            joinFleetChoice = "fresh";
            lastOwnFleetChoice = "fresh";
            buildOverlayContents();
        } else if (BTN_FLEET_IMPORT.equals(buttonId)) {
            joinFleetChoice = "import";
            lastOwnFleetChoice = "import";
            buildOverlayContents();
        } else if (BTN_FLEET_CLONE.equals(buttonId)) {
            joinFleetChoice = "clone";
            lastOwnFleetChoice = "clone";
            buildOverlayContents();
        } else if (BTN_FLEET_RIDER_SHIP_CYCLE.equals(buttonId)) {
            joinRiderShipPref = com.makethefuture.multiplayer.net.RiderProtocol.nextShipPreference(joinRiderShipPref);
            buildOverlayContents();
        } else if (BTN_FLEET_IMPORT_CYCLE.equals(buttonId)) {
            List<MultiplayerHelperClient.Save> saves = selectableSaves(helper == null ? null : helper.snapshot());
            if (!saves.isEmpty()) {
                int cur = 0;
                for (int i = 0; i < saves.size(); i++) {
                    if (saves.get(i).name.equals(joinImportSave)) { cur = i; break; }
                }
                joinImportSave = saves.get((cur + 1) % saves.size()).name;
            }
            buildOverlayContents();
        } else if (BTN_HOST.equals(buttonId)) {
            if (isHosting()) stopHosting();
            else startHosting();
        } else if (BTN_ROLE.equals(buttonId)) {
            if (MultiplayerConfig.ROLE_AUTO.equals(formRole)) formRole = MultiplayerConfig.ROLE_COMMANDER;
            else if (MultiplayerConfig.ROLE_COMMANDER.equals(formRole)) formRole = MultiplayerConfig.ROLE_OFFICER;
            else formRole = MultiplayerConfig.ROLE_AUTO;
            buildOverlayContents();
        } else if (BTN_SAVE.equals(buttonId)) {
            saveAndClose();
        } else if (BTN_CANCEL.equals(buttonId)) {
            closeOverlay();
        }
    }

    private void selectLobby(String index) {
        try {
            int i = Integer.parseInt(index);
            MultiplayerHelperClient.Snapshot s = helper == null ? null : helper.snapshot();
            if (s != null && i >= 0 && i < s.lobbies.size()) {
                String code = s.lobbies.get(i).roomCode;
                if (!code.equals(clean(joinCode).trim())) {
                    // Switching to another game: forget a password typed for the previous one.
                    joinPassword = "";
                    joinPasswordField = null;
                }
                joinCode = code;
                joinCodeField = null;
                joinNote = "";
            }
        } catch (NumberFormatException e) {
            // ignore a bad row id
        }
    }

    private boolean isHosting() {
        MultiplayerHelperClient.Snapshot s = helper == null ? null : helper.snapshot();
        if (!hostedRoomCode.isEmpty()) return true;
        return online(s) && s.status != null && "hosting".equals(s.status.state);
    }

    private void startJoin() {
        String code = clean(joinCode).trim();
        joinNoteError = false;
        if (helper == null || !online(helper.snapshot())) {
            joinNote = OFFLINE_NOTE;
            joinNoteError = true;
        } else if (code.isEmpty()) {
            joinNote = "Pick a game from the list or enter a room code.";
            joinNoteError = true;
        } else {
            joinedReady = false;
            joinNote = "Connecting to host...";
            saveProfileFromMenu(false);
            MultiplayerConfig.pinGuestStartChoice(joinFleetChoice,
                    "import".equals(joinFleetChoice) ? joinImportSave : "",
                    com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equals(joinFleetChoice) ? joinRiderShipPref : "");
            MultiplayerHelperClient.Snapshot s = helper.snapshot();
            if (s != null && s.lobbies != null) {
                for (MultiplayerHelperClient.Lobby l : s.lobbies) {
                    if (code.equals(l.roomCode)) {
                        MultiplayerConfig.pinLobbyMeta(l.pvpEnabled, lobbyDisplayName(l));
                        break;
                    }
                }
            }
            boolean rider = com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equals(joinFleetChoice);
            helper.join(code, clean(joinPassword), rider, PlayerProfileConfig.cleanDisplayName(playerName));
        }
        buildOverlayContents();
    }

    private void startHosting() {
        hostNoteError = false;
        if (helper == null || !online(helper.snapshot())) {
            hostNote = OFFLINE_HOST_NOTE;
            hostNoteError = true;
        } else {
            String name = clean(roomName).trim();
            if (name.isEmpty()) name = "Multiplayer Game";
            saveProfileFromMenu(false);
            // Check the live save list: a temporary joined save may have been cleaned up since the last refresh.
            boolean[] fresh = new boolean[1];
            List<MultiplayerHelperClient.Save> liveSaves = selectableSaveList(helper.refreshSavesNow(fresh));
            if (fresh[0] && !NEW_GAME.equals(selectedSave) && findSaveByName(liveSaves, selectedSave) == null) {
                log.info("Multiplayer: host start refused, selected save is no longer on this computer: " + selectedSave);
                selectedSave = defaultHostSave(liveSaves);
                hostNote = MISSING_SAVE_NOTE;
                hostNoteError = true;
                buildOverlayContents();
                return;
            }
            MultiplayerHelperClient.Save chosen = findSaveByName(liveSaves, selectedSave);
            String hostName = PlayerProfileConfig.cleanDisplayName(playerName);
            if (hostName.isEmpty() && chosen != null) hostName = captainOf(chosen).trim();
            if (hostName.isEmpty()) hostName = clean(MultiplayerConfig.get().callsign).trim();
            if (hostName.isEmpty()) hostName = "Player";
            String version = "";
            try { version = clean(Global.getSettings().getGameVersion()); } catch (RuntimeException e) { version = ""; }
            MultiplayerConfig.pinLobbyMeta(hostPvp, name);
            MultiplayerConfig.pinMaxPlayers(hostMaxPlayers);
            LiveCombatController.get().setPvpAllowed(hostPvp);
            hostNote = "Starting your game...";
            MultiplayerConfig hcfg = MultiplayerConfig.get();
            boolean newGame = NEW_GAME.equals(selectedSave);
            pendingHostNewGame = newGame;
            helper.hostStart(name, hostName, selectedSave, hostPublic, clean(hostPassword), version, hostPvp, hostMaxPlayers,
                    hcfg.hostSharedRadar, hcfg.hostSharedSurveys, hcfg.hostLootSplit, newGame);
        }
        buildOverlayContents();
    }

    private void stopHosting() {
        if (helper != null) helper.hostStop();
        hostNote = "Stopping...";
        hostNoteError = false;
        buildOverlayContents();
    }

    /** Applies finished Multiplayer Helper actions to the game settings. Runs on the game thread. */
    private void handleActionResult(MultiplayerHelperClient.Snapshot snap) {
        MultiplayerHelperClient.ActionResult r = snap.lastResult;
        if (r == null) return;
        String action = snap.lastAction;
        if ("join".equals(action)) {
            if (r.ok) {
                joinedReady = true;
                joinNote = "";
                int port = r.localGamePort > 0 ? r.localGamePort : MultiplayerConfig.get().port;
                MultiplayerConfig.saveMenuSettings(MultiplayerConfig.ROLE_OFFICER, "127.0.0.1", port, clean(joinPassword));
                // 0.6.0: keep this window's choice even if the other window rewrites the shared settings file.
                MultiplayerConfig.pinWindowConnection(MultiplayerConfig.ROLE_OFFICER, "127.0.0.1", port, clean(joinPassword));
                MultiplayerSession.get().onMenuSettingsSaved();
                if (Global.getCurrentState() == GameState.TITLE) {
                    if (!saveExistsNow(r.saveName)) {
                        joinedReady = false;
                        joinNote = MISSING_SAVE_NOTE;
                        joinNoteError = true;
                        log.info("Multiplayer: not loading joined save, it is no longer on this computer: " + r.saveName);
                    } else if (DirectSaveLoader.loadSave(r.saveName)) {
                        closeOverlay();
                    }
                }
            } else {
                joinedReady = false;
                joinNote = r.error.isEmpty() ? "Could not join that game." : r.error;
                joinNoteError = true;
            }
        } else if ("host".equals(action)) {
            if (r.ok) {
                HostNewGameFlow.setHostingRoom(true);
                hostedRoomCode = r.roomCode;
                hostNote = "";
                if (pendingHostNewGame) {
                    pendingHostNewGame = false;
                    HostNewGameFlow.beginHeldNewGame();
                    closeOverlay();
                    if (!DirectSaveLoader.triggerVanillaNewGame(attachedTo)) {
                        HostNewGameFlow.setHostingRoom(false);
                        if (helper != null) helper.hostStop();
                        HostNewGameFlow.machine().reset();
                        hostNote = "Could not open New Game. Please click New Game on the main menu.";
                        hostNoteError = true;
                    }
                    return;
                }
                int port = r.localGamePort > 0 ? r.localGamePort : MultiplayerConfig.get().port;
                MultiplayerConfig.saveMenuSettings(MultiplayerConfig.ROLE_COMMANDER, MultiplayerConfig.get().hostAddress, port, clean(hostPassword));
                MultiplayerConfig.pinWindowConnection(MultiplayerConfig.ROLE_COMMANDER, MultiplayerConfig.get().hostAddress, port, clean(hostPassword));
                MultiplayerSession.get().onMenuSettingsSaved();
                String saveToLoad = (r.saveName != null && !r.saveName.trim().isEmpty())
                        ? r.saveName.trim() : clean(selectedSave).trim();
                if (!saveToLoad.isEmpty() && Global.getCurrentState() == GameState.TITLE) {
                    if (!saveExistsNow(saveToLoad)) {
                        hostNote = MISSING_SAVE_NOTE;
                        hostNoteError = true;
                        log.info("Multiplayer: not loading hosted save, it is no longer on this computer: " + saveToLoad);
                    } else if (DirectSaveLoader.loadSave(saveToLoad)) {
                        closeOverlay();
                    }
                }
            } else {
                pendingHostNewGame = false;
                hostNote = r.error.isEmpty() ? "Could not start hosting." : r.error;
                hostNoteError = true;
            }
        } else if ("stop".equals(action)) {
            if (r.ok) HostNewGameFlow.setHostingRoom(false);
            hostedRoomCode = "";
            hostNote = r.ok ? "Stopped hosting." : (r.error.isEmpty() ? "Could not stop hosting." : r.error);
            hostNoteError = !r.ok;
        } else if ("cancel".equals(action)) {
            joinedReady = false;
            joinNote = r.ok ? "Join cancelled." : (r.error.isEmpty() ? "Could not cancel joining." : r.error);
            joinNoteError = !r.ok;
        } else if ("leave".equals(action)) {
            joinedReady = false;
            joinNote = r.ok ? "You left the game." : (r.error.isEmpty() ? "Could not leave." : r.error);
            joinNoteError = !r.ok;
        }
    }

    private void saveAndClose() {
        String host = hostField == null ? (lanHost != null ? lanHost : MultiplayerConfig.get().hostAddress) : hostField.getText();
        int port = MultiplayerConfig.get().port;
        String portText = portField == null ? lanPort : portField.getText();
        if (portText != null) {
            try {
                port = Integer.parseInt(portText.trim());
            } catch (NumberFormatException e) {
                port = -1;
            }
        }
        boolean badPort = port < 1024 || port > 65535;
        if (badPort) port = 19420;
        String pw = passwordField == null ? (lanPassword != null ? lanPassword : MultiplayerConfig.get().roomPassword) : passwordField.getText();
        int helperPort = MultiplayerConfig.get().helperPort;
        String hpText = helperPortField == null ? helperPortText : helperPortField.getText();
        boolean badHelperPort = false;
        if (hpText != null) {
            try {
                helperPort = Integer.parseInt(hpText.trim());
            } catch (NumberFormatException e) {
                helperPort = -1;
            }
            badHelperPort = helperPort < 1024 || helperPort > 65535;
            if (badHelperPort) helperPort = MultiplayerHelperClient.DEFAULT_PORT;
        }
        saveProfileFromMenu(false);
        MultiplayerConfig.saveMenuSettings(formRole, host, port, pw, helperPort);
        MultiplayerHelperClient.setConfiguredPort(helperPort);
        MultiplayerSession.get().onMenuSettingsSaved();
        if (badPort) log.info("Multiplayer: port on the Multiplayer screen was not valid, using 19420");
        lanHost = null;
        lanPort = null;
        lanPassword = null;
        helperPortText = null;
        closeOverlay();
    }

    private final class OverlayPlugin extends BaseCustomUIPanelPlugin {

        /** Header line and vertical divider between the two panes. */
        private void drawDividers(PositionAPI p) {
            if (p == null || curW <= 0f) return;
            float x = p.getX(), y = p.getY(), w = p.getWidth(), h = p.getHeight();
            float hy = y + h - 66f;
            MpUiPrimitives.drawDividerLine(x + MARGIN, hy, x + w - MARGIN, hy, 0.85f);
            if (findPaneMarker()) {
                TwoPaneBounds tp = computeTwoPaneBounds(curW, curH, MARGIN, BODY_TOP);
                float dx = x + tp.leftX + tp.leftW + (tp.rightX - tp.leftX - tp.leftW) / 2f;
                MpUiPrimitives.drawDividerLine(dx, y + h - BODY_TOP, dx, y + 44f, 0.85f);
            }
        }

        private boolean findPaneMarker() {
            String hostSt = helper == null ? "" : (helper.snapshot().status == null ? "" : helper.snapshot().status.state);
            boolean hostingNow = online(helper == null ? null : helper.snapshot()) && ("hosting".equals(hostSt) || !hostedRoomCode.isEmpty());
            return tab == TAB_JOIN || (tab == TAB_HOST && !hostingNow);
        }

        @Override
        public void buttonPressed(Object buttonId) {
            if (overlay == null) return;
            onButton(buttonId);
        }

        @Override
        public void advance(float amount) {
            if (overlay == null) return;
            MultiplayerHelperClient.Session latest = MultiplayerHelperClient.session();
            if (latest != helper) {
                helper = latest;
                shownVersion = -1;
                if (helper != null) helper.refresh();
            }
            if (helper != null) {
                sinceRefresh += amount;
                if (sinceRefresh >= REFRESH_SECONDS) {
                    sinceRefresh = 0f;
                    if (!online(helper.snapshot())) MultiplayerHelperClient.rediscoverPortAsync();
                    helper.refresh();
                }
                MultiplayerHelperClient.Snapshot snap = helper.snapshot();
                boolean rebuild = false;
                if (snap.actionSerial != shownActionSerial) {
                    shownActionSerial = snap.actionSerial;
                    captureFields();
                    handleActionResult(snap);
                    rebuild = true;
                }
                if (snap.version != shownVersion) {
                    // Only rebuild when something the player sees changed, so typing is not interrupted.
                    if (snap.checked != shownChecked || snap.online != shownOnline || listsChanged(snap)) rebuild = true;
                    shownVersion = snap.version;
                }
                int cs = copySerial;
                if (cs != copySeen) {
                    copySeen = cs;
                    copyNote = copyOk ? COPIED : COPY_FAILED;
                    copyNoteError = !copyOk;
                    rebuild = true;
                }
                int ds = debugBundleSerial;
                if (ds != debugBundleSeen) {
                    debugBundleSeen = ds;
                    rebuild = true;
                }
                if (rebuild) buildOverlayContents();
                else if (helperLabel != null) {
                    helperLabel.setText(helperText(snap));
                    helperLabel.setColor(helperColor(snap));
                }
            }
            if (backdrop != null && attachedTo != null) attachedTo.bringComponentToTop(backdrop);
            if (overlay != null && attachedTo != null) attachedTo.bringComponentToTop(overlay);
            // Keep the mod mismatch dialog above the lobby browser while it is open.
            if (ModMismatchDialog.isOpen()) ModMismatchDialog.bringToTop();
        }

        @Override
        public void processInput(List<InputEventAPI> events) {
            if (overlay == null || events == null) return;
            for (InputEventAPI e : events) {
                if (e.isConsumed()) continue;
                if (e.isKeyboardEvent() && e.isKeyDownEvent() && e.getEventValue() == Keyboard.KEY_ESCAPE) {
                    // Close this window and swallow the key, so the title screen does not also open "Exit game?".
                    e.consume();
                    closeOverlay();
                }
                // Other typing is left alone so the text fields still receive it.
            }
        }

        private PositionAPI pos;
        CustomPanelAPI ownerPanel;

        @Override
        public void positionChanged(PositionAPI position) {
            this.pos = position;
        }

        @Override
        public void renderBelow(float alphaMult) {
            PositionAPI p = pos != null ? pos : (ownerPanel == null ? null : ownerPanel.getPosition());
            MultiplayerPanelBackground.draw(p, alphaMult);
            drawDividers(p);
        }
    }

    private String shownLists = "";

    /** True when the public games, saves or helper status changed since the last rebuild. */
    private boolean listsChanged(MultiplayerHelperClient.Snapshot snap) {
        StringBuilder sb = new StringBuilder();
        for (MultiplayerHelperClient.Lobby l : snap.lobbies) {
            sb.append(l.roomCode).append('|').append(l.roomName).append('|').append(l.hostName).append('|')
              .append(l.hasPassword).append('|').append(l.pvpEnabled).append('|')
              .append(l.sharedRadar).append('|').append(l.sharedSurveys).append('|').append(l.lootSplit).append('|')
              .append(l.playerCount).append('|').append(l.pingMs).append(';');
        }
        sb.append('#');
        for (MultiplayerHelperClient.Save s : snap.saves) sb.append(s.name).append('|').append(s.valid).append(';');
        sb.append('#');
        if (snap.status != null) {
            sb.append(snap.status.state).append('|').append(snap.status.peerCount).append('|')
              .append("downloading_save".equals(snap.status.state) ? copyProgress(snap.status) : "");
        }
        sb.append('#').append(snap.busyAction);
        String now = sb.toString();
        boolean changed = !now.equals(shownLists);
        shownLists = now;
        return changed;
    }

    boolean isOverlayOpen() { return overlay != null; }

    int currentTab() { return tab; }

    /** 0.9.0: Opens the side-by-side ModMismatchDialog immediately on the Join Game screen when the helper reports mod_mismatch. */
    private void maybeShowPreJoinModMismatch(MultiplayerHelperClient.Status st) {
        if (st == null || !"mod_mismatch".equals(st.state)) return;
        String hostCsv = joinModList(st.hostMods);
        String clientCsv = joinModList(st.clientMods);
        String sig = st.roomCode + "|" + st.hostGameVersion + "|" + st.hostModVersion + "|" + hostCsv + "|" + clientCsv;
        if (sig.equals(lastShownHelperMismatchSig)) return;
        lastShownHelperMismatchSig = sig;
        if (st.hostMods.isEmpty() && st.clientMods.isEmpty()) return;
        List<com.makethefuture.multiplayer.net.MultiplayerProtocol.ModCompareRow> rows =
                com.makethefuture.multiplayer.net.MultiplayerProtocol.buildAlphabeticalModComparison(st.hostMods, st.clientMods);
        MultiplayerSession.ModMismatchReport report = new MultiplayerSession.ModMismatchReport(
                "Host", st.hostGameVersion, st.clientGameVersion, st.hostModVersion, st.clientModVersion, rows);
        ModMismatchDialog.show(report);
    }

    private static String joinModList(List<String> mods) {
        if (mods == null || mods.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < mods.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(mods.get(i));
        }
        return sb.toString();
    }

    /** Starsector-styled progress bar shown while downloading the host's save. */
    private static final class ProgressBarPlugin extends BaseCustomUIPanelPlugin {
        private final float fraction;
        private PositionAPI pos;
        ProgressBarPlugin(float fraction) { this.fraction = Math.max(0f, Math.min(1f, fraction)); }
        @Override public void positionChanged(PositionAPI position) { this.pos = position; }
        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            MpUiPrimitives.drawProgressBar(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(), fraction * 100f, alphaMult);
        }
    }

    /** Routes button clicks inside nested table/toggle CustomPanelAPIs back to MultiplayerMenuUI.onButton. */
    private final class RowActionPlugin extends BaseCustomUIPanelPlugin {
        @Override public void buttonPressed(Object buttonId) {
            onButton(buttonId);
        }
    }

    /** Subtle dark teal header bar for columned Lobby and Saves tables. */
    private static final class TableHeaderBgPlugin extends BaseCustomUIPanelPlugin {
        private PositionAPI pos;
        @Override public void positionChanged(PositionAPI position) { this.pos = position; }
        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            MpUiPrimitives.drawHeaderPlate(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(), alphaMult);
        }
    }
}
