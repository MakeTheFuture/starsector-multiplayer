package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.listeners.ShowLootListener;
import com.fs.starfarer.api.util.Misc;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.SharedLootProtocol;
import com.makethefuture.multiplayer.net.SharedLootProtocol.LootKind;
import com.makethefuture.multiplayer.net.SharedLootProtocol.RiderPreviewItem;
import com.makethefuture.multiplayer.net.SharedLootProtocol.RiderPreviewSnapshot;

/**
 * Live read-only Rider loot preview powered by Starsector's native
 * ShowLootListener.reportAboutToShowLootToPlayer(CargoAPI, InteractionDialogAPI).
 *
 * Host side:
 *  - Intercepts loot before display to run Separate-Fleet distribution when applicable.
 *  - Watches the live CargoAPI mutated by Starsector's loot UI on each click and streams
 *    read-only snapshots to Riders in the Host's shared fleet.
 *  - Sends finish/combat close signals so the Rider preview stays open during the closing
 *    grace delay (never holding Host campaign pause) and auto-dismisses on new combat.
 *
 * Rider side:
 *  - Strictly read-only PreviewStateMachine: never mutates Rider cargo and never pauses Host.
 */
public final class RiderLootPreviewController implements ShowLootListener {
    private static final Logger log = Global.getLogger(RiderLootPreviewController.class);
    private static final RiderLootPreviewController INSTANCE = new RiderLootPreviewController();
    public static RiderLootPreviewController get() { return INSTANCE; }

    /** Default closing grace delay after Host finishes collecting loot (including instant Take All). */
    public static final long DEFAULT_GRACE_DELAY_MS = 30_000L;
    private static final long HOST_POLL_INTERVAL_MS = 250L;

    public enum PreviewState {
        IDLE,
        LIVE_VIEWING,
        GRACE_OPEN,
        DISMISSED
    }

    /**
     * Pure, headless-testable read-only state machine for the Rider's loot preview.
     */
    public static final class PreviewStateMachine {
        private PreviewState state = PreviewState.IDLE;
        private String battleId = "";
        private int lastSeq = -1;
        private String title = "Battle Loot";
        private List<RiderPreviewItem> items = Collections.emptyList();
        private long graceUntilMs = 0L;
        private final long graceDelayMs;

        public PreviewStateMachine() {
            this(DEFAULT_GRACE_DELAY_MS);
        }

        public PreviewStateMachine(long graceDelayMs) {
            this.graceDelayMs = Math.max(1_000L, graceDelayMs);
        }

        /** Rider loot preview is strictly read-only and never mutates local cargo. */
        public boolean isReadOnly() { return true; }

        /** Rider loot preview NEVER holds Host campaign pause. */
        public boolean holdsHostPause() { return false; }

        public PreviewState getState() { return state; }
        public String getBattleId() { return battleId; }
        public String getTitle() { return title; }
        public List<RiderPreviewItem> getItems() { return items; }

        public void onPreviewUpdate(RiderPreviewSnapshot snap, long nowMs) {
            if (snap == null || snap.battleId.isEmpty()) return;
            boolean sameBattle = snap.battleId.equals(this.battleId);
            if (sameBattle && snap.seq < this.lastSeq) return;
            this.battleId = snap.battleId;
            this.lastSeq = snap.seq;
            this.title = snap.title;
            this.items = snap.items;
            if (snap.hostFinished) {
                this.state = PreviewState.GRACE_OPEN;
                this.graceUntilMs = nowMs + graceDelayMs;
            } else {
                this.state = PreviewState.LIVE_VIEWING;
                this.graceUntilMs = 0L;
            }
        }

        public void onHostFinished(long nowMs) {
            if (state == PreviewState.LIVE_VIEWING) {
                state = PreviewState.GRACE_OPEN;
                graceUntilMs = nowMs + graceDelayMs;
            }
        }

