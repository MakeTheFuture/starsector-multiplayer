package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.UIComponentAPI;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;

/**
 * Direct save loading and native main-menu lookup using only {@code java.lang.invoke.MethodHandles}
 * (Starsector's mod sandbox blocks {@code java.lang.reflect.*} and {@code java.io.File} but allows
 * {@code MethodHandles}).
 *
 * All lookups match by public class/method signature and fall back cleanly to {@code false}/{@code null}
 * if a future Starsector update changes an internal signature.
 */
public final class DirectSaveLoader {
    private static final Logger log = Global.getLogger(DirectSaveLoader.class);

    private static final String SESSION_CAMPAIGN_STATE_KEY = "campaign state in session";
    private static final String CAMPAIGN_STATE_ID = "Campaign State";

    // Cached resolved handles (resolved lazily on first use).
    private static boolean handlesAttempted = false;
    private static MethodHandle mhAppDriverInstance;
    private static MethodHandle mhGetCurrentState;
    private static MethodHandle mhGetSession;
    private static MethodHandle mhGoToState;
    private static MethodHandle mhResetCampaignEngine;
    private static MethodHandle mhGetSavesDir;
    private static MethodHandle mhLoadByPath;
    private static MethodHandle mhLoadMostRecent;

    private static boolean menuHandleAttempted = false;
    private static Class<?> titleWidgetClass;
    private static MethodHandle mhGetMainMenu;
    private static UIPanelAPI lastTitleScreen;
    private static MethodHandle mhTitleGetScreenPanel;
    private static Class<?> titleScreenPanelStateClass;
    /** Optional test override returning the live TitleScreenState root panel (null in production). */
    static volatile Supplier<UIPanelAPI> liveTitleScreenSupplierForTests = null;

    private DirectSaveLoader() {}

    /**
     * Attempts to load the given save folder directly from the title screen in one click,
     * bypassing Starsector's Continue and Load Game buttons (works even on fresh installs
     * where Continue is disabled).
     *
     * @param saveFolderName folder name inside Starsector's saves directory, or null/empty to load the latest save
     * @return {@code true} if the save loaded and the game is transitioning into the campaign;
     *         {@code false} if direct loading is unavailable or failed (caller should fall back to Continue/Load Game).
     */
    public static boolean loadSave(final String saveFolderName) {
        if (isInsideCombatAdvance() && lastTitleScreen != null) {
            final UIPanelAPI host = lastTitleScreen;
            try {
                final CustomPanelAPI[] holder = new CustomPanelAPI[1];
                CustomPanelAPI runner = Global.getSettings().createCustom(0f, 0f, new BaseCustomUIPanelPlugin() {
                    private boolean fired = false;
                    @Override
                    public void advance(float amount) {
                        if (fired) return;
                        fired = true;
                        try { host.removeComponent(holder[0]); } catch (RuntimeException ignored) {}
                        loadSaveNow(saveFolderName);
                    }
                });
                holder[0] = runner;
                host.addComponent(runner).inTL(0f, 0f);
                return true;
            } catch (RuntimeException ignored) {
                // Fall through to synchronous load
            }
        }
        return loadSaveNow(saveFolderName);
    }

    private static boolean isInsideCombatAdvance() {
        for (StackTraceElement ste : Thread.currentThread().getStackTrace()) {
            if ("com.fs.starfarer.combat.CombatEngine".equals(ste.getClassName())) return true;
        }
        return false;
    }

