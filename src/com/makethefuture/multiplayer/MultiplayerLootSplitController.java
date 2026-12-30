package com.makethefuture.multiplayer;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerQolProtocol;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Automatic Co-op Bounty & Post-Battle Salvage Credit Splitting.
 *
 * When the Host has Loot Split set to Shared, tracks credits earned during and right after
 * a shared co-op battle and splits them evenly across participating teammates (strictly conserving
 * total credits so there is zero double-counting and never negative credits).
 */
public final class MultiplayerLootSplitController {
    private static final Logger log = Global.getLogger(MultiplayerLootSplitController.class);
    private static final MultiplayerLootSplitController INSTANCE = new MultiplayerLootSplitController();
    public static MultiplayerLootSplitController get() { return INSTANCE; }

    /** Seconds after a co-op battle ends to watch for immediate post-battle salvage credit gains. */
    private static final long POST_BATTLE_SALVAGE_WINDOW_MS = 12_000L;

    private final MultiplayerQolProtocol.LootSplitDeduplicator dedup = new MultiplayerQolProtocol.LootSplitDeduplicator();
    private boolean trackingCoopBattle = false;
    private String trackedBattleId = "";
    private int trackedParticipants = 0;
    private final java.util.Set<String> trackedRecipientPeerIds = new java.util.LinkedHashSet<String>();
    private final java.util.Set<String> salvageRecipientPeerIds = new java.util.LinkedHashSet<String>();
    private long creditsBaseline = -1L;
    private long salvageWindowUntilMs = 0L;
    private String salvageBattleId = "";
    private int salvageParticipants = 0;
    private long lastSplitReceivedTotal = 0L;
    private long lastSplitSentTotal = 0L;

    private MultiplayerLootSplitController() {}

    private final java.util.Set<String> loggedRiderExclusions = new java.util.LinkedHashSet<String>();