        public void onRiderDismiss() {
            if (state == PreviewState.LIVE_VIEWING || state == PreviewState.GRACE_OPEN) {
                state = PreviewState.DISMISSED;
                graceUntilMs = 0L;
            }
        }

        public void onCombatStarted() {
            if (state == PreviewState.LIVE_VIEWING || state == PreviewState.GRACE_OPEN) {
                state = PreviewState.DISMISSED;
                graceUntilMs = 0L;
            }
        }

        public void advance(long nowMs) {
            if (state == PreviewState.GRACE_OPEN && graceUntilMs > 0L && nowMs >= graceUntilMs) {
                state = PreviewState.DISMISSED;
                graceUntilMs = 0L;
            }
        }

        public void reset() {
            state = PreviewState.IDLE;
            battleId = "";
            lastSeq = -1;
            title = "Battle Loot";
            items = Collections.emptyList();
            graceUntilMs = 0L;
        }
    }

    // Rider-side state machine
    private final PreviewStateMachine riderPreview = new PreviewStateMachine();

    // Host-side live cargo tracking state
    private CargoAPI hostTrackedLoot = null;
    private InteractionDialogAPI hostTrackedDialog = null;
    private String hostTrackedBattleId = "";
    private Map<String, Integer> hostInitialQuantities = new LinkedHashMap<String, Integer>();
    private Map<String, RiderPreviewItem> hostInitialMeta = new LinkedHashMap<String, RiderPreviewItem>();
    private int hostSeq = 0;
    private long lastHostPollMs = 0L;
    private String lastBroadcastDigest = "";

    private RiderLootPreviewController() {}

    public PreviewStateMachine getRiderPreviewState() {
        return riderPreview;
    }

    public void reset() {
        riderPreview.reset();
        clearHostTracking();
    }

    private void clearHostTracking() {
        hostTrackedLoot = null;
        hostTrackedDialog = null;
        hostTrackedBattleId = "";
        hostInitialQuantities.clear();
        hostInitialMeta.clear();
        hostSeq = 0;
        lastHostPollMs = 0L;
        lastBroadcastDigest = "";
    }

