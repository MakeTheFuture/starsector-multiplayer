package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.util.Misc;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol.FleetWarningPopup;

/**
 * Vanilla-native fleet warning & accident popup pause-vote tracker for Ride in Host's Fleet.
 *
 * Ride-Along players already hold the Host's mirrored fleet (ships, cargo, fuel, supplies, crew,
 * CR, logistics), so Starsector's own native {@code CampaignHelpManager} runs unmodified on both
 * Host and Rider — rendering the native floating help box with per-player "Don't show this again",
 * "Open the fleet/cargo screen", and "Dismiss" controls. This controller NEVER suppresses vanilla
 * {@code CampaignHelpManager} and NEVER promotes vanilla help alerts or accident reports into a
 * custom full-screen {@code InteractionDialog}.
 *
 * When a Host fleet accident report fires,
 * riders receive a non-intrusive campaign feed message via {@code CampaignUIAPI.addMessage}.
 *
 * While a native vanilla help pop-up or accident report is open on either Host (with active riders)
 * or a Rider, that player holds a pop-up pause vote. Dismissing the native pop-up clears that vote,
 * matching vanilla {@code CampaignHelpManager} calling {@code setPaused(false)} on dismiss.
 */
public final class FleetWarningPopupController {
    private static final Logger log = Global.getLogger(FleetWarningPopupController.class);
    private static final FleetWarningPopupController INSTANCE = new FleetWarningPopupController();
    public static FleetWarningPopupController get() { return INSTANCE; }

    public static final String KIND_OVER_CARGO = "chmOverCargoCapacity";
    public static final String KIND_OVER_FUEL = "chmOverFuelCapacity";
    public static final String KIND_OVER_CREW = "chmOverCrewCapacity";
    public static final String KIND_LOW_FUEL = "chmLowFuel";
    public static final String KIND_LOW_SUPPLIES = "chmLowSupplies";
    public static final String KIND_NOT_ENOUGH_CREW = "chmNotEnoughCrew";
    public static final String KIND_ALL_CRIT_CR = "chmAllCritCR";
    public static final String KIND_SOME_CRIT_CR = "chmSomeCritCR";
    public static final String KIND_SOME_LOW_CR = "chmSomeLowCR";
    public static final String KIND_SUPPLY_USE_AFTER_BATTLE = "chmSupplyUseAfterBattle";
    public static final String KIND_RISK_OF_ACCIDENTS = "chmRiskOfAccidents";
    public static final String KIND_ACCIDENT_REPORT = "accidentReport";
    static final int OVER_CARGO_CONFIRM_TICKS = 2;

    /** Vanilla over-capacity warnings trip above 1.2x capacity. */
    public static final float OVER_CAPACITY_FACTOR = 1.2f;
    /** Vanilla low-supplies warning trips below 5 days of supply use. */
    public static final float LOW_SUPPLIES_DAYS = 5f;
    /** Vanilla supply-use-after-battle warning only applies within half a day of the last battle. */
    public static final float AFTER_BATTLE_DAYS = 0.5f;


    private FleetWarningPopupController() {}

    // ------------------------------------------------------------------ pure rules

    /** Plain snapshot of the fleet values vanilla uses for its warning checks. */
    public static final class FleetSnapshot {
        public float spaceUsed;
        public float maxCapacity;
        public float fuel;
        public float maxFuel;
        public float crewAndMarines;
        public float maxPersonnel;
        public float fuelCostPerLightYear;
        public float supplies;
        public float suppliesPerDay;
        public float crew;
        public float minCrew;
        public boolean anyShip;
        public boolean allCriticalCR;
        public boolean someCriticalCR;
        public boolean someLowCR;
        public boolean accidentRisk;
        public boolean recentBattle;
        public boolean needsRecoveryAfterBattle;
    }

    public static boolean lowFuel(float fuel, float fuelCostPerLightYear) {
        return fuelCostPerLightYear > fuel;
    }