    /** Pure-ish: true when the peer is riding in the Host's fleet (or is the local rider). */
    static boolean isRiderPeerForLootSplit(MultiplayerSession session, String peerId) {
        if (session == null || peerId == null || peerId.isEmpty()) return false;
        try {
            if (session.isPeerSpectator(peerId)) return true;
            if (peerId.equals(session.localPeerId())) return RiderFleetController.get().isLocalRider() || session.isLocalSpectator();
            return com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(session.getPeerRiderOf(peerId));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void logRiderExclusion(String peerId) {
        if (peerId == null || !loggedRiderExclusions.add(peerId)) return;
        log.info("Multiplayer: loot_split rider_excluded | peer=" + peerId + " (riders share the Host wallet)");
    }

    public long getLastSplitReceivedTotal() { return lastSplitReceivedTotal; }
    public long getLastSplitSentTotal() { return lastSplitSentTotal; }

    public void reset() {
        dedup.reset();
        trackingCoopBattle = false;
        trackedBattleId = "";
        trackedParticipants = 0;
        creditsBaseline = -1L;
        salvageWindowUntilMs = 0L;
        salvageBattleId = "";
        salvageParticipants = 0;
        trackedRecipientPeerIds.clear();
        salvageRecipientPeerIds.clear();
        lastSplitReceivedTotal = 0L;
        lastSplitSentTotal = 0L;
    }

    /** Called every frame from MultiplayerCampaignScript. */
    public void advance(SectorAPI sector, MultiplayerSession session, long now) {
        if (sector == null || session == null || !session.isLinked() || !session.isSessionLootSplit()) {
            trackingCoopBattle = false;
            salvageWindowUntilMs = 0L;
            return;
        }

        LiveCombatController lc = LiveCombatController.get();
        boolean inCoop = !lc.isPvp()
                && (lc.getPhase() == LiveCombatController.Phase.IN_BATTLE
                    || lc.getPhase() == LiveCombatController.Phase.HOSTING_COOP);

        if (session.isLocalSpectator()) {
            // Spectators are read-only and never take part in loot splits.
            trackingCoopBattle = false;
            salvageWindowUntilMs = 0L;
            trackedRecipientPeerIds.clear();
            salvageRecipientPeerIds.clear();
            return;
        }

        if (RiderFleetController.get().isLocalRider()) {
            // Riders share the Host's wallet; splitting to or from them would double-count shared credits.
            if (trackingCoopBattle || salvageWindowUntilMs > 0L) {
                trackingCoopBattle = false;
                salvageWindowUntilMs = 0L;
                trackedRecipientPeerIds.clear();
                salvageRecipientPeerIds.clear();
            }
            logRiderExclusion(session.localPeerId());
            return;
        }

        long curCredits = readLocalCredits(sector);
        if (curCredits < 0L) return;

        if (inCoop) {
            String myPeer = session.localPeerId();
            for (com.makethefuture.multiplayer.net.CombatProtocol.Participant part : lc.getParticipants()) {
                String pid = part == null ? "" : part.peerId;
                if (pid != null && !pid.isEmpty() && !pid.equals(myPeer)) {
                    if (isRiderPeerForLootSplit(session, pid)) {
                        logRiderExclusion(pid);
                        continue;
                    }
                    if (session.isPeerSpectator(pid)) continue;
                    trackedRecipientPeerIds.add(pid);
                }
            }
            if (!trackingCoopBattle) {
                String bid = lc.getBattleId();
                if (bid == null || bid.isEmpty()) bid = "coop-" + now;
                trackingCoopBattle = true;
                trackedBattleId = bid;
                trackedParticipants = Math.max(1, trackedRecipientPeerIds.size() + 1);
                creditsBaseline = curCredits;
                cargoBaseline = snapshotCommodities(sector);
                salvageWindowUntilMs = 0L;
                return;
            }
            trackedParticipants = Math.max(1, trackedRecipientPeerIds.size() + 1);
        }

        boolean onCampaignMap = Global.getSettings().getCurrentState() == GameState.CAMPAIGN;
        if (trackingCoopBattle && !inCoop && onCampaignMap) {
            long earned = curCredits - creditsBaseline;
            String bid = trackedBattleId;
            int participants = trackedParticipants;
            java.util.List<String> recipients = new java.util.ArrayList<String>(trackedRecipientPeerIds);
            trackingCoopBattle = false;
            trackedBattleId = "";
            trackedRecipientPeerIds.clear();
            salvageRecipientPeerIds.clear();
            salvageRecipientPeerIds.addAll(recipients);
            if (earned > 0L && participants >= 2) {
                distributeLocalGain(sector, session, bid, earned, participants, MultiplayerQolProtocol.REASON_BOUNTY, recipients);
                curCredits = readLocalCredits(sector);
            }
            // Watch briefly for post-battle salvage credits awarded right after closing the battle screen.
            creditsBaseline = curCredits;
            salvageBattleId = bid;
            salvageParticipants = participants;
            salvageWindowUntilMs = now + POST_BATTLE_SALVAGE_WINDOW_MS;
            return;
        }

        if (salvageWindowUntilMs > 0L) {
            if (now >= salvageWindowUntilMs) {
                salvageWindowUntilMs = 0L;
                salvageBattleId = "";
                return;
            }
            // Do not split market trades or player-to-player trades while docked/in dialog.
            CampaignUIAPI ui = sector.getCampaignUI();
            boolean inMenuOrTrade = ui != null && (ui.getCurrentCoreTab() != null || ui.isShowingMenu());
            if (!inMenuOrTrade) {
                if (curCredits > creditsBaseline) {
                    long salvageGain = curCredits - creditsBaseline;
                    distributeLocalGain(sector, session, salvageBattleId, salvageGain, salvageParticipants,
                            MultiplayerQolProtocol.REASON_SALVAGE);
                    creditsBaseline = readLocalCredits(sector);
                } else if (curCredits < creditsBaseline) {
                    creditsBaseline = curCredits;
                }
                distributeCargoGains(sector, session, salvageBattleId, salvageParticipants);
            }
        }
    }

    /**
     * Splits a newly earned co-op battle bounty or salvage payout evenly across participating players.
     * Returns the per-teammate share sent (0 if loot split is off, earned <= 0, or participants < 2).
     */
    public long distributeLocalGain(SectorAPI sector, MultiplayerSession session, String battleId,
                                    long totalEarned, int participants, String reason) {
        return distributeLocalGain(sector, session, battleId, totalEarned, participants, reason,
                new java.util.ArrayList<String>(salvageRecipientPeerIds));
    }

    public long distributeLocalGain(SectorAPI sector, MultiplayerSession session, String battleId,
                                    long totalEarned, int participants, String reason,
                                    java.util.List<String> recipientPeerIds) {
        if (sector == null || session == null || !session.isLinked() || !session.isSessionLootSplit()) return 0L;
        long share = MultiplayerQolProtocol.computeLootShare(totalEarned, participants);
        if (share <= 0L) return 0L;
        long deduct = MultiplayerQolProtocol.computeEarnerDeduction(totalEarned, participants);
        long cur = readLocalCredits(sector);
        if (cur < deduct) return 0L;

        try {
            CampaignFleetAPI me = sector.getPlayerFleet();
            if (me == null || me.getCargo() == null || me.getCargo().getCredits() == null) return 0L;
            me.getCargo().getCredits().subtract(deduct);
            MultiplayerQolProtocol.LootSplitPayout payout = new MultiplayerQolProtocol.LootSplitPayout(
                    battleId, session.localPeerId(), MultiplayerSession.localPlayerDisplayName(),
                    totalEarned, share, participants, reason);
            if (recipientPeerIds != null && !recipientPeerIds.isEmpty()) {
                for (String toPeer : recipientPeerIds) {
                    if (toPeer != null && !toPeer.isEmpty()) {
                        session.send(MultiplayerQolProtocol.lootSplitMessage(payout).put("to", toPeer));
                    }
                }
            } else {
                session.send(MultiplayerQolProtocol.lootSplitMessage(payout));
            }
            lastSplitSentTotal += deduct;

            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                String label = MultiplayerQolProtocol.REASON_SALVAGE.equals(payout.reason)
                        ? "Shared battle salvage" : "Shared battle bounty";
                long kept = totalEarned - deduct;
                MultiplayerChatUI.recordSystemNotice(label + ": kept +" + MultiplayerQolProtocol.formatCreditsWhole(kept)
                        + " credits, shared +" + MultiplayerQolProtocol.formatCreditsWhole(share) + " credits per teammate");
                ui.addMessage(label + ": kept +" + MultiplayerQolProtocol.formatCreditsWhole(kept)
                        + " credits, shared +" + MultiplayerQolProtocol.formatCreditsWhole(share) + " credits per teammate",
                        Misc.getPositiveHighlightColor());
            }
            return share;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not distribute shared loot", e);
            return 0L;
        }
    }

    /** Called when a LOOT_SPLIT message arrives from a teammate. */
    public long onRemoteLootSplit(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg) {
        if (sector == null || session == null || !session.isLinked() || !session.isSessionLootSplit() || msg == null) return 0L;
        if (RiderFleetController.get().isLocalRider()) {
            logRiderExclusion(session.localPeerId());
            return 0L;
        }
        String to = msg.get("to", "").trim();
        if (!to.isEmpty() && !to.equals(session.localPeerId())) return 0L;
        MultiplayerQolProtocol.LootSplitPayout p = MultiplayerQolProtocol.decodeLootSplit(msg);
        if (p == null || p.sharePerPlayer <= 0L) return 0L;
        if (!dedup.tryMarkApplied(p.battleId, p.payerId, p.reason)) return 0L;
        try {
            CampaignFleetAPI me = sector.getPlayerFleet();
            if (me == null || me.getCargo() == null || me.getCargo().getCredits() == null) return 0L;
            me.getCargo().getCredits().add(p.sharePerPlayer);
            lastSplitReceivedTotal += p.sharePerPlayer;
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                MultiplayerChatUI.recordSystemNotice(MultiplayerQolProtocol.formatLootShareNotice(p));
                ui.addMessage(MultiplayerQolProtocol.formatLootShareNotice(p), Misc.getPositiveHighlightColor());
            }
            return p.sharePerPlayer;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not apply shared loot payout", e);
            return 0L;
        }
    }

