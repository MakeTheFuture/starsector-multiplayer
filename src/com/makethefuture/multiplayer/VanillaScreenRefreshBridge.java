package com.makethefuture.multiplayer;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CoreUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;

import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.Surface;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.TabId;

/**
 * Bytecode-verified vanilla UI refresh bridge (starfarer_obf.jar 0.98.5a-RC10).
 *
 * Refreshes open vanilla CoreUIV2 tabs in place without losing scroll position or breaking
 * native controls:
 * - Fleet (F) & Officers (O): com.fs.starfarer.coreui.ifsuper -> getFleetPanel() (coreui.j) -> updateListContents()
 * - Refit (R): com.fs.starfarer.coreui.refit.Objectsuper -> syncWithCurrentVariant(false) (fallback syncWithCurrentVariant())
 * - Cargo (I) & Market Trade: com.fs.starfarer.campaign.ui.trade.F -> getSubmarketTradedWith() / update()
 * - Colonies / Outposts: OutpostListPanel.updateTable()/updateStats(), IndustryListPanel.recreateOverviewNoEconStep()
 * - Tier 2 (Production / Blueprints): CustomProductionPanel.updatePlanTable(...), *BlueprintBrowser.updateTable()
 * - Dialogue: native OptionPanelAPI.setOptionText(...) / setTooltip(...)
 */
public final class VanillaScreenRefreshBridge {
    private static final Logger log = Logger.getLogger(VanillaScreenRefreshBridge.class);

    private VanillaScreenRefreshBridge() {}

    public static TabId toProtocolTabId(CoreUITabId tab) {
        if (tab == null) return null;
        switch (tab) {
            case CHARACTER: return TabId.CHARACTER;
            case FLEET: return TabId.FLEET;
            case REFIT: return TabId.REFIT;
            case CARGO: return TabId.CARGO;
            case MAP: return TabId.MAP;
            case INTEL: return TabId.INTEL;
            case OUTPOSTS: return TabId.OUTPOSTS;
            default: return null;
        }
    }

    public static CoreUITabId toStarsectorTabId(TabId tab) {
        if (tab == null) return null;
        switch (tab) {
            case CHARACTER: return CoreUITabId.CHARACTER;
            case FLEET: return CoreUITabId.FLEET;
            case REFIT: return CoreUITabId.REFIT;
            case CARGO: return CoreUITabId.CARGO;
            case MAP: return CoreUITabId.MAP;
            case INTEL: return CoreUITabId.INTEL;
            case OUTPOSTS: return CoreUITabId.OUTPOSTS;
            default: return null;
        }
    }

    /**
     * Attempts an in-place bytecode-verified refresh of the currently open CoreUI tab
     * corresponding to the updated surface. Returns true if a native refresh hook ran.
     */
    public static boolean refreshOpenSurface(CampaignUIAPI ui, Surface surface) {
        if (ui == null || surface == null) return false;
        CoreUITabId openTab = ui.getCurrentCoreTab();
        if (openTab == null) return false;
        CoreUIAPI core = ui.getCore2();
        if (core == null) return false;

        Object currentTabPanel = invokeZeroArg(core, "getCurrentTab");
        if (currentTabPanel == null) return false;

        try {
            if ((surface == Surface.FLEET || surface == Surface.OFFICERS) && openTab == CoreUITabId.FLEET) {
                return refreshFleetPanel(currentTabPanel);
            }
            if (surface == Surface.REFIT && openTab == CoreUITabId.REFIT) {
                return refreshRefitPanel(currentTabPanel);
            }
            if ((surface == Surface.CARGO || surface == Surface.MARKET_TRADE) && openTab == CoreUITabId.CARGO) {
                return refreshCargoOrTradePanel(currentTabPanel);
            }
            if ((surface == Surface.COLONY || surface == Surface.PRODUCTION
                    || surface == Surface.BLUEPRINTS || surface == Surface.DOCTRINE)
                    && openTab == CoreUITabId.OUTPOSTS) {
                return refreshOutpostsPanel(currentTabPanel);
            }
            if (surface == Surface.INTEL && openTab == CoreUITabId.INTEL) {
                return invokeBoolean(currentTabPanel, "updateTable")
                        || invokeBoolean(currentTabPanel, "updateUI");
            }
        } catch (Throwable t) {
            log.debug("Multiplayer: screen refresh bridge skipped for " + surface + ": " + t.getMessage());
        }
        return false;
    }

    /** Fleet (F) & Officers (O): coreui.ifsuper -> getFleetPanel() (coreui.j) -> updateListContents(). */
    public static boolean refreshFleetPanel(Object tabPanel) {
        if (tabPanel == null) return false;
        Object fleetPanel = invokeZeroArg(tabPanel, "getFleetPanel");
        if (fleetPanel != null) {
            if (invokeBoolean(fleetPanel, "updateListContents")) return true;
            if (invokeOneBoolArg(fleetPanel, "recreateUI", false)) return true;
        }
        return invokeBoolean(tabPanel, "updateListContents")
                || invokeBoolean(tabPanel, "recreateUI");
    }