    public static boolean lowSupplies(float supplies, float suppliesPerDay) {
        return suppliesPerDay * LOW_SUPPLIES_DAYS > supplies;
    }

    public static boolean overCapacity(float used, float max) {
        return max > 0f && used > max * OVER_CAPACITY_FACTOR;
    }

    /** Pure: true when a rider just joined (0->1 or N->N+1) or we are still inside the join settle grace window. */
    public static boolean shouldSeedWarningsOnJoin(boolean hostHadRiders, int lastRiderCount,
                                                   int currentRiderCount, long nowMs, long graceUntilMs) {
        if (currentRiderCount <= 0) return false;
        return !hostHadRiders || currentRiderCount > lastRiderCount || nowMs < graceUntilMs;
    }

    /** Evaluates every warning condition. Returns kind -> tripped, in vanilla check order. */
    public static Map<String, Boolean> evaluate(FleetSnapshot s) {
        Map<String, Boolean> out = new LinkedHashMap<String, Boolean>();
        if (s == null) return out;
        boolean oc = overCapacity(s.spaceUsed, s.maxCapacity);
        boolean of = overCapacity(s.fuel, s.maxFuel);
        boolean op = overCapacity(s.crewAndMarines, s.maxPersonnel);
        // Vanilla shows one over-capacity pop-up: cargo first, then fuel, then personnel.
        out.put(KIND_OVER_CARGO, oc);
        out.put(KIND_OVER_FUEL, !oc && of);
        out.put(KIND_OVER_CREW, !oc && !of && op);
        out.put(KIND_LOW_FUEL, lowFuel(s.fuel, s.fuelCostPerLightYear));
        out.put(KIND_LOW_SUPPLIES, lowSupplies(s.supplies, s.suppliesPerDay));
        out.put(KIND_NOT_ENOUGH_CREW, s.crew < s.minCrew);
        boolean allCrit = s.anyShip && s.allCriticalCR;
        out.put(KIND_ALL_CRIT_CR, allCrit);
        out.put(KIND_SOME_CRIT_CR, !allCrit && s.someCriticalCR);
        out.put(KIND_SOME_LOW_CR, !allCrit && !s.someCriticalCR && s.someLowCR);
        out.put(KIND_SUPPLY_USE_AFTER_BATTLE, s.recentBattle && !s.accidentRisk && s.needsRecoveryAfterBattle);
        out.put(KIND_RISK_OF_ACCIDENTS, s.accidentRisk);
        return out;
    }

    /**
     * Edge trigger: returns the kinds that newly tripped. A tripped kind fires once and re-arms
     * when its condition clears.
     */
    public static List<String> edgeTriggered(Map<String, Boolean> conditions, Set<String> fired) {
        List<String> out = new ArrayList<String>();
        if (conditions == null || fired == null) return out;
        for (Map.Entry<String, Boolean> e : conditions.entrySet()) {
            boolean tripped = Boolean.TRUE.equals(e.getValue());
            if (!tripped) {
                fired.remove(e.getKey());
            } else if (!fired.contains(e.getKey())) {
                fired.add(e.getKey());
                out.add(e.getKey());
            }
        }
        return out;
    }

