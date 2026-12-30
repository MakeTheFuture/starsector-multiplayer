package com.makethefuture.multiplayer;

import java.awt.Color;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.CargoTransferHandlerAPI;
import com.fs.starfarer.api.campaign.CoreUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.CommDirectoryEntryAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.util.Misc;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.ParagraphHighlight;

import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.CommDirEntrySnapshot;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.Surface;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.VoteHighlightPlan;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.VoterEntry;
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
            MpTestMode.onCaughtError("screen-refresh", t);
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
        boolean refreshed = false;
        Object handler = invokeZeroArg(tabPanel, "getTransferHandler");
        if (handler == null && tabPanel instanceof UIPanelAPI) {
            handler = findTransferHandler(tabPanel, new IdentityHashMap<Object, Boolean>(), 0);
        }
        if (handler != null) {
            if (invokeBoolean(handler, "update")) refreshed = true;
            if (invokeBoolean(handler, "updateUI")) refreshed = true;
            if (invokeBoolean(handler, "recreateUI")) refreshed = true;
            Object sub = (handler instanceof CargoTransferHandlerAPI)
                    ? ((CargoTransferHandlerAPI) handler).getSubmarketTradedWith()
                    : invokeZeroArg(handler, "getSubmarketTradedWith");
            if (sub != null && invokeOneArg(handler, "setSubmarketTradedWith", sub)) {
                refreshed = true;
            }
        }
        if (invokeBoolean(tabPanel, "update")) refreshed = true;
        if (!refreshed) {
            Object sub = invokeZeroArg(tabPanel, "getSubmarketTradedWith");
            if (sub != null && invokeOneArg(tabPanel, "setSubmarketTradedWith", sub)) {
                refreshed = true;
            }
        }
        if (!refreshed && invokeBoolean(tabPanel, "recreateUI")) refreshed = true;
        return refreshed;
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

    /**
     * Read-only snapshot of an open vanilla Market Trade screen's unconfirmed transaction
     * (com.fs.starfarer.campaign.ui.trade.F).
     */
    static final class StagedMarketTrade {
        final SubmarketAPI submarket;
        final CargoAPI bought;
        final CargoAPI sold;
        final CargoStackAPI pickedUpStack;
        final boolean cursorFromMarket;
        final boolean uncertain;
        final boolean transactionExists;

        StagedMarketTrade(SubmarketAPI submarket, CargoAPI bought, CargoAPI sold,
                          CargoStackAPI pickedUpStack, boolean cursorFromMarket,
                          boolean uncertain, boolean transactionExists) {
            this.submarket = submarket;
            this.bought = bought;
            this.sold = sold;
            this.pickedUpStack = pickedUpStack;
            this.cursorFromMarket = cursorFromMarket;
            this.uncertain = uncertain;
            this.transactionExists = transactionExists;
        }

        boolean hasUnconfirmedChanges() {
            return transactionExists
                    || (bought != null && !bought.isEmpty())
                    || (sold != null && !sold.isEmpty())
                    || pickedUpStack != null;
        }
    }

    /**
     * Reads the unconfirmed local transaction (staged buys, staged sells, and cursor item)
     * from an open vanilla Market Trade screen, if any.
     */
    static StagedMarketTrade getStagedMarketTrade(CampaignUIAPI ui) {
        if (ui == null || ui.getCurrentCoreTab() != CoreUITabId.CARGO) return null;
        Object target = resolveTradeTarget(ui);
        if (target == null) return null;
        Object subObj = (target instanceof CargoTransferHandlerAPI)
                ? ((CargoTransferHandlerAPI) target).getSubmarketTradedWith()
                : invokeZeroArg(target, "getSubmarketTradedWith");
        if (!(subObj instanceof SubmarketAPI)) return null;
        SubmarketAPI sub = (SubmarketAPI) subObj;

        Object bObj = invokeZeroArg(target, "getBought");
        Object sObj = invokeZeroArg(target, "getSold");
        Object pObj = invokeZeroArg(target, "getPickedUpStack");
        Object txObj = invokeZeroArg(target, "transactionExists");

        CargoAPI bought = bObj instanceof CargoAPI ? (CargoAPI) bObj : null;
        CargoAPI sold = sObj instanceof CargoAPI ? (CargoAPI) sObj : null;
        CargoStackAPI pickedUp = pObj instanceof CargoStackAPI ? (CargoStackAPI) pObj : null;
        if (pickedUp != null && (pickedUp.isNull() || pickedUp.getSize() <= 0f)) {
            pickedUp = null;
        }
        boolean txExists = Boolean.TRUE.equals(txObj);
        boolean cursorFromMarket = false;
        boolean uncertain = false;
        if (pickedUp != null) {
            Object orig = invokeZeroArg(target, "getOrigStackSource");
            Object m1 = (target instanceof CargoTransferHandlerAPI)
                    ? ((CargoTransferHandlerAPI) target).getManifestOne()
                    : invokeZeroArg(target, "getManifestOne");
            Object m2 = invokeZeroArg(target, "getManifestTwo");
            if (orig != null && m2 != null && orig == m2) {
                cursorFromMarket = true;
            } else if (orig != null && m1 != null && orig == m1) {
                cursorFromMarket = false;
            } else {
                uncertain = true;
            }
        }
        if (txExists && bought == null && sold == null && pickedUp == null) {
            uncertain = true;
        }
        StagedMarketTrade staged = new StagedMarketTrade(sub, bought, sold, pickedUp, cursorFromMarket, uncertain, txExists);
        return staged.hasUnconfirmedChanges() ? staged : null;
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
        return scrapeTextPanelParagraphs(textPanel, maxParagraphs, null);
    }

    /**
     * Scrapes live dialogue paragraphs and optional per-paragraph RGB base colors from vanilla
     * TextPanelAPI via public MethodHandles and LabelAPI.getColor().
     */
    public static List<String> scrapeTextPanelParagraphs(TextPanelAPI textPanel, int maxParagraphs,
            List<Integer> outColorRgbs) {
        return scrapeTextPanelParagraphs(textPanel, maxParagraphs, outColorRgbs, null);
    }

    /**
     * Scrapes live dialogue paragraphs, per-paragraph RGB base colors, and per-paragraph inline
     * highlight spans (with highlight RGB colors) via public MethodHandles on LabelAPI.getRenderer().
     */
    public static List<String> scrapeTextPanelParagraphs(TextPanelAPI textPanel, int maxParagraphs,
            List<Integer> outColorRgbs, List<List<ParagraphHighlight>> outHighlights) {
        List<String> all = new ArrayList<String>();
        List<Integer> colors = outColorRgbs != null ? new ArrayList<Integer>() : null;
        List<List<ParagraphHighlight>> highlights = outHighlights != null ? new ArrayList<List<ParagraphHighlight>>() : null;
        if (textPanel == null || maxParagraphs <= 0) return all;
        try {
            Object scroller = invokeZeroArg(textPanel, "getScroller");
            Object root = scroller != null ? invokeZeroArg(scroller, "getContentContainer") : null;
            if (root == null) root = scroller != null ? scroller : textPanel;
            collectLabelTextAndColors(root, all, colors, highlights, 0);
        } catch (Throwable e) {
            log.debug("Multiplayer: TextPanelAPI scrape skipped: " + e.getMessage());
            MpTestMode.onCaughtError("text-panel-scrape", e);
        }
        if (all.size() > maxParagraphs) {
            int start = all.size() - maxParagraphs;
            if (outColorRgbs != null && colors != null && colors.size() >= all.size()) {
                outColorRgbs.addAll(colors.subList(start, all.size()));
            }
            if (outHighlights != null && highlights != null && highlights.size() >= all.size()) {
                outHighlights.addAll(highlights.subList(start, all.size()));
            }
            return new ArrayList<String>(all.subList(start, all.size()));
        }
        if (outColorRgbs != null && colors != null) outColorRgbs.addAll(colors);
        if (outHighlights != null && highlights != null) outHighlights.addAll(highlights);
        return all;
    }

    private static void collectLabelTextAndColors(Object node, List<String> out, List<Integer> colors,
            List<List<ParagraphHighlight>> highlights, int depth) {
        if (node == null || depth > 4) return;
        if (node instanceof LabelAPI) {
            LabelAPI lbl = (LabelAPI) node;
            String t = lbl.getText();
            if (t != null && !t.trim().isEmpty()) {
                out.add(t);
                if (colors != null) {
                    Color c = null;
                    try { c = lbl.getColor(); } catch (RuntimeException ignored) {}
                    colors.add(Integer.valueOf(c != null ? (c.getRGB() & 0xFFFFFF) : 0));
                }
                if (highlights != null) {
                    highlights.add(extractLabelHighlights(lbl, t));
                }
            }
            return;
        }
        Object children = invokeZeroArg(node, "getChildrenCopy");
        if (children instanceof List<?>) {
            for (Object child : (List<?>) children) {
                collectLabelTextAndColors(child, out, colors, highlights, depth + 1);
            }
        }
    }

    /**
     * Extracts inline highlight spans [start, end) and RGB colors from a vanilla LabelAPI
     * via public MethodHandles on getRenderer() -> Object.super() (boolean[]) and Òo0000() (Color).
     * Uses dynamic runtime faction lookup over Global.getSector().getAllFactions() to preserve
     * faction-colored spans when vanilla's default highlight color is set.
     */
    public static List<ParagraphHighlight> extractLabelHighlights(LabelAPI lbl, String text) {
        if (lbl == null || text == null || text.isEmpty()) return java.util.Collections.emptyList();
        try {
            Object renderer = invokeZeroArg(lbl, "getRenderer");
            if (renderer == null) return java.util.Collections.emptyList();
            boolean[] mask = null;
            try {
                MethodHandle mhMask = GameDiscovery.rendererMethod(renderer.getClass(), "()[Z");
                mask = (boolean[]) mhMask.invoke(renderer);
            } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandle.invoke declares Throwable
                if (t instanceof Error) throw (Error) t;
            }
            if (mask == null || mask.length == 0) return java.util.Collections.emptyList();

            Color hlColor = null;
            try {
                MethodHandle mhCol = GameDiscovery.highlightColor(renderer.getClass(), false);
                hlColor = (Color) mhCol.invoke(renderer);
            } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandle.invoke declares Throwable
                if (t instanceof Error) throw (Error) t;
            }
            int defaultHlRgb = 0;
            try {
                Color mc = Misc.getHighlightColor();
                if (mc != null) defaultHlRgb = mc.getRGB() & 0xFFFFFF;
            } catch (RuntimeException ex) {
                defaultHlRgb = 0;
            }
            int baseHlRgb = hlColor != null ? (hlColor.getRGB() & 0xFFFFFF) : defaultHlRgb;
            return extractSpansFromHighlightMask(text, mask, baseHlRgb, defaultHlRgb);
        } catch (RuntimeException ex) {
            return java.util.Collections.emptyList();
        }
    }

    /** Pure span extractor from a per-character boolean[] highlight mask. */
    public static List<ParagraphHighlight> extractSpansFromHighlightMask(
            String text, boolean[] mask, int baseHlRgb, int defaultHlRgb) {
        if (text == null || mask == null || text.isEmpty() || mask.length == 0) {
            return java.util.Collections.emptyList();
        }
        int len = Math.min(text.length(), mask.length);
        List<ParagraphHighlight> spans = new ArrayList<ParagraphHighlight>();
        int i = 0;
        while (i < len && spans.size() < ParagraphHighlight.MAX_SPANS_PER_PARA) {
            if (!mask[i]) { i++; continue; }
            int start = i;
            while (i < len && mask[i]) i++;
            int end = i;
            String sub = text.substring(start, end).trim();
            if (sub.isEmpty()) continue;
            int rgb = baseHlRgb;
            if (rgb == 0 || rgb == defaultHlRgb) {
                int factionRgb = resolveDynamicFactionColorRgb(sub);
                if (factionRgb != 0) rgb = factionRgb;
            }
            spans.add(new ParagraphHighlight(start, end, rgb));
        }
        return spans;
    }

    private static int resolveDynamicFactionColorRgb(String spanText) {
        if (spanText == null || spanText.length() < 3) return 0;
        try {
            if (Global.getSector() == null) return 0;
            String lower = spanText.trim().toLowerCase(java.util.Locale.ROOT);
            for (FactionAPI f : Global.getSector().getAllFactions()) {
                if (f == null || f.getBaseUIColor() == null) continue;
                if (matchesFactionLabel(lower, f.getDisplayName())
                        || matchesFactionLabel(lower, f.getDisplayNameWithArticle())
                        || matchesFactionLabel(lower, f.getDisplayNameLong())
                        || matchesFactionLabel(lower, f.getPersonNamePrefix())) {
                    return f.getBaseUIColor().getRGB() & 0xFFFFFF;
                }
            }
        } catch (RuntimeException ignored) {}
        return 0;
    }

    private static boolean matchesFactionLabel(String lowerSpan, String candidate) {
        if (candidate == null || candidate.trim().isEmpty()) return false;
        String c = candidate.trim().toLowerCase(java.util.Locale.ROOT);
        return lowerSpan.equals(c) || (c.length() >= 4 && lowerSpan.startsWith(c + " "));
    }

    /** Scraped visual-panel flags from vanilla's active person visual (minimalMode + withRelBar). */
    public static final class PersonVisualFlags {
        public final boolean found;
        public final boolean minimalMode;
        public final boolean withRelBar;

        public PersonVisualFlags(boolean found, boolean minimalMode, boolean withRelBar) {
            this.found = found;
            this.minimalMode = minimalMode;
            this.withRelBar = withRelBar;
        }
    }

    /** The primary speaker actually displayed by vanilla's VisualPanelAPI. */
    public static final class DisplayedPerson {
        public final PersonAPI person;
        public final boolean minimalMode;
        public final boolean withRelBar;

        DisplayedPerson(PersonAPI person, boolean minimalMode, boolean withRelBar) {
            this.person = person;
            this.minimalMode = minimalMode;
            this.withRelBar = withRelBar;
        }
    }

    public static DisplayedPerson scrapeDisplayedPerson(InteractionDialogAPI dialog) {
        if (dialog == null) return null;
        Object visual = dialog.getVisualPanel();
        DisplayedPerson found = findDisplayedPerson(visual != null ? visual : dialog, 0);
        if (found == null && visual != null && visual != dialog) {
            found = findDisplayedPerson(dialog, 0);
        }
        return found;
    }

    private static DisplayedPerson findDisplayedPerson(Object node, int depth) {
        if (node == null || depth > 4) return null;
        Class<?> cls = node.getClass();
        if (GameDiscovery.isCommDirectory(cls)) return null;
        try {
            MethodHandle min = PUBLIC_LOOKUP.findVirtual(cls, "isMinimalMode", MethodType.methodType(boolean.class));
            MethodHandle rel = PUBLIC_LOOKUP.findVirtual(cls, "isWithRelBar", MethodType.methodType(boolean.class));
            Class<?> personType = PersonAPI.class;
            boolean nativePanel = GameDiscovery.isPersonPanel(cls);
            if (nativePanel) {
                personType = loadVanilla(node, "com.fs.starfarer.rpg.Person");
            }
            if (personType == null) return null;
            MethodHandle getPerson = PUBLIC_LOOKUP.findVirtual(cls, "getPerson", MethodType.methodType(personType));
            if (nativePanel && isDialogFadingOrFadedOut(node)) return null;
            Object person = getPerson.invoke(node);
            if (!(person instanceof PersonAPI)) return null;
            return new DisplayedPerson((PersonAPI) person, (Boolean) min.invoke(node), (Boolean) rel.invoke(node));
        } catch (NoSuchMethodException | IllegalAccessException ex) {
            // Not a person panel; inspect its children.
        } catch (Throwable ex) { // THROWABLE-EXEMPT: MethodHandle.invoke declares Throwable
            if (ex instanceof Error) throw (Error) ex;
            log.debug("Multiplayer: displayed person probe skipped: " + ex);
            return null;
        }
        Object children = invokeZeroArg(node, "getChildrenCopy");
        if (!(children instanceof List<?>) && node instanceof UIPanelAPI) {
            children = ((UIPanelAPI) node).getChildrenCopy2();
        }
        if (children instanceof List<?>) {
            List<?> list = (List<?>) children;
            // Vanilla appends the replacement visual after the previous, fading visual.
            for (int i = list.size() - 1; i >= 0; i--) {
                DisplayedPerson found = findDisplayedPerson(list.get(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** Dynamically probes the dialog's visual panel children for vanilla PersonInfo flags (public MethodHandles only). */
    public static PersonVisualFlags scrapePersonVisualFlags(InteractionDialogAPI dialog) {
        if (dialog == null) return new PersonVisualFlags(false, false, true);
        try {
            return findPersonVisualFlags(dialog, 0);
        } catch (RuntimeException ex) {
            return new PersonVisualFlags(false, false, true);
        }
    }

    private static PersonVisualFlags findPersonVisualFlags(Object node, int depth) {
        if (node == null || depth > 4) return new PersonVisualFlags(false, false, true);
        try {
            MethodHandle mhMin = PUBLIC_LOOKUP.findVirtual(node.getClass(), "isMinimalMode",
                    MethodType.methodType(boolean.class));
            MethodHandle mhRel = PUBLIC_LOOKUP.findVirtual(node.getClass(), "isWithRelBar",
                    MethodType.methodType(boolean.class));
            boolean min = (Boolean) mhMin.invoke(node);
            boolean rel = (Boolean) mhRel.invoke(node);
            return new PersonVisualFlags(true, min, rel);
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandle.invoke declares Throwable
            if (t instanceof Error) throw (Error) t;
        }
        Object children = invokeZeroArg(node, "getChildrenCopy");
        if (children instanceof List<?>) {
            for (Object child : (List<?>) children) {
                PersonVisualFlags found = findPersonVisualFlags(child, depth + 1);
                if (found.found) return found;
            }
        }
        return new PersonVisualFlags(false, false, true);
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
        if (opts == null) return false;
        if (opts.hasOption(optionId)) {
            opts.setOptionText(annotatedLabel, optionId);
            if (extraTooltip != null) {
                opts.setTooltip(optionId, extraTooltip.isEmpty() ? null : extraTooltip);
            }
            return true;
        }
        // Fallback for fleet-encounter and non-String/null-data options where optionId is an O$Oo wrapper
        // or its string identity rather than a String/Enum accepted by O.hasOption(Object).
        Map<?, ?> buttonMap = getOptionButtonMap(opts);
        if (buttonMap == null || buttonMap.isEmpty()) return false;
        String optStr = String.valueOf(optionId);
        for (Map.Entry<?, ?> e : buttonMap.entrySet()) {
            Object btn = e.getKey();
            Object item = e.getValue();
            Object data = HostDialogMirrorBridge.extractOptionData(item);
            if (matchesOptionEntry(optionId, optStr, item, data)) {
                if (data != null && opts.hasOption(data)) {
                    opts.setOptionText(annotatedLabel, data);
                    if (extraTooltip != null) {
                        opts.setTooltip(data, extraTooltip.isEmpty() ? null : extraTooltip);
                    }
                    return true;
                }
                if (item != null) {
                    try {
                        HostDialogMirrorBridge.setOptionText(item, annotatedLabel);
                    } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandle.invoke declares throws Throwable for optional O$Oo.oO0000 setter
                        log.debug("Multiplayer: O$Oo.oO0000 setter skipped: " + t.getMessage());
                    }
                }
                if (btn instanceof com.fs.starfarer.api.ui.ButtonAPI) {
                    com.fs.starfarer.api.ui.ButtonAPI b = (com.fs.starfarer.api.ui.ButtonAPI) btn;
                    String existing = b.getText();
                    String prefix = extractShortcutPrefix(existing);
                    b.setText(prefix + annotatedLabel);
                    return true;
                }
            }
        }
        return false;
    }

    /** Pure matcher for O.getButtonToItemMap entries covering String, Enum, non-String data, and O$Oo wrappers. */
    public static boolean matchesOptionEntry(Object optionId, String optStr, Object item, Object data) {
        if (optionId == null) return false;
        if (optionId == item || optionId.equals(item)) return true;
        if (data != null && (optionId == data || optionId.equals(data))) return true;
        if (optStr != null && !optStr.isEmpty()) {
            if (data != null && optStr.equals(String.valueOf(data))) return true;
            if (item != null && optStr.equals(String.valueOf(item))) return true;
        }
        return false;
    }

    private static String extractShortcutPrefix(String existing) {
        if (existing == null || existing.isEmpty()) return "";
        int dot = existing.indexOf(". ");
        if (dot > 0 && dot <= 3) {
            boolean allDigits = true;
            for (int i = 0; i < dot; i++) {
                if (!Character.isDigit(existing.charAt(i))) { allDigits = false; break; }
            }
            if (allDigits) return existing.substring(0, dot + 2);
        }
        return "";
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
        try {
            return GameClassMetadata.zeroArg(cls, methodName);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            return null;
        }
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

    /**
     * Closes the currently open native CoreUI screen.
     * Vanilla CampaignState.showCoreUITab(null) does nothing because CoreUIV2.setCurrentTab
     * ignores tabs without a button. CoreUIV2.dismiss(0) is the same path vanilla uses for Escape
     * and for VisualPanelAPI.closeCoreUI().
     */
    public static boolean closeCoreUI(CampaignUIAPI ui) {
        return closeCoreUI(ui, false);
    }

    /**
     * Closes a lock-denied screen. A denied Refit discards unsaved changes and closes the whole
     * CoreUI without showing Refit prompts.
     */
    public static boolean closeDeniedCoreUI(CampaignUIAPI ui) {
        return closeCoreUI(ui, true);
    }

    private static boolean closeCoreUI(CampaignUIAPI ui, boolean denied) {
        if (ui == null || ui.getCurrentCoreTab() == null) return false;
        try {
            CoreUIAPI core = ui.getCore2();
            if (core == null) return false;
            if (denied && ui.getCurrentCoreTab() == CoreUITabId.REFIT) {
                Object refit = optionalGetter(core, "getCurrentTab");
                if (refit == null && nativeDialogBase(core.getClass()) != null) {
                    // The panel is already closed; only the stale tab selection remains.
                    // Do not dismiss again, which could affect another campaign dialog.
                    clearClosedRefitHighlight(core);
                    return true;
                }
                if (refit != null && hasGetter(refit, "getRefitPanel")) {
                    Object panel = optionalGetter(refit, "getRefitPanel");
                    if (panel != null) {
                        MethodHandle edited = PUBLIC_LOOKUP.findVirtual(panel.getClass(), "isEditedSinceSave",
                                MethodType.methodType(boolean.class));
                        if ((boolean) edited.invoke(panel)) {
                            Object design = optionalGetter(panel, "getDesignDisplay");
                            if (design != null) {
                                PUBLIC_LOOKUP.findVirtual(design.getClass(), "undo",
                                        MethodType.methodType(void.class)).invoke(design);
                            }
                            PUBLIC_LOOKUP.findVirtual(panel.getClass(), "setEditedSinceSave",
                                    MethodType.methodType(void.class, boolean.class)).invoke(panel, false);
                        }
                    }
                }
                try {
                    dismissRefitPopups(core, core, refit);
                    Object dialogParent = optionalGetter(core, "getDialogParent");
                    if (dialogParent == null) dialogParent = core.getParent();
                    if (dialogParent instanceof UIPanelAPI && dialogParent != core) {
                        dismissRefitPopups((UIPanelAPI) dialogParent, core, refit);
                    }
                } catch (Throwable e) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
                    log.warn("Multiplayer: could not close a Refit pop-up: " + e);
                }

                Class<?> base = nativeDialogBase(core.getClass());
                if (base != null) {
                    // CoreUIV2 disables the base dialog's own fade, so the base dialog's dismiss()
                    // only notifies CoreUIV2.dialogDismissed(). Call that public callback directly
                    // to bypass Refit prompts and close the current tab exactly once.
                    Class<?> coreClass = core.getClass();
                    MethodHandle dismissed = PUBLIC_LOOKUP.findVirtual(coreClass, "dialogDismissed",
                            MethodType.methodType(void.class, base, int.class));
                    com.fs.starfarer.api.campaign.CoreInteractionListener listener =
                            (com.fs.starfarer.api.campaign.CoreInteractionListener) PUBLIC_LOOKUP.findVirtual(
                                    coreClass, "getListener",
                                    MethodType.methodType(com.fs.starfarer.api.campaign.CoreInteractionListener.class))
                                    .invoke(core);
                    dismissed.invoke(core, core, 0);
                    if (listener != null) listener.coreUIDismissed();
                    clearClosedRefitHighlight(core);
                    return true;
                }
            }
            InteractionDialogAPI dialog = ui.getCurrentInteractionDialog();
            if (dialog != null && dialog.getVisualPanel() != null) {
                dialog.getVisualPanel().closeCoreUI();
                return true;
            }
            MethodHandle dismiss = MethodHandles.publicLookup().findVirtual(
                    core.getClass(), "dismiss", MethodType.methodType(void.class, int.class));
            dismiss.invoke(core, 0);
            if (denied && nativeDialogBase(core.getClass()) == null) {
                clearClosedRefitHighlight(core);
            }
            return true;
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
            log.warn("Multiplayer: could not close native CoreUI screen: " + t);
            MpTestMode.onCaughtError("screen-refresh-close", t);
            return false;
        }
    }

    /**
     * CampaignState.getCurrentCoreTab() derives the open tab from the highlighted tab button.
     * CoreUIV2.closeCurrent() only unhighlights buttons when a panel is still attached, so a
     * closed Refit can leave the Refit button highlighted and appear to remain open.
     */
    private static void clearClosedRefitHighlight(CoreUIAPI core) throws Throwable {
        Class<?> coreClass = core.getClass();
        boolean nativeCore = nativeDialogBase(coreClass) != null;
        if (nativeCore) {
            if (optionalGetter(core, "getCurrentTab") != null) return;
        } else {
            // Alternate implementations used outside the game expose the same public methods.
            try {
                PUBLIC_LOOKUP.findVirtual(coreClass, "getButtons", MethodType.methodType(Object.class));
            } catch (NoSuchMethodException | IllegalAccessException e) {
                return;
            }
            if (optionalGetter(core, "getCurrentTab") != null) return;
        }
        Object buttons = GameClassMetadata.zeroArg(coreClass, "getButtons").invoke(core);
        if (buttons == null) return;
        Object map = PUBLIC_LOOKUP.findVirtual(buttons.getClass(), "getButtons",
                MethodType.methodType(Map.class)).invoke(buttons);
        if (!(map instanceof Map<?, ?>)) return;
        for (Object button : ((Map<?, ?>) map).values()) {
            if (button == null) continue;
            PUBLIC_LOOKUP.findVirtual(button.getClass(), "unhighlight", MethodType.methodType(void.class))
                    .invoke(button);
        }
    }

    /** Vanilla's base dialog class; CoreUIV2 overrides its dismiss() to show Refit prompts. */
    private static Class<?> nativeDialogBase(Class<?> cls) {
        Class<?> parent = cls.getSuperclass();
        return parent == null ? null : GameDiscovery.dialogBase(parent);
    }

    private static Class<?> loadVanilla(Object owner, String name) {
        try {
            return Class.forName(name, false, owner.getClass().getClassLoader());
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    private static boolean hasGetter(Object target, String name) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            if (GameDiscovery.isRefitTab(c)) return true;
        }
        try {
            // Test and alternate implementations expose the same public Refit getter.
            PUBLIC_LOOKUP.findVirtual(target.getClass(), name,
                    MethodType.methodType(Object.class));
            return true;
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return false;
        }
    }

    private static Object optionalGetter(Object target, String name) throws Throwable {
        if (target == null) return null;
        MethodHandle getter;
        try {
            getter = GameClassMetadata.zeroArg(target.getClass(), name);
        } catch (NoSuchMethodException e) {
            return null;
        }
        return getter.invoke(target);
    }

    private static void dismissRefitPopups(UIPanelAPI parent, CoreUIAPI core, Object refit) throws Throwable {
        List<com.fs.starfarer.api.ui.UIComponentAPI> children = parent.getChildrenCopy2();
        if (children == null) return;
        for (com.fs.starfarer.api.ui.UIComponentAPI child : children) {
            if (child == null || child == core) continue;
            // Vanilla screens contain non-public components. Only inspect known dialog classes,
            // and invoke their methods through the public class that declares them.
            Class<?> dialogClass = null;
            boolean warning = false;
            for (Class<?> c = child.getClass(); c != null; c = c.getSuperclass()) {
                if (GameDiscovery.isWarningDialog(c)) warning = true;
                if (GameDiscovery.isDialogImplementation(c)) dialogClass = c;
            }
            if (dialogClass != null) {
                Class<?> base = GameDiscovery.dialogBase(child.getClass());
                if (base != null) dialogClass = base;
            } else {
                try {
                    // Alternate implementations expose a public generic delegate getter.
                    PUBLIC_LOOKUP.findVirtual(child.getClass(), "getDelegate", MethodType.methodType(Object.class));
                    dialogClass = child.getClass();
                } catch (NoSuchMethodException | IllegalAccessException e) {
                    // Non-public vanilla components, such as CampaignState$1, are not dialogs.
                    continue;
                }
            }
            if (dialogClass == null) continue;

            Class<?> delegateType = null;
            try {
                delegateType = GameDiscovery.dialogDelegate(dialogClass);
            } catch (ReflectiveOperationException ignored) {
                // Alternate implementations may expose only a generic delegate getter.
            }
            MethodHandle getter = null;
            MethodHandle setter = null;
            if (delegateType != null) {
                try {
                    getter = PUBLIC_LOOKUP.findVirtual(dialogClass, "getDelegate", MethodType.methodType(delegateType));
                    setter = PUBLIC_LOOKUP.findVirtual(dialogClass, "setDelegate",
                            MethodType.methodType(void.class, delegateType));
                } catch (NoSuchMethodException e) {
                    getter = null;
                    setter = null;
                }
            }
            if (getter == null) {
                getter = PUBLIC_LOOKUP.findVirtual(dialogClass, "getDelegate", MethodType.methodType(Object.class));
                setter = PUBLIC_LOOKUP.findVirtual(dialogClass, "setDelegate", MethodType.methodType(void.class, Object.class));
            }
            Object delegate = getter.invoke(child);
            boolean related = delegate != null && (delegate == core || delegate == refit
                    || isNestedInCore(delegate.getClass(), core.getClass()));
            if (!related && !(warning && parent == core)) continue;

            // Detach the callback so closing the pop-up cannot reopen or save the denied Refit.
            setter.invoke(child, (Object) null);
            Class<?> dismissClass = dialogClass;
            if (GameDiscovery.isWarningDialog(child.getClass())) {
                dismissClass = child.getClass();
            } else {
                for (Class<?> c = child.getClass(); c != null; c = c.getSuperclass()) {
                    if (GameDiscovery.isDialogImplementation(c)) {
                        dismissClass = c;
                        break;
                    }
                }
            }
            PUBLIC_LOOKUP.findVirtual(dismissClass, "dismiss", MethodType.methodType(void.class, int.class))
                    .invoke(child, 1);
        }
    }

    /**
     * True only when a real confirmation dialog is open over a managed CoreUI tab.
     * CampaignState.isShowingDialog() also returns true for the CoreUI itself and for help pop-ups.
     */
    static boolean isConfirmationDialogOverCore(CampaignUIAPI ui) {
        if (ui == null || !ui.isShowingDialog() || ui.getCurrentInteractionDialog() != null) return false;
        try {
            Object dialogType = null;
            boolean known = false;
            try {
                dialogType = GameClassMetadata.zeroArg(ui.getClass(), "getDialogType").invoke(ui);
                known = true;
            } catch (NoSuchMethodException e) {
                known = false;
            }
            if (!known) {
                try {
                    dialogType = PUBLIC_LOOKUP.findVirtual(ui.getClass(), "getDialogType",
                            MethodType.methodType(String.class)).invoke(ui);
                    known = true;
                } catch (NoSuchMethodException e) {
                    known = false;
                }
            }
            if (!known || dialogType == null) return false;
            String name = dialogType instanceof Enum<?> ? ((Enum<?>) dialogType).name() : String.valueOf(dialogType);
            return "MESSAGE".equals(name) || "MESSAGE_WITH_ACTION".equals(name);
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
            log.warn("Multiplayer: could not read campaign dialog type: " + t);
            return false;
        }
    }


    // ------------------------------------------------------------------ Mid-Line Option Vote Colors & Comm Directory Bridge

    public static final class ScrapedCommDirButton {
        public final CommDirEntrySnapshot entry;
        public final Object button;

        public ScrapedCommDirButton(CommDirEntrySnapshot entry, Object button) {
            this.entry = entry;
            this.button = button;
        }
    }

    /**
     * Applies per-player mid-line highlight colors to the trailing " [Name1, Name2]" vote tag
     * on a native OptionPanelAPI button while leaving the vanilla option text in its normal color.
     * Uses com.fs.starfarer.ui.n.getRendererStandard() -> com.fs.starfarer.ui.o0o0.OÒ0000() ->
     * com.fs.graphics.A.C (all public methods via MethodHandles.publicLookup()).
     */
    public static boolean applyOptionVoteHighlights(InteractionDialogAPI dialog, Object optionId,
            List<VoterEntry> voters) {
        if (dialog == null || optionId == null || dialog.getOptionPanel() == null) return false;
        Map<?, ?> buttonMap = getOptionButtonMap(dialog.getOptionPanel());
        if (buttonMap == null || buttonMap.isEmpty()) return false;

        Object targetBtn = null;
        String optStr = String.valueOf(optionId);
        for (Map.Entry<?, ?> e : buttonMap.entrySet()) {
            Object item = e.getValue();
            Object data = HostDialogMirrorBridge.extractOptionData(item);
            if (matchesOptionEntry(optionId, optStr, item, data)) {
                targetBtn = e.getKey();
                break;
            }
        }
        if (targetBtn == null) return false;

        try {
            Object renderer = GameClassMetadata.zeroArg(targetBtn.getClass(), "getRendererStandard").invoke(targetBtn);
            if (renderer == null) return false;

            Object textRenderer = GameDiscovery.textRenderer(renderer.getClass()).invoke(renderer);
            if (textRenderer == null) return false;
            Class<?> textClass = textRenderer.getClass();
            Class<?> buttonClass = targetBtn.getClass();

            MethodHandle getText = GameDiscovery.rendererText(buttonClass, textClass);
            MethodHandle reset = GameDiscovery.resetHighlights(textClass);
            MethodHandle setColors = GameDiscovery.rendererMethod(textClass, "([Ljava/awt/Color;)V");
            String curText = (String) getText.invoke(textRenderer);
            if ((curText == null || curText.isEmpty()) && targetBtn instanceof com.fs.starfarer.api.ui.ButtonAPI) {
                curText = ((com.fs.starfarer.api.ui.ButtonAPI) targetBtn).getText();
            }

            if (voters == null || voters.isEmpty()) {
                // Only clear voter colors if no shortcut needs preserving; re-apply shortcut highlight if present.
                VoteHighlightPlan shortcutOnly = SharedScreenSyncProtocol.computeShortcutOnlyHighlightPlan(curText);
                reset.invoke(textRenderer);
                if (shortcutOnly != null && shortcutOnly.hasShortcutHighlight) {
                    Color sc = resolveButtonShortcutColor(targetBtn);
                    applyHighlights(buttonClass, textRenderer, new Color[] { sc },
                            shortcutOnly.mask, shortcutOnly.colorIndices);
                } else {
                    setColors.invoke(textRenderer, (Color[]) null);
                }
                return true;
            }

            VoteHighlightPlan plan = SharedScreenSyncProtocol.computeVoteHighlightPlan(curText, voters);
            if (plan == null) return false;

            int colorCount = voters.size() + (plan.hasShortcutHighlight ? 1 : 0);
            Color[] colors = new Color[colorCount];
            for (int i = 0; i < voters.size(); i++) {
                colors[i] = CommDirectoryPortraitBadgePlugin.resolveVoterColor(voters.get(i));
            }
            if (plan.hasShortcutHighlight) {
                colors[voters.size()] = resolveButtonShortcutColor(targetBtn);
            }
            reset.invoke(textRenderer);
            applyHighlights(buttonClass, textRenderer, colors, plan.mask, plan.colorIndices);
            return true;
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
            log.warn("Multiplayer: applyOptionVoteHighlights failed: " + t);
            MpTestMode.onCaughtError("vote-highlight", t);
            return false;
        }
    }

    private static void applyHighlights(Class<?> button, Object renderer, Color[] colors,
                                        boolean[] mask, int[] indices) throws Throwable {
        Class<?> c = renderer.getClass();
        GameDiscovery.highlightColor(c, true).invoke(renderer, colors[0]);
        GameDiscovery.calledBy(button, "setShortcut", c, "(Z)V").invoke(renderer, true);
        GameDiscovery.rendererMethod(c, "([Z)V").invoke(renderer, mask);
        GameDiscovery.rendererMethod(c, "([I)V").invoke(renderer, indices);
        GameDiscovery.rendererMethod(c, "([Ljava/awt/Color;)V").invoke(renderer, colors);
        GameDiscovery.rendererMethod(c, "(FZ)V").invoke(renderer, 1f, true);
    }

    private static Color resolveButtonShortcutColor(Object targetBtn) {
        Color shortcutColor = Color.YELLOW;
        try {
            Class<?> uiColorsCls = loadVanilla(targetBtn, "com.fs.starfarer.UIColors");
            if (uiColorsCls != null) {
                Object sc = PUBLIC_LOOKUP.findStaticGetter(uiColorsCls, "BUTTON_SHORTCUT", Color.class).invoke();
                if (sc instanceof Color) shortcutColor = (Color) sc;
            }
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
            log.debug("Multiplayer: UIColors.BUTTON_SHORTCUT probe skipped: " + t.getMessage());
        }
        return shortcutColor;
    }

    /**
     * Finds the active vanilla Comm Directory popup (com.fs.starfarer.ui.newui.V) attached to
     * the Host's InteractionDialogAPI, or null if no Comm Directory popup is currently open.
     */
    public static Object findActiveCommDirectoryPopup(InteractionDialogAPI dialog) {
        if (dialog == null) return null;
        Object found = findCommDirInSubtree(dialog, 0);
        if (found != null) return found;
        try {
            Object parent = optionalGetter(dialog, "getParent");
            if (parent != null) {
                found = findCommDirInSubtree(parent, 0);
                if (found != null) return found;
            }
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
            log.debug("Multiplayer: findActiveCommDirectoryPopup parent probe skipped: " + t.getMessage());
        }
        return null;
    }

    private static Object findCommDirInSubtree(Object node, int depth) {
        if (node == null || depth > 4) return null;
        Object childrenObj = invokeZeroArg(node, "getChildrenCopy");
        if (!(childrenObj instanceof List<?>)) {
            childrenObj = invokeZeroArg(node, "getChildrenCopy2");
        }
        if (!(childrenObj instanceof List<?>)) return null;
        for (Object child : (List<?>) childrenObj) {
            if (child == null) continue;
            if (GameDiscovery.isCommDirectory(child.getClass())) {
                if (!isDialogFadingOrFadedOut(child)) return child;
            }
            Object nested = findCommDirInSubtree(child, depth + 1);
            if (nested != null) return nested;
        }
        return null;
    }

    private static boolean isDialogFadingOrFadedOut(Object uiObj) {
        if (uiObj == null) return true;
        try {
            Class<?> faderCls = loadVanilla(uiObj, "com.fs.graphics.util.Fader");
            if (faderCls == null) return false;
            Object fader = PUBLIC_LOOKUP.findVirtual(uiObj.getClass(), "getFader",
                    MethodType.methodType(faderCls)).invoke(uiObj);
            if (fader == null) return false;
            boolean fadingOut = (boolean) PUBLIC_LOOKUP.findVirtual(faderCls, "isFadingOut",
                    MethodType.methodType(boolean.class)).invoke(fader);
            boolean fadedOut = (boolean) PUBLIC_LOOKUP.findVirtual(faderCls, "isFadedOut",
                    MethodType.methodType(boolean.class)).invoke(fader);
            return fadingOut || fadedOut;
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
            log.debug("Multiplayer: fader check skipped: " + t.getMessage());
            return false;
        }
    }

    /**
     * Scrapes the visible PERSON contact buttons from an open vanilla Comm Directory popup (V).
     */
    public static List<ScrapedCommDirButton> scrapeCommDirectoryButtons(Object commDirPopup) {
        List<ScrapedCommDirButton> out = new ArrayList<ScrapedCommDirButton>();
        if (commDirPopup == null) return out;
        Object inner = null;
        try {
            inner = optionalGetter(commDirPopup, "getInnerPanel");
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
            log.debug("Multiplayer: getInnerPanel skipped: " + t.getMessage());
        }
        if (inner == null) inner = commDirPopup;
        List<Object> grids = new ArrayList<Object>();
        collectCommGrids(inner, grids, 0);

        for (Object grid : grids) {
            if (out.size() >= SharedScreenSyncProtocol.MAX_COMM_DIR_ENTRIES) break;
            Object itemsObj = invokeZeroArg(grid, "getItems");
            if (!(itemsObj instanceof List<?>)) continue;
            MethodHandle getDataMh;
            try {
                getDataMh = GameDiscovery.oneArgument(grid.getClass(), "getData");
            } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles lookup on optional vanilla grid class
                log.debug("Multiplayer: coreui.x.getData lookup skipped: " + t.getMessage());
                continue;
            }
            for (Object item : (List<?>) itemsObj) {
                if (out.size() >= SharedScreenSyncProtocol.MAX_COMM_DIR_ENTRIES) break;
                if (item == null) continue;
                Object data;
                try {
                    data = getDataMh.invoke(grid, item);
                } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
                    continue;
                }
                if (!(data instanceof CommDirectoryEntryAPI)) continue;
                CommDirectoryEntryAPI entry = (CommDirectoryEntryAPI) data;
                if (entry.getType() != CommDirectoryEntryAPI.EntryType.PERSON) continue;
                Object ed = entry.getEntryData();
                if (!(ed instanceof PersonAPI)) continue;
                PersonAPI p = (PersonAPI) ed;
                String pid = p.getId() != null ? p.getId().trim() : "";
                if (pid.isEmpty()) continue;
                String name = p.getNameString() != null ? p.getNameString() : "";
                String rank = p.getRank() != null ? p.getRank().trim() : "";
                String post = p.getPost() != null ? p.getPost().trim() : "";
                String rankAndPost;
                if (!rank.isEmpty() && !post.isEmpty()) {
                    rankAndPost = rank + ", " + post;
                } else {
                    rankAndPost = !post.isEmpty() ? post : rank;
                }
                String factionId = p.getFaction() != null && p.getFaction().getId() != null ? p.getFaction().getId() : "";
                String factionName = p.getFaction() != null && p.getFaction().getDisplayName() != null
                        ? p.getFaction().getDisplayName() : "";
                String portrait = p.getPortraitSprite() != null
                        ? HumanPortraitBadgeController.unwrapOriginalPath(p.getPortraitSprite()) : "";
                if (portrait == null || !SharedScreenSyncProtocol.isSafeDialogPortrait(portrait)) portrait = "";
                boolean important = p.getImportance() != null
                        && p.getImportance() != com.fs.starfarer.api.campaign.PersonImportance.VERY_LOW
                        && p.getImportance() != com.fs.starfarer.api.campaign.PersonImportance.LOW;
                boolean hasRel = p.getRelToPlayer() != null
                        && SharedScreenSyncProtocol.isValidPersonRel(p.getRelToPlayer().getRel());
                float rel = hasRel ? p.getRelToPlayer().getRel() : 0f;
                CommDirEntrySnapshot snap = new CommDirEntrySnapshot(
                        pid, name, rankAndPost, factionId, factionName, portrait, important, hasRel, rel);
                out.add(new ScrapedCommDirButton(snap, item));
            }
        }
        return out;
    }

    private static void collectCommGrids(Object node, List<Object> out, int depth) {
        if (node == null || depth > 5) return;
        if (GameDiscovery.isCommGrid(node.getClass())) {
            out.add(node);
            return;
        }
        Object childrenObj = invokeZeroArg(node, "getChildrenCopy");
        if (childrenObj instanceof List<?>) {
            for (Object child : (List<?>) childrenObj) {
                collectCommGrids(child, out, depth + 1);
            }
        }
    }

    /**
     * Returns the UIPanelAPI backing a custom-panel button (com.fs.starfarer.ui.n.getButtonPanel()),
     * such as each contact card (OoOO) inside the vanilla Comm Directory popup.
     */
    public static UIPanelAPI getButtonPanel(Object buttonObj) {
        if (buttonObj == null) return null;
        try {
            Object panel = GameClassMetadata.zeroArg(buttonObj.getClass(), "getButtonPanel").invoke(buttonObj);
            return panel instanceof UIPanelAPI ? (UIPanelAPI) panel : null;
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandles.invoke() declares throws Throwable
            log.debug("Multiplayer: getButtonPanel skipped: " + t.getMessage());
            return null;
        }
    }

    private static boolean isNestedInCore(Class<?> delegate, Class<?> core) {
        return delegate.getName().startsWith(core.getName() + "$");
    }

}