    private static boolean loadSaveNow(String saveFolderName) {
        try {
            ensureLoadHandles();
            if (mhAppDriverInstance == null || mhGetCurrentState == null || mhGetSession == null
                    || mhGoToState == null || mhResetCampaignEngine == null) {
                return false;
            }

            Object driver = mhAppDriverInstance.invoke();
            if (driver == null) return false;
            Object currentState = mhGetCurrentState.invoke(driver);
            if (currentState == null) return false;

            @SuppressWarnings("unchecked")
            Map<Object, Object> session = (Map<Object, Object>) mhGetSession.invoke(driver);
            if (session == null) return false;
            Object campaignState = session.get(SESSION_CAMPAIGN_STATE_KEY);
            if (campaignState == null) return false;

            ensureCampaignManagerHandles(campaignState);

            String trimmed = saveFolderName == null ? "" : saveFolderName.trim();
            String err = null;
            boolean attempted = false;

            // Primary path: load the exact save folder by path (bypasses Continue even when greyed out).
            if (!trimmed.isEmpty() && mhLoadByPath != null) {
                String savesDir = null;
                if (mhGetSavesDir != null) {
                    savesDir = (String) mhGetSavesDir.invoke();
                }
                if (savesDir == null || savesDir.trim().isEmpty()) {
                    savesDir = System.getProperty("com.fs.starfarer.settings.paths.saves");
                }
                if (savesDir != null && !savesDir.trim().isEmpty()) {
                    String base = savesDir.trim();
                    while (base.endsWith("/") || base.endsWith("\\")) {
                        base = base.substring(0, base.length() - 1);
                    }
                    String fullPath = base + "/" + trimmed;
                    log.info("Multiplayer: direct-loading save " + trimmed);
                    mhResetCampaignEngine.invoke();
                    err = (String) mhLoadByPath.invoke(fullPath, campaignState, campaignState);
                    attempted = true;
                }
            }

            // Secondary path: load the most recent save directly (works if savesDir signature changed).
            if (!attempted && mhLoadMostRecent != null) {
                log.info("Multiplayer: direct-loading most recent save");
                mhResetCampaignEngine.invoke();
                err = (String) mhLoadMostRecent.invoke(campaignState, campaignState, true);
                attempted = true;
            }

            if (!attempted) return false;
            if (err != null) {
                log.warn("Multiplayer: direct save load returned error: " + err);
                return false;
            }

            mhGoToState.invoke(currentState, CAMPAIGN_STATE_ID);
            return true;
        } catch (Throwable t) {
            log.warn("Multiplayer: direct save load unavailable, falling back to Continue/Load Game", t);
            return false;
        }
    }

    private static synchronized void ensureLoadHandles() {
        if (handlesAttempted) return;
        handlesAttempted = true;
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        try {
            Class<?> appDriverCls = Class.forName("com.fs.state.AppDriver");
            Class<?> appStateCls = Class.forName("com.fs.state.AppState");
            Class<?> baseStateCls = Class.forName("com.fs.starfarer.BaseGameState");
            Class<?> engineCls = Class.forName("com.fs.starfarer.campaign.CampaignEngine");

            mhAppDriverInstance = lookup.findStatic(appDriverCls, "getInstance", MethodType.methodType(appDriverCls));
            mhGetCurrentState = lookup.findVirtual(appDriverCls, "getCurrentState", MethodType.methodType(appStateCls));
            mhGetSession = lookup.findVirtual(appDriverCls, "getSession", MethodType.methodType(Map.class));
            mhGoToState = lookup.findVirtual(baseStateCls, "goToState", MethodType.methodType(void.class, String.class));
            mhResetCampaignEngine = lookup.findStatic(engineCls, "resetInstance", MethodType.methodType(void.class));
        } catch (Throwable t) {
            log.info("Multiplayer: direct save loader core handles not available (" + t.getClass().getSimpleName() + ")");
            mhAppDriverInstance = null;
        }

        try {
            Class<?> settingsCls = Class.forName("com.fs.starfarer.settings.StarfarerSettings");
            try {
                mhGetSavesDir = GameDiscovery.savesDirectory(settingsCls);
            } catch (ReflectiveOperationException ignored) {
                mhGetSavesDir = null;
            }
            if (mhGetSavesDir != null) {
                log.info("Multiplayer: DirectSaveLoader discovered StarfarerSettings saves-dir handle");
            } else {
                log.info("Multiplayer: DirectSaveLoader StarfarerSettings saves-dir handle not matched; using com.fs.starfarer.settings.paths.saves property");
            }
        } catch (Throwable ignored) {
            mhGetSavesDir = null;
        }
    }