    /** Title, vanilla help text, and vanilla action button for a warning kind. */
    public static FleetWarningPopup warningFor(String kind) {
        String none = RiderProtocol.WARN_ACTION_NONE;
        String fleet = RiderProtocol.WARN_ACTION_FLEET;
        String cargo = RiderProtocol.WARN_ACTION_CARGO;
        if (KIND_OVER_CARGO.equals(kind)) return helpPopup(KIND_OVER_CARGO, cargo);
        if (KIND_OVER_FUEL.equals(kind)) return helpPopup(KIND_OVER_FUEL, cargo);
        if (KIND_OVER_CREW.equals(kind)) return helpPopup(KIND_OVER_CREW, cargo);
        if (KIND_LOW_FUEL.equals(kind)) return helpPopup(KIND_LOW_FUEL, none);
        if (KIND_LOW_SUPPLIES.equals(kind)) return helpPopup(KIND_LOW_SUPPLIES, fleet);
        if (KIND_NOT_ENOUGH_CREW.equals(kind)) return helpPopup(KIND_NOT_ENOUGH_CREW, fleet);
        if (KIND_SOME_LOW_CR.equals(kind)) return helpPopup(KIND_SOME_LOW_CR, fleet);
        if (KIND_SOME_CRIT_CR.equals(kind)) return helpPopup(KIND_SOME_CRIT_CR, fleet);
        if (KIND_ALL_CRIT_CR.equals(kind)) return helpPopup(KIND_ALL_CRIT_CR, fleet);
        if (KIND_SUPPLY_USE_AFTER_BATTLE.equals(kind)) return helpPopup(KIND_SUPPLY_USE_AFTER_BATTLE, fleet);
        if (KIND_RISK_OF_ACCIDENTS.equals(kind)) return helpPopup(KIND_RISK_OF_ACCIDENTS, none);
        if (KIND_ACCIDENT_REPORT.equals(kind)) return new FleetWarningPopup(kind, "Accident Report",
                "The fleet has suffered an accident.\n\nCheck the fleet and cargo screens for any losses or damage.", none);
        return null;
    }

    /** Reads vanilla campaign help text; built-in text is used only when settings are absent in headless tests. */
    private static FleetWarningPopup helpPopup(String kind, String action) {
        SettingsAPI settings = Global.getSettings();
        String body = settings == null ? "Your fleet needs attention. Check the fleet and cargo screens."
                : settings.getString("campaignHelp", kind + "_text");
        return new FleetWarningPopup(kind, "Fleet Warning", body, action);
    }

    private static boolean isCampaignHelp(String kind) {
        return KIND_OVER_CARGO.equals(kind) || KIND_OVER_FUEL.equals(kind) || KIND_OVER_CREW.equals(kind)
                || KIND_LOW_FUEL.equals(kind) || KIND_LOW_SUPPLIES.equals(kind) || KIND_NOT_ENOUGH_CREW.equals(kind)
                || KIND_SOME_LOW_CR.equals(kind) || KIND_SOME_CRIT_CR.equals(kind) || KIND_ALL_CRIT_CR.equals(kind)
                || KIND_SUPPLY_USE_AFTER_BATTLE.equals(kind) || KIND_RISK_OF_ACCIDENTS.equals(kind);
    }

    private static boolean hasCampaignHelpAction(String kind) {
        return isCampaignHelp(kind) && !KIND_LOW_FUEL.equals(kind) && !KIND_RISK_OF_ACCIDENTS.equals(kind);
    }

    /**
     * Pure: true when the only thing making the local UI "busy" is a native fleet warning pop-up,
     * so the pop-up should take part in pause voting instead of hard-blocking.
     */
    public static boolean exemptWarningDialog(boolean warningOpen, boolean inCombat, boolean otherInteractionDialog,
                                              boolean coreTab, boolean menu) {
        return warningOpen && !inCombat && !otherInteractionDialog && !coreTab && !menu;
    }

    /**
     * Pure: vanilla {@code CampaignHelpManager} is NEVER suppressed on Host, Rider, or Own Fleet.
     * Ride-Along players use Starsector's own native floating help pop-up directly.
     */
    public static boolean shouldSuppressLocalHelp(boolean linked, boolean hostSide, boolean localRider) {
        return false;
    }

    /**
     * Pure: no campaign help alert or accident report is ever promoted to a custom full-screen
     * {@code InteractionDialog}.
     */
    public static boolean shouldOpenCustomWarningDialog(String kind) {
        return false;
    }

    /**
     * Pure: true when a native vanilla help pop-up or accident report should hold a shared
     * pop-up pause vote (for either a Host with active riders or a Ride-Along player).
     */
    public static boolean shouldHoldPopupPauseVote(boolean linked, boolean hostWithRiders, boolean localRider,
                                                   boolean nativeHelpShowing, boolean accidentShowing) {
        return linked && (hostWithRiders || localRider) && (nativeHelpShowing || accidentShowing);
    }

