package com.makethefuture.multiplayer;

import java.awt.Color;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.TradeProtocol;
import com.makethefuture.multiplayer.net.TradeProtocol.Bundle;
import com.makethefuture.multiplayer.net.TradeProtocol.Entry;
import com.makethefuture.multiplayer.net.TradeProtocol.ShipDesign;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.InteractionDialogImageVisual;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.CoreInteractionListener;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.CutStyle;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Live two-way player trading inside Starsector's native Cargo &amp; Fleet Market UI.
 *
 * Both players exchange full live inventory (credits as draggable Cash, cargo stacks, and ships
 * with full variant/hull/CR state) on open. The top submarket shows the partner's live cargo
 * (Cargo tab) and ships (Fleet tab), while the bottom shows your own. Either player can drag
 * items, Cash, or ships freely in either direction in real time. Remote updates reconcile both
 * grids and trigger a sandbox-safe {@code MethodHandles} redraw on Starsector's native Cargo
 * and Fleet grid views.
 *
 * Includes defensive cleanup in finally, beforeGameSave, onGameLoad, and on disconnect so Cash
 * or temporary markets can never leak into a save file.
 */
public final class NativeTradeSession {
    private static final Logger log = Global.getLogger(NativeTradeSession.class);
    public static final String CASH_COMMODITY_ID = PlayerTradeSubmarketPlugin.CASH_COMMODITY_ID;
    public static final String SUBMARKET_ID = PlayerTradeSubmarketPlugin.SUBMARKET_ID;

    private static CampaignFleetAPI activePartnerFleet = null;
    private static MarketAPI savedOldMarket = null;
    // 0.10.1: partner portrait in the Trade screen's top-left image box; prior visual restored on close.
    private static com.fs.starfarer.api.campaign.SectorEntityToken portraitVisualEntity = null;
    private static InteractionDialogImageVisual savedPortraitVisual = null;
    private static boolean portraitVisualApplied = false;
    private static MarketAPI activeTempMarket = null;
    private static InteractionDialogAPI activeDialog = null;
    private static CargoAPI activeSubCargo = null;

    // Local player baseline at trade open (used for exact rollback and clamping)
    private static long activePlayerCreditsAtOpen = 0L;
    private static Bundle myOpenInventorySnapshot = new Bundle();
    private static Map<String, Double> myBaselineItems = new HashMap<String, Double>();
    private static Map<String, Entry> myBaselineItemMeta = new HashMap<String, Entry>();
    private static Map<String, FleetMemberAPI> myBaselineShipsById = new LinkedHashMap<String, FleetMemberAPI>();
    private static Map<String, Entry> myBaselineShipEntriesById = new LinkedHashMap<String, Entry>();
    private static Map<String, PersonAPI> myBaselineCaptainsByShipId = new HashMap<String, PersonAPI>();
    private static String myBaselineFlagshipId = "";

    // Partner baseline from TRADE_INVENTORY_SNAPSHOT
    private static double partnerBaselineCash = 0.0;
    private static Map<String, Double> partnerBaselineItems = new HashMap<String, Double>();
    private static Map<String, Entry> partnerBaselineItemMeta = new HashMap<String, Entry>();
    private static Map<String, Entry> partnerBaselineShipEntriesById = new LinkedHashMap<String, Entry>();
    private static Map<String, FleetMemberAPI> partnerPreviewMemberByShipId = new LinkedHashMap<String, FleetMemberAPI>();
    private static Map<String, String> partnerShipIdByMemberId = new HashMap<String, String>();

    // Last observed canonical state to avoid echoing remote updates back as local deltas
    private static Bundle lastObservedMyGive = new Bundle();
    private static Bundle lastObservedTheirGive = new Bundle();

    private static String activePartnerName = "Partner";
    private static boolean mutualCommitClosing = false;
    private static boolean sessionFinalized = false;
    private static String pendingCommitLiveId = "";
    private static Bundle pendingCommitMyOffer = new Bundle();
    private static Bundle pendingCommitPartnerOffer = new Bundle();
    private static String lastSummarySig = "";
    private static boolean tradeUiOpen = false;
    private static boolean pendingRestore = false;
    private static CampaignFleetAPI pendingRestoreFleet = null;
    private static CargoAPI pendingRestoreSubCargo = null;
    private static long lastRestoreAttemptMs = 0L;
    private static boolean openTradeTickFailed = false;
    private static Bundle lastStagedOffer = new Bundle();

    // Cached MethodHandles for sandbox-safe live redraw of Starsector's Cargo & Fleet grids
    private static final Map<Class<?>, MethodHandle> childrenHandleCache = new HashMap<Class<?>, MethodHandle>();
    private static final Map<Class<?>, MethodHandle> refreshHandleCache = new HashMap<Class<?>, MethodHandle>();
    private static final Map<Class<?>, MethodHandle> updateGridSizeCache = new HashMap<Class<?>, MethodHandle>();
    private static final Map<Class<?>, MethodHandle> updatePositionsCache = new HashMap<Class<?>, MethodHandle>();
    private static final Map<Class<?>, MethodHandle> updateFilteredCargoCache = new HashMap<Class<?>, MethodHandle>();
    private static MethodHandle updateCargoViewsHandle = null;

    private NativeTradeSession() {}

    /** Pure helper: computes net credits offered from baseline vs final Cash in the trade submarket. */
    public static long computeOfferedCash(double baselineSubCash, double finalSubCash, long maxPlayerCredits) {
        long delta = Math.round(finalSubCash - baselineSubCash);
        if (delta <= 0L) return 0L;
        return Math.min(delta, Math.max(0L, maxPlayerCredits));
    }

    /** Pure helper: computes net credits taken from partner's Cash in the trade submarket. */
    public static long computeTakenCash(double baselineSubCash, double finalSubCash) {
        long delta = Math.round(baselineSubCash - finalSubCash);
        if (delta <= 0L) return 0L;
        return Math.min(delta, Math.max(0L, Math.round(baselineSubCash)));
    }

    public static boolean isOpen() { return tradeUiOpen; }
    public static Bundle takeLastStagedOffer() { Bundle b = lastStagedOffer; lastStagedOffer = new Bundle(); return b; }

    /** Pure summary status lines for UI testing and rendering (plain player language, no jargon). */
    public static String[] formatSummaryLines(String partnerName, Bundle myOffer, Bundle partnerOffer,
                                              boolean myConfirmed, boolean partnerConfirmed,
                                              boolean partnerInventoryLoaded, String warning) {
        String who = (partnerName == null || partnerName.trim().isEmpty()) ? "Partner" : partnerName.trim();
        String myText = PartnerTradeController.describe(myOffer);
        if (myText == null || myText.isEmpty()) myText = "Nothing yet";
        String theirText = PartnerTradeController.describe(partnerOffer);
        if (theirText == null || theirText.isEmpty()) {
            theirText = partnerInventoryLoaded ? "Nothing yet" : "Waiting for " + who + "...";
        }
        return new String[] {
            "You give: " + myText,
            who + " gives: " + theirText,
            "You: " + (myConfirmed ? "Confirmed" : "Not confirmed"),
            who + ": " + (partnerConfirmed ? "Confirmed" : "Not confirmed"),
            warning == null ? "" : warning
        };
    }

    /** Holds a fleet stationary (zero velocity &amp; destination at current position) while trading. */
    public static void holdFleetStationary(CampaignFleetAPI fleet) {
        try {
            if (fleet == null || fleet.getLocation() == null) return;
            fleet.setMoveDestination(fleet.getLocation().x, fleet.getLocation().y);
            if (fleet.getVelocity() != null) fleet.getVelocity().set(0f, 0f);
        } catch (RuntimeException ignored) {}
    }

    /** Called when the player clicks Starsector's native Confirm button in the trade screen. */
    public static void onNativeConfirmClicked() {
        if (!tradeUiOpen) return;
        try {
            PartnerTradeController tr = PartnerTradeController.get();
            if (!tr.isLiveMyConfirmed() && shouldEnableNativeTradeButtons(tr.getLiveMyOffer(), tr.getLivePartnerOffer())) {
                tr.setLocalLiveConfirmed(true, PartnerInteractionDialogPlugin.sender());
                updateTradeDialogText();
            }
        } catch (RuntimeException ignored) {}
    }

    /** Called when the player clicks Abort on the Fleet (F) tab: resets staged offers, or closes if none are staged. */
    public static void onNativeAbortClicked() {
        if (!tradeUiOpen) return;
        try {
            PartnerTradeController tr = PartnerTradeController.get();
            Bundle mine = tr.getLiveMyOffer();
            Bundle theirs = tr.getLivePartnerOffer();
            if (!shouldEnableNativeTradeButtons(mine, theirs)) {
                dismissActiveTradeWindow();
                return;
            }
            SectorAPI sector = Global.getSector();
            CampaignFleetAPI pf = sector == null ? null : sector.getPlayerFleet();
            Bundle emptyMine = new Bundle();
            Bundle emptyTheirs = new Bundle();
            Set<String> allKeys = diffBundleKeys(mine, emptyMine, theirs, emptyTheirs);
            if (pf != null && activeSubCargo != null) {
                reconcileGridsToOffers(pf, activeSubCargo, emptyMine, emptyTheirs);
                syncNativeTransferHandler(emptyMine, emptyTheirs);
            }
            lastObservedMyGive = emptyMine.copy();
            lastObservedTheirGive = emptyTheirs.copy();
            boolean isHost = false;
            try { isHost = MultiplayerSession.get().isHostSide(); } catch (RuntimeException ignored) {}
            tr.updateLiveTwoWayState(emptyMine, emptyTheirs, allKeys, isHost, PartnerInteractionDialogPlugin.sender());
            refreshNativeTradeGrids();
            updateTradeDialogText();
        } catch (RuntimeException ignored) {}
    }

    /** Pure: lines shown inside the Fleet (F) tab's Current Transaction widget. */
    public static List<String> formatFleetTransactionLines(Bundle myOffer, Bundle partnerOffer,
                                                           String partnerLabel, boolean myConfirmed, boolean partnerConfirmed) {
        List<String> lines = new ArrayList<String>();
        String who = (partnerLabel == null || partnerLabel.isEmpty()) ? "Partner" : partnerLabel;
        if (!shouldEnableNativeTradeButtons(myOffer, partnerOffer)) {
            lines.add("No items or ships staged yet.");
            lines.add("Drag ships or switch to Cargo (I).");
            return lines;
        }
        lines.add(TradeProtocol.summarizeOffer("Offer", myOffer));
        lines.add(TradeProtocol.summarizeOffer(who, partnerOffer));
        if (myConfirmed && partnerConfirmed) lines.add("Both confirmed - completing...");
        else if (myConfirmed) lines.add("Waiting for " + who + "...");
        else if (partnerConfirmed) lines.add(who + " confirmed - click Confirm.");
        else lines.add("Click Confirm (G) when ready.");
        return lines;
    }

    /** Exact double sum across all Cash stacks so >1,000,000 credits never suffer single-stack/float drift. */
    public static double sumCashExact(CargoAPI cargo) {
        if (cargo == null) return 0.0;
        double total = 0.0;
        for (CargoStackAPI st : cargo.getStacksCopy()) {
            if (st != null && st.isCommodityStack() && CASH_COMMODITY_ID.equals(st.getCommodityId())) {
                total += st.getSize();
            }
        }
        return total;
    }

    /** Sets Cash commodity quantity across stacks using double precision so >1M credit transfers stay exact. */
    private static void setCashQtyExact(CargoAPI cargo, double targetQty) {
        if (cargo == null) return;
        double clamped = Math.max(0.0, Math.rint(targetQty));
        double cur = sumCashExact(cargo);
        double diff = clamped - cur;
        if (Math.abs(diff) < 0.5) return;
        if (diff > 0.0) {
            double rem = diff;
            while (rem > 0.5) {
                float chunk = (float) Math.min(rem, 500_000.0);
                cargo.addCommodity(CASH_COMMODITY_ID, chunk);
                rem -= chunk;
            }
        } else {
            double rem = Math.min(cur, -diff);
            while (rem > 0.5) {
                float chunk = (float) Math.min(rem, 500_000.0);
                cargo.removeCommodity(CASH_COMMODITY_ID, chunk);
                rem -= chunk;
            }
        }
    }