    /**
     * Resolves CampaignGameManager's static load methods by matching against the interfaces
     * implemented by {@code campaignState}, avoiding hardcoded obfuscated interface names.
     */
    private static synchronized void ensureCampaignManagerHandles(Object campaignState) {
        if (mhLoadByPath != null && mhLoadMostRecent != null) return;
        try {
            Class<?> cgmCls = Class.forName("com.fs.starfarer.campaign.save.CampaignGameManager");
            Class<?>[] ifaces = campaignState.getClass().getInterfaces();
            if (mhLoadByPath == null) mhLoadByPath = GameDiscovery.loadGame(cgmCls, ifaces, false);
            if (mhLoadMostRecent == null) mhLoadMostRecent = GameDiscovery.loadGame(cgmCls, ifaces, true);
            if (mhLoadByPath != null || mhLoadMostRecent != null) {
                log.info("Multiplayer: DirectSaveLoader discovered CampaignGameManager handles");
            } else {
                log.info("Multiplayer: DirectSaveLoader could not match CampaignGameManager load method on " + ifaces.length + " interfaces");
            }
        } catch (Throwable t) {
            log.info("Multiplayer: could not resolve CampaignGameManager load handles (" + t.getClass().getSimpleName() + ")");
        }
    }

    /**
     * Finds the {@link UIPanelAPI} holding Starsector's main menu buttons ("Continue", "New Game",
     * "Load Game", "Quit", ...) inside the title screen panel.
     *
     * Walks public {@link UIPanelAPI} children first (which also works in stubbed UI tests) and uses
     * {@code TitleWidget.getMainMenu()} via {@code MethodHandles} to step across Starsector's
     * non-UIPanelAPI border wrapper on the real title screen.
     */
    /**
     * Clears the cached title screen panel (called on campaign entry / controller reset so a
     * previous {@code TitleScreenState} root panel can never linger across a Campaign -> Title round-trip).
     */
    public static void clearTitleScreenCache() {
        lastTitleScreen = null;
    }

