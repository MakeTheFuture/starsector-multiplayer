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
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.CombatReadinessPlugin;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.fleet.FleetLogisticsAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol.FleetWarningPopup;

/**
 * Fleet warning pop-up broadcasts for Ride in Host's Fleet.
 *
 * The Host re-checks the same fleet warning conditions vanilla CampaignHelpManager checks (low fuel,
 * low supplies, over capacity, not enough crew, low combat readiness, supply use after battle, risk of
 * accidents) and watches for vanilla accident reports. Each warning is sent once per trip, as
 * FLEET_WARNING_POPUP, to every active rider, independent of the Host's own "Don't show this again"
 * choices. Riders show it as a plain dialog with Dismiss (plus vanilla's Open Fleet / Open Cargo
 * button where vanilla has one), and their own local help pop-ups are turned off while riding.
 *
 * While a warning pop-up is open on a player (the Host's vanilla pop-up or a rider's broadcast
 * pop-up), that player holds a pop-up pause vote. Dismissing it clears that vote, matching vanilla
 * CampaignHelpManager calling setPaused(false) on dismiss.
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

    private static final String ACCIDENT_DIALOG_CLASS = "com.fs.starfarer.campaign.accidents.ooOO";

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
        return used > max * OVER_CAPACITY_FACTOR;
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
        if (KIND_OVER_CARGO.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "Your fleet is carrying more cargo than it has capacity for.\n\nThis will result in greatly increased daily supply consumption and a reduced travel speed.\n\nIt's recommended that you either jettison some of the cargo now or head to a station quickly so you can sell off the excess. You can jettison cargo from the crew/cargo screen.", cargo);
        if (KIND_OVER_FUEL.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "Your fleet is carrying more fuel than it has capacity for.\n\nThis will result in greatly increased daily supply consumption and a reduced travel speed.\n\nIt's recommended that you either jettison some of the fuel now or head to a station quickly so you can sell off the excess. You can jettison fuel from the crew/cargo screen.", cargo);
        if (KIND_OVER_CREW.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "Your fleet is carrying more personnel than it has capacity for.\n\nThis will result in greatly increased daily supply consumption and a reduced travel speed.\n\nIt's recommended that you head to a nearby market so you can drop them off there.", cargo);
        if (KIND_LOW_FUEL.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "Your fleet is running low on fuel.\n\nIf it runs out of fuel in hyperspace, it will drift towards the nearest star system and may become stranded if you're not able to acquire more fuel there.", none);
        if (KIND_LOW_SUPPLIES.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "Your fleet is running low on supplies.\n\nIf it runs out of supplies, all repairs will stop and ships will start to lose combat readiness over time. After more than a couple of days without supplies, the fleet begins to run the risk of accidents that range from minor (such as the loss of some cargo) to critical (losing a ship).\n\nIt's recommended that you acquire more supplies as quickly as possible.\n\nTo reduce supply consumption, you can suspend any ongoing ship repairs. A last resort way to get more supplies is to scuttle one of your ships.\n\nThe commands to do so are available on the fleet screen.", fleet);
        if (KIND_NOT_ENOUGH_CREW.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "Your fleet does not have enough personnel to fully crew all of your ships.\n\nThis results in reduced combat readiness and combat readiness recovery for the affected ships.\n\nYou can concentrate the available crew on specifc ships by mothballing some ships from the fleet screen. It's recommended that you hire more crew at a nearby space station as soon as possible.", fleet);
        if (KIND_SOME_LOW_CR.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "Some of the ships in your fleet are at low combat readiness (below 40%).\n\nTheir weapon systems and engines are likely to suffer malfunctions and become temporarily disabled during sustained use, making them less capable in combat.\n\nIt's recommended that you let these ships recover before using them in combat. Ships regain combat readiness over time, and friendly stations offer a quick way to do so and effect repairs, as well as hire on additional crew if needed.\n\nYou can check the combat readiness levels of your ships in the fleet screen.", fleet);
        if (KIND_SOME_CRIT_CR.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "Some of the ships in your fleet are at dangerously low combat readiness (below 20%).\n\nDeploying these ships in combat is likely to cause critical malfunctions - dealing damage, disabling some weapons and engines for the duration of the battle, and causing further critical malfunctions during the deployment.\n\nIt's recommended that you let these ships recover before using them in combat. Ships regain combat readiness over time, and friendly stations offer a quick way to do so and effect repairs, as well as hire on additional crew if needed.\n\nYou can check the combat readiness levels of your ships in the fleet screen.", fleet);
        if (KIND_ALL_CRIT_CR.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "All of the ships in your fleet are at dangerously low combat readiness (below 20%).\n\nDeploying these ships in combat is likely to cause critical malfunctions - dealing damage, disabling some weapons and engines for the duration of the battle, and causing further critical malfunctions during the deployment.\n\nIt's recommended that you let your fleet recover before engaging in combat. Ships regain combat readiness over time, and friendly stations offer a quick way to do so and effect repairs, as well as hire on additional crew if needed.\n\nYou can check the combat readiness levels of your ships in the fleet screen.", fleet);
        if (KIND_SUPPLY_USE_AFTER_BATTLE.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "Your fleet's supply consumption has just gone up!\n\nRecovering combat readiness used to deploy ships into battle costs supplies, as does repairing battle damage.\n\nTo reduce supply use, repairs and CR recovery on ships can be suspended from the fleet screen.", fleet);
        if (KIND_RISK_OF_ACCIDENTS.equals(kind)) return new FleetWarningPopup(kind, "Fleet Warning",
                "Some of the ships in your fleet are in danger of suffering accidents due to having 0% combat readiness.\n\nAccidents may damage or even destroy a ship.\n\nIt's recommended that you either mothball those ships or let them recover combat readiness as soon as possible.", none);
        if (KIND_ACCIDENT_REPORT.equals(kind)) return new FleetWarningPopup(kind, "Accident Report",
                "The fleet has suffered an accident.\n\nCheck the fleet and cargo screens for any losses or damage.", none);
        return null;
    }

    /**
     * Pure: true when the only thing making the local UI "busy" is a fleet warning pop-up, so the
     * pop-up should take part in pause voting instead of blocking it.
     */
    public static boolean exemptWarningDialog(boolean warningOpen, boolean inCombat, boolean otherInteractionDialog,
                                              boolean coreTab, boolean menu) {
        return warningOpen && !inCombat && !otherInteractionDialog && !coreTab && !menu;
    }

    // ------------------------------------------------------------------ state

    private final Set<String> fired = new HashSet<String>();
    private final Deque<FleetWarningPopup> riderQueue = new ArrayDeque<FleetWarningPopup>();
    private boolean popupPauseVote = false;
    private boolean riderDialogOpen = false;
    private String riderDialogKind = "";
    private boolean hostAccidentWasShowing = false;
    private boolean accidentReportPending = false;
    private boolean riderHelpSuppressed = false;
    private boolean riderHelpWasEnabled = true;
    private long lastCheckMs = 0L;
    private boolean hostHadRiders = false;
    private int overCargoTicks = 0;

    public synchronized boolean isPopupPauseVote() { return popupPauseVote; }
    public synchronized boolean isRiderDialogOpen() { return riderDialogOpen; }
    public synchronized boolean isRiderHelpSuppressed() { return riderHelpSuppressed; }

    /** Records that a rider's broadcast warning dialog is open (holds the pop-up pause vote). */
    public synchronized void noteRiderDialogShown(String kind) {
        riderDialogOpen = true;
        riderDialogKind = kind == null ? "" : kind;
        popupPauseVote = true;
    }

    /** Pure: local help pop-ups are turned off only for a linked rider. */
    public static boolean shouldSuppressLocalHelp(boolean linked, boolean hostSide, boolean localRider) {
        return linked && !hostSide && localRider;
    }

    /** True while a fleet warning pop-up is open locally and nothing else blocks the UI. */
    public synchronized boolean isWarningPopupOpenOnly(SectorAPI sector) {
        boolean open = riderDialogOpen || hostHelpShowing() || accidentDialogShowing();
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
        hostHadRiders = false;
        overCargoTicks = 0;
        restoreRiderHelp();
    }

    // ------------------------------------------------------------------ main tick

    public synchronized void advance(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null || !session.isLinked()) {
            if (popupPauseVote || riderHelpSuppressed || !fired.isEmpty() || !riderQueue.isEmpty() || riderDialogOpen) reset();
            return;
        }
        boolean rider = !session.isHostSide() && RiderFleetController.get().isLocalRider();
        if (session.isHostSide()) {
            restoreRiderHelp();
            advanceHost(sector, session);
        } else if (rider) {
            suppressRiderHelp();
            advanceRider(sector, session);
        } else {
            restoreRiderHelp();
            riderQueue.clear();
        }
        updatePopupPauseVote(sector, session, rider);
    }

    private void advanceHost(SectorAPI sector, MultiplayerSession session) {
        List<String> riders = activeRiderPeers(session);
        long now = System.currentTimeMillis();
        boolean accidentShowing = accidentDialogShowing();
        if (accidentShowing && !hostAccidentWasShowing) accidentReportPending = true;
        hostAccidentWasShowing = accidentShowing;
        if (riders.isEmpty()) {
            fired.clear();
            accidentReportPending = false;
            hostHadRiders = false;
            overCargoTicks = 0;
            return;
        }
        boolean ridersJustJoined = !hostHadRiders;
        if (now - lastCheckMs < 500L) return;
        lastCheckMs = now;
        CampaignFleetAPI fleet = sector.getPlayerFleet();
        if (fleet == null) return;
        hostHadRiders = true;
        FleetSnapshot snap = snapshot(sector, fleet);
        Map<String, Boolean> conditions = evaluate(snap);
        if (ridersJustJoined) {
            // A rider joined or rejoined: warnings already active on the Host are not new, so seed them
            // as already fired instead of re-broadcasting them.
            int seeded = 0;
            for (Map.Entry<String, Boolean> e : conditions.entrySet()) {
                if (Boolean.TRUE.equals(e.getValue()) && fired.add(e.getKey())) seeded++;
            }
            if (Boolean.TRUE.equals(conditions.get(KIND_OVER_CARGO))) overCargoTicks = OVER_CARGO_CONFIRM_TICKS;
            log.info("Multiplayer: fleet warning tracker seeded on rider join activeWarnings=" + seeded
                    + " riders=" + riders.size());
        }
        // OVER_CARGO must hold for 2 consecutive checks so a one-tick capacity dip never fires it.
        if (Boolean.TRUE.equals(conditions.get(KIND_OVER_CARGO))) {
            overCargoTicks++;
            if (overCargoTicks < OVER_CARGO_CONFIRM_TICKS && !fired.contains(KIND_OVER_CARGO)) {
                conditions.put(KIND_OVER_CARGO, Boolean.FALSE);
            }
        } else {
            overCargoTicks = 0;
        }
        for (String kind : edgeTriggered(conditions, fired)) {
            if (KIND_OVER_CARGO.equals(kind)) {
                int ships = 0;
                try { ships = fleet.getFleetData().getMembersListCopy().size(); } catch (RuntimeException ignored) {}
                log.info("Multiplayer: fleet warning OVER_CARGO triggered spaceUsed=" + snap.spaceUsed
                        + " maxCapacity=" + snap.maxCapacity + " ships=" + ships);
            }
            broadcast(session, riders, warningFor(kind));
        }
        if (accidentReportPending) {
            accidentReportPending = false;
            broadcast(session, riders, warningFor(KIND_ACCIDENT_REPORT));
        }
    }

    private void broadcast(MultiplayerSession session, List<String> riders, FleetWarningPopup w) {
        if (w == null) return;
        for (String id : riders) session.sendTo(id, w.toMessage());
        log.info("Multiplayer: fleet warning broadcast kind=" + w.kind + " action=" + w.action
                + " riders=" + riders.size());
    }

    static List<String> activeRiderPeers(MultiplayerSession session) {
        List<String> out = new ArrayList<String>();
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && RiderProtocol.isRiderPeer(rp.riderOf)) out.add(rp.id);
        }
        return out;
    }

    /** Rider side: queues a broadcast warning received from the Host. */
    public synchronized void receiveOnRider(MultiplayerMessage m) {
        FleetWarningPopup w = FleetWarningPopup.fromMessage(m);
        if (w == null) return;
        riderQueue.add(w);
        log.info("Multiplayer: fleet warning received kind=" + w.kind + " action=" + w.action);
    }

    private void advanceRider(SectorAPI sector, MultiplayerSession session) {
        // Incoming FLEET_WARNING_POPUP messages are handed over by RiderFleetController, which drains the rider queue.
        if (riderDialogOpen || riderQueue.isEmpty()) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null || sector.getPlayerFleet() == null) return;
        if (ui.isShowingDialog() || ui.isShowingMenu() || ui.getCurrentCoreTab() != null
                || ui.getCurrentInteractionDialog() != null) return;
        FleetWarningPopup w = riderQueue.poll();
        if (ui.showInteractionDialog(new WarningDialogPlugin(w), sector.getPlayerFleet())) {
            riderDialogOpen = true;
            riderDialogKind = w.kind;
            popupPauseVote = true;
            log.info("Multiplayer: fleet warning displayed kind=" + w.kind + " action=" + w.action);
        } else {
            riderQueue.addFirst(w);
        }
    }

    /** Called by the rider's warning dialog when it closes, and when it is found closed. */
    public synchronized void onRiderDialogClosed(String kind, String choice) {
        if (!riderDialogOpen) return;
        riderDialogOpen = false;
        popupPauseVote = false;
        log.info("Multiplayer: fleet warning dismissed kind=" + (kind == null ? riderDialogKind : kind)
                + " choice=" + (choice == null ? "dismiss" : choice) + " popupPauseVote=cleared");
        riderDialogKind = "";
    }

    private void updatePopupPauseVote(SectorAPI sector, MultiplayerSession session, boolean rider) {
        if (rider) {
            if (riderDialogOpen) {
                CampaignUIAPI ui = sector.getCampaignUI();
                InteractionDialogAPI d = ui == null ? null : ui.getCurrentInteractionDialog();
                if (d == null || !(d.getPlugin() instanceof WarningDialogPlugin)) {
                    onRiderDialogClosed(riderDialogKind, "closed");
                }
            }
            return;
        }
        if (!session.isHostSide() || activeRiderPeers(session).isEmpty()) {
            popupPauseVote = false;
            return;
        }
        boolean showing = hostHelpShowing() || accidentDialogShowing();
        if (showing && !popupPauseVote) {
            popupPauseVote = true;
            log.info("Multiplayer: fleet warning open on Host, popup pause vote held");
        } else if (!showing && popupPauseVote) {
            popupPauseVote = false;
            log.info("Multiplayer: fleet warning dismissed on Host, popup pause vote cleared");
        }
    }

    // ------------------------------------------------------------------ rider local help suppression

    private void suppressRiderHelp() {
        if (riderHelpSuppressed) return;
        Object help = campaignHelp();
        if (help == null || helpSetEnabled == null) return;
        try {
            riderHelpWasEnabled = (Boolean) helpEnabled.invoke(help);
            helpSetEnabled.invoke(help, false);
            riderHelpSuppressed = true;
            log.info("Multiplayer: local help pop-ups turned off while riding");
        } catch (Throwable t) {
            log.debug("Multiplayer: could not turn off local help pop-ups: " + t.getClass().getSimpleName());
        }
    }

    private void restoreRiderHelp() {
        if (!riderHelpSuppressed) return;
        riderHelpSuppressed = false;
        Object help = campaignHelp();
        if (help == null || helpSetEnabled == null) return;
        try {
            helpSetEnabled.invoke(help, riderHelpWasEnabled);
            log.info("Multiplayer: local help pop-ups restored");
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------ vanilla access (MethodHandles only)

    private static boolean handlesReady = false;
    private static MethodHandle engineInstance;
    private static MethodHandle engineHelp;
    private static MethodHandle helpShowing;
    private static MethodHandle helpEnabled;
    private static MethodHandle helpSetEnabled;
    private static MethodHandle fleetAccidents;
    private static MethodHandle accidentSeverity;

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
            helpEnabled = l.findVirtual(help, "isEnabled", MethodType.methodType(boolean.class));
            helpSetEnabled = l.findVirtual(help, "setEnabled", MethodType.methodType(void.class, boolean.class));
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

    boolean hostHelpShowing() {
        Object help = campaignHelp();
        if (help == null || helpShowing == null) return false;
        try {
            return (Boolean) helpShowing.invoke(help);
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean accidentRisk(CampaignFleetAPI fleet) {
        if (fleet == null) return false;
        try {
            MethodHandles.Lookup l = MethodHandles.publicLookup();
            if (fleetAccidents == null) {
                fleetAccidents = l.findVirtual(fleet.getClass(), "getAccidentManager",
                        MethodType.methodType(Class.forName("com.fs.starfarer.campaign.accidents.AccidentManager")));
            }
            Object am = fleetAccidents.invoke(fleet);
            if (am == null) return false;
            if (accidentSeverity == null) {
                accidentSeverity = l.findVirtual(am.getClass(), "getHighestSeverity",
                        MethodType.methodType(Class.forName("com.fs.starfarer.campaign.accidents.AccidentRisk$o")));
            }
            Object sev = accidentSeverity.invoke(am);
            return sev instanceof Enum && !"NONE".equals(((Enum<?>) sev).name());
        } catch (Throwable t) {
            return false;
        }
    }

    private static List<?> children(Object panel) {
        Class<?> cls = panel.getClass();
        try {
            return (List<?>) MethodHandles.publicLookup().findVirtual(cls, "getChildrenCopy", MethodType.methodType(List.class)).invoke(panel);
        } catch (Throwable t) {
            try {
                return (List<?>) MethodHandles.publicLookup().findVirtual(cls, "getChildrenCopy2", MethodType.methodType(List.class)).invoke(panel);
            } catch (Throwable ignored) {
                return null;
            }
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
                if (ACCIDENT_DIALOG_CLASS.equals(c.getClass().getName())) return true;
                List<?> kids = children(c);
                if (kids != null) for (Object k : kids) if (k != null) stack.push(k);
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // ------------------------------------------------------------------ snapshot

    private FleetSnapshot snapshot(SectorAPI sector, CampaignFleetAPI fleet) {
        FleetSnapshot s = new FleetSnapshot();
        try {
            CargoAPI cargo = fleet.getCargo();
            FleetLogisticsAPI logi = fleet.getLogistics();
            s.spaceUsed = cargo.getSpaceUsed();
            s.maxCapacity = cargo.getMaxCapacity();
            s.fuel = cargo.getFuel();
            s.maxFuel = cargo.getMaxFuel();
            s.crewAndMarines = cargo.getTotalCrew() + cargo.getMarines();
            s.maxPersonnel = cargo.getMaxPersonnel();
            s.supplies = cargo.getSupplies();
            s.crew = cargo.getTotalCrew();
            s.fuelCostPerLightYear = logi == null ? 0f : logi.getFuelCostPerLightYear();
            s.suppliesPerDay = logi == null ? 0f : logi.getTotalSuppliesPerDay();
            s.minCrew = fleet.getFleetData().getMinCrew();
            CombatReadinessPlugin crp = Global.getSettings().getCRPlugin();
            boolean allCrit = true;
            boolean any = false;
            for (FleetMemberAPI m : fleet.getFleetData().getMembersListCopy()) {
                if (m == null || m.isMothballed()) continue;
                any = true;
                if (m.isFighterWing() || crp == null) continue;
                float cr = m.getRepairTracker().getCR();
                float crit = crp.getCriticalMalfunctionThreshold(m.getStats());
                float low = crp.getMalfunctionThreshold(m.getStats());
                if (cr >= crit) allCrit = false;
                if (cr < crit) s.someCriticalCR = true;
                if (cr < low) s.someLowCR = true;
            }
            s.anyShip = any;
            s.allCriticalCR = allCrit;
            s.accidentRisk = accidentRisk(fleet);
            float days = sector.getClock().getElapsedDaysSince(sector.getLastPlayerBattleTimestamp());
            s.recentBattle = days < AFTER_BATTLE_DAYS;
            if (s.recentBattle) {
                for (FleetMemberAPI m : fleet.getFleetData().getMembersListCopy()) {
                    if (m == null) continue;
                    if (m.getRepairTracker().getBaseCR() < m.getRepairTracker().getMaxCR()
                            || (m.needsRepairs() && m.canBeRepaired())) {
                        s.needsRecoveryAfterBattle = true;
                        break;
                    }
                }
            }
        } catch (RuntimeException e) {
            log.debug("Multiplayer: fleet warning snapshot failed", e);
        }
        return s;
    }

    // ------------------------------------------------------------------ rider dialog

    /** Plain warning dialog shown to riders: Dismiss, plus vanilla's Open Fleet / Open Cargo button. */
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
            if (!label.isEmpty()) opts.addOption(label, OPT_ACTION);
            opts.addOption("Dismiss", OPT_DISMISS);
            dialog.setOptionOnEscape("Dismiss", OPT_DISMISS);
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