    @Override
    public void reportAboutToShowLootToPlayer(CargoAPI loot, InteractionDialogAPI dialog) {
        if (loot == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        if (session == null || !session.isLinked()) return;

        SectorAPI sector = Global.getSector();
        // 1. Host Separate-Fleet distribution before Starsector renders the loot screen
        if (session.isHosting() && session.isSessionLootSplit()) {
            SharedLootController.get().interceptAndDistributeHostLoot(sector, session, loot);
        }

        // 2. Host live read-only Rider loot preview stream
        if (session.isHosting() && hasAnyRiders(session)) {
            startHostPreviewTracking(session, loot, dialog);
        }
    }

    private void startHostPreviewTracking(MultiplayerSession session, CargoAPI loot, InteractionDialogAPI dialog) {
        clearHostTracking();
        LiveCombatController lc = LiveCombatController.get();
        String bid = (lc != null && lc.getBattleId() != null && !lc.getBattleId().isEmpty())
                ? lc.getBattleId()
                : ("loot-" + System.currentTimeMillis());
        hostTrackedLoot = loot;
        hostTrackedDialog = dialog;
        hostTrackedBattleId = bid;
        hostSeq = 1;
        snapshotInitialCargo(loot);
        broadcastHostPreview(session, false);
    }

    private void snapshotInitialCargo(CargoAPI loot) {
        hostInitialQuantities.clear();
        hostInitialMeta.clear();
        for (CargoStackAPI stack : loot.getStacksCopy()) {
            if (stack == null || stack.getSize() <= 0f) continue;
            LootKind kind = classifyStack(stack);
            String itemId = extractItemId(stack, kind);
            String specialData = extractSpecialData(stack, kind);
            if (kind == null || itemId.isEmpty()) continue;
            int qty = Math.max(1, Math.round(stack.getSize()));
            String k = kind.name() + "|" + itemId + "|" + specialData;
            Integer prev = hostInitialQuantities.get(k);
            int total = (prev == null ? 0 : prev) + qty;
            hostInitialQuantities.put(k, total);
            hostInitialMeta.put(k, new RiderPreviewItem(kind, itemId, specialData, total, 0));
        }
    }

    private void broadcastHostPreview(MultiplayerSession session, boolean hostFinished) {
        Map<String, Integer> current = new LinkedHashMap<String, Integer>();
        if (hostTrackedLoot != null) {
            try {
                for (CargoStackAPI stack : hostTrackedLoot.getStacksCopy()) {
                    if (stack == null || stack.getSize() <= 0f) continue;
                    LootKind kind = classifyStack(stack);
                    String itemId = extractItemId(stack, kind);
                    String specialData = extractSpecialData(stack, kind);
                    if (kind == null || itemId.isEmpty()) continue;
                    int qty = Math.max(0, Math.round(stack.getSize()));
                    String k = kind.name() + "|" + itemId + "|" + specialData;
                    Integer prev = current.get(k);
                    current.put(k, (prev == null ? 0 : prev) + qty);
                }
            } catch (RuntimeException ignored) {}
        }

        List<RiderPreviewItem> items = new ArrayList<RiderPreviewItem>();
        StringBuilder digest = new StringBuilder();
        for (Map.Entry<String, Integer> entry : hostInitialQuantities.entrySet()) {
            String k = entry.getKey();
            int initQty = entry.getValue();
            int remQty = current.containsKey(k) ? Math.min(initQty, current.get(k)) : 0;
            int takenQty = Math.max(0, initQty - remQty);
            RiderPreviewItem meta = hostInitialMeta.get(k);
            if (meta != null) {
                items.add(new RiderPreviewItem(meta.kind, meta.itemId, meta.specialData, remQty, takenQty));
                digest.append(k).append('=').append(remQty).append('/').append(takenQty).append(';');
            }
        }
        digest.append("done=").append(hostFinished);
        String d = digest.toString();
        if (!hostFinished && d.equals(lastBroadcastDigest)) return;
        lastBroadcastDigest = d;

        String title = hostFinished ? "Battle Loot (Host Finished)" : "Battle Loot (Host Collecting)";
        RiderPreviewSnapshot snap = new RiderPreviewSnapshot(hostTrackedBattleId, hostSeq++, title, hostFinished, items);
        session.send(SharedLootProtocol.encodeRiderPreview(snap));
        if (hostFinished) {
            session.send(SharedLootProtocol.encodeRiderPreviewClose(hostTrackedBattleId,
                    SharedLootProtocol.CLOSE_REASON_FINISHED));
        }
    }

    /** Called every campaign tick from MultiplayerCampaignScript. */
    public void advance(SectorAPI sector, MultiplayerSession session, long nowMs) {
        if (session == null || !session.isLinked()) {
            if (hostTrackedLoot != null) clearHostTracking();
            riderPreview.reset();
            return;
        }

        boolean inCombat = false;
        try {
            inCombat = Global.getCurrentState() == GameState.COMBAT;
        } catch (RuntimeException ignored) {}
        if (!inCombat) {
            LiveCombatController lc = LiveCombatController.get();
            inCombat = lc != null && (lc.getPhase() == LiveCombatController.Phase.IN_BATTLE
                    || lc.getPhase() == LiveCombatController.Phase.HOSTING_COOP);
        }

        // Host live polling & auto-close on dialog dismissal or new combat
        if (session.isHosting() && hostTrackedLoot != null) {
            if (inCombat) {
                session.send(SharedLootProtocol.encodeRiderPreviewClose(hostTrackedBattleId,
                        SharedLootProtocol.CLOSE_REASON_COMBAT));
                clearHostTracking();
            } else {
                boolean dialogStillOpen = isLootDialogOpen(sector);
                if (!dialogStillOpen) {
                    broadcastHostPreview(session, true);
                    clearHostTracking();
                } else if (nowMs - lastHostPollMs >= HOST_POLL_INTERVAL_MS) {
                    lastHostPollMs = nowMs;
                    broadcastHostPreview(session, false);
                }
            }
        }

        // Rider read-only preview auto-dismiss on combat or grace timeout
        if (RiderFleetController.get().isLocalRider()) {
            if (inCombat) {
                riderPreview.onCombatStarted();
            } else {
                riderPreview.advance(nowMs);
            }
        }
    }

    /** Handles incoming LOOT_RIDER_PREVIEW or LOOT_RIDER_PREVIEW_CLOSE on a Rider client. */
    public void onRemoteMessage(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg, long nowMs) {
        if (msg == null || session == null || !session.isLinked()) return;
        if (!RiderFleetController.get().isLocalRider()) return;

        if (SharedLootProtocol.LOOT_RIDER_PREVIEW.equals(msg.type)) {
            RiderPreviewSnapshot snap = SharedLootProtocol.decodeRiderPreview(msg);
            if (snap == null) {
                log.warn("Multiplayer: rejected malformed or inflated LOOT_RIDER_PREVIEW");
                return;
            }
            PreviewState prevState = riderPreview.getState();
            riderPreview.onPreviewUpdate(snap, nowMs);
            if (prevState != PreviewState.LIVE_VIEWING && !snap.hostFinished && sector != null
                    && sector.getCampaignUI() != null) {
                sector.getCampaignUI().addMessage(
                        "Host is collecting battle loot (" + snap.items.size() + " item stacks, read-only preview).",
                        Misc.getHighlightColor());
            }
        } else if (SharedLootProtocol.LOOT_RIDER_PREVIEW_CLOSE.equals(msg.type)) {
            String reason = msg.get("reason", SharedLootProtocol.CLOSE_REASON_FINISHED);
            if (SharedLootProtocol.CLOSE_REASON_COMBAT.equals(reason)) {
                riderPreview.onCombatStarted();
            } else {
                riderPreview.onHostFinished(nowMs);
            }
        }
    }

    private static boolean isLootDialogOpen(SectorAPI sector) {
        try {
            return sector != null && sector.getCampaignUI() != null
                    && sector.getCampaignUI().getCurrentInteractionDialog() != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean hasAnyRiders(MultiplayerSession session) {
        try {
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp != null && com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(session.getPeerRiderOf(rp.id))) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    static LootKind classifyStack(CargoStackAPI stack) {
        if (stack == null) return null;
        if (stack.isCommodityStack()) return LootKind.COMMODITY;
        if (stack.isWeaponStack()) return LootKind.WEAPON;
        if (stack.isFighterWingStack()) return LootKind.FIGHTER_WING;
        if (stack.isSpecialStack()) return LootKind.SPECIAL;
        return null;
    }

    static String extractItemId(CargoStackAPI stack, LootKind kind) {
        if (stack == null || kind == null) return "";
        switch (kind) {
            case COMMODITY:
                return stack.getCommodityId() == null ? "" : stack.getCommodityId();
            case WEAPON:
                return stack.getWeaponSpecIfWeapon() != null ? stack.getWeaponSpecIfWeapon().getWeaponId() : "";
            case FIGHTER_WING:
                return stack.getFighterWingSpecIfWing() != null ? stack.getFighterWingSpecIfWing().getId() : "";
            case SPECIAL:
                SpecialItemData sd = stack.getSpecialDataIfSpecial();
                return sd != null && sd.getId() != null ? sd.getId() : "";
            default:
                return "";
        }
    }

    static String extractSpecialData(CargoStackAPI stack, LootKind kind) {
        if (stack == null || kind != LootKind.SPECIAL) return "";
        SpecialItemData sd = stack.getSpecialDataIfSpecial();
        return sd != null && sd.getData() != null ? sd.getData() : "";
    }
}