    /**
     * Resolves the currently live {@code TitleScreenState} root {@link UIPanelAPI} from the running
     * game via {@code AppDriver.getInstance().getCurrentState()}, with a fallback to
     * {@link com.fs.starfarer.api.SettingsAPI#getScreenPanel()} while in {@link GameState#TITLE}.
     */
    public static UIPanelAPI resolveLiveTitleScreenPanel() {
        Supplier<UIPanelAPI> testSupplier = liveTitleScreenSupplierForTests;
        if (testSupplier != null) {
            return testSupplier.get();
        }
        try {
            ensureLoadHandles();
            if (mhAppDriverInstance != null && mhGetCurrentState != null) {
                Object driver = mhAppDriverInstance.invoke();
                Object state = driver == null ? null : mhGetCurrentState.invoke(driver);
                if (state != null && "com.fs.starfarer.title.TitleScreenState".equals(state.getClass().getName())) {
                    MethodHandle getter = resolveTitleScreenPanelHandle(state.getClass());
                    if (getter != null) {
                        Object panel = getter.invoke(state);
                        if (panel instanceof UIPanelAPI) {
                            return (UIPanelAPI) panel;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            log.debug("Multiplayer: live TitleScreenState screenPanel lookup skipped: " + t.getClass().getSimpleName());
        }
        try {
            if (Global.getCurrentState() == GameState.TITLE && Global.getSettings() != null) {
                return Global.getSettings().getScreenPanel();
            }
        } catch (Throwable ex) { DiagnosticLog.warn(DirectSaveLoader.class, "reading title screen panel", ex); }
        return null;
    }

    private static synchronized MethodHandle resolveTitleScreenPanelHandle(Class<?> stateClass) {
        if (mhTitleGetScreenPanel != null && titleScreenPanelStateClass == stateClass) {
            return mhTitleGetScreenPanel;
        }
        try {
            MethodHandle mh = GameClassMetadata.zeroArg(stateClass, "getScreenPanel");
            mhTitleGetScreenPanel = mh;
            titleScreenPanelStateClass = stateClass;
            return mh;
        } catch (Throwable ex) {
            DiagnosticLog.warn(DirectSaveLoader.class, "resolving title screen panel", ex);
        }
        return null;
    }

    public static UIPanelAPI findMainMenuButtonPanel(UIPanelAPI screen) {
        if (screen == null) return null;
        UIPanelAPI found = findMainMenuButtonPanelInternal(screen);
        if (found != null) {
            UIPanelAPI live = resolveLiveTitleScreenPanel();
            if (live == null || live == screen) {
                lastTitleScreen = screen;
            }
        }
        return found;
    }

    private static UIPanelAPI findMainMenuButtonPanelInternal(UIPanelAPI screen) {
        if (screen == null) return null;
        // 1. Direct UIPanelAPI walk (works if a container is directly a UIPanelAPI, e.g. in tests).
        UIPanelAPI direct = findButtonPanelRecursive(screen, 0);
        if (direct != null) return direct;

        // 2. Real Starsector title screen: screenPanel -> TitleWidget (com.fs.starfarer.title.B)
        //    -> getMainMenu() -> MainMenuWidget (UIPanelAPI) -> button container (UIPanelAPI).
        ensureMenuHandle();
        if (titleWidgetClass == null || mhGetMainMenu == null) return null;
        try {
            List<UIComponentAPI> children = screen.getChildrenCopy2();
            if (children == null) return null;
            for (UIComponentAPI c : children) {
                if (c != null && titleWidgetClass.isInstance(c)) {
                    Object mainMenu = mhGetMainMenu.invoke(c);
                    if (mainMenu instanceof UIPanelAPI) {
                        UIPanelAPI found = findButtonPanelRecursive((UIPanelAPI) mainMenu, 0);
                        if (found != null) return found;
                    }
                }
            }
        } catch (Throwable t) {
            log.debug("Multiplayer: native main menu lookup skipped: " + t.getClass().getSimpleName());
        }
        return null;
    }

    private static synchronized void ensureMenuHandle() {
        if (menuHandleAttempted) return;
        menuHandleAttempted = true;
        try {
            Class<?> widget = Class.forName("com.fs.starfarer.title.B");
            mhGetMainMenu = GameClassMetadata.zeroArg(widget, "getMainMenu");
            titleWidgetClass = widget;
            return;
        } catch (Throwable ignored) {
            titleWidgetClass = null;
            mhGetMainMenu = null;
        }
    }

    private static UIPanelAPI findButtonPanelRecursive(UIPanelAPI panel, int depth) {
        if (panel == null || depth > 5) return null;
        List<UIComponentAPI> children;
        try {
            children = panel.getChildrenCopy2();
        } catch (RuntimeException e) {
            return null;
        }
        if (children == null || children.isEmpty()) return null;

        boolean hasLoadOrNew = false;
        boolean hasQuit = false;
        for (UIComponentAPI c : children) {
            if (c instanceof ButtonAPI) {
                String txt = safeButtonText((ButtonAPI) c);
                if ("Load Game".equalsIgnoreCase(txt) || "New Game".equalsIgnoreCase(txt)
                        || "Continue".equalsIgnoreCase(txt)) {
                    hasLoadOrNew = true;
                } else if ("Quit".equalsIgnoreCase(txt)) {
                    hasQuit = true;
                }
            }
        }
        if (hasLoadOrNew && hasQuit) return panel;

        for (UIComponentAPI c : children) {
            if (c instanceof UIPanelAPI) {
                UIPanelAPI sub = findButtonPanelRecursive((UIPanelAPI) c, depth + 1);
                if (sub != null) return sub;
            }
        }
        return null;
    }

    static String safeButtonText(ButtonAPI b) {
        if (b == null) return "";
        try {
            String t = b.getText();
            return t == null ? "" : t.trim();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static MethodHandle mhTitleIsShowingDialog;
    private static Object titleDialogState;

    /**
     * 1.1.0: whether the main-menu screen is showing a dialog (New Game, Load Game, ...), or null when unknown.
     */
    public static Boolean titleScreenShowingDialog() {
        try {
            ensureLoadHandles();
            if (mhAppDriverInstance == null || mhGetCurrentState == null) return null;
            Object driver = mhAppDriverInstance.invoke();
            if (driver == null) return null;
            Object state = mhGetCurrentState.invoke(driver);
            if (state == null) return null;
            if (!"com.fs.starfarer.title.TitleScreenState".equals(state.getClass().getName())) return null;
            synchronized (DirectSaveLoader.class) {
                if (mhTitleIsShowingDialog == null || titleDialogState != state.getClass()) {
                    mhTitleIsShowingDialog = MethodHandles.publicLookup().findVirtual(state.getClass(), "isShowingDialog",
                            MethodType.methodType(boolean.class));
                    titleDialogState = state.getClass();
                }
            }
            return Boolean.valueOf((boolean) mhTitleIsShowingDialog.invoke(state));
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 1.1.0: presses the vanilla main-menu "New Game" button, exactly as a click would: finds the button by
     * its label, reads its listener (the main menu widget) and calls actionPerformed(source, button).
     * Uses only public MethodHandles lookups, which work on both Linux and Windows.
     */
    public static boolean triggerVanillaNewGame(UIPanelAPI screen) {
        try {
            UIPanelAPI live = resolveLiveTitleScreenPanel();
            ButtonAPI button = null;
            UIPanelAPI matchedRoot = null;

            // 1. Always search the live TitleScreenState root panel FIRST so a stale/detached
            //    panel from before a Campaign -> Title round-trip can never hijack or fail the click.
            if (live != null) {
                button = findNewGameButton(findMainMenuButtonPanelInternal(live), 0);
                if (button != null) matchedRoot = live;
            }

            // 2. Fallback to the caller-supplied panel if different from live.
            if (button == null && screen != null && screen != live) {
                button = findNewGameButton(findMainMenuButtonPanelInternal(screen), 0);
                if (button != null) matchedRoot = screen;
            }

            // 3. Fallback to cached lastTitleScreen only when no live panel was resolved
            //    (when live != null, lastTitleScreen == live was already searched in step 1).
            if (button == null && live == null && lastTitleScreen != null && lastTitleScreen != screen) {
                button = findNewGameButton(findMainMenuButtonPanelInternal(lastTitleScreen), 0);
                if (button != null) matchedRoot = lastTitleScreen;
            }

            if (button == null) {
                log.info("Multiplayer: vanilla New Game button not found on the main menu");
                return false;
            }

            // Only cache lastTitleScreen when the matched panel actually contains the live New Game button.
            if (matchedRoot != null && (live == null || matchedRoot == live)) {
                lastTitleScreen = matchedRoot;
            }

            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Object listener = resolveButtonListener(button);
            if (listener == null) {
                log.info("Multiplayer: vanilla New Game button has no reachable listener");
                return false;
            }
            MethodHandle action = lookup.findVirtual(listener.getClass(), "actionPerformed",
                    MethodType.methodType(void.class, Object.class, Object.class));
            action.invoke(listener, button, button);
            log.info("Multiplayer: triggered vanilla New Game from the main menu");
            return true;
        } catch (Throwable t) {
            log.warn("Multiplayer: could not trigger vanilla New Game", t);
            return false;
        }
    }

    private static Object resolveButtonListener(ButtonAPI button) {
        try {
            return GameClassMetadata.zeroArg(button.getClass(), "getListener").invoke(button);
        } catch (Throwable ex) {
            DiagnosticLog.warn(DirectSaveLoader.class, "resolving button listener", ex);
            return null;
        }
    }

    private static ButtonAPI findNewGameButton(UIPanelAPI panel, int depth) {
        if (panel == null || depth > 5) return null;
        List<UIComponentAPI> children;
        try {
            children = panel.getChildrenCopy2();
        } catch (RuntimeException e) {
            return null;
        }
        if (children == null) return null;
        for (UIComponentAPI c : children) {
            if (c instanceof ButtonAPI && "New Game".equalsIgnoreCase(safeButtonText((ButtonAPI) c))) {
                return (ButtonAPI) c;
            }
        }
        for (UIComponentAPI c : children) {
            if (c instanceof UIPanelAPI) {
                ButtonAPI b = findNewGameButton((UIPanelAPI) c, depth + 1);
                if (b != null) return b;
            }
        }
        return null;
    }
}