    // ------------------------------------------------------------------ state

    private final Set<String> fired = new HashSet<String>();
    private final Deque<FleetWarningPopup> riderQueue = new ArrayDeque<FleetWarningPopup>();
    private boolean popupPauseVote = false;
    private boolean riderDialogOpen = false;
    private String riderDialogKind = "";
    private boolean hostAccidentWasShowing = false;
    private boolean accidentReportPending = false;
    public static final long RIDER_JOIN_GRACE_MS = 3000L;

    public synchronized boolean isPopupPauseVote() { return popupPauseVote; }
    public synchronized boolean isRiderDialogOpen() { return riderDialogOpen; }
    public synchronized boolean isRiderHelpSuppressed() { return false; }

    /** Records that a warning pop-up pause vote is held (used by headless pause-vote tests). */
    public synchronized void noteRiderDialogShown(String kind) {
        riderDialogOpen = true;
        riderDialogKind = kind == null ? "" : kind;
        popupPauseVote = true;
    }

    /**
     * Preemptively dismisses an open custom warning dialog if one were ever present.
     * Native vanilla floating help boxes are not InteractionDialogs, so this returns false for them.
     */
    public synchronized boolean dismissActiveLocalPopup(CampaignUIAPI ui) {
        if (ui == null) return false;
        InteractionDialogAPI cur = ui.getCurrentInteractionDialog();
        boolean isWarning = riderDialogOpen
                || (cur != null && cur.getPlugin() != null
                    && cur.getPlugin().getClass().getName().startsWith("com.makethefuture.multiplayer.FleetWarningPopupController"));
        if (!isWarning) return false;
        riderDialogOpen = false;
        riderDialogKind = "";
        popupPauseVote = false;
        if (cur != null) {
            try {
                cur.dismiss();
            } catch (RuntimeException e) {
                MpTestMode.onCaughtError("warning-popup-preempt", e);
            }
        }
        log.info("Multiplayer: preempted local Rider warning popup for incoming Host dialogue");
        return true;
    }