    private java.util.Map<String, Integer> cargoBaseline = new java.util.HashMap<String, Integer>();

    private static java.util.Map<String, Integer> snapshotCommodities(SectorAPI sector) {
        java.util.Map<String, Integer> out = new java.util.HashMap<String, Integer>();
        try {
            CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            if (me == null || me.getCargo() == null) return out;
            for (com.fs.starfarer.api.campaign.CargoStackAPI st : me.getCargo().getStacksCopy()) {
                if (st == null || !st.isCommodityStack() || st.getSize() <= 0f) continue;
                String cid = st.getCommodityId();
                if (cid == null || cid.isEmpty() || PlayerTradeSubmarketPlugin.isCashCommodity(cid)) continue;
                int prev = out.containsKey(cid) ? out.get(cid).intValue() : 0;
                out.put(cid, Integer.valueOf(prev + Math.round(st.getSize())));
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    private void distributeCargoGains(SectorAPI sector, MultiplayerSession session, String battleId, int participants) {
        if (participants < 2 || cargoBaseline.isEmpty()) return;
        java.util.Map<String, Integer> cur = snapshotCommodities(sector);
        CampaignFleetAPI me = sector.getPlayerFleet();
        if (me == null || me.getCargo() == null) return;
        int sharedTypes = 0;
        for (java.util.Map.Entry<String, Integer> e : cur.entrySet()) {
            String cid = e.getKey();
            int nowQty = e.getValue().intValue();
            int baseQty = cargoBaseline.containsKey(cid) ? cargoBaseline.get(cid).intValue() : 0;
            int gained = nowQty - baseQty;
            int share = MultiplayerQolProtocol.computeCargoShare(gained, participants);
            if (share <= 0) continue;
            int deduct = MultiplayerQolProtocol.computeCargoEarnerDeduction(gained, participants);
            if (deduct <= 0 || me.getCargo().getCommodityQuantity(cid) < deduct) continue;
            com.fs.starfarer.api.campaign.CargoAPI cargo = me.getCargo();
            int sent = 0;
            int attempted = 0;
            float before = 0f;
            boolean reserved = false;
            try {
                java.util.List<MultiplayerMessage> messages = new java.util.ArrayList<MultiplayerMessage>();
                if (!salvageRecipientPeerIds.isEmpty()) {
                    for (String toPeer : salvageRecipientPeerIds) {
                        if (toPeer != null && !toPeer.isEmpty()) {
                            messages.add(MultiplayerQolProtocol.lootCargoSplitMessage(
                                    battleId, session.localPeerId(), MultiplayerSession.localPlayerDisplayName(),
                                    cid, share, participants).put("to", toPeer));
                        }
                    }
                } else {
                    messages.add(MultiplayerQolProtocol.lootCargoSplitMessage(
                            battleId, session.localPeerId(), MultiplayerSession.localPlayerDisplayName(),
                            cid, share, participants));
                }
                if (messages.isEmpty()) continue;
                before = cargo.getCommodityQuantity(cid);
                reserved = true;
                cargo.removeCommodity(cid, deduct);
                RuntimeException sendError = null;
                for (MultiplayerMessage message : messages) {
                    attempted++;
                    try {
                        session.send(message);
                        sent++;
                    } catch (RuntimeException firstSendError) {
                        sendError = firstSendError;
                        // Receivers deduplicate by battle, sender, and commodity, so one retry is safe.
                        try {
                            session.send(message);
                            sent++;
                            sendError = null;
                        } catch (RuntimeException retryError) {
                            sendError = retryError;
                        }
                    }
                }
                if (sent == 0) {
                    throw sendError != null ? sendError : new IllegalStateException("No loot recipients");
                }
                cargoBaseline.put(cid, Integer.valueOf(nowQty - deduct));
                sharedTypes++;
                if (sent < attempted) {
                    warnLoot("Multiplayer: shared loot partially sent; deduction retained to avoid duplicating delivered cargo | commodity="
                            + cid + " sent=" + sent + "/" + attempted + " battle=" + battleId);
                }
            } catch (RuntimeException splitError) {
                String outcome = "cargo unchanged";
                if (reserved) {
                    try {
                        float missing = before - cargo.getCommodityQuantity(cid);
                        if (missing > 0f) cargo.addCommodity(cid, missing);
                        outcome = "previous cargo restored";
                    } catch (RuntimeException rollbackError) {
                        outcome = "cargo rollback failed (" + rollbackError + ")";
                    }
                }
                warnLoot("Multiplayer: shared loot split failed | commodity=" + cid + " battle=" + battleId
                        + " " + outcome + " | error=" + e);
            }
        }
        if (sharedTypes > 0) {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                MultiplayerChatUI.recordSystemNotice("Shared salvaged cargo across " + participants + " players.");
                ui.addMessage("Shared salvaged cargo across " + participants + " players.", Misc.getPositiveHighlightColor());
            }
        }
    }

    private long lastLootWarningMs = 0L;

    private void warnLoot(String message) {
        long now = System.currentTimeMillis();
        if (lastLootWarningMs == 0L || now - lastLootWarningMs >= 30000L || now < lastLootWarningMs) {
            lastLootWarningMs = now;
            log.warn(message);
        }
    }

    /** Called when a LOOT_CARGO_SPLIT message arrives from a teammate. */
    public int onRemoteCargoLootSplit(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg) {
        if (sector == null || session == null || !session.isLinked() || !session.isSessionLootSplit() || msg == null) return 0;
        if (RiderFleetController.get().isLocalRider()) {
            logRiderExclusion(session.localPeerId());
            return 0;
        }
        String to = msg.get("to", "").trim();
        if (!to.isEmpty() && !to.equals(session.localPeerId())) return 0;
        String bid = msg.get("bid", "");
        String from = msg.get("from", "");
        String cid = msg.get("cid", "");
        int qty = msg.getInt("qty", 0);
        if (cid.isEmpty() || qty <= 0) return 0;
        if (!dedup.tryMarkApplied(bid, from, "cargo:" + cid)) return 0;
        try {
            CampaignFleetAPI me = sector.getPlayerFleet();
            if (me == null || me.getCargo() == null) return 0;
            me.getCargo().addCommodity(cid, qty);
            return qty;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not apply shared cargo loot", e);
            return 0;
        }
    }

    private static long readLocalCredits(SectorAPI sector) {
        try {
            CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            if (me == null || me.getCargo() == null || me.getCargo().getCredits() == null) return -1L;
            return Math.max(0L, Math.round(me.getCargo().getCredits().get()));
        } catch (RuntimeException e) {
            return -1L;
        }
    }
}
