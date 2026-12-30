package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.apache.log4j.Logger;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GL11;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.CutStyle;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TextFieldAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIComponentAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Main menu "Multiplayer" button and the redesigned vanilla 1120 x 660 Multiplayer window.
 * Supports both Main Menu (Join Game, Host Game, Profile, Connection Settings, Choose How to Play,
 * Compare Mods, Live Download Progress) and In-Session (Session controls, Players, Host-only
 * Blocked Players, Ping Location / Distress Beacon, Save Debug Bundle, Profile).
 */
public final class MultiplayerMenuUI {
    private static final Logger log = Global.getLogger(MultiplayerMenuUI.class);

    public static final int HELPER_PORT = MultiplayerHelperClient.DEFAULT_PORT;
    public static final String EMBLEM_SPRITE = "graphics/ui/multiplayer_emblem.png";

    private static final float BUTTON_W = 220f;
    private static final float BUTTON_H = 30f;

    static final float TITLE_BUTTON_LEFT = 5f;
    static final float LUNA_TOP_FRACTION = 0.025f;
    static final float LUNA_BUTTON_H = 50f;
    static final float LUNA_BUTTON_GAP = 5f;
    static final float BELOW_LUNA_GAP = 8f;

    static final float TITLE_AREA_W = 1024f;
    static final float TITLE_AREA_H = 768f;
    static final float MENU_BOX_W = 250f;
    static final float MENU_BOX_H = 400f;
    static final float MENU_PAD = 15f;
    static final float MENU_BUTTON_H = 30f;
    static final float MENU_BUTTON_GAP = 4f;
    static final float MENU_GROUP_GAP = 15f;

    /** Approved vanilla main-menu window proportions: centered 1120 x 660 logical units. */
    static final float PANEL_W = 1120f;
    static final float PANEL_H = 660f;
    private static final float MARGIN = 18f;
    private static final float HEADER_H = 58f;
    private static final float TAB_BAR_H = 30f;
    private static final float FOOTER_H = 44f;
    private static final float BODY_TOP = MARGIN + HEADER_H + TAB_BAR_H + 8f;
    private static final float FADE_IN_SEC = 0.30f;
    private static final float FADE_OUT_SEC = 0.20f;

    static final int TAB_JOIN = 0;
    static final int TAB_HOST = 1;
    static final int TAB_PROFILE = 2;
    static final int TAB_SESSION = 3;
    static final int TAB_LAN = 4; // legacy alias -> opens Connection Settings sub-view

    private static final int SUB_NONE = 0;
    private static final int SUB_CHOOSE_PLAY_MODE = 1;
    private static final int SUB_COMPARE_MODS = 2;
    private static final int SUB_CONNECTION_SETTINGS = 3;
    private static final int SUB_DOWNLOAD = 4;
    private static final int SUB_NOTICE = 5;

    public static final String OFFLINE_NOTE =
            "Start Multiplayer Helper (start-helper-1.bat in mods/Multiplayer/helper/windows, or start-helper-1.sh in mods/Multiplayer/helper/linux) to host or join online.";
    static final String OFFLINE_HOST_NOTE = OFFLINE_NOTE;
    public static final String SAVE_READY = "Save ready! Click Back to Main Menu, then click Load Game (or Continue) to enter your game.";
    public static final String COPIED = "Copied to clipboard!";
    public static final String COPY_FAILED = "Could not copy the room code. Copy it manually from the screen.";
    public static final String ROOM_READY = "Room ready! Click Back to Main Menu, then click Continue or Load Game to enter your game.";
    static final String NEW_GAME = "";
    static final float REFRESH_SECONDS = 2f;
    static final String OWN_FLEET_SUMMARY = "Command your own fleet alongside the Host.";
    static final String RIDE_FLEET_SUMMARY = "Pilot a ship inside the Host's fleet.";
    static final float DEBUG_BUNDLE_BUTTON_W = 170f;
    static final String MISSING_SAVE_NOTE = "That save is no longer on this computer. Choose another save.";

    private static final Object BTN_OPEN = "open";
    private static final Object BTN_CLOSE = "close";
    private static final Object BTN_TAB_JOIN = "tab_join";
    private static final Object BTN_TAB_HOST = "tab_host";
    private static final Object BTN_TAB_PROFILE = "tab_profile";
    private static final Object BTN_TAB_SESSION = "tab_session";
    private static final Object BTN_EDIT_PROFILE = "edit_profile_chip";
    private static final Object BTN_CONN_SETTINGS = "open_conn_settings";
    private static final Object BTN_PRIMARY_JOIN = "join_open_mode";
    private static final Object BTN_CONFIRM_JOIN = "join";
    private static final Object BTN_PRIMARY_HOST = "host";
    private static final Object BTN_BACK_SUB = "sub_back";

    private static MultiplayerMenuUI instance;
    private static volatile boolean menuOpenFlag = false;

    public static boolean isMenuOpen() { return menuOpenFlag && instance != null && instance.overlay != null; }
    public static void closeForTests() { if (instance != null && instance.overlay != null) instance.finishCloseOverlay(); menuOpenFlag = false; }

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

    /** Centered 1120 x 660 logical window width, clamped cleanly to screen - 32 at 100%/125%/150% scale. */
    public static float computePanelW(float screenW) {
        return Math.max(560f, Math.min(PANEL_W, screenW - 32f));
    }

    /** Centered 1120 x 660 logical window height, clamped cleanly to screen - 32 at 100%/125%/150% scale. */
    public static float computePanelH(float screenH) {
        return Math.max(400f, Math.min(PANEL_H, screenH - 32f));
    }

    static float panelW() { return computePanelW(Global.getSettings().getScreenWidth()); }
    static float panelH() { return computePanelH(Global.getSettings().getScreenHeight()); }

    /** Pure two-pane layout bounds for Join and Host views. */
    public static final class TwoPaneBounds {
        public final float leftX, leftY, leftW, rightX, rightY, rightW, paneH;
        public TwoPaneBounds(float leftX, float leftY, float leftW, float rightX, float rightY, float rightW, float paneH) {
            this.leftX = leftX; this.leftY = leftY; this.leftW = leftW;
            this.rightX = rightX; this.rightY = rightY; this.rightW = rightW; this.paneH = paneH;
        }
    }

    public static TwoPaneBounds computeTwoPaneBounds(float panelW, float panelH, float margin, float bodyTop) {
        float innerW = panelW - margin * 2f;
        float gap = 14f;
        float leftW = Math.round((innerW - gap) * 0.58f);
        float rightW = innerW - leftW - gap;
        float paneH = Math.max(120f, panelH - bodyTop - FOOTER_H - margin);
        return new TwoPaneBounds(margin, bodyTop, leftW, margin + leftW + gap, bodyTop, rightW, paneH);
    }

    public static float detailRowLabelWidth(float rowW) {
        return Math.max(118f, Math.min(148f, Math.round(rowW * 0.45f)));
    }

    public static final class JoinRightSplit {
        public final float topH, bottomH;
        public JoinRightSplit(float topH, float bottomH) { this.topH = topH; this.bottomH = bottomH; }
    }

    public static JoinRightSplit computeJoinRightSplit(float paneH) {
        float bottom = Math.min(160f, Math.max(90f, paneH * 0.34f));
        return new JoinRightSplit(Math.max(80f, paneH - bottom), bottom);
    }

    // Instance state
    private UIPanelAPI attachedTo;
    private UIPanelAPI nativeMenuPanel;
    private CustomPanelAPI nativeButtonPanel;
    private final List<ButtonAPI> nativeShiftedButtons = new ArrayList<ButtonAPI>();
    private float nativeShiftAmount = 0f;
    private boolean nativeInsertionWorked = false;
    private CustomPanelAPI buttonPanel;
    private CustomPanelAPI backdrop;
    private CustomPanelAPI overlay;
    private boolean failed = false;
    private int minTitleChildren = Integer.MAX_VALUE;

    private boolean inSessionMode = false;
    private float fadeAlpha = 1f;
    private boolean closingFade = false;
    private float curW = PANEL_W, curH = PANEL_H;

    private int tab = TAB_JOIN;
    private int subView = SUB_NONE;
    private MultiplayerHelperClient.Session helper;

    // Join state
    private String searchQuery = "";
    private String joinCode = "";
    private String joinPassword = "";
    private String joinFleetChoice = "clone";
    private String lastOwnFleetChoice = "clone";
    private String joinImportSave = "";
    private String joinStarterPreset = "";
    private com.fs.starfarer.api.ui.ScrollPanelAPI startingFleetScroller;
    private String startingFleetScrollMode = "";
    private String joinRiderShipPref = "";
    private String joinNote = "";
    private boolean joinNoteError = false;
    private boolean joinedReady = false;
    private String noticeTitle = "";
    private String noticeMessage = "";
    private MultiplayerSession.ModMismatchReport lastMismatchReport = null;

    // Host state
    private String roomName = "";
    private String hostPassword = "";
    private boolean hostRequirePassword = false;
    private int hostMaxPlayers = 4;
    private boolean showMoreHostSettings = false;
    private String selectedSave = NEW_GAME;
    private boolean hostSaveChosenByUser = false;
    private boolean hostSaveDefaultApplied = false;
    private boolean pendingHostNewGame = false;
    private String pendingHostSaveName = "";
    private String hostNote = "";
    private boolean hostNoteError = false;
    private String hostedRoomCode = "";

    // Connection settings state
    private String formRole = MultiplayerConfig.ROLE_AUTO;
    private String lanHost = null;
    private String lanPort = null;
    private String lanPassword = null;
    private String helperPortText = null;

    // Profile state
    private String playerName = "";
    private String profilePortrait = PlayerProfileConfig.DEFAULT_PORTRAIT;
    private int loadedProfilePort = -1;
    private List<String> profilePortraits = java.util.Collections.emptyList();
    private String profileNote = "";

    // In-session state
    private String kickTargetPeerId = "";
    private String kickTargetName = "";
    private boolean kickBlockRejoin = false;
    private String kickReason = "";
    private boolean confirmLeave = false;
    private boolean confirmReturnTitle = false;
    private String lastBlockedSig = "";

    // Background async feedback
    private volatile int copySerial = 0;
    private int copySeen = 0;
    private volatile boolean copyOk = false;
    private String copyNote = "";
    private boolean copyNoteError = false;

    private volatile String debugBundleNote = "";
    private volatile boolean debugBundleNoteError = false;
    private volatile boolean debugBundleBusy = false;
    private volatile int debugBundleSerial = 0;
    private int debugBundleSeen = 0;

    private float sinceRefresh = 0f;
    private long shownVersion = -1L;
    private int shownActionSerial = -1;
    private boolean shownChecked = false;
    private boolean shownOnline = false;
    private String shownListSig = "";

    // Active form fields
    private TextFieldAPI searchField;
    private TextFieldAPI joinCodeField;
    private TextFieldAPI joinPasswordField;
    private TextFieldAPI roomNameField;
    private TextFieldAPI hostPasswordField;
    private TextFieldAPI playerNameField;
    private TextFieldAPI kickReasonField;
    private TextFieldAPI hostField;
    private TextFieldAPI portField;
    private TextFieldAPI lanPasswordField;
    private TextFieldAPI helperPortField;

