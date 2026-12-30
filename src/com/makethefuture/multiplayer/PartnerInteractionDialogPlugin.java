package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.makethefuture.multiplayer.net.TradeProtocol.Bundle;
import com.makethefuture.multiplayer.net.TradeProtocol.Entry;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoPickerListener;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.5.0: the menu shown when you click your partner's fleet.
 *   Hail / Chat    - closes this menu and opens the Multiplayer chat bar
 *   Follow Partner - orders your fleet to follow your partner's fleet
 *   Trade          - give and receive credits, cargo and ships
 *   Leave
 */
public final class PartnerInteractionDialogPlugin implements InteractionDialogPlugin {
    public static final String HAIL = "Hail / Chat";
    public static final String FOLLOW = "Follow Partner";
    public static final String STOP_FOLLOW = "Stop Following";
    public static final String TRADE = "Trade";
    public static final String OPEN_TRADE = "Open Trade";
    public static final String DECLINE_TRADE_INVITE = "Decline";
    public static final String LEAVE = "Leave";
    public static final String JOIN_BATTLE = "Join Partner's Battle";
    public static final String PVP = "Engage in Combat (PvP)";
    public static final String PVP_ACCEPT = "Accept Battle";
    public static final String PVP_DECLINE = "Decline Battle";
    public static final String PVP_CONFIRM = "Yes, challenge my partner";
    /** 0.9.0: Maximum distance (su) for a Real PvP engagement; Simulated PvP works at any range. */
    public static final float REAL_PVP_MAX_RANGE = 900f;

    /** Pure: can a PvP battle engage immediately at this distance? */
    public static boolean isWithinRealPvpRange(boolean sameLocation, float distanceSu, boolean simulated) {
        if (simulated) return true;
        return sameLocation && distanceSu >= 0f && distanceSu <= REAL_PVP_MAX_RANGE;
    }

    static final String OPT_HAIL = "mp_partner_hail";
    static final String OPT_FOLLOW = "mp_partner_follow";
    static final String OPT_STOP_FOLLOW = "mp_partner_stop_follow";
    static final String OPT_TRADE = "mp_partner_trade";
    static final String OPT_OPEN_TRADE_INVITE = "mp_partner_open_trade_inv";
    static final String OPT_DECLINE_TRADE_INVITE = "mp_partner_decline_trade_inv";
    static final String OPT_EDIT_NATIVE_OFFER = "mp_partner_edit_native_offer";
    static final String OPT_LEAVE = "mp_partner_leave";
    static final String OPT_JOIN_BATTLE = "mp_partner_join_battle";
    static final String OPT_PVP = "mp_partner_pvp";
    static final String OPT_PVP_ACCEPT = "mp_partner_pvp_accept";
    static final String OPT_PVP_DECLINE = "mp_partner_pvp_decline";
    static final String OPT_PVP_CONFIRM = "mp_partner_pvp_confirm";
    static final String OPT_PVP_CONFIRM_SIM = "mp_partner_pvp_confirm_sim";
    static final String OPT_PVP_BACK = "mp_partner_pvp_back";
    static final String OPT_BACK = "mp_partner_back";
    static final String OPT_CREDITS = "mp_trade_credits";
    static final String OPT_CARGO = "mp_trade_cargo";
    static final String OPT_SHIPS = "mp_trade_ships";
    static final String OPT_CLEAR = "mp_trade_clear";
    static final String OPT_SEND = "mp_trade_send";
    static final String OPT_ACCEPT = "mp_trade_accept";
    static final String OPT_DECLINE = "mp_trade_decline";
    static final String OPT_CANCEL = "mp_trade_cancel";
    static final String SHIP_PREFIX = "mp_trade_ship:";
    static final String CREDIT_PREFIX = "mp_trade_credit:";

    /** Credit amounts offered as choices. */
    static final long[] CREDIT_CHOICES = {0L, 1000L, 5000L, 10000L, 50000L, 100000L};

    enum Screen { MAIN, TRADE, SHIPS, CREDITS }

    private final boolean autoOpenTrade;
    private InteractionDialogAPI dialog;

    public PartnerInteractionDialogPlugin() { this(false); }
    public PartnerInteractionDialogPlugin(boolean autoOpenTrade) { this.autoOpenTrade = autoOpenTrade; }

    /** True when this menu was opened by an incoming trade request rather than by the player. */
    public boolean isAutoOpenedTrade() { return autoOpenTrade; }
    private Screen screen = Screen.MAIN;
    /** What this player currently chose to give (offer) or give back (answer). */
    private Bundle chosen = new Bundle();
    private final List<FleetMemberAPI> chosenShips = new ArrayList<FleetMemberAPI>();
    private static boolean chatRequested = false;

