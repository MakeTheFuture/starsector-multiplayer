package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.CoreInteractionListener;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;
import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.SharedLootProtocol;
import com.makethefuture.multiplayer.net.SharedLootProtocol.ClaimDecision;
import com.makethefuture.multiplayer.net.SharedLootProtocol.ClaimOutcome;
import com.makethefuture.multiplayer.net.SharedLootProtocol.DistributionResult;
import com.makethefuture.multiplayer.net.SharedLootProtocol.FleetLootShare;
import com.makethefuture.multiplayer.net.SharedLootProtocol.LootClaimDeduplicator;
import com.makethefuture.multiplayer.net.SharedLootProtocol.LootEntry;
import com.makethefuture.multiplayer.net.SharedLootProtocol.LootKind;
import com.makethefuture.multiplayer.net.SharedLootProtocol.LootPool;
import com.makethefuture.multiplayer.net.SharedLootProtocol.ShipRecoveryLedger;

/**
 * Host-authoritative Shared Loot & First-In First-Served Ship Recovery Controller.
 *
 * Separate Fleets:
 *  - Intercepts the generated post-battle CargoAPI on the Host, distributes it via
 *    SharedLootProtocol.distributePool() with exact conservation, mutates the Host's
 *    CargoAPI in-place to only the Host's share, and sends each participating remote
 *    fleet commander a LOOT_SHARE that opens Starsector's native post-battle loot screen.
 *  - Enforces atomic first-in, first-served ship recovery via ShipRecoveryLedger with
 *    story-point refund notices when another fleet commander claims a ship first.
 */
public final class SharedLootController {
    private static final Logger log = Global.getLogger(SharedLootController.class);
    private static final SharedLootController INSTANCE = new SharedLootController();
    public static SharedLootController get() { return INSTANCE; }

    private int roundRobinPointer = 0;
    private final ShipRecoveryLedger recoveryLedger = new ShipRecoveryLedger();
    private final LootClaimDeduplicator claimDedup = new LootClaimDeduplicator();

    private SharedLootController() {}

    public void reset() {
        roundRobinPointer = 0;
        recoveryLedger.reset();
        claimDedup.reset();
    }

    public ShipRecoveryLedger getRecoveryLedger() {
        return recoveryLedger;
    }

    /**
     * Intercepts the Host's generated post-battle loot CargoAPI before Starsector shows it,
     * distributes across participating Separate Fleets with exact conservation, sends each
     * remote fleet commander their LOOT_SHARE, and replaces the Host's CargoAPI contents
     * in-place with ONLY the Host fleet's share.
     */
    public void interceptAndDistributeHostLoot(SectorAPI sector, MultiplayerSession session, CargoAPI hostLoot) {
        if (sector == null || session == null || !session.isHosting() || hostLoot == null) return;
        List<String> commanders = collectParticipatingSeparateFleetCommanders(session);
        if (commanders.size() < 2) return; // Solo or Host+Riders only -> no Separate-Fleet split

        LiveCombatController lc = LiveCombatController.get();
        String battleId = (lc != null && lc.getBattleId() != null && !lc.getBattleId().isEmpty())
                ? lc.getBattleId()
                : ("battle-" + System.currentTimeMillis());

        LootPool pool = cargoToLootPool(hostLoot, 0L);
        if (pool.entries.isEmpty()) return;

        DistributionResult dist = SharedLootProtocol.distributePool(battleId, pool, commanders, roundRobinPointer);
        if (!SharedLootProtocol.verifyConservation(pool, dist)) {
            log.error("Multiplayer: shared loot conservation check failed for battle=" + battleId + " — aborting split");
            return;
        }
        roundRobinPointer = dist.nextRoundRobinPointer;

        String hostPeer = session.localPeerId();
        FleetLootShare hostShare = dist.shares.get(hostPeer);
        if (hostShare != null) {
            replaceCargoContents(hostLoot, hostShare);
        }

        for (FleetLootShare share : dist.shares.values()) {
            if (share == null || hostPeer.equals(share.recipientPeerId)) continue;
            if (share.isEmpty()) continue;
            session.send(SharedLootProtocol.encodeLootShare(battleId, share));
        }
        log.info("Multiplayer: shared_loot distributed | battle=" + battleId
                + " fleets=" + commanders.size() + " nextPtr=" + roundRobinPointer);
    }