    public static void tick() {
        try {
            if (instance == null) instance = new MultiplayerMenuUI();
            HostNewGameFlow.tickTitle();
            instance.update();
        } catch (RuntimeException e) {
            if (instance != null && !instance.failed) {
                instance.failed = true;
                log.warn("Multiplayer: could not show the Multiplayer button on the main menu", e);
            }
        }
    }

    /** Called every campaign frame so the In-Session Multiplayer window & first-join tip work seamlessly. */
    public static void tickInSession() {
        try {
            if (instance == null) instance = new MultiplayerMenuUI();
            instance.updateInSession();
        } catch (RuntimeException ignored) {}
    }

    /** Opens the redesigned Multiplayer window in In-Session mode (from the Players HUD button). */
    public static void openInSession() {
        try {
            if (instance == null) instance = new MultiplayerMenuUI();
            UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) return;
            instance.attachedTo = screen;
            instance.openOverlay(true);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not open In-Session Multiplayer window", e);
        }
    }

    public static void closeInSession() {
        if (instance != null && instance.inSessionMode && instance.overlay != null) {
            instance.finishCloseOverlay();
        }
    }

    private void updateInSession() {
        MultiplayerSession sess = MultiplayerSession.get();
        if (sess != null && (sess.isLinked() || sess.isHosting())) {
            if (MultiplayerMenuStorage.consumeFirstJoinTipIfNeeded()) {
                try {
                    if (Global.getSector() != null && Global.getSector().getCampaignUI() != null) {
                        Global.getSector().getCampaignUI().addMessage(MultiplayerMenuStorage.FIRST_JOIN_TIP, Misc.getHighlightColor());
                    }
                } catch (RuntimeException ignored) {}
            }
        }
        if (inSessionMode && overlay != null && sess != null) {
            String bSig = blockedSignature(sess);
            if (!bSig.equals(lastBlockedSig)) {
                lastBlockedSig = bSig;
                buildOverlayContents();
            }
        }
    }

    private static String blockedSignature(MultiplayerSession sess) {
        if (sess == null || !sess.isHostSide()) return "";
        List<MultiplayerSession.BlockedPlayer> list = sess.blockedPlayersForHost();
        StringBuilder sb = new StringBuilder();
        for (MultiplayerSession.BlockedPlayer b : list) {
            sb.append(b.key()).append('|').append(b.name()).append('|').append(b.reason()).append(';');
        }
        return sb.toString();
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
            if (!inSessionMode && attachedTo != null) detach();
            return;
        }
        if (failed) return;
        if (attachedTo != screen) {
            detach();
            minTitleChildren = Integer.MAX_VALUE;
            attachedTo = screen;
        }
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
            removeNativeMenuButton();
            return nativeInsertionWorked;
        }
        boolean ok = attachNativeMenuButton(menuPanel);
        if (ok) nativeInsertionWorked = true;
        return ok;
    }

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

    private boolean attachNativeMenuButton(UIPanelAPI menuPanel) {
        if (nativeButtonPanel != null && nativeMenuPanel == menuPanel) {
            try {
                if (menuPanel.getChildrenCopy2().contains(nativeButtonPanel)) return true;
            } catch (RuntimeException ignored) {}
        }
        removeNativeMenuButton();
        List<ButtonAPI> buttons = new ArrayList<ButtonAPI>();
        try {
            for (UIComponentAPI c : menuPanel.getChildrenCopy2()) {
                if (c instanceof ButtonAPI) buttons.add((ButtonAPI) c);
            }
        } catch (RuntimeException e) {
            return false;
        }
        if (buttons.size() < 3) return false;
        java.util.Collections.sort(buttons, new java.util.Comparator<ButtonAPI>() {
            @Override public int compare(ButtonAPI a, ButtonAPI b) {
                float ya = a.getPosition() == null ? 0f : a.getPosition().getY();
                float yb = b.getPosition() == null ? 0f : b.getPosition().getY();
                return Float.compare(yb, ya);
            }
        });
        int anchorIdx = findButtonByLabel(buttons, "Load Game");
        if (anchorIdx < 0) anchorIdx = findButtonByLabel(buttons, "New Game");
        if (anchorIdx < 0) anchorIdx = findButtonByLabel(buttons, "Continue");
        if (anchorIdx < 0) return false;

        ButtonAPI anchorBtn = buttons.get(anchorIdx);
        ButtonAPI nextBtn = (anchorIdx + 1 < buttons.size()) ? buttons.get(anchorIdx + 1) : null;
        float bw = BUTTON_W, bh = BUTTON_H, gap = MENU_BUTTON_GAP;
        if (anchorBtn.getPosition() != null) {
            if (anchorBtn.getPosition().getWidth() >= 60f) bw = anchorBtn.getPosition().getWidth();
            if (anchorBtn.getPosition().getHeight() >= 16f) bh = anchorBtn.getPosition().getHeight();
            if (nextBtn != null && nextBtn.getPosition() != null) {
                float measured = anchorBtn.getPosition().getY() - (nextBtn.getPosition().getY() + nextBtn.getPosition().getHeight());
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
            if (backdrop != null) attachedTo.removeComponent(backdrop);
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
        menuOpenFlag = false;
        inSessionMode = false;
        startingFleetScroller = null;
        startingFleetScrollMode = "";
        clearFields();
    }

    private void clearFields() {
        searchField = null;
        joinCodeField = null;
        joinPasswordField = null;
        roomNameField = null;
        hostPasswordField = null;
        playerNameField = null;
        kickReasonField = null;
        hostField = null;
        portField = null;
        lanPasswordField = null;
        helperPortField = null;
    }

    private void captureFields() {
        if (searchField != null) searchQuery = searchField.getText();
        if (joinCodeField != null) joinCode = joinCodeField.getText();
        if (joinPasswordField != null) joinPassword = joinPasswordField.getText();
        if (roomNameField != null) roomName = roomNameField.getText();
        if (hostPasswordField != null) hostPassword = hostPasswordField.getText();
        if (playerNameField != null) playerName = PlayerProfileConfig.cleanDisplayName(playerNameField.getText());
        if (kickReasonField != null) kickReason = MultiplayerMetadata.sanitizeReason(kickReasonField.getText());
        if (hostField != null) lanHost = hostField.getText();
        if (portField != null) lanPort = portField.getText();
        if (lanPasswordField != null) lanPassword = lanPasswordField.getText();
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
        t.setButtonFontOrbitron24Bold();
        Color bg = menuColor("buttonBgDark", new Color(31, 94, 112, 175));
        Color fg = menuColor("buttonText", new Color(170, 222, 255, 255));
        ButtonAPI b = t.addButton("Multiplayer", BTN_OPEN, fg, bg, Alignment.RMID, CutStyle.TL_BR, bw, bh, 0f);
        b.setShortcut(Keyboard.KEY_NONE, false);
        p.addUIElement(t).inTL(0f, 0f);
        p.getPosition().inTL(menuButtonLeft(s.getScreenWidth(), s.getScreenHeight()),
                menuButtonTop(s.getScreenWidth(), s.getScreenHeight()));
        screen.addComponent(p);
        attachedTo = screen;
        buttonPanel = p;
    }

    private final class ButtonPlugin extends BaseCustomUIPanelPlugin {
        @Override public void buttonPressed(Object buttonId) {
            if (BTN_OPEN.equals(buttonId) && overlay == null) openOverlay(false);
        }
    }

    private void openOverlay(boolean sessionMode) {
        if (attachedTo == null) return;
        inSessionMode = sessionMode;
        MultiplayerConfig cfg = MultiplayerConfig.reload();
        formRole = MultiplayerConfig.normalizeRole(cfg.effectiveRoleSetting());
        playerName = MultiplayerConfig.sanitizePlayerName(cfg.callsign);
        loadedProfilePort = MultiplayerHelperClient.activePort();
        PlayerProfileConfig.Profile savedProfile = PlayerProfileConfig.get();
        profilePortraits = PlayerProfileConfig.portraits();
        profilePortrait = savedProfile != null ? savedProfile.portraitPath
                : (profilePortraits.isEmpty() ? PlayerProfileConfig.DEFAULT_PORTRAIT : profilePortraits.get(0));
        if (savedProfile != null) playerName = savedProfile.displayName;
        profileNote = "";
        lanHost = null;
        lanPort = null;
        lanPassword = null;
        helperPortText = null;
        kickTargetPeerId = "";
        kickTargetName = "";
        kickBlockRejoin = false;
        kickReason = "";
        confirmLeave = false;
        confirmReturnTitle = false;

        MultiplayerMenuStorage.Prefs prefs = MultiplayerMenuStorage.load();
        if ("ride".equals(prefs.lastPlayMode)) {
            joinFleetChoice = com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER;
        } else {
            joinFleetChoice = lastOwnFleetChoice;
        }

        tab = sessionMode ? TAB_SESSION : TAB_JOIN;
        subView = SUB_NONE;
        fadeAlpha = 0f;
        closingFade = false;

        MultiplayerHelperClient.setDefaultPortFromConfig(MultiplayerConfig.get().helperPort);
        helper = MultiplayerHelperClient.session();
        if (helper != null) helper.refresh();
        sinceRefresh = 0f;
        shownVersion = -1;
        shownActionSerial = helper == null ? -1 : helper.snapshot().actionSerial;
        lastBlockedSig = blockedSignature(MultiplayerSession.get());

        if (backdrop != null) attachedTo.removeComponent(backdrop);
        if (overlay != null) attachedTo.removeComponent(overlay);

        startingFleetScroller = null;
        startingFleetScrollMode = "";
        SettingsAPI s = Global.getSettings();
        curW = panelW();
        curH = panelH();
        OverlayPlugin plug = new OverlayPlugin();
        overlay = s.createCustom(curW, curH, plug);
        plug.ownerPanel = overlay;
        center(overlay, curW, curH);
        attachedTo.addComponent(overlay);
        menuOpenFlag = true;
        buildOverlayContents();
    }

    private void closeOverlay() {
        closingFade = true;
        if (fadeAlpha <= 0.01f) finishCloseOverlay();
    }

    private void finishCloseOverlay() {
        if (attachedTo != null) {
            if (overlay != null) attachedTo.removeComponent(overlay);
            if (backdrop != null) attachedTo.removeComponent(backdrop);
        }
        overlay = null;
        backdrop = null;
        startingFleetScroller = null;
        startingFleetScrollMode = "";
        menuOpenFlag = false;
        inSessionMode = false;
        closingFade = false;
        MultiplayerMenuShared.activeButtonSink = null;
        clearFields();
    }

    private void buildOverlayContents() {
        if (overlay == null) return;
        // Capture before removing the old list: rebuilding replaces its native scroller.
        String previousStartingFleetMode = startingFleetScrollMode;
        boolean hadStartingFleetScroller = startingFleetScroller != null;
        float previousStartingFleetY = hadStartingFleetScroller ? startingFleetScroller.getYOffset() : 0f;
        MultiplayerMenuShared.activeButtonSink = new MultiplayerMenuShared.ButtonSink() {
            @Override public void onButton(Object buttonId) {
                if (overlay == null) return;
                try {
                    MultiplayerMenuUI.this.onButton(buttonId);
                } catch (Throwable e) {
                    log.error("Multiplayer: button action failed for " + buttonId, e);
                }
            }
        };
        for (UIComponentAPI c : new ArrayList<UIComponentAPI>(overlay.getChildrenCopy2())) {
            overlay.removeComponent(c);
        }
        // Keep whatever the player typed: a background rebuild must not wipe in-progress fields.
        // Button handlers capture (and drop) the old fields first, so intentional clears still apply.
        captureFields();
        clearFields();
        startingFleetScroller = null;
        startingFleetScrollMode = "";

        if (!inSessionMode && tab != TAB_PROFILE) {
            int activePort = MultiplayerHelperClient.activePort();
            if (loadedProfilePort != -1 && activePort != loadedProfilePort) {
                loadedProfilePort = activePort;
                PlayerProfileConfig.Profile portProf = PlayerProfileConfig.get();
                if (portProf != null) {
                    playerName = portProf.displayName;
                    profilePortrait = portProf.portraitPath;
                    MultiplayerConfig.pinPlayerName(playerName);
                }
            }
        }
        MultiplayerHelperClient.Snapshot snap = helper == null ? null : helper.snapshot();
        boolean on = online(snap);
        List<MultiplayerHelperClient.Save> saves = selectableSaveList(snap == null ? null : snap.saves);
        if (!hostSaveDefaultApplied && !hostSaveChosenByUser && !saves.isEmpty()) {
            selectedSave = defaultHostSave(saves);
            hostSaveDefaultApplied = true;
        }

        // In-Session: captain identity is locked on join — never allow TAB_PROFILE mid-session.
        if (inSessionMode && tab == TAB_PROFILE) {
            tab = TAB_SESSION;
        }

        // 1. Shared header: 54px Multiplayer emblem with title and borderless Helper status
        float hdrY = MARGIN - 2f;
        CustomPanelAPI emblem = MultiplayerMenuShared.addPortraitOrEmblem(overlay, EMBLEM_SPRITE, MARGIN, hdrY, 54f);
        CustomPanelAPI brand = MultiplayerMenuShared.createForwardingCustom(220f, 54f);
        overlay.addComponent(brand).rightOfTop(emblem, 10f);

        TooltipMakerAPI titleEl = brand.createUIElement(220f, 27f, false);
        titleEl.setParaFont(Fonts.ORBITRON_24AABOLD);
        LabelAPI title = titleEl.addPara("Multiplayer", MpUiPrimitives.safeBrightPlayerColor(), 0f);
        placeHeaderLabel(title, 0f);
        brand.addUIElement(titleEl).inTL(0f, 2f);

        boolean checking = (snap != null && !snap.checked);
        String helperBadgeText = on ? "Helper: Connected"
                : (checking ? "Helper: Checking..." : "Helper: Not Running");
        final Color helperBadgeColor = on ? Misc.getPositiveHighlightColor()
                : (checking ? Misc.getGrayColor() : Misc.getNegativeHighlightColor());


        final CustomPanelAPI dot = Global.getSettings().createCustom(6f, 6f, new BaseCustomUIPanelPlugin() {
            private PositionAPI pos;
            @Override public void positionChanged(PositionAPI position) { this.pos = position; }
            @Override public void renderBelow(float alphaMult) {
                if (pos == null) return;
                GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_CURRENT_BIT);
                try {
                    GL11.glEnable(GL11.GL_BLEND);
                    GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                    GL11.glDisable(GL11.GL_TEXTURE_2D);
                    float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
                    GL11.glColor4f(helperBadgeColor.getRed() / 255f, helperBadgeColor.getGreen() / 255f,
                            helperBadgeColor.getBlue() / 255f, a);
                    float cx = pos.getX() + pos.getWidth() * 0.5f;
                    float cy = pos.getY() + pos.getHeight() * 0.5f;
                    GL11.glBegin(GL11.GL_TRIANGLE_FAN);
                    GL11.glVertex2f(cx, cy);
                    for (int i = 0; i <= 20; i++) {
                        double angle = i * Math.PI * 2.0 / 20.0;
                        GL11.glVertex2f(cx + (float) Math.cos(angle) * 3f, cy + (float) Math.sin(angle) * 3f);
                    }
                    GL11.glEnd();
                } finally {
                    GL11.glPopAttrib();
                }
            }
        });
        CustomPanelAPI statusRow = MultiplayerMenuShared.createForwardingCustom(220f, 18f);
        brand.addComponent(statusRow).belowLeft(titleEl, 5f);
        TooltipMakerAPI statusEl = statusRow.createUIElement(208f, 18f, false);
        statusEl.setParaFont(Fonts.DEFAULT_SMALL);
        LabelAPI statusLabel = statusEl.addPara(helperBadgeText, helperBadgeColor, 0f);
        placeHeaderLabel(statusLabel, 0f);
        statusRow.addComponent(dot).inTL(0f, 5f);
        statusRow.addUIElement(statusEl).inTL(12f, 0f);

        // Top-right Profile box: Main-Menu ONLY shortcut to the Profile tab.
        if (!inSessionMode) {
            buildProfileHeaderBox();
        }

        boolean pendingJoin = isPendingJoin(snap);
        if (pendingJoin && subView == SUB_NONE && !inSessionMode) {
            subView = SUB_DOWNLOAD;
        }

        // 2. Vanilla CutStyle.TOP tab bar (Main Menu: Join Game, Host Game, Profile; In-Session: Session only)
        float tabY = MARGIN + HEADER_H;
        if (subView == SUB_NONE) {
            if (inSessionMode) {
                addTopTab(MARGIN, tabY, 150f, "Session", BTN_TAB_SESSION, tab == TAB_SESSION);
            } else {
                addTopTab(MARGIN, tabY, 150f, "Join Game", BTN_TAB_JOIN, tab == TAB_JOIN);
                addTopTab(MARGIN + 156f, tabY, 150f, "Host Game", BTN_TAB_HOST, tab == TAB_HOST);
                addTopTab(MARGIN + 312f, tabY, 150f, "Profile", BTN_TAB_PROFILE, tab == TAB_PROFILE);
            }
        }

        // 3. Main body area
        float bodyW = curW - MARGIN * 2f;
        float bodyH = Math.max(120f, curH - BODY_TOP - FOOTER_H - MARGIN);
        CustomPanelAPI body = MultiplayerMenuShared.createForwardingCustom(bodyW, bodyH);
        overlay.addComponent(body).inTL(MARGIN, BODY_TOP);

        if (subView == SUB_CONNECTION_SETTINGS) {
            MultiplayerInSessionView.ConnFields cf = MultiplayerInSessionView.buildConnectionSettings(
                    body, bodyW, bodyH, formRole, lanHost, lanPort, lanPassword, helperPortText,
                    debugBundleBusy, debugBundleNote, debugBundleNoteError);
            hostField = cf.hostField;
            portField = cf.portField;
            lanPasswordField = cf.passwordField;
            helperPortField = cf.helperPortField;
        } else if (subView == SUB_CHOOSE_PLAY_MODE) {
            MultiplayerHelperClient.Lobby sel = findSelectedLobby(snap);
            String rName = sel != null ? lobbyDisplayName(sel) : clean(joinCode).trim();
            startingFleetScroller = MultiplayerJoinView.buildChoosePlayMode(body, bodyW, bodyH, rName, joinFleetChoice, joinImportSave, saves,
                    joinStarterPreset, StarterShipCatalog.discoverOrFallback());
            if (startingFleetScroller != null) startingFleetScrollMode = joinFleetChoice;
        } else if (subView == SUB_COMPARE_MODS) {
            MultiplayerJoinView.buildCompareMods(body, bodyW, bodyH, findSelectedLobby(snap), lastMismatchReport);
        } else if (subView == SUB_DOWNLOAD) {
            MultiplayerJoinView.buildDownloadProgress(body, bodyW, bodyH, snap == null ? null : snap.status, joinNote, joinNoteError);
        } else if (subView == SUB_NOTICE) {
            MultiplayerJoinView.buildNotice(body, bodyW, bodyH, noticeTitle, noticeMessage);
        } else if (!inSessionMode && tab == TAB_PROFILE) {
            playerNameField = MultiplayerProfileView.build(body, bodyW, bodyH, playerName, profilePortrait, profilePortraits, profileNote);
        } else if (tab == TAB_SESSION || inSessionMode) {
            String code = !hostedRoomCode.isEmpty() ? hostedRoomCode
                    : (snap != null && snap.status != null ? snap.status.roomCode : "");
            boolean distressActive = false;
            try { distressActive = MapPingController.get().isLocalDistressActive(System.currentTimeMillis()); }
            catch (RuntimeException ignored) {}
            MultiplayerInSessionView.SessionFields sf = MultiplayerInSessionView.buildSession(
                    body, bodyW, bodyH, MultiplayerSession.get(), code, copyNote, copyNoteError,
                    kickTargetPeerId, kickTargetName, kickBlockRejoin, kickReason, confirmLeave, confirmReturnTitle,
                    debugBundleBusy, debugBundleNote, debugBundleNoteError, distressActive);
            kickReasonField = sf.kickReasonField;
        } else if (tab == TAB_HOST) {
            String hostSt = snap == null || snap.status == null ? "" : snap.status.state;
            boolean hostingNow = on && ("hosting".equals(hostSt) || !hostedRoomCode.isEmpty());
            String code = !hostedRoomCode.isEmpty() ? hostedRoomCode
                    : (snap != null && snap.status != null ? snap.status.roomCode : "");
            MultiplayerHostView.HostFields hf = MultiplayerHostView.build(
                    body, bodyW, bodyH, on, hostingNow, code, copyNote, copyNoteError,
                    saves, selectedSave, roomName, hostRequirePassword, hostPassword,
                    showMoreHostSettings, hostMaxPlayers, hostNote, hostNoteError);
            roomNameField = hf.roomNameField;
            hostPasswordField = hf.passwordField;
        } else {
            MultiplayerJoinView.JoinFields jf = MultiplayerJoinView.buildMain(
                    body, bodyW, bodyH, snap, on, searchQuery, joinCode, joinPassword,
                    joinNote, joinNoteError, MultiplayerMenuStorage.load());
            searchField = jf.searchField;
            joinCodeField = jf.codeField;
            joinPasswordField = jf.passwordField;
        }

        // 4. Fixed bottom footer: Back/Close + Connection Settings on left, single primary action on right
        buildFooter(snap, on);

        // Keep the same Starting Fleet list anchored across selection and background refreshes.
        if (hadStartingFleetScroller && startingFleetScroller != null
                && previousStartingFleetMode.equals(startingFleetScrollMode)) {
            startingFleetScroller.setYOffset(previousStartingFleetY);
        }
    }

    private static void placeHeaderLabel(LabelAPI label, float x) {
        label.getPosition().inTL(x, 0f);
        label.getPosition().setXAlignOffset(0f);
    }

    private static float headerTextWidth(TooltipMakerAPI measure, String text, boolean large) {
        if (text == null || text.isEmpty()) return 0f;
        float width = -1f;
        try { width = measure.computeStringWidth(text); } catch (Throwable ignored) {}
        if (width > 0f && !Float.isInfinite(width)) return width;
        // Conservative estimate when native font metrics are unavailable (headless tests).
        float estimate = 0f;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            float w;
            if (cp == ' ') w = 4f;
            else if (cp == 'i' || cp == 'l' || cp == 'I' || cp == '.' || cp == ',' || cp == '\'') w = 4f;
            else if (cp == 'W' || cp == 'M' || cp == '@' || cp == '%' || cp > 255) w = 14f;
            else if (Character.isUpperCase(cp) || cp == 'm' || cp == 'w') w = 11f;
            else w = 8f;
            estimate += large ? w * 1.35f : w;
        }
        return estimate;
    }

    private static List<String> wrapHeaderName(TooltipMakerAPI measure, String name, float avail) {
        List<String> lines = new ArrayList<String>();
        String rest = name.trim();
        while (!rest.isEmpty()) {
            if (headerTextWidth(measure, rest, false) <= avail) {
                lines.add(rest);
                break;
            }
            int end = 0;
            int lastSpace = -1;
            while (end < rest.length()) {
                int next = end + Character.charCount(rest.codePointAt(end));
                if (headerTextWidth(measure, rest.substring(0, next), false) > avail) break;
                if (rest.charAt(end) == ' ') lastSpace = end;
                end = next;
            }
            if (end == 0) end = Character.charCount(rest.codePointAt(0));
            int cut = lastSpace > 0 && end < rest.length() && rest.charAt(end) != ' ' ? lastSpace : end;
            lines.add(rest.substring(0, cut).trim());
            rest = rest.substring(cut).trim();
        }
        if (lines.size() > 3) {
            String last = lines.get(2);
            while (!last.isEmpty() && headerTextWidth(measure, last + "...", false) > avail) {
                last = last.substring(0, last.offsetByCodePoints(last.length(), -1));
            }
            lines = new ArrayList<String>(lines.subList(0, 2));
            lines.add(last.trim() + "...");
        }
        return lines;
    }

    private void buildProfileHeaderBox() {
        final String shownName = PlayerProfileConfig.sanitizeDisplayName(playerName, PlayerProfileConfig.localCaptainName(), null);
        final float chipH = 86f;
        final float portraitSize = 72f;
        final float portraitPad = 7f;
        final float textLeft = 10f;
        final float textGap = 8f;
        final float overhead = textLeft + textGap + portraitSize + portraitPad;

        TooltipMakerAPI largeMeasure = overlay.createUIElement(100f, 24f, false);
        largeMeasure.setParaFont(Fonts.INSIGNIA_LARGE);
        final TooltipMakerAPI measure = overlay.createUIElement(100f, 24f, false);
        measure.setParaFont(Fonts.DEFAULT_SMALL);

        float panelWidth = computePanelW(Global.getSettings().getScreenWidth());
        float tabsRight = MARGIN + 3f * 150f + 12f;
        float maxW = Math.max(196f, Math.min(280f, panelWidth - MARGIN - tabsRight - 12f));

        boolean large = headerTextWidth(largeMeasure, shownName, true) <= 196f - overhead;
        float naturalW = (float) Math.ceil(headerTextWidth(measure, shownName, false) + overhead);
        final float chipW = large ? 196f : Math.max(196f, Math.min(maxW, naturalW));
        final float textW = chipW - overhead;
        final List<String> lines;
        if (large) {
            lines = new ArrayList<String>();
            lines.add(shownName);
        } else {
            lines = wrapHeaderName(measure, shownName, textW);
        }

        final boolean active = tab == TAB_PROFILE;
        final Color fill = active ? new Color(18, 66, 82, 240) : new Color(12, 43, 53, 240);
        final Color border = active ? MultiplayerMenuShared.CARD_SEL_BORDER : MpUiPrimitives.safeBasePlayerColor();
        CustomPanelAPI chip = Global.getSettings().createCustom(chipW, chipH, new BaseCustomUIPanelPlugin() {
            private PositionAPI pos;
            @Override public void positionChanged(PositionAPI position) { this.pos = position; }
            @Override public void renderBelow(float alphaMult) {
                if (pos == null) return;
                MultiplayerMenuShared.drawCrispBox(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(),
                        fill, null, alphaMult);
            }
            @Override public void render(float alphaMult) {
                if (pos == null) return;
                MultiplayerMenuShared.drawCrispRectOutline(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(),
                        1f, border, alphaMult);
            }
            @Override public void buttonPressed(Object buttonId) {
                MultiplayerMenuShared.ButtonSink sink = MultiplayerMenuShared.activeButtonSink;
                if (sink != null) sink.onButton(buttonId);
            }
        });
        float chipTop = MARGIN + HEADER_H + (TAB_BAR_H - 2f) - chipH;
        overlay.addComponent(chip).inTR(MARGIN, chipTop);

        TooltipMakerAPI bt = chip.createUIElement(chipW - 4f, chipH - 4f, false);
        Color fg = active ? MultiplayerMenuShared.ACTIVE_TEXT : MpUiPrimitives.safeBrightPlayerColor();
        ButtonAPI chipBtn = bt.addButton("", BTN_EDIT_PROFILE, fg, fill, Alignment.MID, CutStyle.NONE,
                chipW - 4f, chipH - 4f, 0f);
        chipBtn.setShortcut(Keyboard.KEY_NONE, false);
        chipBtn.getPosition().inTL(0f, 0f);
        // Keep the dark teal fill on hover; the active border still indicates selection.
        chipBtn.setHighlightBrightness(0f);
        chipBtn.setGlowBrightness(0f);
        final String hoverText = shownName + " - Edit captain profile (name & portrait)";
        bt.addTooltipTo(new TooltipMakerAPI.TooltipCreator() {
            @Override public boolean isTooltipExpandable(Object tooltipParam) { return false; }
            @Override public float getTooltipWidth(Object tooltipParam) { return 240f; }
            @Override public void createTooltip(TooltipMakerAPI tooltip, boolean expanded, Object tooltipParam) {
                tooltip.addPara(hoverText, Misc.getHighlightColor(), 0f);
            }
        }, chipBtn, TooltipMakerAPI.TooltipLocation.LEFT);
        chip.addUIElement(bt).inTL(2f, 2f);

        CustomPanelAPI portrait = MultiplayerMenuShared.addFramedPortrait(chip, profilePortrait,
                chipW - portraitPad - portraitSize, portraitPad, portraitSize, border);
        portrait.getPosition().inBR(portraitPad, portraitPad);

        float lineH = large ? 21f : 18f;
        float totalH = lines.size() * lineH;
        float y = Math.round((chipH - totalH) * 0.5f);
        for (String line : lines) {
            TooltipMakerAPI nt = chip.createUIElement(textW, lineH, false);
            nt.setParaFont(large ? Fonts.INSIGNIA_LARGE : Fonts.DEFAULT_SMALL);
            LabelAPI label = nt.addPara(line, fg, 0f);
            float lw = headerTextWidth(large ? largeMeasure : measure, line, large);
            placeHeaderLabel(label, 0f);
            // Center the containing element: vanilla resets a label's own position when its tooltip is attached.
            float offset = Math.max(0f, Math.round((textW - lw) * 0.5f));
            chip.addUIElement(nt).inTL(textLeft + offset, y);
            y += lineH;
        }
    }

    private void addTopTab(float x, float y, float w, String label, Object id, boolean active) {
        TooltipMakerAPI t = overlay.createUIElement(w + 10f, TAB_BAR_H, false);
        ButtonAPI b = MultiplayerMenuShared.vanillaBtn(t, label, id, w, TAB_BAR_H - 2f, 0f, CutStyle.TOP, active, active);
        b.setChecked(active);
        if (active) b.highlight(); else b.unhighlight();
        b.getPosition().inTL(0f, 0f);
        overlay.addUIElement(t).inTL(x, y);
    }

    private void buildFooter(MultiplayerHelperClient.Snapshot snap, boolean on) {
        float fy = curH - MARGIN - 30f;
        boolean inSub = subView != SUB_NONE;

        // Left footer button: Back (when in a sub-view), Close (in-session), or Back to Main Menu (main menu)
        float leftW = inSub ? 120f : (inSessionMode ? 120f : 176f);
        String leftLabel = inSub ? "Back" : (inSessionMode ? "Close" : "Back to Main Menu");
        Object leftId = inSub ? BTN_BACK_SUB : BTN_CLOSE;
        TooltipMakerAPI fl = overlay.createUIElement(leftW + 10f, 30f, false);
        ButtonAPI bl = MultiplayerMenuShared.vanillaBtn(fl, leftLabel, leftId, leftW, 28f, 0f, CutStyle.ALL, false, false);
        bl.getPosition().inTL(0f, 0f);
        overlay.addUIElement(fl).inTL(MARGIN, fy);

        // Connection Settings tucked neatly in the footer (not a top-level tab)
        if (!inSub) {
            float cw = 176f;
            TooltipMakerAPI fc = overlay.createUIElement(cw + 10f, 30f, false);
            ButtonAPI bc = MultiplayerMenuShared.vanillaBtn(fc, "Connection Settings", BTN_CONN_SETTINGS, cw, 28f, 0f, CutStyle.ALL, false, false);
            bc.getPosition().inTL(0f, 0f);
            overlay.addUIElement(fc).inTL(MARGIN + leftW + 10f, fy);
        }

        // Right footer: single highlighted primary action
        boolean busy = snap != null && !snap.busyAction.isEmpty();
        if (subView == SUB_DOWNLOAD) {
            TooltipMakerAPI fr = overlay.createUIElement(158f, 30f, false);
            ButtonAPI b = MultiplayerMenuShared.vanillaBtn(fr, "Cancel", MultiplayerJoinView.BTN_CANCEL_JOIN, 148f, 28f, 0f, CutStyle.ALL, false, false);
            b.getPosition().inTL(0f, 0f);
            b.setEnabled(snap == null || !"cancel".equals(snap.busyAction));
            overlay.addUIElement(fr).inTR(MARGIN, fy);
        } else if (subView == SUB_CHOOSE_PLAY_MODE) {
            TooltipMakerAPI fr = overlay.createUIElement(166f, 30f, false);
            ButtonAPI b = MultiplayerMenuShared.footerActionBtn(fr, "Join Game", BTN_CONFIRM_JOIN, 156f, 28f, on && !busy, false);
            b.getPosition().inTL(0f, 0f);
            overlay.addUIElement(fr).inTR(MARGIN, fy);
        } else if (!inSub && !inSessionMode && tab == TAB_JOIN) {
            boolean canJoin = on && !busy && !clean(joinCode).trim().isEmpty();
            TooltipMakerAPI fr = overlay.createUIElement(166f, 30f, false);
            ButtonAPI b = MultiplayerMenuShared.footerActionBtn(fr, "Join Game", BTN_PRIMARY_JOIN, 156f, 28f, canJoin, false);
            b.getPosition().inTL(0f, 0f);
            overlay.addUIElement(fr).inTR(MARGIN, fy);
        } else if (!inSub && !inSessionMode && tab == TAB_HOST) {
            boolean hosting = isHosting();
            boolean canAct = on && !busy;
            TooltipMakerAPI fr = overlay.createUIElement(174f, 30f, false);
            ButtonAPI b = MultiplayerMenuShared.footerActionBtn(fr, hosting ? "Stop Hosting" : "Start Hosting",
                    BTN_PRIMARY_HOST, 164f, 28f, canAct, hosting);
            b.getPosition().inTL(0f, 0f);
            overlay.addUIElement(fr).inTR(MARGIN, fy);
        } else if (!inSub && !inSessionMode && tab == TAB_PROFILE) {
            TooltipMakerAPI fr = overlay.createUIElement(166f, 30f, false);
            ButtonAPI b = MultiplayerMenuShared.footerActionBtn(fr, "Save Profile", MultiplayerProfileView.BTN_SAVE_PROFILE, 156f, 28f, true, false);
            b.getPosition().inTL(0f, 0f);
            overlay.addUIElement(fr).inTR(MARGIN, fy);
        }
    }

    private void onButton(Object buttonId) {
        captureFields();
        String id = buttonId == null ? "" : buttonId.toString();

        if (BTN_CLOSE.equals(buttonId)) {
            closeOverlay();
            return;
        }
        if (BTN_BACK_SUB.equals(buttonId) || MultiplayerJoinView.BTN_BACK_TO_JOIN.equals(id)) {
            subView = SUB_NONE;
            buildOverlayContents();
            return;
        }
        if (BTN_TAB_JOIN.equals(buttonId)) { tab = TAB_JOIN; subView = SUB_NONE; buildOverlayContents(); return; }
        if (BTN_TAB_HOST.equals(buttonId)) { tab = TAB_HOST; subView = SUB_NONE; buildOverlayContents(); return; }
        if (BTN_TAB_PROFILE.equals(buttonId) || BTN_EDIT_PROFILE.equals(buttonId)) {
            if (inSessionMode) return;
            tab = TAB_PROFILE; subView = SUB_NONE; buildOverlayContents(); return;
        }
        if (BTN_TAB_SESSION.equals(buttonId)) { tab = TAB_SESSION; subView = SUB_NONE; buildOverlayContents(); return; }
        if (BTN_CONN_SETTINGS.equals(buttonId)) { subView = SUB_CONNECTION_SETTINGS; buildOverlayContents(); return; }

        // Join view actions
        if (MultiplayerJoinView.BTN_REFRESH_LIST.equals(id)) {
            if (helper != null) helper.refresh();
            buildOverlayContents();
            return;
        }
        if (MultiplayerJoinView.BTN_FIND_CODE.equals(id)) {
            joinCode = clean(joinCode).trim();
            if (!joinCode.isEmpty()) {
                joinNote = "";
                subView = SUB_CHOOSE_PLAY_MODE;
            }
            buildOverlayContents();
            return;
        }
        if (MultiplayerJoinView.BTN_REJOIN_LAST.equals(id)) {
            MultiplayerMenuStorage.Prefs p = MultiplayerMenuStorage.load();
            if (!p.lastRoomCode.isEmpty()) {
                joinCode = p.lastRoomCode;
                joinPassword = "";
                subView = SUB_CHOOSE_PLAY_MODE;
            }
            buildOverlayContents();
            return;
        }
        if (MultiplayerJoinView.BTN_FORGET_LAST.equals(id)) {
            MultiplayerMenuStorage.forgetLastRoom();
            buildOverlayContents();
            return;
        }
        if (id.startsWith(MultiplayerJoinView.LOBBY_PREFIX)) {
            selectLobby(id.substring(MultiplayerJoinView.LOBBY_PREFIX.length()));
            buildOverlayContents();
            return;
        }
        if (MultiplayerJoinView.BTN_COMPARE_MODS.equals(id)) {
            MultiplayerHelperClient.Lobby compared = helper == null ? null : findSelectedLobby(helper.snapshot());
            log.info("Multiplayer " + MultiplayerModPlugin.MOD_VERSION + ": Compare Mods opened, compatibility="
                    + MultiplayerMenuShared.modMatchState(compared) + ", hostModList="
                    + (MultiplayerMenuShared.hasHostModList(compared) ? "available" : "unavailable"));
            lastMismatchReport = null;
            subView = SUB_COMPARE_MODS;
            buildOverlayContents();
            return;
        }
        if (BTN_PRIMARY_JOIN.equals(buttonId)) {
            MultiplayerHelperClient.Lobby selected = helper == null ? null : findSelectedLobby(helper.snapshot());
            if (clean(joinCode).trim().isEmpty()) {
                joinNote = "Pick a game from the list or enter a room code.";
                joinNoteError = true;
            } else if (requiresPassword(selected, joinPassword)) {
                joinNote = "This game requires a password.";
                joinNoteError = true;
                log.info("Multiplayer: Join Game stopped because the selected game requires a password");
            } else {
                if ("This game requires a password.".equals(joinNote)) {
                    joinNote = "";
                    joinNoteError = false;
                }
                subView = SUB_CHOOSE_PLAY_MODE;
            }
            buildOverlayContents();
            return;
        }
        if (MultiplayerJoinView.BTN_CHOOSE_RIDE.equals(id)) {
            joinFleetChoice = com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER;
            MultiplayerMenuStorage.rememberPlayMode(true);
            buildOverlayContents();
            return;
        }
        if (MultiplayerJoinView.BTN_CHOOSE_OWN.equals(id)) {
            joinFleetChoice = lastOwnFleetChoice;
            MultiplayerMenuStorage.rememberPlayMode(false);
            buildOverlayContents();
            return;
        }
        if (MultiplayerJoinView.BTN_CHOOSE_SPECTATE.equals(id)) {
            joinFleetChoice = com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_SPECTATOR;
            buildOverlayContents();
            return;
        }
        if (MultiplayerJoinView.BTN_FLEET_CLONE.equals(id)) {
            joinFleetChoice = "clone"; lastOwnFleetChoice = "clone"; buildOverlayContents(); return;
        }
        if (MultiplayerJoinView.BTN_FLEET_FRESH.equals(id)) {
            joinFleetChoice = "fresh"; lastOwnFleetChoice = "fresh";
            if (joinStarterPreset == null || joinStarterPreset.isEmpty()) {
                List<StarterShipCatalog.StarterShip> presets = StarterShipCatalog.discoverOrFallback();
                if (!presets.isEmpty()) joinStarterPreset = presets.get(0).optionId;
            }
            buildOverlayContents(); return;
        }
        if (id.startsWith(MultiplayerJoinView.PRESET_PREFIX)) {
            joinStarterPreset = id.substring(MultiplayerJoinView.PRESET_PREFIX.length());
            joinFleetChoice = "fresh";
            lastOwnFleetChoice = "fresh";
            buildOverlayContents();
            return;
        }
        if (MultiplayerJoinView.BTN_FLEET_IMPORT.equals(id)) {
            joinFleetChoice = "import"; lastOwnFleetChoice = "import";
            MultiplayerHelperClient.Snapshot s = helper == null ? null : helper.snapshot();
            List<MultiplayerHelperClient.Save> saves = selectableSaveList(s == null ? null : s.saves);
            if ((joinImportSave == null || joinImportSave.isEmpty()) && !saves.isEmpty()) {
                joinImportSave = saves.get(0).name;
            }
            buildOverlayContents();
            return;
        }
        if (id.startsWith(MultiplayerJoinView.IMPORT_SAVE_PREFIX)) {
            joinImportSave = id.substring(MultiplayerJoinView.IMPORT_SAVE_PREFIX.length());
            joinFleetChoice = "import";
            lastOwnFleetChoice = "import";
            buildOverlayContents();
            return;
        }
        if (BTN_CONFIRM_JOIN.equals(buttonId)) {
            startJoin();
            return;
        }
        if (MultiplayerJoinView.BTN_CANCEL_JOIN.equals(id)) {
            if (helper != null) helper.cancelJoin();
            subView = SUB_NONE;
            buildOverlayContents();
            return;
        }

        // Host view actions
        if (id.startsWith(MultiplayerHostView.SAVE_PREFIX)) {
            selectedSave = id.substring(MultiplayerHostView.SAVE_PREFIX.length());
            hostSaveChosenByUser = true;
            buildOverlayContents();
            return;
        }
        if (MultiplayerHostView.BTN_REQUIRE_PW.equals(id)) {
            hostRequirePassword = !hostRequirePassword;
            if (!hostRequirePassword) hostPassword = "";
            buildOverlayContents();
            return;
        }
        if (MultiplayerHostView.BTN_MORE_SETTINGS.equals(id)) { showMoreHostSettings = !showMoreHostSettings; buildOverlayContents(); return; }
        if (MultiplayerHostView.BTN_MAX_PLAYERS.equals(id)) {
            hostMaxPlayers = hostMaxPlayers >= 8 ? 2 : (hostMaxPlayers + 1);
            buildOverlayContents();
            return;
        }
        if (MultiplayerHostView.BTN_SHARED_RADAR.equals(id)) {
            MultiplayerConfig c = MultiplayerConfig.get();
            c.hostSharedRadar = !c.hostSharedRadar;
            buildOverlayContents();
            return;
        }
        if (BTN_PRIMARY_HOST.equals(buttonId)) {
            if (isHosting()) stopHosting();
            else startHosting();
            return;
        }
        if (MultiplayerHostView.BTN_COPY_CODE.equals(id) || MultiplayerInSessionView.BTN_COPY_CODE.equals(id)) {
            copyRoomCode();
            return;
        }

        // Profile view actions
        if (id.startsWith(MultiplayerProfileView.PORTRAIT_PREFIX)) {
            try {
                int idx = Integer.parseInt(id.substring(MultiplayerProfileView.PORTRAIT_PREFIX.length()));
                if (idx >= 0 && idx < profilePortraits.size()) {
                    profilePortrait = profilePortraits.get(idx);
                    profileNote = "";
                }
            } catch (NumberFormatException ignored) {}
            buildOverlayContents();
            return;
        }
        if (MultiplayerProfileView.BTN_RANDOM_PORTRAIT.equals(id)) {
            if (!profilePortraits.isEmpty()) {
                profilePortrait = profilePortraits.get(new Random().nextInt(profilePortraits.size()));
                profileNote = "";
            }
            buildOverlayContents();
            return;
        }
        if (MultiplayerProfileView.BTN_SAVE_PROFILE.equals(id)) {
            saveProfileFromMenu(true);
            buildOverlayContents();
            return;
        }

        // In-session & connection settings actions
        if (MultiplayerInSessionView.BTN_PING_LOCATION.equals(id)) {
            try { MapPingController.get().sendLocalPing(Global.getSector(), MultiplayerSession.get(), false, ""); }
            catch (RuntimeException ignored) {}
            return;
        }
        if (MultiplayerInSessionView.BTN_DISTRESS_BEACON.equals(id)) {
            try {
                MapPingController pings = MapPingController.get();
                if (pings.isLocalDistressActive(System.currentTimeMillis())) {
                    pings.clearLocalDistress();
                } else {
                    pings.sendLocalPing(Global.getSector(), MultiplayerSession.get(), true, "");
                }
            } catch (RuntimeException ignored) {}
            buildOverlayContents();
            return;
        }
        if (MultiplayerInSessionView.BTN_SHOW_TEAMMATE_CONTRACTS.equals(id)) {
            boolean next = !MultiplayerConfig.get().isShowTeammateContracts();
            MultiplayerConfig.setShowTeammateContracts(next);
            SharedMissionController.get().refreshMirroredIntelCards(Global.getSector());
            buildOverlayContents();
            return;
        }
        if (MultiplayerInSessionView.BTN_DEBUG_BUNDLE.equals(id)) {
            saveDebugBundleFromMenu();
            buildOverlayContents();
            return;
        }
        if (id.startsWith(MultiplayerInSessionView.KICK_ASK_PREFIX)) {
            kickTargetPeerId = id.substring(MultiplayerInSessionView.KICK_ASK_PREFIX.length());
            kickTargetName = MultiplayerSession.get().displayNameForPeer(kickTargetPeerId);
            kickBlockRejoin = false;
            kickReason = "";
            buildOverlayContents();
            return;
        }
        if (MultiplayerInSessionView.BTN_KICK_BLOCK_TOGGLE.equals(id)) {
            kickBlockRejoin = !kickBlockRejoin;
            buildOverlayContents();
            return;
        }
        if (MultiplayerInSessionView.BTN_KICK_CONFIRM.equals(id)) {
            if (!kickTargetPeerId.isEmpty()) {
                MultiplayerSession.get().kickPeer(kickTargetPeerId, kickBlockRejoin, kickReason);
            }
            kickTargetPeerId = "";
            kickTargetName = "";
            kickBlockRejoin = false;
            kickReason = "";
            buildOverlayContents();
            return;
        }
        if (MultiplayerInSessionView.BTN_KICK_CANCEL.equals(id)) {
            kickTargetPeerId = "";
            kickTargetName = "";
            kickReason = "";
            buildOverlayContents();
            return;
        }
        if (id.startsWith(MultiplayerInSessionView.UNBLOCK_PREFIX)) {
            String key = id.substring(MultiplayerInSessionView.UNBLOCK_PREFIX.length());
            MultiplayerSession.get().unblockBlockedPlayer(key);
            lastBlockedSig = blockedSignature(MultiplayerSession.get());
            buildOverlayContents();
            return;
        }
        if (MultiplayerInSessionView.BTN_LEAVE_ASK.equals(id)) { confirmLeave = true; confirmReturnTitle = false; buildOverlayContents(); return; }
        if (MultiplayerInSessionView.BTN_LEAVE_CANCEL.equals(id)) { confirmLeave = false; buildOverlayContents(); return; }
        if (MultiplayerInSessionView.BTN_LEAVE_CONFIRM.equals(id)) {
            confirmLeave = false;
            try { RollingExitBackupController.get().triggerOnGracefulExitIfNeeded(Global.getSector()); } catch (RuntimeException ignored) {}
            if (MultiplayerSession.get().isHostSide()) {
                if (helper != null) helper.hostStop();
                hostedRoomCode = "";
            } else {
                if (helper != null) helper.leave();
            }
            MultiplayerSession.get().leaveToMainMenu();
            finishCloseOverlay();
            return;
        }
        if (MultiplayerInSessionView.BTN_RETURN_TITLE_ASK.equals(id)) {
            confirmReturnTitle = true;
            confirmLeave = false;
            buildOverlayContents();
            return;
        }
        if (MultiplayerInSessionView.BTN_RETURN_TITLE_CANCEL.equals(id)) {
            confirmReturnTitle = false;
            buildOverlayContents();
            return;
        }
        if (MultiplayerInSessionView.BTN_RETURN_TITLE.equals(id) || MultiplayerInSessionView.BTN_RETURN_TITLE_CONFIRM.equals(id)) {
            confirmReturnTitle = false;
            try { RollingExitBackupController.get().triggerOnGracefulExitIfNeeded(Global.getSector()); } catch (RuntimeException ignored) {}
            if (helper != null) {
                if (MultiplayerSession.get().isHostSide()) helper.hostStop();
                else helper.leave();
            }
            MultiplayerSession.get().leaveToMainMenu();
            finishCloseOverlay();
            try { if (!Global.getSector().getCampaignUI().cmdSaveAndExit()) Global.getSector().getCampaignUI().cmdExitWithoutSaving(); } catch (RuntimeException ignored) {}
            return;
        }
        if (MultiplayerInSessionView.BTN_ROLE.equals(id)) {
            if (MultiplayerConfig.ROLE_AUTO.equals(formRole)) formRole = MultiplayerConfig.ROLE_COMMANDER;
            else if (MultiplayerConfig.ROLE_COMMANDER.equals(formRole)) formRole = MultiplayerConfig.ROLE_OFFICER;
            else formRole = MultiplayerConfig.ROLE_AUTO;
            buildOverlayContents();
            return;
        }
        if (MultiplayerInSessionView.BTN_CHAT_HOTKEY.equals(id)) {
            MultiplayerConfig.cycleChatHotkey();
            buildOverlayContents();
            return;
        }
        if (MultiplayerInSessionView.BTN_SAVE_CONN.equals(id)) {
            saveConnectionSettings();
            subView = SUB_NONE;
            buildOverlayContents();
        }
    }

    private void selectLobby(String index) {
        try {
            int i = Integer.parseInt(index);
            MultiplayerHelperClient.Snapshot s = helper == null ? null : helper.snapshot();
            if (s != null && i >= 0 && i < s.lobbies.size()) {
                String code = s.lobbies.get(i).roomCode;
                if (!code.equals(clean(joinCode).trim())) {
                    joinPassword = "";
                    joinPasswordField = null;
                }
                joinCode = code;
                joinNote = "";
            }
        } catch (NumberFormatException ignored) {}
    }

    static boolean requiresPassword(MultiplayerHelperClient.Lobby selected, String joinPassword) {
        return selected != null && selected.hasPassword && clean(joinPassword).trim().isEmpty();
    }

    private MultiplayerHelperClient.Lobby findSelectedLobby(MultiplayerHelperClient.Snapshot snap) {
        if (snap == null || snap.lobbies == null) return null;
        String code = clean(joinCode).trim();
        if (code.isEmpty()) return null;
        for (MultiplayerHelperClient.Lobby l : snap.lobbies) {
            if (code.equalsIgnoreCase(l.roomCode)) return l;
        }
        return null;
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
            subView = SUB_NONE;
        } else if (code.isEmpty()) {
            joinNote = "Pick a game from the list or enter a room code.";
            joinNoteError = true;
            subView = SUB_NONE;
        } else {
            joinedReady = false;
            joinNote = "Connecting to host...";
            saveProfileFromMenu(false);
            boolean rider = com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equals(joinFleetChoice);
            MultiplayerMenuStorage.rememberPlayMode(rider);
            MultiplayerConfig.pinGuestStartChoice(joinFleetChoice,
                    "import".equals(joinFleetChoice) ? joinImportSave : "",
                    rider ? joinRiderShipPref : "",
                    "fresh".equals(joinFleetChoice) ? joinStarterPreset : "");
            MultiplayerConfig.persistGuestStartChoice();
            MultiplayerHelperClient.Lobby sel = findSelectedLobby(helper.snapshot());
            String rName = sel != null ? lobbyDisplayName(sel) : code;
            if (sel != null) {
                MultiplayerConfig.pinLobbyMeta(rName);
            }
            // Remember room code & room name locally — NEVER passwords!
            MultiplayerMenuStorage.rememberLastRoom(code, rName);
            subView = SUB_DOWNLOAD;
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
            boolean[] fresh = new boolean[1];
            List<MultiplayerHelperClient.Save> liveSaves = selectableSaveList(helper.refreshSavesNow(fresh));
            if (fresh[0] && !NEW_GAME.equals(selectedSave) && findSaveByName(liveSaves, selectedSave) == null) {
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
            MultiplayerConfig.pinLobbyMeta(name);
            MultiplayerConfig.pinMaxPlayers(hostMaxPlayers);
            hostNote = "Starting your game...";
            MultiplayerConfig hcfg = MultiplayerConfig.get();
            boolean newGame = NEW_GAME.equals(selectedSave);
            pendingHostNewGame = newGame;
            pendingHostSaveName = newGame ? "" : clean(selectedSave).trim();
            String pw = hostRequirePassword ? clean(hostPassword) : "";
            helper.hostStart(name, hostName, selectedSave, true, pw, version, MultiplayerConfig.DUELS_ALLOWED, hostMaxPlayers,
                    hcfg.hostSharedRadar, hcfg.hostSharedSurveys, hcfg.hostLootSplit, newGame);
        }
        buildOverlayContents();
    }

    private void stopHosting() {
        if (helper != null) helper.hostStop();
        pendingHostNewGame = false;
        pendingHostSaveName = "";
        hostedRoomCode = "";
        hostNote = "Stopping...";
        hostNoteError = false;
        buildOverlayContents();
    }

    private void saveProfileFromMenu(boolean explicit) {
        if (inSessionMode) return;
        PlayerProfileConfig.Profile saved = PlayerProfileConfig.save(playerName, profilePortrait);
        if (saved != null) {
            playerName = saved.displayName;
            profilePortrait = saved.portraitPath;
            if (explicit) profileNote = "Profile saved.";
        }
    }

    private void saveConnectionSettings() {
        String host = lanHost != null ? lanHost : MultiplayerConfig.get().hostAddress;
        int port = MultiplayerConfig.get().port;
        if (lanPort != null) {
            try { port = Integer.parseInt(lanPort.trim()); } catch (NumberFormatException e) { port = -1; }
        }
        if (port < 1024 || port > 65535) port = 19420;
        String pw = lanPassword != null ? lanPassword : MultiplayerConfig.get().roomPassword;
        int hp = MultiplayerConfig.get().helperPort;
        if (helperPortText != null) {
            try { hp = Integer.parseInt(helperPortText.trim()); } catch (NumberFormatException e) { hp = -1; }
            if (hp < 1024 || hp > 65535) hp = MultiplayerHelperClient.DEFAULT_PORT;
        }
        saveProfileFromMenu(false);
        MultiplayerConfig.saveMenuSettings(formRole, host, port, pw, hp);
        // Pin this window's choice in memory. saveMenuSettings only refreshes an existing pin, so a
        // window that never hosted or joined stayed unpinned and re-read the other window's role/port
        // from the shared saves/common/multiplayer_config.json.
        MultiplayerConfig.pinWindowConnection(formRole, host, port, pw);
        MultiplayerHelperClient.setConfiguredPort(hp);
        MultiplayerSession.get().onMenuSettingsSaved();
    }

    private void copyRoomCode() {
        MultiplayerHelperClient.Snapshot snap = helper == null ? null : helper.snapshot();
        final String code = !hostedRoomCode.isEmpty() ? hostedRoomCode
                : (snap != null && snap.status != null ? clean(snap.status.roomCode) : "");
        if (code.isEmpty()) return;
        final MultiplayerMenuUI self = this;
        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = false;
                try {
                    java.awt.Toolkit.getDefaultToolkit().getSystemClipboard()
                            .setContents(new java.awt.datatransfer.StringSelection(code), null);
                    ok = true;
                } catch (Throwable ignored) {}
                self.copyOk = ok;
                self.copySerial++;
            }
        }, "mp-copy-code").start();
    }

    private void handleActionResult(MultiplayerHelperClient.Snapshot snap) {
        MultiplayerHelperClient.ActionResult r = snap.lastResult;
        if (r == null) return;
        String action = snap.lastAction;
        if ("join".equals(action)) {
            if (r.ok) {
                joinedReady = true;
                joinNote = "";
                subView = SUB_NONE;
                int port = r.localGamePort > 0 ? r.localGamePort : MultiplayerConfig.get().port;
                MultiplayerConfig.saveMenuSettings(MultiplayerConfig.ROLE_OFFICER, "127.0.0.1", port, clean(joinPassword));
                MultiplayerConfig.pinWindowConnection(MultiplayerConfig.ROLE_OFFICER, "127.0.0.1", port, clean(joinPassword));
                MultiplayerSession.get().onLobbyJoin();
                if (Global.getCurrentState() == GameState.TITLE) {
                    if (!saveExistsNow(r.saveName, true)) {
                        joinedReady = false;
                        noticeTitle = "Save Not Found";
                        noticeMessage = MISSING_SAVE_NOTE;
                        subView = SUB_NOTICE;
                    } else if (DirectSaveLoader.loadSave(r.saveName)) {
                        finishCloseOverlay();
                    }
                }
            } else {
                joinedReady = false;
                String err = r.error == null || r.error.isEmpty() ? "Could not join that game." : r.error;
                if (snap.status != null && "mod_mismatch".equals(snap.status.state)) {
                    if (snap.status.hostMods != null && !snap.status.hostMods.isEmpty()) {
                        MultiplayerHelperClient.Lobby sel = findSelectedLobby(snap);
                        String hostName = sel != null && !sel.hostName.isEmpty() ? sel.hostName : "Host";
                        java.util.List<String> clientMods = snap.status.clientMods != null && !snap.status.clientMods.isEmpty()
                                ? snap.status.clientMods : MultiplayerSession.localModList();
                        lastMismatchReport = new MultiplayerSession.ModMismatchReport(
                                hostName, snap.status.hostGameVersion, snap.status.clientGameVersion,
                                snap.status.hostModVersion, snap.status.clientModVersion,
                                com.makethefuture.multiplayer.net.MultiplayerProtocol.buildAlphabeticalModComparison(
                                        snap.status.hostMods, clientMods, snap.status.hostCosmeticMods),
                                snap.status.hostCosmeticMods);
                    }
                    subView = SUB_COMPARE_MODS;
                } else {
                    noticeTitle = "Could Not Join";
                    noticeMessage = err;
                    subView = SUB_NOTICE;
                }
            }
        } else if ("cancel".equals(action) || "leave".equals(action)) {
            joinedReady = false;
            subView = SUB_NONE;
            if (r.ok) {
                joinNote = "cancel".equals(action) ? "Join cancelled." : "Left the game.";
                joinNoteError = false;
            } else {
                joinNote = r.error == null || r.error.isEmpty() ? "Could not leave the game." : r.error;
                joinNoteError = true;
            }
        } else if ("host".equals(action)) {
            if (r.ok) {
                HostNewGameFlow.setHostingRoom(true);
                hostedRoomCode = r.roomCode;
                hostNote = "";
                // A previous Guest join saved and pinned ROLE_OFFICER (and the guest's local port).
                // Starting to host must switch this window back to Host, otherwise loading the hosted
                // save connects to 127.0.0.1 as an officer instead of starting the Host server.
                applyHostConnection(r);
                if (pendingHostNewGame) {
                    pendingHostNewGame = false;
                    pendingHostSaveName = "";
                    HostNewGameFlow.beginHeldNewGame();
                    UIPanelAPI targetPanel = attachedTo;
                    finishCloseOverlay();
                    if (!DirectSaveLoader.triggerVanillaNewGame(targetPanel)) {
                        HostNewGameFlow.setHostingRoom(false);
                        if (helper != null) helper.hostStop();
                        HostNewGameFlow.machine().reset();
                        hostNote = "Could not open New Game. Please click New Game on the main menu.";
                        hostNoteError = true;
                    }
                } else {
                    String targetSave = !clean(r.saveName).trim().isEmpty()
                            ? clean(r.saveName).trim()
                            : clean(pendingHostSaveName).trim();
                    pendingHostSaveName = "";
                    if (Global.getCurrentState() == GameState.TITLE && !targetSave.isEmpty()) {
                        if (!saveExistsNow(targetSave)) {
                            hostNote = MISSING_SAVE_NOTE;
                            hostNoteError = true;
                        } else if (DirectSaveLoader.loadSave(targetSave)) {
                            finishCloseOverlay();
                        } else {
                            hostNote = "Hosting started. Please load \"" + targetSave + "\" from the main menu.";
                            hostNoteError = false;
                        }
                    }
                }
            } else {
                pendingHostNewGame = false;
                pendingHostSaveName = "";
                hostNote = r.error == null || r.error.isEmpty() ? "Could not start hosting." : r.error;
                hostNoteError = true;
            }
        } else if ("stop".equals(action) || "host_stop".equals(action)) {
            // MultiplayerHelperClient.hostStop() reports its result as "stop".
            HostNewGameFlow.setHostingRoom(false);
            hostedRoomCode = "";
            hostNote = r.ok ? "Hosting stopped." : clean(r.error);
            hostNoteError = !r.ok;
        }
    }

    /** Saves and pins this window as Host, on the port the Multiplayer Helper forwards guests to. */
    private void applyHostConnection(MultiplayerHelperClient.ActionResult r) {
        int port = hostGamePort(r);
        String pw = hostRequirePassword ? clean(hostPassword) : "";
        MultiplayerConfig.saveMenuSettings(MultiplayerConfig.ROLE_COMMANDER, "127.0.0.1", port, pw);
        MultiplayerConfig.pinWindowConnection(MultiplayerConfig.ROLE_COMMANDER, "127.0.0.1", port, pw);
        formRole = MultiplayerConfig.ROLE_COMMANDER;
        lanHost = null;
        lanPort = null;
        lanPassword = null;
        MultiplayerSession.get().onMenuSettingsSaved();
    }

    /**
     * Port the Host game listens on. /host/start returns the helper's --game-port (19420 by default),
     * which is where the helper forwards guests. A saved guest local port (e.g. 19425) must not be reused.
     */
    private int hostGamePort(MultiplayerHelperClient.ActionResult r) {
        if (r != null && r.localGamePort > 0) return r.localGamePort;
        MultiplayerHelperClient.Snapshot snap = helper == null ? null : helper.snapshot();
        if (snap != null && snap.status != null && "hosting".equals(snap.status.state)
                && snap.status.localGamePort > 0) {
            return snap.status.localGamePort;
        }
        return 19420;
    }

    private boolean saveExistsNow(String saveName) {
        return saveExistsNow(saveName, false);
    }

    private boolean saveExistsNow(String saveName, boolean joinedHostSave) {
        if (saveName == null || saveName.trim().isEmpty()) return false;
        if (helper == null) return true;
        boolean[] fresh = new boolean[1];
        List<MultiplayerHelperClient.Save> live = joinedHostSave
                ? helper.savesForJoinVerification(fresh) : helper.refreshSavesNow(fresh);
        if (!fresh[0]) return true;
        for (MultiplayerHelperClient.Save s : live) {
            if (saveName.equals(s.name)) {
                return !joinedHostSave || s.valid || !(s.temporaryHostSave || s.name.startsWith("mp_join_"));
            }
        }
        return false;
    }

    private final class BackdropPlugin extends BaseCustomUIPanelPlugin {
        @Override public void renderBelow(float alphaMult) {
            if (overlay == null) return;
            float a = Math.max(0f, Math.min(1f, fadeAlpha * alphaMult));
            float sw = Global.getSettings().getScreenWidth();
            float sh = Global.getSettings().getScreenHeight();
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColor4f(0.01f, 0.03f, 0.05f, 0.56f * a);
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(0f, 0f);
            GL11.glVertex2f(sw, 0f);
            GL11.glVertex2f(sw, sh);
            GL11.glVertex2f(0f, sh);
            GL11.glEnd();
            GL11.glEnable(GL11.GL_TEXTURE_2D);
        }
    }

    private final class OverlayPlugin extends BaseCustomUIPanelPlugin {
        private PositionAPI pos;
        CustomPanelAPI ownerPanel;

        @Override public void positionChanged(PositionAPI position) { this.pos = position; }

        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            float a = Math.max(0f, Math.min(1f, fadeAlpha * alphaMult));
            float sw = Global.getSettings().getScreenWidth();
            float sh = Global.getSettings().getScreenHeight();
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColor4f(0.01f, 0.03f, 0.05f, 0.56f * a);
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(0f, 0f);
            GL11.glVertex2f(sw, 0f);
            GL11.glVertex2f(sw, sh);
            GL11.glVertex2f(0f, sh);
            GL11.glEnd();
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            MpUiPrimitives.drawVanillaWindowFrame(pos, a);
        }

        @Override public void buttonPressed(Object buttonId) {
            if (overlay == null) return;
            try {
                onButton(buttonId);
            } catch (Throwable e) {
                log.error("Multiplayer: button action failed for " + buttonId, e);
            }
        }

        @Override public void advance(float amount) {
            if (overlay == null) return;
            if (closingFade) {
                fadeAlpha = Math.max(0f, fadeAlpha - amount / FADE_OUT_SEC);
                if (fadeAlpha <= 0.01f) {
                    finishCloseOverlay();
                    return;
                }
            } else if (fadeAlpha < 1f) {
                fadeAlpha = Math.min(1f, fadeAlpha + amount / FADE_IN_SEC);
            }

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
                    String sig = listSignature(snap);
                    if (snap.checked != shownChecked || snap.online != shownOnline || !sig.equals(shownListSig)) {
                        if (deferLobbyListRebuild()) {
                            // Leave shown* untouched so the rebuild runs once typing/sub-view/Profile ends.
                        } else {
                            shownChecked = snap.checked;
                            shownOnline = snap.online;
                            shownListSig = sig;
                            rebuild = true;
                            shownVersion = snap.version;
                        }
                    } else {
                        shownVersion = snap.version;
                    }
                }
                if (copySerial != copySeen) {
                    copySeen = copySerial;
                    copyNote = copyOk ? COPIED : COPY_FAILED;
                    copyNoteError = !copyOk;
                    rebuild = true;
                }
                if (debugBundleSerial != debugBundleSeen) {
                    debugBundleSeen = debugBundleSerial;
                    rebuild = true;
                }
                if (rebuild && overlay != null) buildOverlayContents();
            }
            if (backdrop != null && attachedTo != null) attachedTo.bringComponentToTop(backdrop);
            if (overlay != null && attachedTo != null) attachedTo.bringComponentToTop(overlay);
        }

        @Override public void processInput(List<InputEventAPI> events) {
            if (overlay == null || events == null) return;
            for (InputEventAPI e : events) {
                if (e.isConsumed()) continue;
                if (e.isKeyboardEvent() && e.isKeyDownEvent() && e.getEventValue() == Keyboard.KEY_ESCAPE) {
                    e.consume();
                    if (subView != SUB_NONE) {
                        subView = SUB_NONE;
                        buildOverlayContents();
                    } else {
                        closeOverlay();
                    }
                }
            }
        }
    }

    /** True while a lobby-list refresh would rebuild the overlay under the player's typing or another view. */
    private boolean deferLobbyListRebuild() {
        if (tab == TAB_PROFILE || subView != SUB_NONE) return true;
        TextFieldAPI[] fields = { searchField, joinCodeField, joinPasswordField, roomNameField, hostPasswordField,
                playerNameField, kickReasonField, hostField, portField, lanPasswordField, helperPortField };
        for (TextFieldAPI f : fields) {
            if (f == null) continue;
            try {
                if (f.hasFocus()) return true;
            } catch (RuntimeException ignored) {}
        }
        return false;
    }

    private static String listSignature(MultiplayerHelperClient.Snapshot snap) {
        if (snap == null) return "";
        StringBuilder sb = new StringBuilder();
        if (snap.status != null) {
            sb.append(snap.status.state).append(':').append(snap.status.message).append(':').append(snap.status.roomCode).append(':')
              .append(snap.status.bytesTransferred).append('/').append(snap.status.totalBytes).append(';');
        }
        if (snap.lobbies != null) {
            for (MultiplayerHelperClient.Lobby l : snap.lobbies) {
                // Raw pingMs is deliberately excluded: 1 ms jitter must not rebuild the overlay.
                // The displayed Ping column still has to refresh, so the signature tracks ping in
                // 10 ms steps (and whether it is known yet), which ignores 1 ms jitter.
                sb.append(l.roomCode).append(',').append(l.playerCount).append(',')
                  .append(l.pingMs < 0 ? "unknown" : Integer.toString(l.pingMs / LOBBY_PING_SIG_STEP_MS)).append(';');
            }
        }
        if (snap.saves != null) sb.append("saves=").append(snap.saves.size());
        return sb.toString();
    }

    /** M4.4: short plain summary saved inside the debug bundle. Never includes passwords or keys. */
    public static String debugBundleSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("Multiplayer version: ").append(MultiplayerModPlugin.MOD_VERSION).append('\n');
        String game = "";
        try { game = Global.getSettings().getGameVersion(); } catch (RuntimeException e) { log.warn("Multiplayer: could not read game version for debug bundle", e); }
        sb.append("Starsector version: ").append(game == null ? "" : game).append('\n');
        String os = System.getProperty("os.name", "Unknown") + " " + System.getProperty("os.version", "")
                + " (" + System.getProperty("os.arch", "") + ")";
        sb.append("Operating system: ").append(os.trim()).append('\n');
        float scale = 1f;
        try { scale = Global.getSettings().getScreenScaleMult(); } catch (RuntimeException e) { log.warn("Multiplayer: could not read UI scale for debug bundle", e); }
        sb.append("UI scale: ").append(Math.round(scale * 100f)).append('%').append('\n');
        sb.append("Play mode: ").append(debugBundlePlayMode()).append('\n');
        sb.append(formatCosmeticModsSummary(debugBundleHostCosmeticMods(), debugBundleCosmeticExemptions()));
        return sb.toString();
    }

    /** Pure formatter for the Host cosmeticMods list and active exemptions in debug bundle summaries. */
    public static String formatCosmeticModsSummary(java.util.Collection<String> hostCosmeticMods,
                                                   java.util.Collection<String> exemptionsUsed) {
        java.util.Set<String> allowed = com.makethefuture.multiplayer.net.MultiplayerProtocol.normalizeCosmeticMods(hostCosmeticMods);
        StringBuilder sb = new StringBuilder();
        sb.append("Host cosmeticMods: ");
        if (allowed.isEmpty()) {
            sb.append("none");
        } else {
            boolean first = true;
            for (String id : allowed) {
                if (!first) sb.append(", ");
                sb.append(id);
                first = false;
            }
        }
        sb.append('\n');
        sb.append("Cosmetic mod exemptions in use: ");
        if (exemptionsUsed == null || exemptionsUsed.isEmpty()) {
            sb.append("none");
        } else {
            boolean first = true;
            for (String ex : exemptionsUsed) {
                if (ex == null || ex.trim().isEmpty()) continue;
                if (!first) sb.append("; ");
                sb.append(ex.trim());
                first = false;
            }
            if (first) sb.append("none");
        }
        sb.append('\n');
        return sb.toString();
    }

    private static java.util.Set<String> debugBundleHostCosmeticMods() {
        try {
            MultiplayerSession session = MultiplayerSession.get();
            if (session == null) return java.util.Collections.emptySet();
            return session.getDebugHostCosmeticMods();
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not read host cosmeticMods for debug bundle", e);
            return java.util.Collections.emptySet();
        }
    }

    private static java.util.List<String> debugBundleCosmeticExemptions() {
        try {
            MultiplayerSession session = MultiplayerSession.get();
            if (session == null) return java.util.Collections.emptyList();
            return session.getDebugCosmeticExemptionsUsed();
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not read cosmetic mod exemptions for debug bundle", e);
            return java.util.Collections.emptyList();
        }
    }

    static String debugBundlePlayMode() {
        try {
            MultiplayerSession session = MultiplayerSession.get();
            if (session == null || session.getState() == MultiplayerSession.State.OFF) return "Not in a multiplayer game";
            if (session.isHostSide()) return "Host";
            if (CampaignSpeedAndPauseController.localIsRider()) return "Guest riding in the Host's fleet";
            return "Guest with own fleet";
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not read play mode for debug bundle", e);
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
            @Override public void done(boolean ok, String pathOrMessage) {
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
    }

    // ---- Pure static formatting & compatibility helpers (used by views & tests) ----

    private static String clean(String s) { return s == null ? "" : s; }
    private static boolean online(MultiplayerHelperClient.Snapshot s) { return s != null && s.online; }

    private static boolean isPendingJoin(MultiplayerHelperClient.Snapshot s) {
        if (s == null || s.status == null) {
            MultiplayerSession.get().setSaveDownloadInProgress(false);
            return false;
        }
        String st = s.status.state;
        boolean downloading = "downloading".equals(st) || "downloading_save".equals(st);
        MultiplayerSession.get().setSaveDownloadInProgress(downloading);
        return "joining".equals(st) || downloading || "connecting".equals(st) || "awaiting_rider_approval".equals(st);
    }

    static List<MultiplayerHelperClient.Save> selectableSaveList(List<MultiplayerHelperClient.Save> saves) {
        List<MultiplayerHelperClient.Save> out = new ArrayList<MultiplayerHelperClient.Save>();
        if (saves == null) return out;
        for (MultiplayerHelperClient.Save s : saves) {
            if (isSelectableSave(s)) out.add(s);
        }
        return out;
    }

    private static MultiplayerHelperClient.Save findSaveByName(List<MultiplayerHelperClient.Save> saves, String name) {
        if (saves == null || name == null) return null;
        for (MultiplayerHelperClient.Save s : saves) {
            if (name.equals(s.name)) return s;
        }
        return null;
    }

    public static boolean isSelectableSave(MultiplayerHelperClient.Save s) {
        if (s == null || !s.valid || s.name == null) return false;
        String n = s.name.trim();
        return !n.isEmpty() && !n.startsWith("mp_join_") && !s.temporaryHostSave;
    }

    public static String defaultHostSave(List<MultiplayerHelperClient.Save> saves) {
        if (saves == null || saves.isEmpty()) return NEW_GAME;
        MultiplayerHelperClient.Save best = null;
        for (MultiplayerHelperClient.Save s : saves) {
            if (!isSelectableSave(s)) continue;
            if (best == null || s.lastModified > best.lastModified) best = s;
        }
        return best == null ? NEW_GAME : best.name;
    }

    public static boolean hostSelectionAvailable(List<MultiplayerHelperClient.Save> saves, String selected) {
        if (NEW_GAME.equals(selected)) return true;
        return findSaveByName(selectableSaveList(saves), selected) != null;
    }

    public static String displayRoomCode(String code) {
        if (code == null) return "";
        return code.trim().toUpperCase(java.util.Locale.ROOT);
    }

    static String shortCycleText(long ts) {
        if (ts == Long.MIN_VALUE) return "--";
        try {
            java.util.GregorianCalendar cal = new java.util.GregorianCalendar();
            cal.setTimeInMillis(ts);
            return "c+" + cal.get(java.util.Calendar.YEAR);
        } catch (RuntimeException e) { return "--"; }
    }

    /** Ping step (ms) tracked by the lobby-list rebuild signature; keeps 1 ms jitter from rebuilding. */
    static final int LOBBY_PING_SIG_STEP_MS = 10;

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

    static void center(CustomPanelAPI panel, float w, float h) {
        SettingsAPI s = Global.getSettings();
        float x = Math.max(0f, (s.getScreenWidth() - w) / 2f);
        float y = Math.max(0f, (s.getScreenHeight() - h) / 2f);
        panel.getPosition().inBL(x, y);
    }

    static String captainOf(MultiplayerHelperClient.Save s) {
        if (s == null) return "";
        if (s.characterName != null && !s.characterName.trim().isEmpty()) return s.characterName.trim();
        return saveDisplayName(s.name);
    }

    public static String saveDisplayName(String folder) {
        if (folder == null) return "";
        String n = folder.trim();
        if (n.regionMatches(true, 0, "save_", 0, 5)) n = n.substring(5);
        return n.isEmpty() ? folder : n;
    }

    public static String savedAtText(MultiplayerHelperClient.Save s) {
        if (s == null) return "";
        long ms = parseUtcSaveDate(s.saveDateUtc);
        if (ms <= 0L) ms = s.lastModified;
        return localTimeText(ms);
    }

    static String sizeText(long bytes) {
        if (bytes < 1024L * 1024L) return Math.max(1L, bytes / 1024L) + " KB";
        long tenths = bytes * 10L / (1024L * 1024L);
        return (tenths / 10L) + "." + (tenths % 10L) + " MB";
    }

    public static String copyProgress(MultiplayerHelperClient.Status s) {
        if (MultiplayerJoinView.isWaitingForRiderApproval(s)) return MultiplayerJoinView.RIDER_APPROVAL_WAIT;
        if (s != null && s.totalBytes > 0) {
            int pct = (int) Math.min(100L, Math.max(0L, s.bytesTransferred * 100L / s.totalBytes));
            return "Downloading save from host... " + pct + "% ("
                    + formatMegabytes(s.bytesTransferred) + " / " + formatMegabytes(s.totalBytes) + " MB)";
        }
        return "Downloading save from host...";
    }

    public static float downloadFraction(MultiplayerHelperClient.Status s) {
        if (s == null || s.totalBytes <= 0L) return 0f;
        return Math.max(0f, Math.min(1f, (float) s.bytesTransferred / (float) s.totalBytes));
    }

    public static String hostSharedRadarLabel(boolean on) {
        return "Shared radar: " + (on ? "On" : "Off");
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

    public static String localTimeText(long epochMs) {
        if (epochMs <= 0L) return "";
        try {
            return new java.text.SimpleDateFormat("MMM d, h:mm a", java.util.Locale.US).format(new java.util.Date(epochMs));
        } catch (RuntimeException e) {
            return "";
        }
    }

    public static String formatMegabytes(long bytes) {
        long clamped = Math.max(0L, bytes);
        long tenths = (clamped * 10L + (512L * 1024L)) / (1024L * 1024L);
        return (tenths / 10L) + "." + (tenths % 10L);
    }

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

    public static String saveRowLabel(String folder, long sizeBytes) {
        String size = "  (" + sizeText(sizeBytes) + ")";
        return middleShorten(saveDisplayName(folder), Math.max(8, 38 - size.length())) + size;
    }

    public static String lobbyRowLabel(MultiplayerHelperClient.Lobby l, float buttonW) {
        String host = l.hostName == null ? "" : l.hostName.trim();
        String tail = "  -  " + l.playerCount + "/" + Math.max(l.maxPlayers, l.playerCount) + (l.hasPassword ? "  [Password]" : "");
        String mid = host.isEmpty() ? "" : "  -  " + host;
        int budget = charsFor(buttonW) - tail.length();
        String name = lobbyDisplayName(l);
        if (mid.length() + name.length() <= budget) return name + mid + tail;
        if (name.length() + 3 <= budget && budget - name.length() >= 8) {
            return name + middleShorten(mid, budget - name.length()) + tail;
        }
        return middleShorten(name, Math.max(6, budget)) + tail;
    }

    public static String lobbyRowLabel(MultiplayerHelperClient.Lobby l) {
        return lobbyRowLabel(l, 456f);
    }

    static int charsFor(float buttonW) {
        return Math.max(10, (int) Math.floor((buttonW - 22f) / 7.5f));
    }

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
}