    /** True while a native vanilla fleet warning pop-up or accident report is open locally and nothing else blocks the UI. */
    public synchronized boolean isWarningPopupOpenOnly(SectorAPI sector) {
        boolean open = riderDialogOpen || localHelpShowing() || accidentDialogShowing();
        if (!open) return false;
        try {
            if (Global.getSettings().getCurrentState() == GameState.COMBAT) return false;
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui == null) return false;
            boolean otherInteraction = ui.getCurrentInteractionDialog() != null && !riderDialogOpen;
            return exemptWarningDialog(true, false, otherInteraction, ui.getCurrentCoreTab() != null, ui.isShowingMenu());
        } catch (RuntimeException e) {
            return false;
        }
    }

    public synchronized void reset() {
        fired.clear();
        riderQueue.clear();
        popupPauseVote = false;
        riderDialogOpen = false;
        riderDialogKind = "";
        hostAccidentWasShowing = false;
        accidentReportPending = false;
    }

    // ------------------------------------------------------------------ main tick

    public synchronized void advance(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null || !session.isLinked()) {
            if (popupPauseVote || !fired.isEmpty() || !riderQueue.isEmpty() || riderDialogOpen) reset();
            return;
        }
        boolean rider = !session.isHostSide() && RiderFleetController.get().isLocalRider();
        if (session.isHostSide()) {
            advanceHost(sector, session);
        } else if (rider) {
            advanceRider(sector, session);
        } else {
            riderQueue.clear();
        }
        updatePopupPauseVote(sector, session, rider);
    }

    private void advanceHost(SectorAPI sector, MultiplayerSession session) {
        List<String> riders = activeRiderPeers(session);
        boolean accidentShowing = accidentDialogShowing();
        if (accidentShowing && !hostAccidentWasShowing) accidentReportPending = true;
        hostAccidentWasShowing = accidentShowing;
        if (riders.isEmpty()) {
            fired.clear();
            accidentReportPending = false;
            return;
        }
        // Vanilla CampaignHelpManager runs natively on each Rider's mirrored fleet, so the Host
        // never re-evaluates or broadcasts chm* help warnings as custom full-screen dialogs.
        // Only Host-side RNG accident reports are forwarded as a non-intrusive campaign message.
        if (accidentReportPending) {
            accidentReportPending = false;
            broadcast(session, riders, warningFor(KIND_ACCIDENT_REPORT));
        }
    }

    private void broadcast(MultiplayerSession session, List<String> riders, FleetWarningPopup w) {
        if (w == null) return;
        for (String id : riders) session.sendTo(id, w.toMessage());
        log.info("Multiplayer: fleet accident notice broadcast kind=" + w.kind + " riders=" + riders.size());
    }

    static List<String> activeRiderPeers(MultiplayerSession session) {
        List<String> out = new ArrayList<String>();
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && RiderProtocol.isRiderPeer(rp.riderOf)) out.add(rp.id);
        }
        return out;
    }

    /** Rider side: queues a broadcast accident notice received from the Host (chm* alerts defer to vanilla CampaignHelpManager). */
    public synchronized void receiveOnRider(MultiplayerMessage m) {
        FleetWarningPopup w = FleetWarningPopup.fromMessage(m);
        if (w == null) return;
        if (!KIND_ACCIDENT_REPORT.equals(w.kind)) {
            log.debug("Multiplayer: ignoring legacy FLEET_WARNING_POPUP kind=" + w.kind + " (vanilla CampaignHelpManager handles help pop-ups)");
            return;
        }
        riderQueue.add(w);
        log.info("Multiplayer: fleet accident notice received kind=" + w.kind);
    }

    /** True when {@code plugin} is a legacy Multiplayer fleet warning popup dialog. */
    public static boolean isWarningDialogPlugin(Object plugin) {
        return plugin instanceof WarningDialogPlugin;
    }

    private void advanceRider(SectorAPI sector, MultiplayerSession session) {
        if (riderQueue.isEmpty()) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null) return;
        while (!riderQueue.isEmpty()) {
            FleetWarningPopup w = riderQueue.poll();
            if (w == null) continue;
            if (KIND_ACCIDENT_REPORT.equals(w.kind)) {
                ui.addMessage("Fleet accident report: check the Fleet and Cargo screens for damage or losses.",
                        Misc.getNegativeHighlightColor());
                log.info("Multiplayer: fleet accident notice posted to Rider feed");
            }
        }
    }

    /** Clears a held pop-up pause vote (kept for headless tests and legacy callbacks). */
    public synchronized void onRiderDialogClosed(String kind, String choice) {
        if (!riderDialogOpen && !popupPauseVote) return;
        riderDialogOpen = false;
        popupPauseVote = false;
        log.info("Multiplayer: fleet warning dismissed kind=" + (kind == null ? riderDialogKind : kind)
                + " choice=" + (choice == null ? "dismiss" : choice) + " popupPauseVote=cleared");
        riderDialogKind = "";
    }

    private void updatePopupPauseVote(SectorAPI sector, MultiplayerSession session, boolean rider) {
        boolean hostWithRiders = session.isHostSide() && !activeRiderPeers(session).isEmpty();
        boolean linked = session.isLinked();
        boolean showing = linked && (hostWithRiders || rider) && shouldHoldPopupPauseVote(
                linked, hostWithRiders, rider, localHelpShowing(), accidentDialogShowing());
        if (showing && !popupPauseVote) {
            popupPauseVote = true;
            log.info("Multiplayer: native fleet warning open on " + (rider ? "Rider" : "Host") + ", popup pause vote held");
        } else if (!showing && popupPauseVote) {
            popupPauseVote = false;
            log.info("Multiplayer: native fleet warning dismissed on " + (rider ? "Rider" : "Host") + ", popup pause vote cleared");
        }
    }

    // ------------------------------------------------------------------ vanilla access (MethodHandles only)

    private static boolean handlesReady = false;
    private static MethodHandle engineInstance;
    private static MethodHandle engineHelp;
    private static MethodHandle helpShowing;

    private static void initHandles() {
        if (handlesReady) return;
        handlesReady = true;
        try {
            MethodHandles.Lookup l = MethodHandles.publicLookup();
            Class<?> engine = Class.forName("com.fs.starfarer.campaign.CampaignEngine");
            Class<?> help = Class.forName("com.fs.starfarer.campaign.CampaignHelpManager");
            engineInstance = l.findStatic(engine, "getInstance", MethodType.methodType(engine));
            engineHelp = l.findVirtual(engine, "getCampaignHelp", MethodType.methodType(help));
            helpShowing = l.findVirtual(help, "isShowingDialog", MethodType.methodType(boolean.class));
        } catch (Throwable t) {
            log.debug("Multiplayer: campaign help access unavailable: " + t.getClass().getSimpleName());
        }
    }

    private static Object campaignHelp() {
        initHandles();
        if (engineInstance == null || engineHelp == null) return null;
        try {
            Object engine = engineInstance.invoke();
            return engine == null ? null : engineHelp.invoke(engine);
        } catch (Throwable t) {
            return null;
        }
    }

    /** True while vanilla {@code CampaignHelpManager} is showing a native floating help box locally. */
    boolean localHelpShowing() {
        Object help = campaignHelp();
        if (help == null || helpShowing == null) return false;
        try {
            return (Boolean) helpShowing.invoke(help);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Alias for {@link #localHelpShowing()}. */
    boolean hostHelpShowing() {
        return localHelpShowing();
    }

    /** Per-class accessors, including missing ones, so UI leaves do not repeat failed lookups every frame. */
    private static final class ChildAccessors {
        final MethodHandle primary;
        MethodHandle fallback;
        boolean fallbackResolved;

        ChildAccessors(Class<?> cls) {
            primary = findChildrenAccessor(cls, "getChildrenCopy");
        }

        synchronized MethodHandle fallback(Class<?> cls) {
            if (!fallbackResolved) {
                fallback = findChildrenAccessor(cls, "getChildrenCopy2");
                fallbackResolved = true;
            }
            return fallback;
        }
    }

    private static final int MAX_CHILD_ACCESSORS = 512;
    private static final Map<Class<?>, ChildAccessors> CHILD_ACCESSORS =
            new java.util.HashMap<Class<?>, ChildAccessors>();

    private static MethodHandle findChildrenAccessor(Class<?> cls, String name) {
        try {
            return MethodHandles.publicLookup().findVirtual(cls, name, MethodType.methodType(List.class));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private static List<?> children(Object panel) {
        Class<?> cls = panel.getClass();
        ChildAccessors access;
        synchronized (CHILD_ACCESSORS) {
            access = CHILD_ACCESSORS.get(cls);
            if (access == null) {
                if (CHILD_ACCESSORS.size() >= MAX_CHILD_ACCESSORS) CHILD_ACCESSORS.clear();
                access = new ChildAccessors(cls);
                CHILD_ACCESSORS.put(cls, access);
            }
        }
        try {
            if (access.primary != null) return (List<?>) access.primary.invoke(panel);
        } catch (Throwable t) {
            // THROWABLE-EXEMPT: optional UI accessor; fall back to the public panel accessor.
        }
        try {
            MethodHandle fallback = access.fallback(cls);
            return fallback == null ? null : (List<?>) fallback.invoke(panel);
        } catch (Throwable ignored) {
            // THROWABLE-EXEMPT: optional UI accessor; a component without readable children is a leaf.
            return null;
        }
    }

    boolean accidentDialogShowing() {
        try {
            UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) return false;
            IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<Object, Boolean>();
            Deque<Object> stack = new ArrayDeque<Object>();
            stack.push(screen);
            int guard = 0;
            while (!stack.isEmpty() && guard++ < 4000) {
                Object c = stack.pop();
                if (c == null || seen.containsKey(c)) continue;
                seen.put(c, Boolean.TRUE);
                if (GameDiscovery.isAccidentDialog(c.getClass())) return true;
                List<?> kids = children(c);
                if (kids != null) for (Object k : kids) if (k != null) stack.push(k);
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // ------------------------------------------------------------------ legacy dialog type (never opened at runtime)

    /**
     * @deprecated No longer instantiated or shown at runtime; vanilla {@code CampaignHelpManager}
     * renders native floating help pop-ups directly on Ride-Along players. Retained only for
     * compile-time compatibility with dialog-exclusion checks.
     */
    @Deprecated
    public static final class WarningDialogPlugin implements InteractionDialogPlugin {
        static final String OPT_DISMISS = "mp_fleet_warning_dismiss";
        static final String OPT_ACTION = "mp_fleet_warning_action";
        private final FleetWarningPopup warning;
        private InteractionDialogAPI dialog;

        public WarningDialogPlugin(FleetWarningPopup warning) {
            this.warning = warning == null ? new FleetWarningPopup() : warning;
        }

        public FleetWarningPopup getWarning() { return warning; }

        @Override
        public void init(InteractionDialogAPI dialog) {
            this.dialog = dialog;
            TextPanelAPI text = dialog.getTextPanel();
            OptionPanelAPI opts = dialog.getOptionPanel();
            try { dialog.hideVisualPanel(); } catch (RuntimeException ignored) {}
            if (warning.title != null && !warning.title.trim().isEmpty()) text.addParagraph(warning.title);
            String body = warning.body == null ? "" : warning.body;
            for (String para : body.split("\n\n")) {
                if (!para.trim().isEmpty()) text.addParagraph(para.trim());
            }
            String label = RiderProtocol.warningActionLabel(warning.action);
            String dismiss = "Dismiss";
            SettingsAPI settings = Global.getSettings();
            if (settings != null && isCampaignHelp(warning.kind)) {
                if (!label.isEmpty() && hasCampaignHelpAction(warning.kind)) {
                    label = settings.getString("campaignHelp", warning.kind + "_action");
                }
                dismiss = settings.getString("campaignHelp", warning.kind + "_dismiss");
            }
            if (!label.isEmpty()) opts.addOption(label, OPT_ACTION);
            opts.addOption(dismiss, OPT_DISMISS);
            dialog.setOptionOnEscape(dismiss, OPT_DISMISS);
        }

        @Override
        public void optionSelected(String optionText, Object optionData) {
            String choice = "dismiss";
            CoreUITabId openTab = null;
            if (OPT_ACTION.equals(optionData)) {
                choice = RiderProtocol.normalizeWarningAction(warning.action);
                if (RiderProtocol.WARN_ACTION_FLEET.equals(choice)) openTab = CoreUITabId.FLEET;
                else if (RiderProtocol.WARN_ACTION_CARGO.equals(choice)) openTab = CoreUITabId.CARGO;
            }
            if (dialog != null) dialog.dismiss();
            FleetWarningPopupController.get().onRiderDialogClosed(warning.kind, choice);
            if (openTab != null) {
                try {
                    CampaignUIAPI ui = Global.getSector().getCampaignUI();
                    if (ui != null) ui.showCoreUITab(openTab);
                } catch (RuntimeException ignored) {}
            }
        }

        @Override public void optionMousedOver(String optionText, Object optionData) {}
        @Override public void advance(float amount) {}
        @Override public void backFromEngagement(EngagementResultAPI battleResult) {}
        @Override public Object getContext() { return null; }
        @Override public Map<String, MemoryAPI> getMemoryMap() { return null; }
    }
}