    /** Dispatches incoming SharedLootProtocol messages from session.drainSharedLootUpdates(). */
    public void onMessage(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg, long nowMs) {
        if (msg == null || session == null || !session.isLinked()) return;
        String type = msg.type;
        if (SharedLootProtocol.LOOT_RIDER_PREVIEW.equals(type)
                || SharedLootProtocol.LOOT_RIDER_PREVIEW_CLOSE.equals(type)) {
            RiderLootPreviewController.get().onRemoteMessage(sector, session, msg, nowMs);
            return;
        }
        if (SharedLootProtocol.LOOT_SHARE.equals(type)) {
            onRemoteLootShare(sector, session, msg);
        } else if (SharedLootProtocol.LOOT_RECOVERY_CLAIM.equals(type)) {
            onHostRecoveryClaim(session, msg);
        } else if (SharedLootProtocol.LOOT_RECOVERY_RESULT.equals(type)) {
            onRemoteRecoveryResult(sector, session, msg);
        }
    }

    private void onRemoteLootShare(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg) {
        if (session.isHosting()) return; // Host already kept its own share
        if (RiderFleetController.get().isLocalRider()) return; // Riders share Host fleet cargo
        if (session.isLocalSpectator()) return; // Spectators are read-only and never receive loot shares

        FleetLootShare share = SharedLootProtocol.decodeLootShare(msg);
        if (share == null) {
            log.warn("Multiplayer: rejected malformed or inflated LOOT_SHARE payload");
            return;
        }
        String me = session.localPeerId();
        if (!me.equals(share.recipientPeerId)) return;
        if (!claimDedup.tryMarkBattleClaimed(share.battleId, me)) {
            log.warn("Multiplayer: rejected replayed/duplicate LOOT_SHARE for battle=" + share.battleId);
            return;
        }

        if (sector == null) return;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf != null && pf.getCargo() != null && share.credits > 0L) {
            pf.getCargo().getCredits().add(share.credits);
        }

