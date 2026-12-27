package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CargoTransferHandlerAPI;
import com.fs.starfarer.api.campaign.CoreUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;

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

    /**
     * CoreUIV2.getCurrentTab() returns com.fs.starfarer.ui.z. Its Cargo/Market tab
     * (com.fs.starfarer.campaign.ui.E) owns the transfer handler (trade.F), which
     * holds the active submarket.
     */
    private static Object resolveTradeTarget(CampaignUIAPI ui) {
        if (ui == null || ui.getCore2() == null) return null;
        CoreUIAPI core = ui.getCore2();
        Object tab = invokeZeroArg(core, "getCurrentTab");
        if (tab != null) {
            Object handler = invokeZeroArg(tab, "getTransferHandler");
            if (handler != null) return handler;
            return tab;
        }
        // Platform-independent fallback through the public UI tree.
        if (ui.getCurrentCoreTab() == CoreUITabId.CARGO) {
            return findTransferHandler(core, new IdentityHashMap<Object, Boolean>(), 0);
        }
        return null;
    }

    private static Object findTransferHandler(Object node, IdentityHashMap<Object, Boolean> seen, int depth) {
        if (node == null || depth > 24 || seen.containsKey(node)) return null;
        seen.put(node, Boolean.TRUE);
        if (node instanceof CargoTransferHandlerAPI) return node;
        if (node instanceof UIPanelAPI) {
            List<?> children = ((UIPanelAPI) node).getChildrenCopy2();
            if (children != null) {
                for (Object child : children) {
                    Object hit = findTransferHandler(child, seen, depth + 1);
                    if (hit != null) return hit;
                }
            }
        }
        return null;
    }

    /** Reads the currently active SubmarketAPI from an open Market Trade screen, if any. */
    public static SubmarketAPI getActiveSubmarket(CampaignUIAPI ui) {
        Object target = resolveTradeTarget(ui);
        if (target == null) return null;
        if (target instanceof CargoTransferHandlerAPI) {
            return ((CargoTransferHandlerAPI) target).getSubmarketTradedWith();
        }
        Object sub = invokeZeroArg(target, "getSubmarketTradedWith");
        return sub instanceof SubmarketAPI ? (SubmarketAPI) sub : null;
    }

    /** Selects a specific SubmarketAPI on an open vanilla Market Trade screen (com.fs.starfarer.campaign.ui.trade.F). */
    public static boolean selectSubmarket(CampaignUIAPI ui, SubmarketAPI submarket) {
        if (ui == null || submarket == null || ui.getCore2() == null) return false;
        Object target = resolveTradeTarget(ui);
        if (target == null) return false;
        Object tab = invokeZeroArg(ui.getCore2(), "getCurrentTab");
        if (tab != null && tab != target) {
            // E.submarketPicked updates both the transfer handler and the visible cargo views.
            if (invokeOneArg(tab, "submarketPicked", submarket)) return true;
        }
        return invokeOneArg(target, "setSubmarketTradedWith", submarket);
    }

    /**
     * Scrapes live dialogue paragraphs from vanilla TextPanelAPI (com.fs.starfarer.ui.newui.c)
     * via public MethodHandles: getScroller() -> getContentContainer() -> getChildrenCopy() -> LabelAPI.getText().
     * Preserves the most recent maxParagraphs entries when long dialogues exceed the wire cap.
     */
    public static List<String> scrapeTextPanelParagraphs(TextPanelAPI textPanel, int maxParagraphs) {
        List<String> all = new ArrayList<String>();
        if (textPanel == null || maxParagraphs <= 0) return all;
        try {
            Object scroller = invokeZeroArg(textPanel, "getScroller");
            Object root = scroller != null ? invokeZeroArg(scroller, "getContentContainer") : null;
            if (root == null) root = scroller != null ? scroller : textPanel;
            collectLabelText(root, all, 0);
        } catch (Throwable e) {
            log.debug("Multiplayer: TextPanelAPI scrape skipped: " + e.getMessage());
        }
        if (all.size() > maxParagraphs) {
            return new ArrayList<String>(all.subList(all.size() - maxParagraphs, all.size()));
        }
        return all;
    }

    private static void collectLabelText(Object node, List<String> out, int depth) {
        if (node == null || depth > 4) return;
        if (node instanceof LabelAPI) {
            String t = ((LabelAPI) node).getText();
            if (t != null) {
                String trimmed = t.trim();
                if (!trimmed.isEmpty()) out.add(trimmed);
            }
            return;
        }
        Object childrenObj = invokeZeroArg(node, "getChildrenCopy");
        if (!(childrenObj instanceof List<?>)) {
            childrenObj = invokeZeroArg(node, "getChildrenCopy2");
        }
        if (childrenObj instanceof List<?>) {
            for (Object child : (List<?>) childrenObj) {
                collectLabelText(child, out, depth + 1);
            }
        }
    }

    /**
     * Annotates an option on a native vanilla OptionPanelAPI with inline player suggestion tags
     * (e.g. "Open the comm directory [Player 2]") without any custom UI or GL containers.
     * Passing non-null extraTooltip updates (or restores) the option tooltip; null leaves it unchanged.
     */
    public static boolean annotateNativeDialogOption(InteractionDialogAPI dialog, Object optionId,
            String annotatedLabel, String extraTooltip) {
        if (dialog == null || optionId == null || annotatedLabel == null) return false;
        OptionPanelAPI opts = dialog.getOptionPanel();
        if (opts == null || !opts.hasOption(optionId)) return false;
        opts.setOptionText(annotatedLabel, optionId);
        if (extraTooltip != null) {
            opts.setTooltip(optionId, extraTooltip.isEmpty() ? null : extraTooltip);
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

    private static final MethodHandles.Lookup PUBLIC_LOOKUP = MethodHandles.publicLookup();

    private static Object invokeZeroArg(Object target, String methodName) {
        if (target == null || methodName == null) return null;
        Class<?> cls = target.getClass();
        // Try common concrete return types (void is handled by invokeBoolean)
        Class<?>[] returnTypes = new Class<?>[] {
            Object.class, Map.class, SubmarketAPI.class, List.class
        };
        for (Class<?> rt : returnTypes) {
            try {
                MethodHandle mh = PUBLIC_LOOKUP.findVirtual(cls, methodName, MethodType.methodType(rt));
                return mh.invoke(target);
            } catch (NoSuchMethodException | IllegalAccessException ignored) {
                // try next return type
            } catch (Throwable ignored) {
                return null;
            }
        }
        // Fallback: try exact return types via privateLookupIn when the method returns a package/obf UI type
        try {
            MethodHandle mh = findZeroArgObjectHandle(cls, methodName);
            if (mh != null) return mh.invoke(target);
        } catch (Throwable ignored) {
            // safe no-op
        }
        return null;
    }

    private static MethodHandle findZeroArgObjectHandle(Class<?> cls, String methodName) {
        // Known vanilla CoreUI/Refit/Fleet getter return classes (obf or API)
        String[] knownReturnClasses = new String[] {
            "com.fs.starfarer.ui.O00o",
            "com.fs.starfarer.ui.O00o$Oo",
            "com.fs.starfarer.api.ui.ScrollPanelAPI",
            "com.fs.starfarer.api.ui.UIPanelAPI",
            "com.fs.starfarer.coreui.j",
            "com.fs.starfarer.coreui.refit.Objectsuper",
            "com.fs.starfarer.api.campaign.econ.SubmarketAPI",
            "com.fs.starfarer.ui.z",
            "com.fs.starfarer.campaign.ui.trade.F",
            "com.fs.starfarer.campaign.ui.trade.return",
            "java.util.Map"
        };
        for (String name : knownReturnClasses) {
            try {
                Class<?> rt = Class.forName(name, false, cls.getClassLoader());
                return PUBLIC_LOOKUP.findVirtual(cls, methodName, MethodType.methodType(rt));
            } catch (Throwable ignored) {
                // try next
            }
        }
        Class<?> enc = cls.getEnclosingClass();
        if (enc != null) {
            for (Class<?> sibling : enc.getDeclaredClasses()) {
                try {
                    return PUBLIC_LOOKUP.findVirtual(cls, methodName, MethodType.methodType(sibling));
                } catch (Throwable ignored) {
                    // try next
                }
            }
        }
        return null;
    }

    private static boolean invokeBoolean(Object target, String methodName) {
        if (target == null || methodName == null) return false;
        Class<?> cls = target.getClass();
        try {
            MethodHandle mh = PUBLIC_LOOKUP.findVirtual(cls, methodName, MethodType.methodType(void.class));
            mh.invoke(target);
            return true;
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
            try {
                MethodHandle mh = PUBLIC_LOOKUP.findVirtual(cls, methodName, MethodType.methodType(boolean.class));
                mh.invoke(target);
                return true;
            } catch (Throwable ignored2) {
                return false;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean invokeOneBoolArg(Object target, String methodName, boolean val) {
        if (target == null || methodName == null) return false;
        try {
            MethodHandle mh = PUBLIC_LOOKUP.findVirtual(target.getClass(), methodName,
                    MethodType.methodType(void.class, boolean.class));
            mh.invoke(target, val);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean invokeOneArg(Object target, String methodName, Object arg) {
        if (target == null || methodName == null || arg == null) return false;
        Class<?> cls = target.getClass();
        Class<?> argCls = arg.getClass();
        // Try exact class, SubmarketAPI interface, and Object
        Class<?>[] candidates = new Class<?>[] { argCls, SubmarketAPI.class, Object.class };
        for (Class<?> param : candidates) {
            if (!param.isAssignableFrom(argCls)) continue;
            try {
                MethodHandle mh = PUBLIC_LOOKUP.findVirtual(cls, methodName, MethodType.methodType(void.class, param));
                mh.invoke(target, arg);
                return true;
            } catch (NoSuchMethodException | IllegalAccessException ignored) {
                // try next
            } catch (Throwable e) {
                log.debug("Multiplayer: MethodHandle skip: " + e.getMessage());
                return false;
            }
        }
        return false;
    }

    private static Object findMethodReturningMatching(Object parent, String targetMethod) {
        if (parent == null || targetMethod == null) return null;
        // Known wrapper getters (e.g. RefitTab -> getRefitPanel / getPanel)
        for (String getter : new String[] { "getRefitPanel", "getPanel", "getInner", "getContent" }) {
            Object child = invokeZeroArg(parent, getter);
            if (child != null) return child;
        }
        return null;
    }
}