    /**
     * Refit (R): coreui.refit.Objectsuper.syncWithCurrentVariant(false) refreshes weapons, hullmods,
     * vents/capacitors, OP, and weapon groups in place without losing scroll position.
     */
    public static boolean refreshRefitPanel(Object tabPanel) {
        if (tabPanel == null) return false;
        if (invokeOneBoolArg(tabPanel, "syncWithCurrentVariant", false)) return true;
        if (invokeBoolean(tabPanel, "syncWithCurrentVariant")) return true;
        // Walk one level if tabPanel is RefitTab (coreui.refit.void) wrapping RefitPanel (Objectsuper)
        Object inner = findMethodReturningMatching(tabPanel, "syncWithCurrentVariant");
        if (inner != null) {
            if (invokeOneBoolArg(inner, "syncWithCurrentVariant", false)) return true;
            if (invokeBoolean(inner, "syncWithCurrentVariant")) return true;
        }
        return invokeBoolean(tabPanel, "updateFromCurrentVariant");
    }

    /** Cargo (I) & Market Trade: trade.F / trade.D live refresh. */
    public static boolean refreshCargoOrTradePanel(Object tabPanel) {
        if (tabPanel == null) return false;
        if (invokeBoolean(tabPanel, "update")) return true;
        // Re-trigger active submarket display if open on trade.F
        Object sub = invokeZeroArg(tabPanel, "getSubmarketTradedWith");
        if (sub != null) {
            if (invokeOneArg(tabPanel, "setSubmarketTradedWith", sub)) return true;
        }
        return invokeBoolean(tabPanel, "recreateUI");
    }

    /** Colony / Outposts / Custom Production / Blueprints refresh. */
    public static boolean refreshOutpostsPanel(Object tabPanel) {
        if (tabPanel == null) return false;
        boolean refreshed = false;
        if (invokeBoolean(tabPanel, "updateTable")) refreshed = true;
        if (invokeBoolean(tabPanel, "updateStats")) refreshed = true;
        if (invokeBoolean(tabPanel, "recreateOverviewNoEconStep")) refreshed = true;
        if (!refreshed && invokeBoolean(tabPanel, "recreate")) refreshed = true;
        return refreshed;
    }

    /** Reads the currently active SubmarketAPI from an open Market Trade screen, if any. */
    public static SubmarketAPI getActiveSubmarket(CampaignUIAPI ui) {
        if (ui == null || ui.getCore2() == null) return null;
        Object tab = invokeZeroArg(ui.getCore2(), "getCurrentTab");
        if (tab == null) return null;
        Object sub = invokeZeroArg(tab, "getSubmarketTradedWith");
        return sub instanceof SubmarketAPI ? (SubmarketAPI) sub : null;
    }

    /**
     * Annotates an option on a native vanilla OptionPanelAPI with inline player suggestion tags
     * (e.g. "Open the comm directory [Player 2]") without any custom UI or GL containers.
     */
    public static boolean annotateNativeDialogOption(InteractionDialogAPI dialog, Object optionId,
            String annotatedLabel, String extraTooltip) {
        if (dialog == null || optionId == null || annotatedLabel == null) return false;
        OptionPanelAPI opts = dialog.getOptionPanel();
        if (opts == null || !opts.hasOption(optionId)) return false;
        opts.setOptionText(annotatedLabel, optionId);
        if (extraTooltip != null && !extraTooltip.isEmpty()) {
            opts.setTooltip(optionId, extraTooltip);
        }
        return true;
    }

    /** Reads saved option list from vanilla OptionPanelAPI (com.fs.starfarer.ui.newui.O.getSavedOptionList). */
    public static List<?> getSavedOptions(InteractionDialogAPI dialog) {
        if (dialog == null || dialog.getOptionPanel() == null) return null;
        try {
            return dialog.getOptionPanel().getSavedOptionList();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Reads button-to-item map from com.fs.starfarer.ui.newui.O when available. */
    public static Map<?, ?> getOptionButtonMap(OptionPanelAPI opts) {
        if (opts == null) return null;
        Object res = invokeZeroArg(opts, "getButtonToItemMap");
        return res instanceof Map ? (Map<?, ?>) res : null;
    }

    private static Object invokeZeroArg(Object target, String methodName) {
        try {
            Method m = target.getClass().getMethod(methodName);
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean invokeBoolean(Object target, String methodName) {
        try {
            Method m = target.getClass().getMethod(methodName);
            m.invoke(target);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean invokeOneBoolArg(Object target, String methodName, boolean val) {
        try {
            Method m = target.getClass().getMethod(methodName, boolean.class);
            m.invoke(target, Boolean.valueOf(val));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean invokeOneArg(Object target, String methodName, Object arg) {
        if (arg == null) return false;
        try {
            for (Method m : target.getClass().getMethods()) {
                if (methodName.equals(m.getName()) && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].isAssignableFrom(arg.getClass())) {
                    m.invoke(target, arg);
                    return true;
                }
            }
        } catch (Throwable e) { log.debug("Multiplayer: reflection skip: " + e.getMessage()); }
        return false;
    }

    private static Object findMethodReturningMatching(Object parent, String targetMethod) {
        try {
            for (Method m : parent.getClass().getMethods()) {
                if (m.getParameterCount() == 0 && m.getName().startsWith("get")) {
                    Class<?> rt = m.getReturnType();
                    if (rt == null || rt.isPrimitive() || rt == String.class || rt == Object.class) continue;
                    for (Method innerM : rt.getMethods()) {
                        if (targetMethod.equals(innerM.getName())) {
                            return m.invoke(parent);
                        }
                    }
                }
            }
        } catch (Throwable e) { log.debug("Multiplayer: reflection skip: " + e.getMessage()); }
        return null;
    }
}