    /** True once after Hail / Chat was chosen; the campaign loop then opens the chat bar. */
    public static boolean takeChatRequest() {
        boolean r = chatRequested;
        chatRequested = false;
        return r;
    }
    private String shownTradeKey = "";

    /** True if the clicked fleet is the partner's stand-in fleet. */
    public static boolean isPartnerFleet(SectorEntityToken target) {
        if (target == null) return false;
        try {
            return target.getMemoryWithoutUpdate() != null
                    && target.getMemoryWithoutUpdate().contains(PartnerFleetController.PARTNER_FLAG);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Resolves a specific peer's display name by peerId (N-player safe). */
    public static String partnerName(String peerId) {
        try {
            if (peerId != null && !peerId.trim().isEmpty()) {
                return MultiplayerSession.get().displayNameForPeer(peerId);
            }
            // No specific peer known: use the only other player when there is exactly one, never guess among several.
            java.util.List<MultiplayerSession.RemotePeer> peers = MultiplayerSession.get().getRemotePeers();
            if (peers.size() == 1 && peers.get(0).name != null && !peers.get(0).name.isEmpty()) return peers.get(0).name;
            return MultiplayerSession.get().partnerDisplayName();
        } catch (RuntimeException e) {
            return "your partner";
        }
    }

    static String partnerName() {
        return partnerName(null);
    }

    /**
     * Pure: resolves the actual peer ID for an incoming trade invite. When a ride-along player initiates a trade,
     * the interaction target is the Host's stand-in fleet (riders have no stand-in), so the incoming invite's
     * sender peer ID takes precedence over the stand-in fleet's peer ID.
     */
    public static String resolveIncomingTradePartnerPeer(String incomingFrom, String tradePartnerPeer, String fleetPeerId) {
        if (incomingFrom != null && !incomingFrom.trim().isEmpty()) return incomingFrom.trim();
        if (tradePartnerPeer != null && !tradePartnerPeer.trim().isEmpty()) return tradePartnerPeer.trim();
        return fleetPeerId == null ? "" : fleetPeerId.trim();
    }

    /** Resolves the specific peer's display name for this dialog's clicked target (partner fleet, enemy fleet, or station). */
    private String peerDisplayName() {
        try {
            if (dialog != null && dialog.getInteractionTarget() instanceof CampaignFleetAPI) {
                CampaignFleetAPI pf = (CampaignFleetAPI) dialog.getInteractionTarget();
                String pid = PartnerFleetController.peerIdOf(pf);
                if (pid != null && !pid.isEmpty()) return partnerName(pid);
            }
            String inviter = LiveCombatController.get().getInviterPeerId();
            if (inviter != null && !inviter.isEmpty()) return partnerName(inviter);
        } catch (RuntimeException ignored) {}
        return partnerName(null);
    }

    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        try {
            CampaignFleetAPI partner = (dialog.getInteractionTarget() instanceof CampaignFleetAPI
                    && isPartnerFleet(dialog.getInteractionTarget()))
                    ? (CampaignFleetAPI) dialog.getInteractionTarget()
                    : LiveCombatGame.partnerStandIn(Global.getSector());
            CampaignFleetAPI me = Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
            String visualName = peerDisplayName();
            if (autoOpenTrade) {
                PartnerTradeController trInit = PartnerTradeController.get();
                String invPeer = resolveIncomingTradePartnerPeer(trInit.getIncomingInviteFrom(), trInit.getTradePartnerPeerId(),
                        partner != null ? PartnerFleetController.peerIdOf(partner) : "");
                if (!invPeer.isEmpty()) visualName = partnerName(invPeer);
            }
            if (partner != null && me != null) dialog.getVisualPanel().showFleetInfo(visualName, partner, "You", me);
        } catch (RuntimeException e) {
            // the picture is optional
        }
        if (autoOpenTrade && dialog != null && dialog.getInteractionTarget() instanceof CampaignFleetAPI) {
            PartnerTradeController trAuto = PartnerTradeController.get();
            CampaignFleetAPI pf = (CampaignFleetAPI) dialog.getInteractionTarget();
            String tradePeerId = resolveIncomingTradePartnerPeer(trAuto.getIncomingInviteFrom(), trAuto.getTradePartnerPeerId(),
                    PartnerFleetController.peerIdOf(pf));
            String tradePartnerName = !tradePeerId.isEmpty() ? partnerName(tradePeerId) : peerDisplayName();
            if (!RiderTradeLockController.get().allowTradeStart(tradePartnerName)) {
                trAuto.declineTradeInvite(sender());
                dialog.dismiss();
                return;
            }
            trAuto.acceptTradeInvite();
            if (NativeTradeSession.open(dialog, pf, tradePeerId, tradePartnerName,
                    true, null, new Runnable() { public void run() { dialog.dismiss(); } })) {
                return;
            }
        }
        showMain();
    }

    private TextPanelAPI text() { return dialog.getTextPanel(); }
    private OptionPanelAPI options() { return dialog.getOptionPanel(); }

    private void showMain() {
        screen = Screen.MAIN;
        text().clear();
        options().clearOptions();
        String partner = peerDisplayName();
        text().addPara("Your partner's fleet: " + partner + ".");
        // Scope partner-specific offers to the clicked partner fleet. A direct click on an enemy fleet has no
        // partner peer ID; that path is routed only for the active co-op battle and keeps its Join Battle option.
        String targetPeerId = PartnerFleetController.peerIdOf(dialog.getInteractionTarget());
        if (targetPeerId == null) targetPeerId = "";
        PartnerTradeController trade = PartnerTradeController.get();
        if (trade.getPhase() == PartnerTradeController.Phase.OFFER_RECEIVED) {
            if (targetPeerId.isEmpty() || targetPeerId.equals(trade.getTradePartnerPeerId())) {
                String offerDesc = PartnerTradeController.describe(trade.getTheirBundle());
                text().addPara(partner + " has sent you a trade offer"
                        + (offerDesc.isEmpty() ? "" : ": " + offerDesc)
                        + ". Select Trade to review and respond in the cargo screen.", Misc.getHighlightColor());
            }
        } else if (trade.getPhase() == PartnerTradeController.Phase.OFFER_SENT) {
            text().addPara("Your trade offer is waiting for " + partner + " to answer.", Misc.getHighlightColor());
        } else if (trade.isBusy()) {
            text().addPara("Your trade with " + partner + " is being completed.", Misc.getHighlightColor());
        } else if (!trade.getLastResult().isEmpty()) {
            text().addPara(trade.getLastResult(), resultColor(trade.getLastResult()));
        }
        LiveCombatController liveTop = LiveCombatController.get();
        if (liveTop.getPhase() == LiveCombatController.Phase.CAN_JOIN
                && (targetPeerId.isEmpty() || MultiplayerCampaignPlugin.isActiveCoopPeer(liveTop, targetPeerId))) {
            text().addPara(partner + " is fighting " + (liveTop.getEnemyName().isEmpty() ? "a fleet" : liveTop.getEnemyName())
                    + ". You can join the battle as an ally.", Misc.getHighlightColor());
            options().addOption("Join Battle", OPT_JOIN_BATTLE, "Join your partner's battle and fight alongside them.");
        }
        PartnerTradeController invCheck = PartnerTradeController.get();
        if (invCheck.hasIncomingInvite()) {
            text().addPara(invCheck.getIncomingInviteName() + " wants to trade with you.", Misc.getHighlightColor());
            options().addOption(OPEN_TRADE, OPT_OPEN_TRADE_INVITE, "Open the trade screen and choose items to offer.");
            options().addOption(DECLINE_TRADE_INVITE, OPT_DECLINE_TRADE_INVITE, "Decline the trade request.");
        }
        options().addOption(HAIL, OPT_HAIL, "Close this menu and open the Multiplayer chat bar.");
        options().addOption(TRADE, OPT_TRADE, "Give and receive credits, cargo and ships with your partner.");
        LiveCombatController live = LiveCombatController.get();
        if (live.getPhase() == LiveCombatController.Phase.CAN_JOIN) {
            // shown at the top
        } else if (live.getPhase() == LiveCombatController.Phase.PVP_RECEIVED
                && (targetPeerId.isEmpty() || targetPeerId.equals(live.getPvpOpponentPeerId()))) {
            text().addPara(partner + " challenges you to a battle between your fleets.", Misc.getHighlightColor());
            boolean sim = live.isSimulatedPvp();
            options().addOption(sim ? "Accept Simulated PvP Battle" : "Accept Real PvP Battle", OPT_PVP_ACCEPT,
                    sim ? "Fight your partner's fleet in a live simulation (all ships and CR restored afterward)."
                        : "Fight your partner's fleet for real (damage and losses are permanent).");
            options().addOption(PVP_DECLINE, OPT_PVP_DECLINE, "Politely decline the challenge.");
        } else if (live.getPhase() == LiveCombatController.Phase.PVP_SENT) {
            text().addPara("Your challenge is waiting for " + partner + " to answer.", Misc.getHighlightColor());
            options().addOption("Cancel Challenge", OPT_PVP_DECLINE);
        } else if (live.getPhase() == LiveCombatController.Phase.IDLE) {
            options().addOption(PVP, OPT_PVP, "Challenge your partner to a battle between your fleets. They must accept first.");
        }
        options().addOption(LEAVE, OPT_LEAVE);
        dialog.setOptionOnEscape(LEAVE, OPT_LEAVE);
        shownTradeKey = tradeKey();
    }

    private static String tradeKey() {
        PartnerTradeController t = PartnerTradeController.get();
        LiveCombatController live = LiveCombatController.get();
        return t.getPhase() + ":" + t.getTradeId() + ":" + t.getLastResult() + ":" + live.getPhase() + ":" + live.getBattleId();
    }

    private boolean answering() {
        return PartnerTradeController.get().getPhase() == PartnerTradeController.Phase.OFFER_RECEIVED;
    }

    private void showTrade() {
        screen = Screen.TRADE;
        text().clear();
        options().clearOptions();
        PartnerTradeController t = PartnerTradeController.get();
        String partner = peerDisplayName();
        switch (t.getPhase()) {
            case IDLE: {
                if (!t.getLastResult().isEmpty()) text().addPara(t.getLastResult(), resultColor(t.getLastResult()));
                text().addPara("Trade with " + partner + ".");
                text().addPara("Choose what you want to give. Your partner can give something back when they answer.");
                describeChosen();
                addChoiceOptions();
                options().addOption("Confirm Trade", OPT_SEND);
                options().addOption("Edit Offer", OPT_EDIT_NATIVE_OFFER);
                options().addOption("Back", OPT_BACK);
                break;
            }
            case OFFER_SENT: {
                text().addPara("Your trade offer to " + partner + ": " + orNothing(PartnerTradeController.describe(t.getMyBundle())) + ".");
                text().addPara("Waiting for " + partner + " to answer.");
                options().addOption("Cancel trade offer", OPT_CANCEL);
                options().addOption("Back", OPT_BACK);
                break;
            }
            case OFFER_RECEIVED: {
                text().addPara(partner + " offers you: " + orNothing(PartnerTradeController.describe(t.getTheirBundle())) + ".");
                text().addPara("You can give something back if you like, then accept or decline.");
                describeChosen();
                addChoiceOptions();
                options().addOption("Confirm Trade", OPT_ACCEPT);
                options().addOption("Edit Offer", OPT_EDIT_NATIVE_OFFER);
                options().addOption("Cancel Trade", OPT_DECLINE);
                options().addOption("Back", OPT_BACK);
                break;
            }
            default: {
                text().addPara("Your trade with " + partner + " is being completed.");
                options().addOption("Back", OPT_BACK);
            }
        }
        dialog.setOptionOnEscape("Back", OPT_BACK);
        shownTradeKey = tradeKey();
    }

    static java.awt.Color resultColor(String result) {
        return result != null && result.startsWith("Trade complete") ? Misc.getPositiveHighlightColor()
                : Misc.getNegativeHighlightColor();
    }

    private static String orNothing(String s) { return s == null || s.isEmpty() ? "nothing" : s; }

    private void describeChosen() {
        Bundle b = currentChoice();
        text().addPara((answering() ? "You give back: " : "You give: ") + orNothing(PartnerTradeController.describe(b)) + ".",
                Misc.getHighlightColor());
    }

    private void addChoiceOptions() {
        options().addOption("Choose credits to give...", OPT_CREDITS);
        options().addOption("Choose cargo to give...", OPT_CARGO);
        options().addOption("Choose ships to give...", OPT_SHIPS);
        if (!currentChoice().isEmpty()) options().addOption("Clear what you give", OPT_CLEAR);
    }

    private Bundle currentChoice() {
        Bundle b = new Bundle();
        for (Entry e : chosen.entries) if (e.kind != 's') b.entries.add(e);
        for (FleetMemberAPI m : chosenShips) b.entries.add(PlayerGoods.shipEntry(m));
        return b;
    }

    private void showCredits() {
        screen = Screen.CREDITS;
        text().clear();
        options().clearOptions();
        long have = 0;
        try { have = (long) Global.getSector().getPlayerFleet().getCargo().getCredits().get(); } catch (RuntimeException e) { have = 0; }
        text().addPara("How many credits do you want to give? You have " + String.format(java.util.Locale.US, "%,d", have) + " credits.");
        for (long c : CREDIT_CHOICES) {
            String label = c == 0 ? "No credits" : String.format(java.util.Locale.US, "%,d", c) + " credits";
            options().addOption(label, CREDIT_PREFIX + c);
            if (c > have) options().setEnabled(CREDIT_PREFIX + c, false);
        }
        if (have > 0) options().addOption("All your credits (" + String.format(java.util.Locale.US, "%,d", have) + ")", CREDIT_PREFIX + have);
        dialog.setOptionOnEscape("No credits", CREDIT_PREFIX + chosenCredits());
    }

    private long chosenCredits() { return chosen.credits(); }

    private void setCredits(long c) {
        for (int i = chosen.entries.size() - 1; i >= 0; i--) if (chosen.entries.get(i).kind == 'c') chosen.entries.remove(i);
        if (c > 0) chosen.entries.add(Entry.credits(c));
    }

    private void showShips() {
        screen = Screen.SHIPS;
        text().clear();
        options().clearOptions();
        List<FleetMemberAPI> all = PlayerGoods.ships();
        text().addPara("Choose the ships you want to give. You always keep at least one ship.");
        List<String> names = new ArrayList<String>();
        List<String> hulls = new ArrayList<String>();
        for (FleetMemberAPI m : all) {
            names.add(m.getShipName());
            hulls.add(hullName(m));
        }
        List<String> labels = PlayerGoods.shipLabels(names, hulls);
        int i = 0;
        for (FleetMemberAPI m : all) {
            String label = labels.get(i) + (chosenShips.contains(m) ? "  -  giving" : "");
            options().addOption(label, SHIP_PREFIX + i);
            if (chosenShips.contains(m)) options().setEnabled(SHIP_PREFIX + i, true);
            i++;
        }
        options().addOption("Done choosing ships", OPT_BACK);
        dialog.setOptionOnEscape("Done choosing ships", OPT_BACK);
    }

    private static String hullName(FleetMemberAPI m) {
        try { return m.getHullSpec().getHullName(); } catch (RuntimeException e) { return m.getHullId(); }
    }

    /** Pure: limits a picked amount to what the player owns (never below zero). */
    public static float capCount(float picked, float owned) {
        if (picked <= 0f || owned <= 0f) return 0f;
        return Math.min(picked, owned);
    }

    private void openCargoPicker() {
        try {
            // Only what the player actually has: the cargo picker never offers more than that.
            CargoAPI mine = Global.getSector().getPlayerFleet().getCargo().createCopy();
            dialog.showCargoPickerDialog("Choose cargo to give", "Give", "Cancel", false, 310f, mine,
                    new CargoPickerListener() {
                        public void pickedCargo(CargoAPI cargo) {
                            for (int i = chosen.entries.size() - 1; i >= 0; i--) {
                                if (chosen.entries.get(i).kind == 'i') chosen.entries.remove(i);
                            }
                            boolean capped = false;
                            if (cargo != null) {
                                CargoAPI have = null;
                                try { have = Global.getSector().getPlayerFleet().getCargo(); } catch (RuntimeException e) { have = null; }
                                for (CargoStackAPI s : cargo.getStacksCopy()) {
                                    if (s == null || s.isNull() || s.getSize() <= 0) continue;
                                    String type;
                                    String id;
                                    String data = "";
                                    Object key;
                                    if (s.getType() == CargoAPI.CargoItemType.SPECIAL) {
                                        com.fs.starfarer.api.campaign.SpecialItemData d = s.getSpecialDataIfSpecial();
                                        if (d == null) continue;
                                        type = "SPECIAL";
                                        id = d.getId();
                                        data = d.getData() == null ? "" : d.getData();
                                        key = d;
                                    } else if (s.getData() instanceof String) {
                                        type = s.getType().name();
                                        id = (String) s.getData();
                                        key = id;
                                    } else {
                                        continue;
                                    }
                                    float count = s.getSize();
                                    // Never give more than the player has.
                                    if (have != null) {
                                        try {
                                            float owned = have.getQuantity(s.getType(), key);
                                            float cappedCount = capCount(count, owned);
                                            if (cappedCount < count) capped = true;
                                            count = cappedCount;
                                        } catch (RuntimeException e) { /* keep the picked amount */ }
                                    }
                                    if (count <= 0f) continue;
                                    chosen.entries.add(Entry.item(type, id, data, count));
                                }
                            }
                            showTrade();
                            if (capped) {
                                text().addPara("You cannot give more than you have, so the amount was lowered.",
                                        Misc.getNegativeHighlightColor());
                            }
                            showTrade();
                        }
                        public void cancelledCargoSelection() { showTrade(); }
                        public void recreateTextPanel(com.fs.starfarer.api.ui.TooltipMakerAPI panel, CargoAPI cargo,
                                                      CargoStackAPI picked, boolean pickedUp, CargoAPI pickedCargo) {
                            if (panel != null) panel.addPara("Pick the cargo you want to give to your partner.", 0f);
                        }
                    });
        } catch (RuntimeException e) {
            text().addPara("Could not open the cargo list.", Misc.getNegativeHighlightColor());
        }
    }

    public void optionSelected(String optionText, Object optionData) {
        if (dialog == null || optionData == null) return;
        String id = String.valueOf(optionData);
        PartnerTradeController t = PartnerTradeController.get();
        long now = System.currentTimeMillis();
        if (OPT_LEAVE.equals(id)) {
            dialog.dismiss();
        } else if (OPT_HAIL.equals(id)) {
            chatRequested = true;
            dialog.dismiss();
        } else if (OPT_JOIN_BATTLE.equals(id)) {
            String battleLoc = LiveCombatController.get().getLocationId();
            String myLoc = "";
            try { myLoc = LocalFleetState.locationId(Global.getSector().getPlayerFleet().getContainingLocation()); } catch (RuntimeException ignored) {}
            if (battleLoc != null && !battleLoc.isEmpty() && !battleLoc.equals(myLoc)) {
                String locName = battleLoc;
                try {
                    com.fs.starfarer.api.campaign.LocationAPI loc = PartnerFleetController.resolveLocation(Global.getSector(), battleLoc);
                    if (loc != null) locName = loc.isHyperspace() ? "Hyperspace" : loc.getName();
                } catch (RuntimeException ignored) {}
                text().addPara(peerDisplayName() + " is fighting in " + locName
                        + ". Travel to " + locName + " first to join the battle.", Misc.getHighlightColor());
            } else {
                LiveCombatController.get().requestJoin(LiveCombatGame.sender(), System.currentTimeMillis());
                dialog.dismiss();
            }
        } else if (OPT_PVP.equals(id)) {
            showPvpConfirm();
        } else if (OPT_PVP_CONFIRM.equals(id) || OPT_PVP_CONFIRM_SIM.equals(id)) {
            boolean simulated = OPT_PVP_CONFIRM_SIM.equals(id);
            if (!simulated && !checkRealPvpRangeOrApproach()) {
                return;
            }
            String loc = "";
            try { loc = LocalFleetState.locationId(Global.getSector().getPlayerFleet().getContainingLocation()); } catch (RuntimeException e) { loc = ""; }
            LiveCombatGame.freezeLocalFleetBriefly();
            try {
                CampaignFleetAPI clicked = dialog != null && dialog.getInteractionTarget() instanceof CampaignFleetAPI
                        ? (CampaignFleetAPI) dialog.getInteractionTarget() : null;
                LiveCombatController.get().setPvpTargetPeerId(PartnerFleetController.peerIdOf(clicked));
            } catch (RuntimeException ignored) {}
            LiveCombatController.get().challengePvp(loc, simulated, MultiplayerSession.get().isLinked(), LiveCombatGame.sender(), System.currentTimeMillis());
            LiveCombatGame.sendLocalRosterNow(MultiplayerSession.get(), LiveCombatController.get());
            dialog.dismiss();
        } else if (OPT_PVP_ACCEPT.equals(id)) {
            LiveCombatGame.freezeLocalFleetBriefly();
            LiveCombatController.get().acceptPvp(LiveCombatGame.sender(), System.currentTimeMillis());
            LiveCombatGame.sendLocalRosterNow(MultiplayerSession.get(), LiveCombatController.get());
            dialog.dismiss();
        } else if (OPT_PVP_DECLINE.equals(id)) {
            LiveCombatController.get().declinePvp(LiveCombatGame.sender());
            showMain();
        } else if (OPT_PVP_BACK.equals(id)) {
            showMain();
        } else if (OPT_DECLINE_TRADE_INVITE.equals(id)) {
            PartnerTradeController.get().declineTradeInvite(sender());
            showMain();
        } else if (OPT_TRADE.equals(id) || OPT_OPEN_TRADE_INVITE.equals(id) || OPT_EDIT_NATIVE_OFFER.equals(id)) {
            PartnerTradeController tr = PartnerTradeController.get();
            if (OPT_TRADE.equals(id) && tr.getPhase() == PartnerTradeController.Phase.IDLE && isTargetPartnerBusy()) {
                text().addPara(peerDisplayName() + " is currently busy (in combat, docked, or in a menu). Try again once they are back in open flight.",
                        Misc.getHighlightColor());
                return;
            }
            if (!RiderTradeLockController.get().allowTradeStart(peerDisplayName())) {
                if (OPT_OPEN_TRADE_INVITE.equals(id)) tr.declineTradeInvite(sender());
                showMain();
                return;
            }
            if (OPT_OPEN_TRADE_INVITE.equals(id)) {
                tr.acceptTradeInvite();
            } else if (OPT_TRADE.equals(id) && tr.getPhase() == PartnerTradeController.Phase.IDLE) {
                String targetPeer = null;
                try {
                    if (dialog != null && dialog.getInteractionTarget() instanceof CampaignFleetAPI) {
                        targetPeer = PartnerFleetController.peerIdOf((CampaignFleetAPI) dialog.getInteractionTarget());
                    }
                } catch (RuntimeException ignored) {}
                tr.sendTradeInvite(MultiplayerSession.get().getLocalPeerId(), MultiplayerSession.localPlayerDisplayName(),
                        targetPeer, sender(), System.currentTimeMillis());
            }
            if (dialog != null && dialog.getInteractionTarget() instanceof com.fs.starfarer.api.campaign.CampaignFleetAPI
                    && (tr.getPhase() == PartnerTradeController.Phase.IDLE
                        || tr.getPhase() == PartnerTradeController.Phase.OFFER_RECEIVED)) {
                com.fs.starfarer.api.campaign.CampaignFleetAPI pf =
                        (com.fs.starfarer.api.campaign.CampaignFleetAPI) dialog.getInteractionTarget();
                String peerId = OPT_OPEN_TRADE_INVITE.equals(id)
                        ? resolveIncomingTradePartnerPeer(tr.getIncomingInviteFrom(), tr.getTradePartnerPeerId(), PartnerFleetController.peerIdOf(pf))
                        : PartnerFleetController.peerIdOf(pf);
                String tradeName = (peerId != null && !peerId.isEmpty()) ? partnerName(peerId) : peerDisplayName();
                boolean answering = tr.getPhase() == PartnerTradeController.Phase.OFFER_RECEIVED;
                if (NativeTradeSession.open(dialog, pf, peerId, tradeName,
                        answering, answering ? tr.getTheirBundle() : null, new Runnable() {
                            public void run() {
                                NativeTradeSession.takeLastStagedOffer();
                                chosen = new Bundle();
                                chosenShips.clear();
                                if (dialog != null) dialog.dismiss();
                            }
                        })) {
                    return;
                }
            }
            showTrade();
        } else if (OPT_BACK.equals(id)) {
            if (screen == Screen.SHIPS || screen == Screen.CREDITS) showTrade();
            else showMain();
        } else if (OPT_CREDITS.equals(id)) {
            showCredits();
        } else if (id.startsWith(CREDIT_PREFIX)) {
            try { setCredits(Long.parseLong(id.substring(CREDIT_PREFIX.length()))); } catch (NumberFormatException e) { /* ignore */ }
            showTrade();
        } else if (OPT_CARGO.equals(id)) {
            openCargoPicker();
        } else if (OPT_SHIPS.equals(id)) {
            showShips();
        } else if (id.startsWith(SHIP_PREFIX)) {
            try {
                int i = Integer.parseInt(id.substring(SHIP_PREFIX.length()));
                List<FleetMemberAPI> all = PlayerGoods.ships();
                if (i >= 0 && i < all.size()) {
                    FleetMemberAPI m = all.get(i);
                    if (chosenShips.contains(m)) chosenShips.remove(m);
                    else if (all.size() - chosenShips.size() > 1) chosenShips.add(m);
                    else text().addPara("You need to keep at least one ship.", Misc.getNegativeHighlightColor());
                }
            } catch (NumberFormatException e) { /* ignore */ }
            showShips();
        } else if (OPT_CLEAR.equals(id)) {
            chosen = new Bundle();
            chosenShips.clear();
            showTrade();
        } else if (OPT_SEND.equals(id)) {
            Bundle b = currentChoice();
            if (!MultiplayerSession.get().isLinked()) {
                text().addPara("Your partner is not connected.", Misc.getNegativeHighlightColor());
            } else if (!PlayerGoods.INSTANCE.has(b)) {
                text().addPara("You no longer have everything you chose.", Misc.getNegativeHighlightColor());
            } else if (t.startOffer(b, PlayerGoods.INSTANCE, sender(), now)) {
                chosen = new Bundle();
                chosenShips.clear();
                showTrade();
            } else {
                text().addPara("A trade is already going on.", Misc.getNegativeHighlightColor());
            }
        } else if (OPT_ACCEPT.equals(id)) {
            Bundle b = currentChoice();
            if (!PlayerGoods.INSTANCE.has(b)) {
                text().addPara("You no longer have everything you chose.", Misc.getNegativeHighlightColor());
            } else if (t.acceptOffer(b, PlayerGoods.INSTANCE, sender(), now)) {
                chosen = new Bundle();
                chosenShips.clear();
                showTrade();
            }
        } else if (OPT_DECLINE.equals(id) || OPT_CANCEL.equals(id)) {
            t.declineOrCancel(sender());
            showTrade();
        }
    }

    static PartnerTradeController.Sender sender() {
        return new PartnerTradeController.Sender() {
            public void send(com.makethefuture.multiplayer.net.MultiplayerMessage m) { MultiplayerSession.get().send(m); }
        };
    }

    private void follow() {
        try {
            SectorEntityToken target = dialog.getInteractionTarget();
            CampaignFleetAPI partner = target instanceof CampaignFleetAPI ? (CampaignFleetAPI) target : null;
            if (partner == null) return;
            FollowPartnerController.get().startFollowing(partner);
        } catch (RuntimeException e) {
            // ignore
        }
    }

    private void showPvpConfirm() {
        text().clear();
        options().clearOptions();
        text().addPara("Choose a PvP battle mode to challenge " + peerDisplayName() + " (the battle starts only if they accept):");
        text().addPara("Real Battle: Standard combat with permanent ship, crew, and combat readiness outcomes.");
        text().addPara("Simulated Battle: Fight live with your real fleets; all ships, hull damage, crew, and combat readiness are restored afterward with zero lasting losses.");
        options().addOption("Challenge: Real PvP Battle", OPT_PVP_CONFIRM,
                "Fight for real with permanent ship, crew, and CR outcomes.");
        options().addOption("Challenge: Simulated PvP Battle", OPT_PVP_CONFIRM_SIM,
                "Fight live with your real fleets; everything is fully restored afterward.");
        options().addOption("Back", OPT_PVP_BACK);
        dialog.setOptionOnEscape("Back", OPT_PVP_BACK);
    }

    public void optionMousedOver(String optionText, Object optionData) {}

    public void advance(float amount) {
        if (dialog == null) return;
        // Refresh the trade screen if the partner answered while it is open.
        if ((screen == Screen.TRADE || screen == Screen.MAIN) && !tradeKey().equals(shownTradeKey)) {
            if (screen == Screen.TRADE) showTrade();
            else showMain();
        }
    }

    private boolean isTargetPartnerBusy() {
        try {
            MultiplayerSession s = MultiplayerSession.get();
            List<MultiplayerSession.RemotePeer> peers = s.getRemotePeers();
            String targetPeer = null;
            try {
                if (dialog != null && dialog.getInteractionTarget() instanceof CampaignFleetAPI) {
                    targetPeer = PartnerFleetController.peerIdOf((CampaignFleetAPI) dialog.getInteractionTarget());
                }
            } catch (RuntimeException ignored) {}
            MultiplayerSession.RemotePeer rp = null;
            for (MultiplayerSession.RemotePeer cand : peers) {
                if (cand == null) continue;
                if (targetPeer != null && !targetPeer.isEmpty()) {
                    if (targetPeer.equals(cand.id)) { rp = cand; break; }
                } else if (peers.size() == 1) {
                    rp = cand;
                }
            }
            if (rp != null) {
                if (LocalFleetState.IN_COMBAT.equalsIgnoreCase(rp.status)
                        || LocalFleetState.IN_DIALOG.equalsIgnoreCase(rp.status)
                        || LocalFleetState.IN_MENU.equalsIgnoreCase(rp.status)
                        || LocalFleetState.REFITTING.equalsIgnoreCase(rp.status)) {
                    return true;
                }
                if (rp.lastState != null && rp.lastState.getBool("busy", false)) return true;
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    public void backFromEngagement(EngagementResultAPI battleResult) {
        if (dialog != null) dialog.dismiss();
    }

    public Object getContext() { return null; }
    public Map<String, MemoryAPI> getMemoryMap() { return null; }


    /** 0.9.0: Ensures Real PvP engagements start within clean contact range; lays in course if too far. */
    private boolean checkRealPvpRangeOrApproach() {
        try {
            com.fs.starfarer.api.campaign.SectorAPI sector = Global.getSector();
            com.fs.starfarer.api.campaign.CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            com.fs.starfarer.api.campaign.SectorEntityToken target = dialog == null ? null : dialog.getInteractionTarget();
            if (me == null || target == null) return true;
            boolean sameLoc = me.getContainingLocation() != null && me.getContainingLocation() == target.getContainingLocation();
            float dist = sameLoc ? Misc.getDistance(me.getLocation(), target.getLocation()) : Float.MAX_VALUE;
            if (isWithinRealPvpRange(sameLoc, dist, false)) return true;
            String distText = sameLoc ? (Math.round(dist) + " su away") : "in another location";
            text().addPara(peerDisplayName() + " is too far away for a Real PvP engagement (" + distText
                    + " — close within " + Math.round(REAL_PVP_MAX_RANGE) + " su first). Course laid in to approach.",
                    Misc.getHighlightColor());
            if (sector.getCampaignUI() != null) {
                sector.layInCourseFor(target);
            }
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }
}