        if (!share.entries.isEmpty()) {
            CargoAPI lootCargo = Global.getFactory().createCargo(true);
            populateCargo(lootCargo, share);
            openNativeLootDialog(sector, lootCargo);
        } else if (share.credits > 0L && sector.getCampaignUI() != null) {
            sector.getCampaignUI().addMessage(
                    "Shared battle loot: +" + share.credits + " credits",
                    Misc.getPositiveHighlightColor());
        }
    }

    private void onHostRecoveryClaim(MultiplayerSession session, MultiplayerMessage msg) {
        if (!session.isHosting()) return;
        String fromPeer = msg.get("from", "").trim();
        String bid = msg.get("bid", "").trim();
        String shipId = msg.get("ship", "").trim();
        boolean sp = "1".equals(msg.get("sp", "0"));
        String name = session.displayNameForPeer(fromPeer);
        ClaimOutcome outcome = recoveryLedger.tryClaim(bid, fromPeer, name, shipId, sp);
        session.send(SharedLootProtocol.encodeRecoveryResult(fromPeer, outcome));
    }

    private void onRemoteRecoveryResult(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg) {
        String to = msg.get("to", "").trim();
        if (!to.isEmpty() && !to.equals(session.localPeerId())) return;
        String decName = msg.get("dec", "");
        String byName = msg.get("byName", "Another player");
        boolean refund = "1".equals(msg.get("refund", "0"));
        if (ClaimDecision.REJECTED_ALREADY_CLAIMED.name().equals(decName)
                && sector != null && sector.getCampaignUI() != null) {
            String suffix = refund ? " (no story point was spent)." : ".";
            sector.getCampaignUI().addMessage(
                    byName + " already recovered this ship" + suffix,
                    Misc.getNegativeHighlightColor());
        }
    }

    private static List<String> collectParticipatingSeparateFleetCommanders(MultiplayerSession session) {
        List<String> commanders = new ArrayList<String>();
        String hostPeer = session.localPeerId();
        commanders.add(hostPeer);
        LiveCombatController lc = LiveCombatController.get();
        if (lc != null && !lc.isPvp()) {
            for (CombatProtocol.Participant part : lc.getParticipants()) {
                if (part == null || part.peerId == null || part.peerId.isEmpty()) continue;
                String pid = part.peerId;
                if (pid.equals(hostPeer)) continue;
                if (RiderProtocol.isRiderPeer(session.getPeerRiderOf(pid))) continue;
                if (session.isPeerSpectator(pid)) continue;
                if (!commanders.contains(pid)) commanders.add(pid);
            }
        }
        return commanders;
    }

    private static LootPool cargoToLootPool(CargoAPI cargo, long credits) {
        List<LootEntry> entries = new ArrayList<LootEntry>();
        for (CargoStackAPI stack : cargo.getStacksCopy()) {
            if (stack == null || stack.getSize() <= 0f) continue;
            LootKind kind = RiderLootPreviewController.classifyStack(stack);
            String itemId = RiderLootPreviewController.extractItemId(stack, kind);
            String specialData = RiderLootPreviewController.extractSpecialData(stack, kind);
            if (kind == null || itemId.isEmpty()) continue;
            int qty = Math.max(1, Math.round(stack.getSize()));
            int val = Math.max(0, stack.getBaseValuePerUnit());
            entries.add(new LootEntry(kind, itemId, specialData, qty, val));
        }
        return new LootPool(credits, entries);
    }

    private static void replaceCargoContents(CargoAPI target, FleetLootShare share) {
        target.clear();
        populateCargo(target, share);
    }

    private static void populateCargo(CargoAPI target, FleetLootShare share) {
        for (LootEntry e : share.entries) {
            if (e == null || e.quantity <= 0 || e.itemId.isEmpty()) continue;
            switch (e.kind) {
                case COMMODITY:
                    target.addCommodity(e.itemId, e.quantity);
                    break;
                case WEAPON:
                    target.addWeapons(e.itemId, e.quantity);
                    break;
                case FIGHTER_WING:
                    target.addFighters(e.itemId, e.quantity);
                    break;
                case SPECIAL:
                    target.addSpecial(new SpecialItemData(e.itemId,
                            e.specialData.isEmpty() ? null : e.specialData), e.quantity);
                    break;
            }
        }
    }

    /** Opens Starsector's native post-battle loot screen for a Separate Fleet commander's share. */
    private static void openNativeLootDialog(SectorAPI sector, final CargoAPI lootCargo) {
        try {
            if (sector.getCampaignUI() == null) return;
            sector.getCampaignUI().showInteractionDialog(new InteractionDialogPlugin() {
                private InteractionDialogAPI dialog;

                @Override
                public void init(InteractionDialogAPI d) {
                    this.dialog = d;
                    d.getVisualPanel().showLoot("Shared Battle Loot", lootCargo, true, new CoreInteractionListener() {
                        @Override
                        public void coreUIDismissed() {
                            if (dialog != null) dialog.dismiss();
                        }
                    });
                }

                @Override public void optionSelected(String optionText, Object optionData) { if (dialog != null) dialog.dismiss(); }
                @Override public void optionMousedOver(String optionText, Object optionData) {}
                @Override public void advance(float amount) {}
                @Override public void backFromEngagement(EngagementResultAPI battleResult) {}
                @Override public Object getContext() { return null; }
                @Override public java.util.Map<String, MemoryAPI> getMemoryMap() { return null; }
            }, null);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not open native shared loot screen", e);
        }
    }
}
