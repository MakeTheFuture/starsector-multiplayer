package com.makethefuture.multiplayer;

import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.CoreUIAPI;
import com.fs.starfarer.api.campaign.SubmarketPlugin;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin;

/**
 * 0.7.2: Free-transfer submarket used inside Starsector's native Cargo / Fleet Market UI
 * for player-to-player trading. Never participates in the sector economy and charges zero tariff.
 */
public final class PlayerTradeSubmarketPlugin extends StoragePlugin {
    public static final String SUBMARKET_ID = "mp_player_trade";
    public static final String CASH_COMMODITY_ID = "mp_trade_cash";

    /** 0.10.1: partner name shown on the partner's side of the Trade screen while a trade is open. */
    private static String activePartnerName = null;

    public static void setActivePartnerName(String name) { activePartnerName = name; }
    public static String getActivePartnerName() { return activePartnerName; }

    @Override
    public String getName() {
        // Vanilla uses the plugin name when it is non-null, otherwise the submarkets.csv name.
        // 0.10.1: vanilla submarket tabs are fixed width and use two short lines ("Open\nMarket").
        // "<Partner>'s Trade Offer" overflowed the tab, so the tab uses a two-line label; the full
        // partner name stays in the left panel summary and the market header.
        return "Trade\nOffer";
    }

    @Override
    public void init(SubmarketAPI submarket) {
        super.init(submarket);
        setPlayerPaidToUnlock(true);
    }

    @Override
    public void updateCargoPrePlayerInteraction() {
        // Keep the staged trade cargo & ships intact; never generate economy stock.
    }

    @Override public boolean isFreeTransfer() { return true; }
    @Override public float getTariff() { return 0f; }
    @Override public boolean isParticipatesInEconomy() { return false; }
    @Override public boolean showInCargoScreen() { return true; }
    @Override public boolean showInFleetScreen() { return true; }
    @Override public boolean isEnabled(CoreUIAPI ui) { return true; }
    @Override public boolean isPlayerPaidToUnlock() { return true; }

    @Override
    public SubmarketPlugin.OnClickAction getOnClickAction(CoreUIAPI ui) {
        return SubmarketPlugin.OnClickAction.OPEN_SUBMARKET;
    }

    @Override public boolean isIllegalOnSubmarket(CargoStackAPI stack, TransferAction action) { return false; }
    @Override public boolean isIllegalOnSubmarket(String commodityId, TransferAction action) { return false; }
    @Override public boolean isIllegalOnSubmarket(FleetMemberAPI member, TransferAction action) { return false; }

    @Override public String getBuyVerb() { return "Take"; }
    @Override public String getSellVerb() { return "Offer"; }
    @Override public String getTariffTextOverride() { return "Player Trade"; }
    @Override public String getTariffValueOverride() { return ""; }
    @Override public String getTotalTextOverride() {
        String s = currentShipTransactionSummary();
        return s.isEmpty() ? "" : "Ships";
    }
    @Override public String getTotalValueOverride() {
        return currentShipTransactionSummary();
    }

    private static String currentShipTransactionSummary() {
        try {
            PartnerTradeController tr = PartnerTradeController.get();
            return formatShipTransactionSummary(tr.getLiveMyOffer(), tr.getLivePartnerOffer());
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    /** Pure: compact summary of staged ships for Starsector's native Current Transaction widget. */
    public static String formatShipTransactionSummary(com.makethefuture.multiplayer.net.TradeProtocol.Bundle myOffer,
                                                      com.makethefuture.multiplayer.net.TradeProtocol.Bundle partnerOffer) {
        int give = 0, take = 0;
        String firstGive = "", firstTake = "";
        if (myOffer != null) {
            for (com.makethefuture.multiplayer.net.TradeProtocol.Entry e : myOffer.entries) {
                if (e != null && e.kind == 's' && e.count > 0) {
                    give++;
                    if (firstGive.isEmpty()) firstGive = (e.data != null && !e.data.isEmpty()) ? e.data : e.id;
                }
            }
        }
        if (partnerOffer != null) {
            for (com.makethefuture.multiplayer.net.TradeProtocol.Entry e : partnerOffer.entries) {
                if (e != null && e.kind == 's' && e.count > 0) {
                    take++;
                    if (firstTake.isEmpty()) firstTake = (e.data != null && !e.data.isEmpty()) ? e.data : e.id;
                }
            }
        }
        if (give == 0 && take == 0) return "";
        StringBuilder sb = new StringBuilder();
        if (give > 0) {
            sb.append("Offer ").append(give == 1 && !firstGive.isEmpty() ? firstGive : (give + " ships"));
        }
        if (take > 0) {
            if (sb.length() > 0) sb.append(", ");
            sb.append("Take ").append(take == 1 && !firstTake.isEmpty() ? firstTake : (take + " ships"));
        }
        return sb.toString();
    }

    @Override
    public void reportPlayerMarketTransaction(com.fs.starfarer.api.campaign.PlayerMarketTransaction transaction) {
        super.reportPlayerMarketTransaction(transaction);
        NativeTradeSession.onNativeConfirmClicked();
    }

    public static boolean isCashCommodity(String commodityId) {
        return CASH_COMMODITY_ID.equals(commodityId);
    }
}