    /** Pure helper: Starsector's native Confirm and Abort buttons should be enabled whenever either player has staged any change. */
    public static boolean shouldEnableNativeTradeButtons(Bundle myOffer, Bundle partnerOffer) {
        return (myOffer != null && !myOffer.isEmpty()) || (partnerOffer != null && !partnerOffer.isEmpty());
    }

    private static void dismissActiveTradeWindow() {
        InteractionDialogAPI dlg = activeDialog;
        if (dlg == null) {
            try {
                SectorAPI s = Global.getSector();
                if (s != null && s.getCampaignUI() != null) dlg = s.getCampaignUI().getCurrentInteractionDialog();
            } catch (RuntimeException ignored) {}
        }
        if (dlg == null) return;
        // Close Starsector's CoreUI (CARGO/FLEET trade screen) FIRST so the trade window never stays stuck open.
        try {
            if (dlg.getVisualPanel() != null) dlg.getVisualPanel().closeCoreUI();
        } catch (RuntimeException ignored) {}
        try {
            dlg.dismiss();
        } catch (RuntimeException ignored) {}
    }

    /**
     * Single idempotent finalizer for mutual commit OR cancel/dismiss.
     * Restores all preview mutations back to pre-trade baseline, strips Cash, executes atomic
     * commit once on mutual confirm, removes the overlay, and resets all state for future trades.
     */
    private static void finalizeActiveTrade(boolean doCommit, String liveId, Bundle myOffer, Bundle partnerOffer) {
        if (sessionFinalized) {
            tradeUiOpen = false;
            return;
        }
        sessionFinalized = true;
        // Clear Starsector's native pending transfer buffer FIRST so dismissing the dialog never
        // runs CargoTransferHandler.cancelTransaction() and overwrites committed player cargo.
        clearNativeTransferTransaction();
        SectorAPI sector = Global.getSector();
        CampaignFleetAPI pf = sector == null ? null : sector.getPlayerFleet();
        CargoAPI subCargo = activeSubCargo;
        Bundle finalMyGive = myOffer != null ? myOffer.copy() : lastObservedMyGive.copy();
        Bundle finalTheirGive = partnerOffer != null ? partnerOffer.copy() : lastObservedTheirGive.copy();
        try {
            if (pf != null && subCargo != null) {
                restoreLocalInventoryToBaseline(pf, subCargo);
            } else if (pf == null && tradeUiOpen) {
                throw new IllegalStateException("Player fleet unavailable while restoring trade");
            }
        } catch (RuntimeException e) {
            pendingRestore = true;
            pendingRestoreFleet = pf;
            pendingRestoreSubCargo = subCargo;
            lastRestoreAttemptMs = System.currentTimeMillis();
            log.warn("Multiplayer: error restoring trade baseline; baseline retained | error=" + e);
        } finally {
            cleanupAllLeaks(sector);
            tradeUiOpen = false;
            mutualCommitClosing = false;
            activeSubCargo = null;
            lastSummarySig = "";
            if (!pendingRestore) clearSessionBaselines();
        }
        if (pendingRestore && doCommit) {
            doCommit = false;
            log.warn("Multiplayer: trade commit cancelled because local inventory could not be restored");
        }
        lastStagedOffer = finalMyGive;
        try {
            PartnerTradeController trade = PartnerTradeController.get();
            long now = System.currentTimeMillis();
            if (doCommit) {
                String commitId = (liveId != null && !liveId.isEmpty()) ? liveId : pendingCommitLiveId;
                trade.commitLiveTrade(commitId, finalMyGive, finalTheirGive,
                        PlayerGoods.INSTANCE, PartnerInteractionDialogPlugin.sender(), now);
            } else {
                trade.cancelLiveTrade(PartnerInteractionDialogPlugin.sender());
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error finalizing live trade", e);
        } finally {
            pendingCommitLiveId = "";
            pendingCommitMyOffer = new Bundle();
            pendingCommitPartnerOffer = new Bundle();
        }
    }

    private static void clearSessionBaselines() {
        myOpenInventorySnapshot = new Bundle();
        myBaselineItems.clear();
        myBaselineItemMeta.clear();
        myBaselineShipsById.clear();
        myBaselineShipEntriesById.clear();
        myBaselineCaptainsByShipId.clear();
        myBaselineFlagshipId = "";
        partnerBaselineCash = 0.0;
        partnerBaselineItems.clear();
        partnerBaselineItemMeta.clear();
        partnerBaselineShipEntriesById.clear();
        partnerPreviewMemberByShipId.clear();
        partnerShipIdByMemberId.clear();
        lastObservedMyGive = new Bundle();
        lastObservedTheirGive = new Bundle();
    }

    /**
     * Called every frame while NativeTradeSession.isOpen() to apply partner's live inventory &amp; remote
     * deltas, enforce the last-ship guard, stream local drags, and handle mutual confirm/cancel.
     */
    public static void tickOpenTrade(SectorAPI sector) {
        if (!tradeUiOpen) {
            if (pendingRestore) {
                long now = System.currentTimeMillis();
                if (now - lastRestoreAttemptMs >= 1000L || now < lastRestoreAttemptMs) {
                    lastRestoreAttemptMs = now;
                    retryPendingRestore(sector);
                }
            }
            return;
        }
        if (sector == null || activeSubCargo == null || sector.getPlayerFleet() == null) {
            finalizeActiveTrade(false, "", null, null);
            return;
        }
        PartnerTradeController tr = PartnerTradeController.get();
        if (tr.consumeLiveBothConfirmedCommit()) {
            mutualCommitClosing = true;
            pendingCommitLiveId = tr.getLiveTradeId();
            pendingCommitMyOffer = tr.getLiveMyOffer().copy();
            pendingCommitPartnerOffer = tr.getLivePartnerOffer().copy();
            finalizeActiveTrade(true, pendingCommitLiveId, pendingCommitMyOffer, pendingCommitPartnerOffer);
            dismissActiveTradeWindow();
            return;
        }
        if (tr.consumeLiveRemoteClosed()) {
            finalizeActiveTrade(false, "", null, null);
            dismissActiveTradeWindow();
            return;
        }
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null && !ui.isShowingDialog() && ui.getCurrentCoreTab() == null) {
                finalizeActiveTrade(false, "", null, null);
                return;
            }
            CampaignFleetAPI pf = sector.getPlayerFleet();
            PartnerTradeController.Sender out = PartnerInteractionDialogPlugin.sender();

            // 1. Re-send our inventory snapshot if partner just opened after us
            if (tr.consumeLiveNeedResendSnapshot()) {
                tr.sendLiveInventorySnapshot(myOpenInventorySnapshot, out);
            }

            // Check whether the player is currently holding a cargo stack on their mouse cursor.
            // While a stack is mid-drag, Starsector has temporarily removed it from its grid into
            // CargoTransferHandler.getPickedUpStack(). Polling grids or mutating bought/sold/cargo
            // mid-drag would emit phantom TRADE_DELTAs and double stacks when the player drops!
            boolean draggingCargo = isLocalCargoDragInProgress();

            // 2. Populate partner's full live inventory into top Cargo + Fleet tabs when received
            if (shouldReconcileRemoteTradeUpdate(draggingCargo) && tr.consumeLivePartnerInventoryDirty()) {
                applyPartnerInventorySnapshot(pf, activeSubCargo, tr.getLivePartnerInventory(),
                        tr.getLiveMyOffer(), tr.getLivePartnerOffer());
                syncNativeTransferHandler(tr.getLiveMyOffer(), tr.getLivePartnerOffer());
                refreshNativeTradeGrids();
            }

            // 3. Enforce last-ship guard: never allow dragging away the player's last local ship
            if (enforceLastShipGuard(pf, activeSubCargo)) {
                tr.setLiveWarningMessage("You cannot trade away your last ship.");
                refreshNativeTradeGrids();
            }

            // 4. Apply any incoming remote TRADE_DELTA to both grids, sync native Confirm/Abort, and redraw live
            if (shouldReconcileRemoteTradeUpdate(draggingCargo) && tr.consumeLiveRemoteDeltaDirty()) {
                reconcileGridsToOffers(pf, activeSubCargo, tr.getLiveMyOffer(), tr.getLivePartnerOffer());
                syncNativeTransferHandler(tr.getLiveMyOffer(), tr.getLivePartnerOffer());
                lastObservedMyGive = tr.getLiveMyOffer().copy();
                lastObservedTheirGive = tr.getLivePartnerOffer().copy();
                refreshNativeTradeGrids();
            }

            // 5. Detect settled local drags in Cargo or Fleet tab and stream TRADE_DELTA (never mid-drag!)
            if (shouldPollLocalTradeOffers(draggingCargo)) {
                Bundle[] observed = readCurrentOffersFromGrids(pf, activeSubCargo);
                Bundle curMyGive = observed[0];
                Bundle curTheirGive = observed[1];
                Set<String> changedKeys = diffBundleKeys(lastObservedMyGive, curMyGive, lastObservedTheirGive, curTheirGive);
                if (shouldSyncTransferHandlerOnLocalChange(!changedKeys.isEmpty())) {
                    if (!tr.getLiveWarningMessage().isEmpty()) tr.setLiveWarningMessage("");
                    lastObservedMyGive = curMyGive.copy();
                    lastObservedTheirGive = curTheirGive.copy();
                    boolean isHost = false;
                    try { isHost = MultiplayerSession.get().isHostSide(); } catch (RuntimeException ignored) {}
                    tr.updateLiveTwoWayState(curMyGive, curTheirGive, changedKeys, isHost, out);
                    // Enforce strict item conservation across both grids and overwrite bought/sold
                    // to exact authoritative counts so no stack can ever double.
                    reconcileGridsToOffers(pf, activeSubCargo, tr.getLiveMyOffer(), tr.getLivePartnerOffer());
                    syncNativeTransferHandler(tr.getLiveMyOffer(), tr.getLivePartnerOffer());
                    refreshNativeTradeGrids();
                }
            }

            // 6. Keep Colony Info hidden and native Confirm/Abort synced on both giver and receiver
            syncNativeTradeControls(tr);

            // 6b. Refresh left-panel trade summary whenever offers or confirmation state change
            String sig = TradeProtocol.canonicalBundleString(tr.getLiveMyOffer()) + "|"
                    + TradeProtocol.canonicalBundleString(tr.getLivePartnerOffer()) + "|"
                    + tr.isLiveMyConfirmed() + "|" + tr.isLivePartnerConfirmed() + "|"
                    + tr.isLivePartnerInventoryReceived() + "|" + tr.getLiveWarningMessage();
            if (!sig.equals(lastSummarySig)) {
                lastSummarySig = sig;
                updateTradeDialogText();
            }
            refreshTradeFlavorPanel(false);

            // 7. Commit atomically when both players have confirmed the exact same state
            if (tr.consumeLiveBothConfirmedCommit()) {
                mutualCommitClosing = true;
                pendingCommitLiveId = tr.getLiveTradeId();
                pendingCommitMyOffer = tr.getLiveMyOffer().copy();
                pendingCommitPartnerOffer = tr.getLivePartnerOffer().copy();
                finalizeActiveTrade(true, pendingCommitLiveId, pendingCommitMyOffer, pendingCommitPartnerOffer);
                dismissActiveTradeWindow();
            }
        } catch (RuntimeException e) {
            if (!openTradeTickFailed) {
                openTradeTickFailed = true;
                log.warn("Multiplayer: open trade update failed; cancelling trade and restoring inventory | error=" + e);
            }
            try {
                if (!sessionFinalized) {
                    finalizeActiveTrade(false, "", null, null);
                } else {
                    cleanupAllLeaks(sector);
                }
            } catch (RuntimeException cleanupError) {
                log.warn("Multiplayer: cancelling trade after update failure also failed | error=" + cleanupError);
            }
            try {
                dismissActiveTradeWindow();
            } catch (RuntimeException dismissError) {
                log.warn("Multiplayer: could not close trade window after update failure | error=" + dismissError);
            }
        }
    }

    /**
     * Opens the native Starsector Market UI (CARGO + FLEET tabs with free-transfer Player Trade submarket)
     * against the partner's stand-in fleet and exchanges full live inventories.
     */
    public static boolean open(final InteractionDialogAPI dialog,
                               final CampaignFleetAPI partnerFleet,
                               final String partnerPeerId,
                               final String partnerName,
                               final boolean answeringIncoming,
                               final Bundle incomingOffer,
                               final Runnable onClosedCallback) {
        if (dialog == null || partnerFleet == null) return false;
        final SectorAPI sector = Global.getSector();
        if (sector == null || sector.getPlayerFleet() == null || sector.getPlayerFleet().getCargo() == null) {
            return false;
        }

        // Always strip any stray cash or temp market before starting.
        cleanupAllLeaks(sector);
        if (pendingRestore) {
            log.warn("Multiplayer: new trade blocked until the previous trade inventory is restored");
            return false;
        }
        clearSessionBaselines();
        openTradeTickFailed = false;

        final CampaignFleetAPI pf = sector.getPlayerFleet();
        final CargoAPI playerCargo = pf.getCargo();
        final long playerCreditsAtOpen = Math.max(0L, Math.round(playerCargo.getCredits().get()));

        String safePeer = (partnerPeerId == null || partnerPeerId.isEmpty()) ? "partner"
                : partnerPeerId.replaceAll("[^A-Za-z0-9_]", "_");
        String title = (partnerName == null || partnerName.trim().isEmpty()) ? "Player Trade" : partnerName.trim();

        // Snapshot local player's pre-trade baseline BEFORE injecting Cash or opening UI.
        activePlayerCreditsAtOpen = playerCreditsAtOpen;
        myOpenInventorySnapshot = PlayerGoods.snapshotFullInventory();
        snapshotNonCashItemsWithMeta(playerCargo, myBaselineItems, myBaselineItemMeta);
        if (pf.getFleetData() != null) {
            for (FleetMemberAPI m : pf.getFleetData().getMembersListCopy()) {
                if (m == null || m.isFighterWing()) continue;
                String mid = m.getId();
                if (mid == null || mid.isEmpty()) continue;
                myBaselineShipsById.put(mid, m);
                Entry se = PlayerGoods.shipEntry(m);
                if (se != null) myBaselineShipEntriesById.put(mid, se);
                try {
                    if (m.getCaptain() != null) myBaselineCaptainsByShipId.put(mid, m.getCaptain());
                    if (m.isFlagship()) myBaselineFlagshipId = mid;
                } catch (RuntimeException ignored) {}
            }
        }

        // Create temporary non-economy market (NEVER registered with EconomyAPI).
        // 0.10.0: Use partner's actual faction emblem & captain portrait instead of generic Neutral/Colony Info.
        final MarketAPI tempMarket = Global.getFactory().createMarket("mp_trade_" + safePeer, title, 3);
        // 0.10.1: non-player faction so TradePanelV2 never renders "Your" or clickable Faction/Colony rename popups.
        tempMarket.setFactionId(Factions.NEUTRAL);
        tempMarket.setPlayerOwned(false);
        // Vanilla non-colony transfer screen: suppresses Stability/Access/Fleets/Defenses header
        // in campaign/ui/o0oO and disables the Colony button in campaign/ui/E on both sides.
        try { tempMarket.addTag(Tags.NO_MARKET_INFO); } catch (RuntimeException ignored) {}
        try { tempMarket.setSurveyLevel(MarketAPI.SurveyLevel.FULL); } catch (RuntimeException ignored) {}
        try { tempMarket.setHidden(Boolean.TRUE); } catch (RuntimeException ignored) {}
        PlayerTradeSubmarketPlugin.setActivePartnerName(title);
        tempMarket.setPrimaryEntity(partnerFleet);
        tempMarket.addSubmarket(SUBMARKET_ID);

        final SubmarketAPI sub = tempMarket.getSubmarket(SUBMARKET_ID);
        if (sub == null || sub.getCargo() == null) {
            log.warn("Multiplayer: could not create mp_player_trade submarket");
            return false;
        }
        final CargoAPI subCargo = sub.getCargo();
        subCargo.clear();
        try { subCargo.initMothballedShips(Factions.PLAYER); } catch (RuntimeException ignored) {}

        // Inject draggable Cash into player's cargo matching their current credits (chunked for >1M precision).
        if (playerCreditsAtOpen > 0L) {
            setCashQtyExact(playerCargo, playerCreditsAtOpen);
        }

        // Attach temporary market to partner fleet (saving previous market to restore on close).
        activePartnerFleet = partnerFleet;
        savedOldMarket = partnerFleet.getMarket();
        activeTempMarket = tempMarket;
        partnerFleet.setMarket(tempMarket);
        tradeUiOpen = true;
        resetTradeUiHookState();
        mutualCommitClosing = false;
        sessionFinalized = false;
        pendingCommitLiveId = "";
        pendingCommitMyOffer = new Bundle();
        pendingCommitPartnerOffer = new Bundle();
        activeDialog = dialog;
        activeSubCargo = subCargo;
        activePartnerName = title;
        lastSummarySig = "";
        lastStagedOffer = new Bundle();
        holdFleetStationary(pf);

        // Immediately send our full live inventory to partner, and populate partner's if already buffered.
        PartnerTradeController tr = PartnerTradeController.get();
        tr.sendLiveInventorySnapshot(myOpenInventorySnapshot, PartnerInteractionDialogPlugin.sender());
        if (tr.isLivePartnerInventoryReceived()) {
            tr.consumeLivePartnerInventoryDirty();
            applyPartnerInventorySnapshot(pf, subCargo, tr.getLivePartnerInventory(),
                    tr.getLiveMyOffer(), tr.getLivePartnerOffer());
        }

        updateTradeDialogText();

        // 0.10.1: the Trade screen's top-left image box draws the interaction entity's custom image visual,
        // so show the trading partner's captain portrait there (before showCore builds the screen).
        applyTradePortraitVisual(partnerFleet);

        dialog.getVisualPanel().showCore(CoreUITabId.CARGO, partnerFleet,
                CampaignUIAPI.CoreUITradeMode.OPEN, new CoreInteractionListener() {
                    public void coreUIDismissed() {
                        boolean doCommit = mutualCommitClosing;
                        finalizeActiveTrade(doCommit, pendingCommitLiveId, pendingCommitMyOffer, pendingCommitPartnerOffer);
                        activeDialog = null;
                        clearAttachedFleetPanel();
        flavorPanel = null;
                        lastHiddenMarketInfoCore = null;
                        lastFlavorSig = null;
                        PlayerTradeSubmarketPlugin.setActivePartnerName(null);
                        if (onClosedCallback != null) {
                            try { onClosedCallback.run(); } catch (RuntimeException ignored) {}
                        }
                    }
                });
        // 0.10.1: showCore builds the Trade screen, which fills its left panel with vanilla port flavor
        // text. Rewrite that left panel with the live trade summary and keep it replaced. Do NOT call
        // showPersonInfo here: on the Trade screen it draws the portrait over the top cargo grid.
        flavorPanel = null;
        lastFlavorSig = null;
        lastHiddenMarketInfoCore = null;
        syncNativeTransferHandler(tr.getLiveMyOffer(), tr.getLivePartnerOffer());
        syncNativeTradeControls(tr);
        refreshTradeFlavorPanel(true);
        return true;
    }

    // ------------------------------------------------------------------ Live two-way inventory reconciliation

    /** Populates the top submarket (Cargo + Fleet tabs) with partner's full live inventory. */
    private static void applyPartnerInventorySnapshot(CampaignFleetAPI pf, CargoAPI subCargo,
                                                      Bundle partnerInv, Bundle curMyGive, Bundle curTheirGive) {
        if (subCargo == null) return;
        // Remove any previously spawned partner preview ships from both grids first, so a repeated
        // inventory exchange never leaves a second copy of the partner's ships in the trade box.
        if (!partnerPreviewMemberByShipId.isEmpty()) {
            FleetDataAPI oldMoth = subCargo.getMothballedShips();
            for (FleetMemberAPI pm : partnerPreviewMemberByShipId.values()) {
                if (pf != null && pf.getFleetData() != null) {
                    try { pf.getFleetData().removeFleetMember(pm); } catch (RuntimeException ignored) {}
                }
                if (oldMoth != null) {
                    try { oldMoth.removeFleetMember(pm); } catch (RuntimeException ignored) {}
                }
            }
        }
        partnerBaselineCash = 0.0;
        partnerBaselineItems.clear();
        partnerBaselineItemMeta.clear();
        partnerBaselineShipEntriesById.clear();
        partnerPreviewMemberByShipId.clear();
        partnerShipIdByMemberId.clear();

        if (partnerInv != null) {
            int shipIdx = 0;
            for (Entry e : partnerInv.entries) {
                if (e == null || e.count <= 0) continue;
                if (e.kind == 'c') {
                    partnerBaselineCash += e.count;
                } else if (e.kind == 'i') {
                    if ("RESOURCES".equals(e.type) && CASH_COMMODITY_ID.equals(e.id)) continue;
                    String k = e.canonicalKey();
                    Double prev = partnerBaselineItems.get(k);
                    partnerBaselineItems.put(k, Double.valueOf((prev == null ? 0.0 : prev.doubleValue()) + e.count));
                    partnerBaselineItemMeta.put(k, e);
                } else if (e.kind == 's') {
                    String sid = ShipDesign.extractShipId(e.type);
                    if (sid.isEmpty()) sid = "pship_" + (++shipIdx);
                    partnerBaselineShipEntriesById.put(sid, e);
                    FleetMemberAPI preview = PlayerGoods.createShip(e.type, e.id, e.data);
                    if (preview != null) {
                        partnerPreviewMemberByShipId.put(sid, preview);
                        if (preview.getId() != null) partnerShipIdByMemberId.put(preview.getId(), sid);
                    }
                }
            }
        }

        reconcileGridsToOffers(pf, subCargo, curMyGive, curTheirGive);
        lastObservedMyGive = curMyGive == null ? new Bundle() : curMyGive.copy();
        lastObservedTheirGive = curTheirGive == null ? new Bundle() : curTheirGive.copy();
    }

    /**
     * Reconciles BOTH grids (Bottom = playerCargo/playerFleet, Top = subCargo/mothballedShips)
     * to the exact canonical state:
     *   Top    = partnerBaseline - theirGive + myGive
     *   Bottom = myBaseline      - myGive    + theirGive
     */
    private static void reconcileGridsToOffers(CampaignFleetAPI pf, CargoAPI subCargo,
                                               Bundle myGive, Bundle theirGive) {
        if (pf == null || pf.getCargo() == null || subCargo == null) return;
        CargoAPI playerCargo = pf.getCargo();

        long myGiveCash = myGive == null ? 0L : Math.min(activePlayerCreditsAtOpen, Math.max(0L, myGive.credits()));
        long theirGiveCash = theirGive == null ? 0L : Math.min(Math.round(partnerBaselineCash), Math.max(0L, theirGive.credits()));
        double targetTopCash = Math.max(0.0, partnerBaselineCash - theirGiveCash + myGiveCash);
        double targetBotCash = Math.max(0.0, activePlayerCreditsAtOpen - myGiveCash + theirGiveCash);
        setCashQtyExact(subCargo, targetTopCash);
        setCashQtyExact(playerCargo, targetBotCash);

        // Non-cash items
        Map<String, Double> myGiveMap = bundleItemMap(myGive);
        Map<String, Double> theirGiveMap = bundleItemMap(theirGive);
        Map<String, Entry> allMeta = new HashMap<String, Entry>();
        allMeta.putAll(myBaselineItemMeta);
        allMeta.putAll(partnerBaselineItemMeta);
        if (myGive != null) for (Entry e : myGive.entries) if (e.kind == 'i') allMeta.put(e.canonicalKey(), e);
        if (theirGive != null) for (Entry e : theirGive.entries) if (e.kind == 'i') allMeta.put(e.canonicalKey(), e);

        Set<String> allItemKeys = new LinkedHashSet<String>(allMeta.keySet());
        Map<String, Double> curTopItems = snapshotNonCashItems(subCargo);
        Map<String, Double> curBotItems = snapshotNonCashItems(playerCargo);
        allItemKeys.addAll(curTopItems.keySet());
        allItemKeys.addAll(curBotItems.keySet());

        for (String k : allItemKeys) {
            Entry meta = allMeta.get(k);
            if (meta == null) meta = entryFromKey(k);
            if (meta == null) continue;
            double myBase = myBaselineItems.containsKey(k) ? myBaselineItems.get(k).doubleValue() : 0.0;
            double partnerBase = partnerBaselineItems.containsKey(k) ? partnerBaselineItems.get(k).doubleValue() : 0.0;
            double mgRaw = myGiveMap.containsKey(k) ? myGiveMap.get(k).doubleValue() : 0.0;
            double tgRaw = theirGiveMap.containsKey(k) ? theirGiveMap.get(k).doubleValue() : 0.0;
            double[] targets = computeReconciledItemTargets(myBase, partnerBase, mgRaw, tgRaw);
            double targetTop = targets[0];
            double targetBot = targets[1];
            double curTop = curTopItems.containsKey(k) ? curTopItems.get(k).doubleValue() : 0.0;
            double curBot = curBotItems.containsKey(k) ? curBotItems.get(k).doubleValue() : 0.0;
            adjustItemQty(subCargo, meta, targetTop - curTop);
            adjustItemQty(playerCargo, meta, targetBot - curBot);
        }

        // Ships: local ships in myGive -> top (mothballed); otherwise bottom (playerFleet)
        FleetDataAPI moth = subCargo.getMothballedShips();
        FleetDataAPI pfd = pf.getFleetData();
        if (moth != null && pfd != null) {
            Set<String> myGiveShipIds = bundleShipIds(myGive);
            Set<String> theirGiveShipIds = bundleShipIds(theirGive);

            for (Map.Entry<String, FleetMemberAPI> entry : myBaselineShipsById.entrySet()) {
                String sid = entry.getKey();
                FleetMemberAPI m = entry.getValue();
                boolean wantInTop = myGiveShipIds.contains(sid);
                boolean inTop = containsMember(moth, m);
                boolean inBot = containsMember(pfd, m);
                if (wantInTop) {
                    if (inBot) pfd.removeFleetMember(m);
                    if (!inTop) moth.addFleetMember(m);
                } else {
                    if (inTop) moth.removeFleetMember(m);
                    if (!inBot) pfd.addFleetMember(m);
                }
            }

            for (Map.Entry<String, FleetMemberAPI> entry : partnerPreviewMemberByShipId.entrySet()) {
                String sid = entry.getKey();
                FleetMemberAPI pm = entry.getValue();
                boolean wantInBot = theirGiveShipIds.contains(sid);
                boolean inTop = containsMember(moth, pm);
                boolean inBot = containsMember(pfd, pm);
                if (wantInBot) {
                    if (inTop) moth.removeFleetMember(pm);
                    if (!inBot) pfd.addFleetMember(pm);
                } else {
                    if (inBot) pfd.removeFleetMember(pm);
                    if (!inTop) moth.addFleetMember(pm);
                }
            }
            try { pfd.syncIfNeeded(); } catch (RuntimeException ignored) {}
            try { moth.syncIfNeeded(); } catch (RuntimeException ignored) {}
        }
    }

    /** Reads the current two-way offers (myGive, theirGive) directly from the native Cargo + Fleet grids. */
    private static Bundle[] readCurrentOffersFromGrids(CampaignFleetAPI pf, CargoAPI subCargo) {
        Bundle myGive = new Bundle();
        Bundle theirGive = new Bundle();
        if (pf == null || subCargo == null) return new Bundle[] {myGive, theirGive};

        // 1. Cash (sum across stacks in double precision so >1,000,000 credit stacks never drift)
        double topCash = sumCashExact(subCargo);
        long givenCash = computeOfferedCash(partnerBaselineCash, topCash, activePlayerCreditsAtOpen);
        long takenCash = computeTakenCash(partnerBaselineCash, topCash);
        if (givenCash > 0L) myGive.entries.add(Entry.credits(givenCash));
        if (takenCash > 0L) theirGive.entries.add(Entry.credits(takenCash));

        // 2. Non-cash cargo items
        Map<String, Double> topItems = new HashMap<String, Double>();
        Map<String, Entry> topMeta = new HashMap<String, Entry>();
        snapshotNonCashItemsWithMeta(subCargo, topItems, topMeta);

        Set<String> allKeys = new LinkedHashSet<String>();
        allKeys.addAll(topItems.keySet());
        allKeys.addAll(partnerBaselineItems.keySet());
        for (String k : allKeys) {
            double topQty = topItems.containsKey(k) ? topItems.get(k).doubleValue() : 0.0;
            double baseQty = partnerBaselineItems.containsKey(k) ? partnerBaselineItems.get(k).doubleValue() : 0.0;
            double delta = topQty - baseQty;
            if (delta > 0.001) {
                double maxGive = myBaselineItems.containsKey(k) ? myBaselineItems.get(k).doubleValue() : delta;
                double clamped = Math.min(delta, maxGive);
                if (clamped > 0.001) {
                    Entry meta = topMeta.containsKey(k) ? topMeta.get(k)
                            : (myBaselineItemMeta.containsKey(k) ? myBaselineItemMeta.get(k) : entryFromKey(k));
                    if (meta != null) myGive.entries.add(Entry.item(meta.type, meta.id, meta.data, clamped));
                }
            } else if (delta < -0.001) {
                double clamped = Math.min(-delta, baseQty);
                if (clamped > 0.001) {
                    Entry meta = partnerBaselineItemMeta.containsKey(k) ? partnerBaselineItemMeta.get(k) : entryFromKey(k);
                    if (meta != null) theirGive.entries.add(Entry.item(meta.type, meta.id, meta.data, clamped));
                }
            }
        }

        // 3. Ships
        FleetDataAPI moth = subCargo.getMothballedShips();
        FleetDataAPI pfd = pf.getFleetData();
        if (moth != null) {
            for (FleetMemberAPI m : moth.getMembersListCopy()) {
                if (m == null || m.isFighterWing()) continue;
                String mid = m.getId();
                if (mid != null && myBaselineShipEntriesById.containsKey(mid)) {
                    myGive.entries.add(myBaselineShipEntriesById.get(mid));
                }
            }
        }
        if (pfd != null) {
            for (FleetMemberAPI m : pfd.getMembersListCopy()) {
                if (m == null || m.isFighterWing()) continue;
                String mid = m.getId();
                if (mid != null && partnerShipIdByMemberId.containsKey(mid)) {
                    String psid = partnerShipIdByMemberId.get(mid);
                    Entry pe = partnerBaselineShipEntriesById.get(psid);
                    if (pe != null) theirGive.entries.add(pe);
                }
            }
        }
        return new Bundle[] {myGive, theirGive};
    }

    /** Blocks trading away the local player's last ship by returning it to their fleet immediately. */
    private static boolean enforceLastShipGuard(CampaignFleetAPI pf, CargoAPI subCargo) {
        if (pf == null || pf.getFleetData() == null || subCargo == null || subCargo.getMothballedShips() == null) {
            return false;
        }
        if (myBaselineShipsById.isEmpty()) return false;
        FleetDataAPI pfd = pf.getFleetData();
        FleetDataAPI moth = subCargo.getMothballedShips();

        List<FleetMemberAPI> localShipsInTop = new ArrayList<FleetMemberAPI>();
        for (FleetMemberAPI m : moth.getMembersListCopy()) {
            if (m != null && !m.isFighterWing() && m.getId() != null && myBaselineShipsById.containsKey(m.getId())) {
                localShipsInTop.add(m);
            }
        }
        if (TradeProtocol.canTradeOutShips(myBaselineShipsById.size(), localShipsInTop.size())) {
            return false;
        }
        // Move the last-moved local ship back into player's fleet so at least 1 local ship remains!
        FleetMemberAPI back = localShipsInTop.get(localShipsInTop.size() - 1);
        moth.removeFleetMember(back);
        pfd.addFleetMember(back);
        PersonAPI origCap = myBaselineCaptainsByShipId.get(back.getId());
        if (origCap != null) {
            try { back.setCaptain(origCap); } catch (RuntimeException ignored) {}
        }
        if (back.getId() != null && back.getId().equals(myBaselineFlagshipId)) {
            try { pfd.setFlagship(back); } catch (RuntimeException ignored) {}
        }
        try { pfd.syncIfNeeded(); } catch (RuntimeException ignored) {}
        try { moth.syncIfNeeded(); } catch (RuntimeException ignored) {}
        return true;
    }

    /** Restores local player's cargo and fleet to their exact pre-trade baseline (used on cancel, disconnect, and right before atomic commit). */
    private static void restoreLocalInventoryToBaseline(CampaignFleetAPI pf, CargoAPI subCargo) {
        if (pf == null || pf.getCargo() == null) {
            throw new IllegalStateException("Player cargo unavailable while restoring trade inventory");
        }
        CargoAPI playerCargo = pf.getCargo();
        List<RuntimeException> failures = new ArrayList<RuntimeException>();

        // 1. Strip all draggable Cash
        try { setCashQtyExact(playerCargo, 0.0); } catch (RuntimeException e) { failures.add(e); }
        if (subCargo != null) {
            try { setCashQtyExact(subCargo, 0.0); } catch (RuntimeException e) { failures.add(e); }
        }

        // 2. Restore every non-cash cargo item to exact pre-trade baseline
        try {
            Map<String, Double> curBot = snapshotNonCashItems(playerCargo);
            Set<String> allKeys = new LinkedHashSet<String>();
            allKeys.addAll(curBot.keySet());
            allKeys.addAll(myBaselineItems.keySet());
            for (String k : allKeys) {
                double want = myBaselineItems.containsKey(k) ? myBaselineItems.get(k).doubleValue() : 0.0;
                double have = curBot.containsKey(k) ? curBot.get(k).doubleValue() : 0.0;
                if (Math.abs(want - have) <= 0.001) continue;
                Entry meta = myBaselineItemMeta.containsKey(k) ? myBaselineItemMeta.get(k) : entryFromKey(k);
                if (meta != null) adjustItemQty(playerCargo, meta, want - have);
            }
            Map<String, Double> restored = snapshotNonCashItems(playerCargo);
            Set<String> verify = new LinkedHashSet<String>(restored.keySet());
            verify.addAll(myBaselineItems.keySet());
            for (String k : verify) {
                double want = myBaselineItems.containsKey(k) ? myBaselineItems.get(k).doubleValue() : 0.0;
                double have = restored.containsKey(k) ? restored.get(k).doubleValue() : 0.0;
                if (Math.abs(want - have) > 0.001) {
                    failures.add(new IllegalStateException("Cargo item not restored: " + k));
                    break;
                }
            }
        } catch (RuntimeException e) {
            failures.add(e);
        }

        // 3. Restore fleet ships (remove partner previews, return any staged local ships, restore captains & flagship)
        FleetDataAPI pfd = pf.getFleetData();
        FleetDataAPI moth = subCargo == null ? null : subCargo.getMothballedShips();
        if (pfd != null) {
            for (FleetMemberAPI pm : partnerPreviewMemberByShipId.values()) {
                try {
                    pfd.removeFleetMember(pm);
                } catch (RuntimeException e) {
                    if (containsMember(pfd, pm)) failures.add(e);
                }
                if (moth != null) {
                    try {
                        moth.removeFleetMember(pm);
                    } catch (RuntimeException e) {
                        if (containsMember(moth, pm)) failures.add(e);
                    }
                }
            }
            for (Map.Entry<String, FleetMemberAPI> entry : myBaselineShipsById.entrySet()) {
                String sid = entry.getKey();
                FleetMemberAPI m = entry.getValue();
                try {
                    if (!containsMember(pfd, m)) pfd.addFleetMember(m);
                    if (!containsMember(pfd, m)) throw new IllegalStateException("Ship not restored: " + sid);
                    if (moth != null && containsMember(moth, m)) moth.removeFleetMember(m);
                } catch (RuntimeException e) {
                    failures.add(e);
                }
                PersonAPI origCap = myBaselineCaptainsByShipId.get(sid);
                if (origCap != null) {
                    try { m.setCaptain(origCap); } catch (RuntimeException e) { failures.add(e); }
                }
            }
            if (!myBaselineFlagshipId.isEmpty() && myBaselineShipsById.containsKey(myBaselineFlagshipId)) {
                try { pfd.setFlagship(myBaselineShipsById.get(myBaselineFlagshipId)); }
                catch (RuntimeException e) { failures.add(e); }
            }
            try { pfd.syncIfNeeded(); } catch (RuntimeException e) { failures.add(e); }
        } else if (!myBaselineShipsById.isEmpty()) {
            failures.add(new IllegalStateException("Player fleet data unavailable while restoring trade"));
        }
        if (!failures.isEmpty()) {
            throw new IllegalStateException("Trade inventory restoration incomplete (" + failures.size()
                    + " failure(s)): " + failures.get(0), failures.get(0));
        }
    }

    public static boolean hasPendingRestore() {
        return pendingRestore;
    }

    private static boolean retryPendingRestore(SectorAPI sector) {
        if (!pendingRestore) return true;
        try {
            CampaignFleetAPI current = sector == null ? null : sector.getPlayerFleet();
            if (pendingRestoreFleet == null) pendingRestoreFleet = current;
            if (pendingRestoreFleet == null) return false;
            // Never apply an old trade baseline to a different campaign or fleet.
            if (current != null && current != pendingRestoreFleet) return false;
            restoreLocalInventoryToBaseline(pendingRestoreFleet, pendingRestoreSubCargo);
            pendingRestore = false;
            pendingRestoreFleet = null;
            pendingRestoreSubCargo = null;
            clearSessionBaselines();
            log.info("Multiplayer: retained trade baseline restored successfully");
            return true;
        } catch (RuntimeException e) {
            logHookErrorOnce("pending-trade-restore", "retained trade baseline still could not be restored", e);
            return false;
        }
    }

    // ------------------------------------------------------------------ Sandbox-safe MethodHandles UI refresh

    /**
     * Triggers an immediate visual redraw of Starsector's native {@code CargoDataGridView} and
     * Fleet tab ({@code GenericGridViewContent}) using only {@code java.lang.invoke.MethodHandles}
     * (zero {@code java.lang.reflect}). Safe no-op if a future game version changes internal classes.
     */
    /**
     * Pure: computes idempotent exact target item quantities {@code {targetTop, targetBot}} from baselines
     * and authoritative offers. Clamps offers to baselines so repeated or malformed updates never double items.
     */
    public static double[] computeReconciledItemTargets(double myBase, double partnerBase,
                                                        double myGiveRaw, double theirGiveRaw) {
        double safeMyBase = Math.max(0.0, myBase);
        double safePartnerBase = Math.max(0.0, partnerBase);
        double mg = Math.max(0.0, Math.min(safeMyBase, myGiveRaw));
        double tg = Math.max(0.0, Math.min(safePartnerBase, theirGiveRaw));
        return new double[] {
                Math.max(0.0, safePartnerBase - tg + mg),
                Math.max(0.0, safeMyBase - mg + tg)
        };
    }

    /** Pure: never poll grids or emit TRADE_DELTA while the player holds a cargo stack on their cursor. */
    public static boolean shouldPollLocalTradeOffers(boolean hasPickedUpStack) {
        return !hasPickedUpStack;
    }

    /** Pure: defer reconciling incoming remote TRADE_DELTA / snapshots until any local cursor drag settles. */
    public static boolean shouldReconcileRemoteTradeUpdate(boolean hasPickedUpStack) {
        return !hasPickedUpStack;
    }

    private static boolean isLocalCargoDragInProgress() {
        try {
            Object core = findActiveCoreTradeUi();
            Object handler = getNativeTransferHandler(core);
            return hasPickedUpCargoStack(handler);
        } catch (Throwable t) {
            logHookErrorOnce("drag_check", "isLocalCargoDragInProgress", t);
            return false;
        }
    }

    public static void refreshNativeTradeGrids() {
        try {
            // Rebuild filtered cargo views on TradePanelV2 (campaign.ui.E) first so active filter tabs
            // (Resources / Ship weapons / Other) immediately pick up remote adds/removals.
            Object core = findActiveCoreTradeUi();
            if (core != null) {
                invokeUpdateCargoViews(core);
            }
            UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) return;
            IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<Object, Boolean>();
            walkAndRefresh(screen, visited, 0);
        } catch (Throwable ignored) {}
    }

    private static void invokeUpdateCargoViews(Object core) {
        if (core == null) return;
        try {
            if (updateCargoViewsHandle == null) {
                updateCargoViewsHandle = MethodHandles.publicLookup().findVirtual(
                        core.getClass(), "updateCargoViews", MethodType.methodType(void.class));
            }
            updateCargoViewsHandle.invoke(core);
        } catch (Throwable t) {
            logHookErrorOnce("update_cargo_views", "updateCargoViews", t);
        }
    }

    private static void walkAndRefresh(Object comp, IdentityHashMap<Object, Boolean> visited, int depth) {
        if (comp == null || depth > 24 || visited.containsKey(comp)) return;
        visited.put(comp, Boolean.TRUE);
        Class<?> cls = comp.getClass();
        String name = cls.getName();

        if (GameDiscovery.isCargoGrid(cls)) {
            invokeNoArgVoid(comp, cls, "updateFilteredCargo", updateFilteredCargoCache);
            invokeNoArgVoid(comp, cls, "updateGridSize", updateGridSizeCache);
        }
        if ("com.fs.starfarer.campaign.ui.trade.CargoDataGridView".equals(name)) {
            invokeNoArgVoid(comp, cls, "clearChildren", refreshHandleCache);
            return;
        }
        if ("com.fs.starfarer.campaign.ui.fleet.GenericGridViewContent".equals(name)) {
            invokeNoArgVoid(comp, cls, "reset", refreshHandleCache);
            return;
        }
        if (name.startsWith("com.fs.starfarer.campaign.ui.fleet.")) {
            invokeNoArgVoid(comp, cls, "updateGridSize", updateGridSizeCache);
            invokeNoArgVoid(comp, cls, "updatePositions", updatePositionsCache);
        }

        if (comp instanceof UIPanelAPI) {
            List<?> children = getPanelChildren(comp, cls);
            if (children != null) {
                for (Object child : children) {
                    walkAndRefresh(child, visited, depth + 1);
                }
            }
        }
    }

    private static List<?> getPanelChildren(Object panel, Class<?> cls) {
        MethodHandle mh = childrenHandleCache.get(cls);
        if (mh == null && !childrenHandleCache.containsKey(cls)) {
            try {
                mh = MethodHandles.publicLookup().findVirtual(cls, "getChildrenCopy2", MethodType.methodType(List.class));
            } catch (Throwable t) {
                try {
                    mh = MethodHandles.publicLookup().findVirtual(cls, "getChildrenCopy", MethodType.methodType(List.class));
                } catch (Throwable ignored) {
                    mh = null;
                }
            }
            childrenHandleCache.put(cls, mh);
        }
        if (mh == null) return null;
        try {
            Object res = mh.invoke(panel);
            return res instanceof List ? (List<?>) res : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void invokeNoArgVoid(Object target, Class<?> cls, String methodName, Map<Class<?>, MethodHandle> cache) {
        MethodHandle mh = cache.get(cls);
        if (mh == null && !cache.containsKey(cls)) {
            try {
                mh = MethodHandles.publicLookup().findVirtual(cls, methodName, MethodType.methodType(void.class));
            } catch (Throwable ignored) {
                mh = null;
            }
            cache.put(cls, mh);
        }
        if (mh != null) {
            try { mh.invoke(target); } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------------ Helpers

    private static Set<String> diffBundleKeys(Bundle oldMine, Bundle newMine, Bundle oldTheirs, Bundle newTheirs) {
        Set<String> changed = new LinkedHashSet<String>();
        diffOneSide(oldMine, newMine, changed);
        diffOneSide(oldTheirs, newTheirs, changed);
        return changed;
    }

    private static void diffOneSide(Bundle a, Bundle b, Set<String> out) {
        Map<String, String> ma = keySigMap(a);
        Map<String, String> mb = keySigMap(b);
        Set<String> keys = new LinkedHashSet<String>(ma.keySet());
        keys.addAll(mb.keySet());
        for (String k : keys) {
            String va = ma.get(k);
            String vb = mb.get(k);
            if (va == null ? vb != null : !va.equals(vb)) out.add(k);
        }
    }

    private static Map<String, String> keySigMap(Bundle b) {
        Map<String, String> out = new HashMap<String, String>();
        if (b == null) return out;
        long cash = 0L;
        for (Entry e : b.entries) {
            if (e == null || e.count <= 0) continue;
            if (e.kind == 'c') cash += (long) e.count;
            else if (e.kind == 's') out.put(e.canonicalKey(), "1");
            else out.put(e.canonicalKey(), Long.toString(Math.round(e.count * 1000.0)));
        }
        if (cash > 0L) out.put("CASH", Long.toString(cash));
        return out;
    }

    private static Map<String, Double> bundleItemMap(Bundle b) {
        Map<String, Double> out = new HashMap<String, Double>();
        if (b == null) return out;
        for (Entry e : b.entries) {
            if (e == null || e.kind != 'i' || e.count <= 0) continue;
            String k = e.canonicalKey();
            Double prev = out.get(k);
            out.put(k, Double.valueOf((prev == null ? 0.0 : prev.doubleValue()) + e.count));
        }
        return out;
    }

    private static Set<String> bundleShipIds(Bundle b) {
        Set<String> out = new HashSet<String>();
        if (b == null) return out;
        for (Entry e : b.entries) {
            if (e == null || e.kind != 's') continue;
            String sid = ShipDesign.extractShipId(e.type);
            if (!sid.isEmpty()) out.add(sid);
        }
        return out;
    }

    private static boolean containsMember(FleetDataAPI fd, FleetMemberAPI target) {
        if (fd == null || target == null) return false;
        for (FleetMemberAPI m : fd.getMembersListCopy()) {
            if (m == target) return true;
            if (m != null && m.getId() != null && m.getId().equals(target.getId())) return true;
        }
        return false;
    }

    private static void adjustItemQty(CargoAPI cargo, Entry meta, double delta) {
        if (cargo == null || meta == null || Math.abs(delta) <= 0.001) return;
        try {
            if ("RESOURCES".equals(meta.type)) {
                if (delta > 0) cargo.addCommodity(meta.id, (float) delta);
                else cargo.removeCommodity(meta.id, Math.min(cargo.getCommodityQuantity(meta.id), (float) (-delta)));
            } else if ("WEAPONS".equals(meta.type)) {
                int q = (int) Math.round(Math.abs(delta));
                if (q <= 0) return;
                if (delta > 0) cargo.addWeapons(meta.id, q);
                else cargo.removeWeapons(meta.id, Math.min(cargo.getNumWeapons(meta.id), q));
            } else if ("FIGHTER_CHIP".equals(meta.type)) {
                int q = (int) Math.round(Math.abs(delta));
                if (q <= 0) return;
                if (delta > 0) cargo.addFighters(meta.id, q);
                else cargo.removeFighters(meta.id, Math.min(cargo.getNumFighters(meta.id), q));
            } else if ("SPECIAL".equals(meta.type)) {
                int q = (int) Math.round(Math.abs(delta));
                if (q <= 0) return;
                SpecialItemData sd = new SpecialItemData(meta.id, meta.data.isEmpty() ? null : meta.data);
                if (delta > 0) cargo.addSpecial(sd, q);
                else cargo.removeItems(CargoAPI.CargoItemType.SPECIAL, sd, Math.min(cargo.getQuantity(CargoAPI.CargoItemType.SPECIAL, sd), q));
            }
        } catch (RuntimeException ignored) {}
    }

    private static Entry entryFromKey(String key) {
        if (key == null) return null;
        String[] parts = key.split("\\|", -1);
        if (parts.length < 3) return null;
        return Entry.item(parts[0], parts[1], parts[2], 1);
    }

    private static Map<String, Double> snapshotNonCashItems(CargoAPI cargo) {
        Map<String, Double> out = new HashMap<String, Double>();
        snapshotNonCashItemsWithMeta(cargo, out, null);
        return out;
    }

    private static void snapshotNonCashItemsWithMeta(CargoAPI cargo, Map<String, Double> outQty, Map<String, Entry> outMeta) {
        if (cargo == null) return;
        for (CargoStackAPI st : cargo.getStacksCopy()) {
            if (st == null || st.getSize() <= 0f) continue;
            if (st.isCommodityStack() && CASH_COMMODITY_ID.equals(st.getCommodityId())) continue;
            Entry e = stackToEntry(st, st.getSize());
            if (e == null) continue;
            String k = e.canonicalKey();
            Double prev = outQty.get(k);
            outQty.put(k, Double.valueOf((prev == null ? 0.0 : prev.doubleValue()) + st.getSize()));
            if (outMeta != null) outMeta.put(k, e);
        }
    }

    private static Entry stackToEntry(CargoStackAPI st, double count) {
        if (st.isCommodityStack()) return Entry.item("RESOURCES", st.getCommodityId(), "", count);
        if (st.isWeaponStack()) return Entry.item("WEAPONS", (st.getWeaponSpecIfWeapon() == null ? "" : st.getWeaponSpecIfWeapon().getWeaponId()), "", Math.round(count));
        if (st.isFighterWingStack()) return Entry.item("FIGHTER_CHIP", (st.getFighterWingSpecIfWing() == null ? "" : st.getFighterWingSpecIfWing().getId()), "", Math.round(count));
        if (st.isSpecialStack() && st.getSpecialDataIfSpecial() != null) {
            SpecialItemData d = st.getSpecialDataIfSpecial();
            return Entry.item("SPECIAL", d.getId(), d.getData() == null ? "" : d.getData(), Math.round(count));
        }
        return null;
    }

    /** 0.10.1: Portrait sprite shown for the trading partner; vanilla default portrait when missing or blank. */
    public static String resolveTradePortraitSprite(CampaignFleetAPI partnerFleet) {
        String sprite = null;
        try {
            PersonAPI c = partnerFleet == null ? null : partnerFleet.getCommander();
            if (c != null) sprite = HumanPortraitBadgeController.originalPath(c);
        } catch (RuntimeException ignored) {}
        if (sprite == null || sprite.trim().isEmpty()) {
            try { sprite = Global.getSettings().getString("default_portrait"); } catch (RuntimeException ignored) {}
        }
        if (sprite == null || sprite.trim().isEmpty()) sprite = "graphics/portraits/portrait_generic_grayscale.png";
        return sprite.trim();
    }

    /**
     * 0.10.1: Puts the partner's captain portrait into the Trade screen's top-left image box through the public
     * vanilla custom interaction image visual. Any visual the entity already had is remembered and restored on close.
     */
    public static void applyTradePortraitVisual(CampaignFleetAPI partnerFleet) {
        restoreTradePortraitVisual();
        if (partnerFleet == null) return;
        try {
            savedPortraitVisual = partnerFleet.getCustomInteractionDialogImageVisual();
            portraitVisualEntity = partnerFleet;
            partnerFleet.setCustomInteractionDialogImageVisual(
                    new InteractionDialogImageVisual(resolveTradePortraitSprite(partnerFleet), 128f, 128f));
            portraitVisualApplied = true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not set trade partner portrait image", e);
        }
    }

    /** Restores the partner fleet's previous custom interaction image visual (or clears ours). Safe to call repeatedly. */
    public static void restoreTradePortraitVisual() {
        if (!portraitVisualApplied) return;
        try {
            if (portraitVisualEntity != null) portraitVisualEntity.setCustomInteractionDialogImageVisual(savedPortraitVisual);
        } catch (RuntimeException ignored) {}
        portraitVisualApplied = false;
        portraitVisualEntity = null;
        savedPortraitVisual = null;
    }

    /**
     * Defensive cleanup: strips ALL mp_trade_cash from the player's cargo and any active trade submarket,
     * and restores the partner fleet's previous market. Safe to call from anywhere (finally, save, load, disconnect).
     */
    public static void cleanupAllLeaks(SectorAPI sector) {
        if (pendingRestore) {
            retryPendingRestore(sector);
        } else if (tradeUiOpen && !sessionFinalized && sector != null && sector.getPlayerFleet() != null) {
            try {
                restoreLocalInventoryToBaseline(sector.getPlayerFleet(), activeSubCargo);
                clearSessionBaselines();
            } catch (RuntimeException e) {
                pendingRestore = true;
                pendingRestoreFleet = sector.getPlayerFleet();
                pendingRestoreSubCargo = activeSubCargo;
                lastRestoreAttemptMs = System.currentTimeMillis();
                sessionFinalized = true;
                log.warn("Multiplayer: trade cleanup could not restore inventory; baseline retained | error=" + e);
            }
        } else if (tradeUiOpen && !sessionFinalized) {
            pendingRestore = true;
            pendingRestoreFleet = null;
            pendingRestoreSubCargo = activeSubCargo;
            lastRestoreAttemptMs = System.currentTimeMillis();
            sessionFinalized = true;
            log.warn("Multiplayer: trade cleanup could not find the player fleet; baseline retained");
        }
        tradeUiOpen = false;
        activeSubCargo = null;
        try {
            if (sector != null && sector.getPlayerFleet() != null && sector.getPlayerFleet().getCargo() != null) {
                CargoAPI pc = sector.getPlayerFleet().getCargo();
                float cash = pc.getCommodityQuantity(CASH_COMMODITY_ID);
                if (cash > 0f) pc.removeCommodity(CASH_COMMODITY_ID, cash);
            }
        } catch (RuntimeException ignored) {}
        try {
            if (activeTempMarket != null) {
                SubmarketAPI sub = activeTempMarket.getSubmarket(SUBMARKET_ID);
                if (sub != null && sub.getCargo() != null) sub.getCargo().clear();
            }
        } catch (RuntimeException ignored) {}
        try {
            if (activePartnerFleet != null) {
                activePartnerFleet.setMarket(savedOldMarket);
            }
        } catch (RuntimeException ignored) {}
        restoreTradePortraitVisual();
        activePartnerFleet = null;
        savedOldMarket = null;
        activeTempMarket = null;
    }

    /** 0.10.0: Keeps persistent live Player Trade status & offer summary in the dialog's left text panel (replacing generic colony flavor text). */
    private static void updateTradeDialogText() {
        if (!tradeUiOpen || activeDialog == null) return;
        try {
            com.fs.starfarer.api.campaign.TextPanelAPI tp = activeDialog.getTextPanel();
            if (tp == null) return;
            writeTradeSummary(tp, false);
        } catch (RuntimeException ignored) {}
        refreshTradeFlavorPanel(false);
    }

    /** Lines of the live trade summary (plain text + colour), shared by the dialog text panel and the Trade screen's left panel. */
    static List<Object[]> tradeSummaryLines() {
        List<Object[]> out = new ArrayList<Object[]>();
        PartnerTradeController tr = PartnerTradeController.get();
        String partnerLabel = partnerTradeLabel();
        out.add(new Object[] {"Player Trade with " + partnerLabel, Misc.getHighlightColor()});
        out.add(new Object[] {"Drag cargo, Cash, or ships between fleets. Both players must click Confirm to complete the trade, or Abort to reset.", Misc.getTextColor()});
        out.add(new Object[] {TradeProtocol.summarizeOffer("Your Offer", tr.getLiveMyOffer()), Misc.getTextColor()});
        out.add(new Object[] {TradeProtocol.summarizeOffer(partnerLabel + "'s Offer", tr.getLivePartnerOffer()), Misc.getPositiveHighlightColor()});
        if (tr.isLiveMyConfirmed() && tr.isLivePartnerConfirmed()) {
            out.add(new Object[] {"Both players confirmed - completing trade.", Misc.getPositiveHighlightColor()});
        } else if (tr.isLivePartnerConfirmed()) {
            out.add(new Object[] {partnerLabel + " has confirmed. Click Confirm to finish.", Misc.getPositiveHighlightColor()});
        } else if (tr.isLiveMyConfirmed()) {
            out.add(new Object[] {"You confirmed. Waiting for " + partnerLabel + " to confirm.", Misc.getHighlightColor()});
        }
        String warn = tr.getLiveWarningMessage();
        if (warn != null && !warn.isEmpty()) {
            out.add(new Object[] {warn, Misc.getNegativeHighlightColor()});
        }
        return out;
    }

    static String partnerTradeLabel() {
        return (activePartnerName == null || activePartnerName.isEmpty()) ? "Partner" : activePartnerName;
    }

    /** Label of the partner's side of the Trade screen, e.g. "Rin's Trade Offer". */
    public static String partnerSubmarketName(String partnerName) {
        String n = partnerName == null ? "" : partnerName.trim();
        if (n.isEmpty() || "Player Trade".equals(n)) return "Player Trade Offer";
        return n + "'s Trade Offer";
    }

    private static void writeTradeSummary(com.fs.starfarer.api.campaign.TextPanelAPI tp, boolean withPortrait) {
        tp.clear();
        for (Object[] line : tradeSummaryLines()) {
            tp.addPara((String) line[0], (Color) line[1]);
        }
    }

    private static com.fs.starfarer.api.campaign.TextPanelAPI flavorPanel = null;
    private static String lastFlavorSig = null;
    private static MethodHandle flavorTextHandle = null;
    private static MethodHandle transferHandlerHandle = null;
    private static MethodHandle confirmButtonHandle = null;
    private static MethodHandle resetButtonHandle = null;
    private static MethodHandle fleetConfirmButtonHandle = null;
    private static MethodHandle fleetResetButtonHandle = null;
    private static Class<?> fleetConfirmOwnerClass = null;
    private static Class<?> fleetResetOwnerClass = null;
    private static Boolean lastFleetConfirmLocked = null;
    private static MethodHandle marketInfoButtonHandle = null;
    private static MethodHandle showTransactionWidgetHandle = null;
    private static MethodHandle transactionExistsHandle = null;
    private static MethodHandle pickedUpStackHandle = null;
    private static MethodHandle getBoughtHandle = null;
    private static MethodHandle getSoldHandle = null;
    private static MethodHandle resetTransactionHandle = null;
    private static MethodHandle factionTitleHandle = null;
    private static Object lastHiddenMarketInfoCore = null;
    private static Object lastTitledCore = null;
    private static Boolean lastConfirmLocked = null;
    private static int missingCoreUiTicks = 0;
    private static final Set<String> loggedHookErrors = new HashSet<String>();

    private static void resetTradeUiHookState() {
        flavorPanel = null;
        lastFlavorSig = null;
        lastHiddenMarketInfoCore = null;
        lastTitledCore = null;
        lastConfirmLocked = null;
        lastFleetConfirmLocked = null;
        missingCoreUiTicks = 0;
        loggedHookErrors.clear();
    }

    private static void logHookErrorOnce(String key, String msg, Throwable t) {
        if (loggedHookErrors.add(key)) {
            log.warn("Multiplayer: trade UI hook [" + key + "] failed: " + msg, t);
        }
    }

    private static Object findActiveCoreTradeUi() {
        try {
            UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) return null;
            Object core = findCoreTradeUi(screen, new IdentityHashMap<Object, Boolean>(), 0);
            if (core != null) {
                missingCoreUiTicks = 0;
            } else if (++missingCoreUiTicks == 20) {
                logHookErrorOnce("core_not_found", "TradePanelV2 (campaign.ui.E) not found under ScreenPanel after 20 ticks", null);
            }
            return core;
        } catch (Throwable t) {
            logHookErrorOnce("find_core", "exception walking ScreenPanel", t);
            return null;
        }
    }

    /** Resolves a zero-arg virtual MethodHandle from the live game's declared return type. */
    private static MethodHandle findVirtualAnyReturn(Class<?> owner, String methodName) throws Throwable {
        return GameClassMetadata.zeroArg(owner, methodName);
    }

    private static Object getNativeTransferHandler(Object core) {
        if (core == null) return null;
        try {
            if (transferHandlerHandle == null) {
                transferHandlerHandle = findVirtualAnyReturn(core.getClass(), "getTransferHandler");
            }
            return transferHandlerHandle.invoke(core);
        } catch (Throwable t) {
            logHookErrorOnce("transfer_handler", "getTransferHandler", t);
            return null;
        }
    }

    private static CargoAPI invokeCargoGetter(Object handler, String methodName, boolean isBought) {
        if (handler == null) return null;
        try {
            MethodHandle mh = isBought ? getBoughtHandle : getSoldHandle;
            if (mh == null) {
                Class<?> ret = Class.forName("com.fs.starfarer.campaign.fleet.CargoData", false, handler.getClass().getClassLoader());
                mh = MethodHandles.publicLookup().findVirtual(handler.getClass(), methodName, MethodType.methodType(ret));
                if (isBought) getBoughtHandle = mh;
                else getSoldHandle = mh;
            }
            Object res = mh.invoke(handler);
            return res instanceof CargoAPI ? (CargoAPI) res : null;
        } catch (Throwable t) {
            logHookErrorOnce("cargo_getter_" + methodName, methodName, t);
            return null;
        }
    }

    /**
     * Populates Starsector's native {@code CargoTransferHandler} bought/sold buffers from the agreed
     * two-way offers so Starsector's native Transaction Widget and Confirm/Abort buttons automatically
     * enable on BOTH players' screens (including a one-way gift receiver who dragged nothing).
     */
    private static void syncNativeTransferHandler(Bundle myGive, Bundle theirGive) {
        try {
            Object core = findActiveCoreTradeUi();
            Object handler = getNativeTransferHandler(core);
            if (handler == null) return;
            CargoAPI bought = invokeCargoGetter(handler, "getBought", true);
            CargoAPI sold = invokeCargoGetter(handler, "getSold", false);
            if (bought == null || sold == null) return;
            bought.clear();
            sold.clear();
            populateCargoFromBundle(bought, theirGive);
            populateCargoFromBundle(sold, myGive);
        } catch (Throwable ignored) {}
    }

    private static void populateCargoFromBundle(CargoAPI target, Bundle b) {
        if (target == null || b == null) return;
        Bundle norm = PartnerTradeController.normalizeAuthoritativeOffer(b);
        long cash = norm.credits();
        if (cash > 0L) setCashQtyExact(target, cash);
        for (Entry e : norm.entries) {
            if (e == null || e.kind != 'i' || e.count <= 0) continue;
            adjustItemQty(target, e, e.count);
        }
    }

    /** Clears Starsector's native CargoTransferHandler pending transaction so dialog dismiss never rolls back cargo. */
    private static void clearNativeTransferTransaction() {
        try {
            Object core = findActiveCoreTradeUi();
            Object handler = getNativeTransferHandler(core);
            if (handler == null) return;
            if (resetTransactionHandle == null) {
                resetTransactionHandle = MethodHandles.publicLookup().findVirtual(handler.getClass(), "resetTransaction",
                        MethodType.methodType(void.class));
            }
            resetTransactionHandle.invoke(handler);
        } catch (Throwable ignored) {}
    }

    /** Pure helper: local offer changes must immediately sync Starsector's native CargoTransferHandler. */
    public static boolean shouldSyncTransferHandlerOnLocalChange(boolean changedKeysNonEmpty) {
        return changedKeysNonEmpty;
    }

    /**
     * Pure helper: true when a trade has staged ships only (zero cargo and zero Cash), requiring an explicit
     * showTransactionWidget() call so Starsector displays the native Confirm/Abort buttons.
     */
    public static boolean shouldForceShowTransactionWidget(Bundle myOffer, Bundle partnerOffer) {
        return shouldEnableNativeTradeButtons(myOffer, partnerOffer)
                && !hasCargoOrCashEntries(myOffer) && !hasCargoOrCashEntries(partnerOffer);
    }

    /**
     * Pure helper: hides Starsector's native "Colony Info (M)" button in place so non-colony Player Trade
     * screens never render a stray/dimmed Colony Info button. The button stays attached to its parent panel:
     * TradePanelV2 anchors sibling widgets to it, so detaching it breaks layout anchoring when the trade
     * screen closes ("May only anchor on siblings").
     */
    public static boolean hideMarketInfoButtonFromPanel(ButtonAPI marketInfoBtn) {
        if (marketInfoBtn == null) return false;
        try { marketInfoBtn.setOpacity(0f); } catch (Throwable ignored) {}
        try { marketInfoBtn.setEnabled(false); } catch (Throwable ignored) {}
        try { marketInfoBtn.setClickable(false); } catch (Throwable ignored) {}
        try { marketInfoBtn.setShortcut(0, false); } catch (Throwable ignored) {}
        return true;
    }

    private static void hideMarketInfoButton(Object core) {
        if (core == null) return;
        try {
            if (marketInfoButtonHandle == null) {
                marketInfoButtonHandle = findVirtualAnyReturn(core.getClass(), "getMarketInfo");
            }
            Object btn = marketInfoButtonHandle.invoke(core);
            if (btn instanceof ButtonAPI) {
                ButtonAPI b = (ButtonAPI) btn;
                if (core != lastHiddenMarketInfoCore || b.getOpacity() > 0f || b.isEnabled()) {
                    hideMarketInfoButtonFromPanel(b);
                    lastHiddenMarketInfoCore = core;
                }
            }
        } catch (Throwable t) {
            logHookErrorOnce("hide_market_info", "getMarketInfo", t);
        }
    }

    /** Relabels TradePanelV2's non-clickable top-left faction title from "Neutral" to "Player Trade". */
    private static void applyTradeFactionHeader(Object core) {
        if (core == null || core == lastTitledCore) return;
        try {
            if (factionTitleHandle == null) {
                factionTitleHandle = findVirtualAnyReturn(core.getClass(), "getFactionTitle");
            }
            Object title = factionTitleHandle.invoke(core);
            if (title instanceof com.fs.starfarer.api.ui.LabelAPI) {
                ((com.fs.starfarer.api.ui.LabelAPI) title).setText("Player Trade");
                lastTitledCore = core;
            }
        } catch (Throwable t) {
            logHookErrorOnce("faction_title", "getFactionTitle", t);
        }
    }

    /**
     * Pure helper: locks/unlocks the native Confirm button without toggling setEnabled(false) against
     * TradePanelV2.advanceImpl (which unconditionally calls enable(confirm) every frame and replays the
     * button hover tick sound if we disable it). Using setClickable + shortcut + label avoids oscillation.
     */
    public static void applyConfirmLockState(ButtonAPI confirmBtn, boolean locked) {
        if (confirmBtn == null) return;
        try { confirmBtn.setClickable(!locked); } catch (Throwable ignored) {}
        try { confirmBtn.setText(locked ? "Waiting..." : "Confirm"); } catch (Throwable ignored) {}
        try { confirmBtn.setShortcut(locked ? 0 : org.lwjgl.input.Keyboard.KEY_G, !locked); } catch (Throwable ignored) {}
    }

    private static boolean isNativeTransactionActive(Object handler) {
        if (handler == null) return false;
        try {
            if (transactionExistsHandle == null) {
                transactionExistsHandle = MethodHandles.publicLookup().findVirtual(handler.getClass(), "transactionExists",
                        MethodType.methodType(boolean.class));
            }
            Object res = transactionExistsHandle.invoke(handler);
            return Boolean.TRUE.equals(res);
        } catch (Throwable t) {
            logHookErrorOnce("tx_exists", "transactionExists", t);
            return false;
        }
    }

    private static boolean hasPickedUpCargoStack(Object handler) {
        if (handler == null) return false;
        try {
            if (pickedUpStackHandle == null) {
                Class<?> ret = Class.forName("com.fs.starfarer.campaign.ui.trade.CargoItemStack", false, handler.getClass().getClassLoader());
                pickedUpStackHandle = MethodHandles.publicLookup().findVirtual(handler.getClass(), "getPickedUpStack",
                        MethodType.methodType(ret));
            }
            return pickedUpStackHandle.invoke(handler) != null;
        } catch (Throwable t) {
            logHookErrorOnce("picked_up", "getPickedUpStack", t);
            return false;
        }
    }

    private static void invokeShowTransactionWidget(Object core) {
        if (core == null) return;
        try {
            if (showTransactionWidgetHandle == null) {
                showTransactionWidgetHandle = MethodHandles.publicLookup().findVirtual(core.getClass(), "showTransactionWidget",
                        MethodType.methodType(void.class));
            }
            showTransactionWidgetHandle.invoke(core);
        } catch (Throwable t) {
            logHookErrorOnce("show_tx_widget", "showTransactionWidget", t);
        }
    }

    private static ButtonAPI invokeTradeButton(Object core, boolean isConfirm) {
        if (core == null) return null;
        try {
            MethodHandle mh = isConfirm ? confirmButtonHandle : resetButtonHandle;
            if (mh == null) {
                mh = findVirtualAnyReturn(core.getClass(), isConfirm ? "getConfirmButton" : "getResetButton");
                if (isConfirm) confirmButtonHandle = mh;
                else resetButtonHandle = mh;
            }
            Object btn = mh.invoke(core);
            return btn instanceof ButtonAPI ? (ButtonAPI) btn : null;
        } catch (Throwable t) {
            logHookErrorOnce(isConfirm ? "confirm_btn" : "reset_btn", isConfirm ? "getConfirmButton" : "getResetButton", t);
            return null;
        }
    }

    /**
     * Keeps Starsector's native TradePanelV2 controls aligned on BOTH giver and receiver:
     * 1. Hides the non-colony "Colony Info (M)" button and sets the top-left header to "Player Trade".
     * 2. Re-syncs CargoTransferHandler if cargo/Cash is staged and shows the TransactionWidget so native
     *    Confirm (G) and Abort appear immediately on both sides.
     * 3. For ship-only offers (zero cargo/Cash), shows the TransactionWidget and enables Confirm/Abort.
     * 4. Locks Confirm via setClickable(false) (never setEnabled(false)) so hovering never replays tick sound.
     */
    private static void syncNativeTradeControls(PartnerTradeController tr) {
        if (tr == null) return;
        try {
            Bundle mine = tr.getLiveMyOffer();
            Bundle theirs = tr.getLivePartnerOffer();
            boolean hasChanges = shouldEnableNativeTradeButtons(mine, theirs);

            // Also keep Current transaction, Abort, and Confirm (G) visible on the Fleet (F) tab
            // (market/submarket coreui.ifsuper and cargo-transfer campaign.ui.Stringnew).
            SectorAPI tabSector = Global.getSector();
            CoreUITabId activeTab = (tabSector != null && tabSector.getCampaignUI() != null)
                    ? tabSector.getCampaignUI().getCurrentCoreTab() : null;
            Object fleetUi = (activeTab == CoreUITabId.FLEET) ? findActiveFleetTradeUi() : null;
            if (fleetUi != null) {
                syncFleetTabButtons(fleetUi, tr, hasChanges);
            } else {
                clearAttachedFleetPanel();
            }

            Object core = findActiveCoreTradeUi();
            if (core == null) return;
            hideMarketInfoButton(core);
            applyTradeFactionHeader(core);

            // Always show the Current Transaction widget right away on open (never lingering on port concourse text)
            // and keep Abort always visible; show Confirm only once either player has made a change.
            if (hasChanges && (hasCargoOrCashEntries(mine) || hasCargoOrCashEntries(theirs))) {
                Object handler = getNativeTransferHandler(core);
                if (handler != null && !isNativeTransactionActive(handler) && !hasPickedUpCargoStack(handler)) {
                    syncNativeTransferHandler(mine, theirs);
                }
            }
            invokeShowTransactionWidget(core);

            ButtonAPI confirmBtn = invokeTradeButton(core, true);
            ButtonAPI resetBtn = invokeTradeButton(core, false);
            if (resetBtn != null) {
                try { resetBtn.setOpacity(1f); } catch (Throwable ignored) {}
                try { resetBtn.setClickable(true); } catch (Throwable ignored) {}
            }
            if (confirmBtn != null) {
                if (!hasChanges) {
                    if (confirmBtn.getOpacity() > 0f || lastConfirmLocked != null) {
                        try { confirmBtn.setOpacity(0f); } catch (Throwable ignored) {}
                        try { confirmBtn.setClickable(false); } catch (Throwable ignored) {}
                        try { confirmBtn.setShortcut(0, false); } catch (Throwable ignored) {}
                        lastConfirmLocked = null;
                    }
                } else {
                    boolean locked = tr.isLiveMyConfirmed();
                    if (confirmBtn.getOpacity() < 1f || lastConfirmLocked == null || lastConfirmLocked.booleanValue() != locked) {
                        try { confirmBtn.setOpacity(1f); } catch (Throwable ignored) {}
                        applyConfirmLockState(confirmBtn, locked);
                        lastConfirmLocked = Boolean.valueOf(locked);
                    }
                }
            }
        } catch (Throwable t) {
            logHookErrorOnce("sync_controls", "syncNativeTradeControls", t);
        }
    }

    private static boolean hasCargoOrCashEntries(Bundle b) {
        if (b == null) return false;
        for (Entry e : b.entries) {
            if (e != null && e.count > 0 && (e.kind == 'c' || e.kind == 'i')) return true;
        }
        return false;
    }

    /**
     * 0.10.1: The Trade screen (vanilla {@code campaign/ui/E}) writes its own left panel by firing the
     * {@code TradePanelFlavorText} rules (port concourse text) when it lays itself out, which happens after
     * {@code showCore} and again on tab switches or resizes. That panel is not the interaction dialog's text
     * panel, so the summary is written straight into it through the screen's public {@code getFlavorText()}
     * (a {@code TextPanelAPI}), located by walking the screen with the same sandbox-safe MethodHandles used
     * for grid redraws. No obfuscated fields are touched; if the panel cannot be found this is a safe no-op.
     */
    private static void refreshTradeFlavorPanel(boolean force) {
        if (!tradeUiOpen) return;
        try {
            if (flavorPanel == null) flavorPanel = findTradeFlavorPanel();
            if (flavorPanel == null) return;
            StringBuilder sb = new StringBuilder();
            for (Object[] line : tradeSummaryLines()) sb.append(line[0]).append('\n');
            String sig = sb.toString();
            if (!force && sig.equals(lastFlavorSig)) return;
            writeTradeSummary(flavorPanel, true);
            lastFlavorSig = sig;
        } catch (Throwable ignored) {
            flavorPanel = null;
        }
    }

    private static com.fs.starfarer.api.campaign.TextPanelAPI findTradeFlavorPanel() {
        UIPanelAPI screen = Global.getSettings().getScreenPanel();
        if (screen == null) return null;
        Object core = findCoreTradeUi(screen, new IdentityHashMap<Object, Boolean>(), 0);
        if (core == null) return null;
        try {
            if (flavorTextHandle == null) {
                // findVirtual needs the exact declared return type (vanilla's text panel class), looked up by name.
                Class<?> ret = Class.forName("com.fs.starfarer.ui.newui.c", false, core.getClass().getClassLoader());
                flavorTextHandle = MethodHandles.publicLookup().findVirtual(core.getClass(), "getFlavorText",
                        MethodType.methodType(ret));
            }
            Object tp = flavorTextHandle.invoke(core);
            return tp instanceof com.fs.starfarer.api.campaign.TextPanelAPI ? (com.fs.starfarer.api.campaign.TextPanelAPI) tp : null;
        } catch (Throwable t) {
            logHookErrorOnce("flavor_panel", "getFlavorText", t);
            return null;
        }
    }

    private static Object findActiveFleetTradeUi() {
        try {
            UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) return null;
            return findFleetTradeUi(screen, new IdentityHashMap<Object, Boolean>(), 0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object findFleetTradeUi(Object comp, IdentityHashMap<Object, Boolean> visited, int depth) {
        if (comp == null || depth > 24 || visited.containsKey(comp)) return null;
        visited.put(comp, Boolean.TRUE);
        Class<?> cls = comp.getClass();
        String cname = cls.getName();
        if ("com.fs.starfarer.coreui.ifsuper".equals(cname)) {
            return comp;
        }
        if (cname.startsWith("com.fs.starfarer.campaign.ui.")
                && !"com.fs.starfarer.campaign.ui.E".equals(cname)
                && !"com.fs.starfarer.campaign.ui.o0OO".equals(cname)
                && hasFleetTradeButtons(cls)) {
            return comp;
        }
        if (comp instanceof UIPanelAPI) {
            List<?> children = getPanelChildren(comp, cls);
            if (children != null) {
                for (Object child : children) {
                    Object hit = findFleetTradeUi(child, visited, depth + 1);
                    if (hit != null) return hit;
                }
            }
        }
        return null;
    }

    private static boolean isPanelChildOf(Object parent, Object child) {
        if (parent == null || child == null) return false;
        try {
            List<?> children = getPanelChildren(parent, parent.getClass());
            if (children != null) {
                for (Object c : children) {
                    if (c == child) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean hasFleetTradeButtons(Class<?> cls) {
        try {
            findVirtualAnyReturn(cls, "getConfirmButton");
            findVirtualAnyReturn(cls, "getResetButton");
            findVirtualAnyReturn(cls, "getCancelButton");
            return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private static ButtonAPI invokeFleetTradeButton(Object fleetUi, boolean isConfirm) {
        if (fleetUi == null) return null;
        try {
            Class<?> cls = fleetUi.getClass();
            MethodHandle mh = isConfirm
                    ? (cls == fleetConfirmOwnerClass ? fleetConfirmButtonHandle : null)
                    : (cls == fleetResetOwnerClass ? fleetResetButtonHandle : null);
            if (mh == null) {
                mh = findVirtualAnyReturn(cls, isConfirm ? "getConfirmButton" : "getResetButton");
                if (isConfirm) { fleetConfirmButtonHandle = mh; fleetConfirmOwnerClass = cls; }
                else { fleetResetButtonHandle = mh; fleetResetOwnerClass = cls; }
            }
            Object btn = mh.invoke(fleetUi);
            return btn instanceof ButtonAPI ? (ButtonAPI) btn : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object attachedFleetUi = null;
    private static CustomPanelAPI attachedFleetPanel = null;
    private static FleetTradeControlsPlugin attachedFleetPlugin = null;

    private static void clearAttachedFleetPanel() {
        try {
            if (attachedFleetUi instanceof UIPanelAPI && attachedFleetPanel != null) {
                ((UIPanelAPI) attachedFleetUi).removeComponent(attachedFleetPanel);
            }
        } catch (Throwable ignored) {}
        attachedFleetUi = null;
        attachedFleetPanel = null;
        attachedFleetPlugin = null;
        lastFleetConfirmLocked = null;
    }

    /**
     * Attached directly to Starsector's Fleet (F) tab panel (market/submarket coreui.ifsuper or
     * cargo-transfer campaign.ui.Stringnew) so its advance() runs inside the UI pass, keeping
     * Current transaction, Abort (always visible), and Confirm (G) (visible when staged) reliable
     * with zero flicker and clean alignment in the left sidebar above the Credits/Supplies HUD.
     */
    private static final class FleetTradeControlsPlugin extends BaseCustomUIPanelPlugin {
        private static final float PANEL_W = 253f;
        private static final float PANEL_H = 124f;
        private static final float BTN_W = 122f;
        private static final float BTN_H = 24f;
        private final Object fleetUi;
        private final boolean hasBuiltInButtons;
        private CustomPanelAPI hostPanel;
        private TooltipMakerAPI ui;
        private ButtonAPI confirmBtn;
        private ButtonAPI abortBtn;
        private String lastSig = "";

        FleetTradeControlsPlugin(Object fleetUi) {
            this.fleetUi = fleetUi;
            this.hasBuiltInButtons = fleetUi != null && hasFleetTradeButtons(fleetUi.getClass());
        }

        void bind(CustomPanelAPI panel) {
            this.hostPanel = panel;
            rebuild(true);
        }

        private void suppressBuiltInFleetButtons() {
            if (!hasBuiltInButtons) return;
            ButtonAPI builtInReset = invokeFleetTradeButton(fleetUi, false);
            if (builtInReset != null) {
                try { builtInReset.setOpacity(0f); } catch (Throwable ignored) {}
                try { builtInReset.setClickable(false); } catch (Throwable ignored) {}
                try { builtInReset.setShortcut(0, false); } catch (Throwable ignored) {}
            }
            ButtonAPI builtInConfirm = invokeFleetTradeButton(fleetUi, true);
            if (builtInConfirm != null) {
                try { builtInConfirm.setOpacity(0f); } catch (Throwable ignored) {}
                try { builtInConfirm.setClickable(false); } catch (Throwable ignored) {}
                try { builtInConfirm.setShortcut(0, false); } catch (Throwable ignored) {}
            }
        }

        @Override
        public void advance(float amount) {
            if (!tradeUiOpen) return;
            suppressBuiltInFleetButtons();
            if (confirmBtn != null && confirmBtn.isChecked()) {
                confirmBtn.setChecked(false);
                onNativeConfirmClicked();
            }
            if (abortBtn != null && abortBtn.isChecked()) {
                abortBtn.setChecked(false);
                onNativeAbortClicked();
            }
            rebuild(false);
        }

        void rebuild(boolean force) {
            if (hostPanel == null) return;
            PartnerTradeController tr = PartnerTradeController.get();
            Bundle mine = tr.getLiveMyOffer();
            Bundle theirs = tr.getLivePartnerOffer();
            boolean hasChanges = shouldEnableNativeTradeButtons(mine, theirs);
            boolean myConf = tr.isLiveMyConfirmed();
            boolean theirConf = tr.isLivePartnerConfirmed();
            String partnerLabel = partnerTradeLabel();
            String sig = hasChanges + "|" + myConf + "|" + theirConf + "|" + partnerLabel + "|"
                    + TradeProtocol.canonicalBundleString(mine) + "|"
                    + TradeProtocol.canonicalBundleString(theirs);
            if (!force && sig.equals(lastSig)) return;
            lastSig = sig;
            if (ui != null) {
                try { hostPanel.removeComponent(ui); } catch (Throwable ignored) {}
                ui = null;
            }
            confirmBtn = null;
            abortBtn = null;
            TooltipMakerAPI tp = hostPanel.createUIElement(PANEL_W, PANEL_H, false);
            tp.addSectionHeading("Current transaction", Alignment.MID, 0f);
            List<String> lines = formatFleetTransactionLines(mine, theirs, partnerLabel, myConf, theirConf);
            for (int i = 0; i < lines.size(); i++) {
                Color col = (i == lines.size() - 1 && (myConf || theirConf))
                        ? Misc.getPositiveHighlightColor()
                        : Misc.getTextColor();
                tp.addPara(lines.get(i), col, i == 0 ? 4f : 2f);
            }
            abortBtn = tp.addButton("Abort", "mp_fleet_abort",
                    Misc.getButtonTextColor(), Misc.getDarkPlayerColor(),
                    Alignment.MID, CutStyle.ALL, BTN_W, BTN_H, 0f);
            abortBtn.getPosition().inBL(0f, 0f);
            abortBtn.setClickable(true);
            if (hasChanges) {
                confirmBtn = tp.addButton(myConf ? "Waiting..." : "Confirm", "mp_fleet_confirm",
                        Misc.getButtonTextColor(), Misc.getDarkPlayerColor(),
                        Alignment.MID, CutStyle.ALL, BTN_W, BTN_H, 0f);
                confirmBtn.getPosition().inBR(0f, 0f);
                applyConfirmLockState(confirmBtn, myConf);
            }
            hostPanel.addUIElement(tp).inTL(0f, 0f);
            ui = tp;
        }
    }

    private static void syncFleetTabButtons(Object fleetUi, PartnerTradeController tr, boolean hasChanges) {
        if (fleetUi == null) {
            clearAttachedFleetPanel();
            return;
        }
        boolean stillAttached = (fleetUi == attachedFleetUi) && isPanelChildOf(fleetUi, attachedFleetPanel);
        if (!stillAttached) {
            clearAttachedFleetPanel();
            if (fleetUi instanceof UIPanelAPI) {
                try {
                    String cname = fleetUi.getClass().getName();
                    FleetTradeControlsPlugin plugin = new FleetTradeControlsPlugin(fleetUi);
                    CustomPanelAPI panel = Global.getSettings().createCustom(
                            FleetTradeControlsPlugin.PANEL_W, FleetTradeControlsPlugin.PANEL_H, plugin);
                    plugin.bind(panel);
                    if ("com.fs.starfarer.coreui.ifsuper".equals(cname)) {
                        // Align with FleetActionMenu in the left sidebar (x=-263, w=253), directly above the Credits HUD.
                        ((UIPanelAPI) fleetUi).addComponent(panel).inBL(0f, 232f).setXAlignOffset(-263f);
                    } else {
                        ((UIPanelAPI) fleetUi).addComponent(panel).inBR(20f, 5f);
                    }
                    attachedFleetUi = fleetUi;
                    attachedFleetPanel = panel;
                    attachedFleetPlugin = plugin;
                    log.info("MP trade: attached Fleet (F) tab Current transaction controls to " + cname);
                } catch (Throwable t) {
                    logHookErrorOnce("fleet_panel_attach", "attachFleetControls", t);
                }
            }
        }
        if (attachedFleetPlugin != null) {
            attachedFleetPlugin.suppressBuiltInFleetButtons();
            attachedFleetPlugin.rebuild(false);
        }
    }

    private static Object findCoreTradeUi(Object comp, IdentityHashMap<Object, Boolean> visited, int depth) {
        if (comp == null || depth > 24 || visited.containsKey(comp)) return null;
        visited.put(comp, Boolean.TRUE);
        Class<?> cls = comp.getClass();
        String cname = cls.getName();
        if ("com.fs.starfarer.campaign.ui.E".equals(cname)
                || "com.fs.starfarer.campaign.ui.o0OO".equals(cname)) return comp;
        if (comp instanceof UIPanelAPI) {
            List<?> children = getPanelChildren(comp, cls);
            if (children != null) {
                for (Object child : children) {
                    Object hit = findCoreTradeUi(child, visited, depth + 1);
                    if (hit != null) return hit;
                }
            }
        }
        return null;
    }
}
