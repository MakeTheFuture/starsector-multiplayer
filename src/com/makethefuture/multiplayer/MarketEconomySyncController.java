package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.CargoDelta;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.ColonyDiffTracker;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.ColonyIndustry;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.ColonySnapshot;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.MarketTxEvent;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.ShipDelta;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.TxDedupGuard;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.VaultEvent;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoAPI.CargoItemType;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.PlayerMarketTransaction;
import com.fs.starfarer.api.campaign.PlayerMarketTransaction.ShipSaleInfo;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.econ.EconomyAPI;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.econ.MonthlyReport;
import com.fs.starfarer.api.campaign.listeners.ColonyInteractionListener;
import com.fs.starfarer.api.campaign.listeners.EconomyTickListener;
import com.fs.starfarer.api.impl.campaign.econ.RecentUnrest;
import com.fs.starfarer.api.impl.campaign.econ.ShippingDisruption;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.intel.bases.LuddicPathCellsIntel;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel;
import com.fs.starfarer.api.impl.campaign.shared.SharedData;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;

/**
 * 0.8.0: Live Market Economy & Colony Sync Controller.
 *
 * Implements Starsector's ColonyInteractionListener (registered transiently, never written to saves):
 *  - On reportPlayerMarketTransaction: immediately extracts bought/sold cargo stacks (commodities,
 *    weapons, fighter wings, special items) and bought/sold ships, and broadcasts MKT_TX.
 *  - On reportPlayerClosedMarket: immediately diffs that market and broadcasts MKT_COLONY.
 *  - Periodically diffs all non-hidden markets (and handles colony founding/decivilization/disruption)
 *    with echo suppression and authority/last-writer-wins conflict resolution.
 */
public final class MarketEconomySyncController implements ColonyInteractionListener, EconomyTickListener,
        com.fs.starfarer.api.campaign.listeners.SubmarketUpdateListener {
    private static final Logger log = Global.getLogger(MarketEconomySyncController.class);
    private static final MarketEconomySyncController INSTANCE = new MarketEconomySyncController();

    public static final String STAT_MOD_ID = "coop_mkt_econ_sync";
    private static final float COLONY_POLL_S = 2.0f;
    private static final int COLONY_CHUNK_SIZE = 32;

    public static MarketEconomySyncController get() { return INSTANCE; }

    private final TxDedupGuard txDedup = new TxDedupGuard();
    private MarketStockSync stock = new MarketStockSync();
    private final ColonyDiffTracker colonyTracker = new ColonyDiffTracker();
    private final Set<String> modifiedMarkets = new LinkedHashSet<String>();
    /** 0.9.0: Previously active in-economy markets (marketId -> planetEntityId) to detect decivilization. */
    private final Map<String, String> knownActiveMarkets = new LinkedHashMap<String, String>();
    private boolean wasLinked = false;
    private boolean saving = false;
    private boolean applyingRemote = false;
    private long seq = 0L;
    private float colonyTimer = 0f;

    private MarketEconomySyncController() {}

    public void onLoad(SectorAPI sector) {
        resetAll();
        if (sector != null && sector.getListenerManager() != null) {
            sector.getListenerManager().removeListenerOfClass(MarketEconomySyncController.class);
            sector.getListenerManager().addListener(this, true);
        }
    }

    public void resetAll() {
        clearStatMods();
        txDedup.clear();
        stock.reset();
        colonyTracker.reset();
        wasLinked = false;
        saving = false;
        applyingRemote = false;
        colonyTimer = 0f;
    }

    public void beforeSave() {
        saving = true;
        clearStatMods();
    }

    public void afterSave() {
        saving = false;
    }

    public void triggerSnapshotForNewPeer() {
        wasLinked = false;
    }

    private void clearStatMods() {
        if (modifiedMarkets.isEmpty()) return;
        try {
            SectorAPI sector = Global.getSector();
            EconomyAPI econ = sector == null ? null : sector.getEconomy();
            if (econ != null) {
                for (String mid : modifiedMarkets) {
                    MarketAPI m = econ.getMarket(mid);
                    if (m != null) {
                        if (m.getStability() != null) m.getStability().unmodify(STAT_MOD_ID);
                        if (m.getHazard() != null) m.getHazard().unmodify(STAT_MOD_ID);
                    }
                }
            }
        } catch (RuntimeException ignored) {
        }
        modifiedMarkets.clear();
    }

    // ------------------------------------------------------------------ EconomyTickListener (Shared Colony Income/Upkeep Split)

    @Override
    public void reportEconomyTick(int iterIndex) {
        // Monthly colony split is finalized on month-end so each player gets an exact 1/N share.
    }

    @Override
    public void reportEconomyMonthEnd() {
        MultiplayerSession session = MultiplayerSession.get();
        if (saving || session == null || !session.isLinked()) return;
        if (session.isLocalSpectator()) return;
        // Ride-Along Riders share the Host's wallet and colonies; they never split colony income.
        if (RiderFleetController.get().isLocalRider()) return;
        int activeRemote = 0;
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && !rp.spectator
                    && !com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(rp.riderOf)) activeRemote++;
        }
        int playerCount = SessionAuthorityPolicy.countActiveEconomyPlayers(activeRemote);
        if (playerCount <= 1) return;
        try {
            MonthlyReport report = SharedData.getData() == null ? null : SharedData.getData().getCurrentReport();
            if (report == null) return;
            MonthlyReport.FDNode coloniesNode = report.getColoniesNode();
            if (coloniesNode == null) return;
            float income = coloniesNode.totalIncome;
            float upkeep = coloniesNode.totalUpkeep;
            if (income == 0f && upkeep == 0f && coloniesNode.getChildren() != null) {
                for (MonthlyReport.FDNode child : coloniesNode.getChildren().values()) {
                    if (child == null) continue;
                    income += (child.totalIncome != 0f ? child.totalIncome : child.income);
                    upkeep += (child.totalUpkeep != 0f ? child.totalUpkeep : child.upkeep);
                }
            }
            float net = income - upkeep;
            float adj = MarketEconomyProtocol.computeSharedColonySplitAdjustment(net, playerCount);
            if (Math.abs(adj) < 1f) return;
            MonthlyReport.FDNode shareNode = report.getNode(coloniesNode, "mp_colony_share");
            shareNode.name = "Multiplayer colony share (1/" + playerCount + ")";
            if (adj >= 0f) {
                shareNode.income = adj;
                shareNode.upkeep = 0f;
            } else {
                shareNode.income = 0f;
                shareNode.upkeep = -adj;
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying shared colony income split", e);
        }
    }

    // ------------------------------------------------------------------ ColonyInteractionListener

    @Override
    public void reportPlayerOpenedMarket(MarketAPI market) {
        // Stock is requested after vanilla has updated the submarket cargo.
    }

    @Override
    public void reportPlayerOpenedMarketAndCargoUpdated(MarketAPI market) {
        MultiplayerSession session = MultiplayerSession.get();
        if (saving || applyingRemote || market == null || session == null) return;
        if (!session.isLinked()) {
            if (session.isHostSide()) {
                try { stock.trackHostMarket(Global.getSector(), market); } catch (RuntimeException e) { log.warn("Multiplayer: error tracking unlinked host market stock", e); }
            }
            return;
        }
        try {
            stock.opened(Global.getSector(), session, market);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error syncing market stock on open", e);
        }
    }

    /** Vanilla calls this after updating each submarket for trade, fleet and refit screens. */
    @Override
    public void reportSubmarketCargoAndShipsUpdated(SubmarketAPI sub) {
        MultiplayerSession session = MultiplayerSession.get();
        if (saving || applyingRemote || sub == null || session == null) return;
        if (!session.isLinked()) {
            if (session.isHostSide() && sub.getMarket() != null) {
                try { stock.trackHostMarket(Global.getSector(), sub.getMarket()); } catch (RuntimeException e) { log.warn("Multiplayer: error tracking unlinked host submarket stock", e); }
            }
            return;
        }
        try {
            stock.submarketUpdated(Global.getSector(), session, sub);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error syncing submarket stock", e);
        }
    }

    void hostStockChanged(SectorAPI sector, MultiplayerSession session, String marketId, String submarketId) {
        if (!saving) stock.changed(sector, session, marketId, submarketId);
    }

    @Override
    public void reportPlayerClosedMarket(MarketAPI market) {
        if (saving || applyingRemote || market == null || market.isHidden()) return;
        MultiplayerSession session = MultiplayerSession.get();
        if (session == null || !session.isLinked()) return;
        if (!SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator())) return;
        try {
            ColonySnapshot snap = captureColony(market, localPeerId(session), MultiplayerSession.localPlayerDisplayName());
            if (snap == null) return;
            List<ColonySnapshot> one = new ArrayList<ColonySnapshot>(1);
            one.add(snap);
            List<ColonySnapshot> changed = colonyTracker.pollLocalChanges(one);
            if (!changed.isEmpty()) {
                sendColoniesChunked(session, changed);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error syncing market on close", e);
        }
    }

    @Override
    public void reportPlayerMarketTransaction(PlayerMarketTransaction tx) {
        if (saving || applyingRemote || tx == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        if (session == null || !session.isLinked()) return;
        if (!SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator())) {
            log.warn("Multiplayer [SECURITY]: suppressed local market transaction in read-only Spectator Mode");
            try {
                SectorAPI sec = Global.getSector();
                if (sec != null && sec.getCampaignUI() != null) {
                    sec.getCampaignUI().addMessage("Multiplayer: " + SessionAuthorityPolicy.spectatorReadOnlyNotice(),
                            com.fs.starfarer.api.util.Misc.getNegativeHighlightColor());
                }
            } catch (RuntimeException ex) { DiagnosticLog.warn(MarketEconomySyncController.class, "showing spectator trade notice; trade remains blocked", ex); }
            return;
        }
        try {
            // Ride-Along clients submit ALL confirmed market & storage transactions atomically
            // through the Host's AtomicMarketTradeArbitrator instead of broadcasting raw MKT_TX.
            if (!session.isHostSide() && RiderFleetController.get().isLocalRider()) {
                SharedFleetMirrorController.get().onRiderConfirmedMarketTransaction(Global.getSector(), session, tx);
                stock.riderTransactionConfirmed(Global.getSector(), tx);
                return;
            }
            MarketAPI market = tx.getMarket();
            SubmarketAPI sub = tx.getSubmarket();
            if (market == null || sub == null || market.isHidden()) return;
            String smid = sub.getSpecId();
            boolean sharedVault = MarketEconomyProtocol.isSharedVaultSubmarket(smid, market.isPlayerOwned());
            boolean privateOrFree = !sharedVault && (MarketEconomyProtocol.isPrivateSubmarket(smid)
                    || (sub.getPlugin() != null && sub.getPlugin().isFreeTransfer()));

            MarketTxEvent ev = new MarketTxEvent();
            ev.originPeerId = localPeerId(session);
            ev.seq = ++seq;
            ev.marketId = market.getId();
            ev.submarketId = smid;

            extractCargoDeltas(tx.getBought(), ev.boughtCargo);
            extractCargoDeltas(tx.getSold(), ev.soldCargo);
            extractShipDeltas(tx.getShipsBought(), ev.shipsBought);
            extractShipDeltas(tx.getShipsSold(), ev.shipsSold);

            if (privateOrFree) {
                // Own-Fleet peers keep personal NPC storage private, but Host's connected Riders
                // share the Host's fleet and station storage so they receive Rider-only storage sync.
                if (session.isHostSide() && !ev.isEmpty()) {
                    MultiplayerMessage msg = MarketEconomyProtocol.buildMarketTx(ev);
                    msg.put("riderStorage", "1");
                    if (sub.getPlugin() instanceof com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin
                            && ((com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin) sub.getPlugin()).isPlayerPaidToUnlock()) {
                        msg.put("storageUnlocked", "1");
                    }
                    for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                        if (rp != null && com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(rp.riderOf)) {
                            session.sendTo(rp.id, msg);
                        }
                    }
                }
                return;
            }

            if (!ev.isEmpty()) {
                if (MarketStockSync.isShared(Global.getSector(), market, sub)) {
                    stock.localTransaction(Global.getSector(), session, tx, ev);
                    return;
                }
                if (sharedVault) {
                    VaultEvent v = new VaultEvent();
                    v.tx.originPeerId = ev.originPeerId;
                    v.tx.seq = ev.seq;
                    v.tx.marketId = ev.marketId;
                    v.tx.submarketId = ev.submarketId;
                    v.tx.boughtCargo.addAll(ev.boughtCargo);
                    v.tx.soldCargo.addAll(ev.soldCargo);
                    v.tx.shipsBought.addAll(ev.shipsBought);
                    v.tx.shipsSold.addAll(ev.shipsSold);
                    v.playerName = MultiplayerSession.localPlayerDisplayName();
                    v.colonyName = market.getName() == null ? market.getId() : market.getName();
                    v.summary = buildVaultSummary(v.playerName, v.colonyName, ev);
                    session.sendMarketEconomy(MarketEconomyProtocol.buildVaultSync(v));
                    if (!v.summary.isEmpty()) session.addSystemChatLine(v.summary);
                } else {
                    session.sendMarketEconomy(MarketEconomyProtocol.buildMarketTx(ev));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error broadcasting market transaction", e);
        }
    }

    // ------------------------------------------------------------------ Campaign tick

    public void advance(float amount, MultiplayerSession session) {
        if (saving || session == null) return;
        SectorAPI sector = Global.getSector();
        if (sector == null) return;

        boolean linked = session.isLinked();
        if (!linked) {
            if (wasLinked) resetAll();
            return;
        }

        if (!wasLinked) {
            wasLinked = true;
            onLinkEstablished(sector, session);
        }

        List<MultiplayerMessage> incoming = session.drainMarketEconomyUpdates();
        Set<String> handledRequests = new LinkedHashSet<String>();
        for (MultiplayerMessage msg : incoming) {
            if (msg != null && com.makethefuture.multiplayer.net.MarketStockProtocol.REQUEST.equals(msg.type)) {
                String k = msg.get("peer", "") + "|" + msg.get("mid", "");
                if (!handledRequests.add(k)) continue;
            }
            handleIncoming(sector, session, msg);
        }
        stock.advance(amount, sector, session);

        if (!SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator())) {
            return;
        }

        float dt = amount > 0f ? amount : 0.016f;
        colonyTimer += dt;
        if (colonyTimer >= COLONY_POLL_S) {
            colonyTimer = 0f;
            pollColonies(sector, session);
        }
    }

    private void onLinkEstablished(SectorAPI sector, MultiplayerSession session) {
        txDedup.clear();
        colonyTracker.reset();
        List<ColonySnapshot> all = captureAllColonies(sector, session);
        colonyTracker.seed(all);
        if (session.isHostSide() && !all.isEmpty()) {
            sendColoniesChunked(session, all);
        }
        if (session.isHostSide()) stock.newPeer(sector, session);
    }

    private void pollColonies(SectorAPI sector, MultiplayerSession session) {
        try {
            List<ColonySnapshot> current = captureAllColonies(sector, session);
            List<ColonySnapshot> changed = colonyTracker.pollLocalChanges(current);
            if (!changed.isEmpty()) {
                sendColoniesChunked(session, changed);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling colony state", e);
        }
    }

    private void sendColoniesChunked(MultiplayerSession session, List<ColonySnapshot> list) {
        if (list == null || list.isEmpty()) return;
        String peerId = localPeerId(session);
        boolean isAuth = session.isHostSide();
        for (int i = 0; i < list.size(); i += COLONY_CHUNK_SIZE) {
            int end = Math.min(list.size(), i + COLONY_CHUNK_SIZE);
            List<ColonySnapshot> chunk = list.subList(i, end);
            session.sendMarketEconomy(MarketEconomyProtocol.buildColonySync(peerId, ++seq, isAuth, chunk));
        }
    }

    // ------------------------------------------------------------------ Incoming apply

    private void handleIncoming(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg) {
        if (msg == null || msg.type == null) return;
        if (session.isHostSide()) {
            String sender = msg.get("peer", "");
            if (sender.isEmpty()) sender = msg.get("origin", "");
            if (!sender.isEmpty() && session.isPeerSpectator(sender)) {
                log.warn("Multiplayer [SECURITY]: dropped market economy packet " + msg.type + " from Spectator peer=" + sender);
                return;
            }
        }
        String localId = localPeerId(session);
        applyingRemote = true;
        try {
            if (com.makethefuture.multiplayer.net.MarketStockProtocol.handles(msg.type)) {
                stock.handle(sector, session, msg);
            } else if (MarketEconomyProtocol.MKT_TX.equals(msg.type)) {
                if (MarketStockSync.isShared(sector, msg.get("mid"), msg.get("smid"))) {
                    if (session.isHostSide()) stock.hostTransaction(sector, session, msg);
                    else log.warn("Multiplayer [SECURITY]: ignored relayed market transaction; Host snapshots own shared stock");
                    return;
                }
                if (session.isHostSide()) {
                    stock.hostTransaction(sector, session, msg);
                    return;
                }
                MarketTxEvent ev = MarketEconomyProtocol.parseMarketTx(msg);
                boolean riderStorage = RiderFleetController.get().isLocalRider() && msg.getInt("riderStorage", 0) != 0;
                boolean unlockStorage = riderStorage && msg.getInt("storageUnlocked", 0) != 0;
                if (txDedup.shouldApply(localId, ev)) {
                    applyMarketTx(sector, ev, riderStorage, unlockStorage);
                    if (sector.getCampaignUI() != null) {
                        VanillaScreenRefreshBridge.refreshOpenSurface(sector.getCampaignUI(),
                                com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.Surface.MARKET_TRADE);
                    }
                }
            } else if (MarketEconomyProtocol.MKT_VAULT.equals(msg.type)) {
                VaultEvent v = MarketEconomyProtocol.parseVaultSync(msg);
                if (txDedup.shouldApply(localId, v.tx)) {
                    applyVaultEvent(sector, session, v);
                }
            } else if (MarketEconomyProtocol.MKT_COLONY.equals(msg.type)) {
                String origin = msg.get("origin", "");
                long remoteSeq = msg.getLong("seq", 0L);
                boolean fromAuth = msg.getBool("auth", false);
                List<ColonySnapshot> incoming = MarketEconomyProtocol.decodeColonies(msg.get("c", ""));
                for (ColonySnapshot snap : incoming) {
                    if (colonyTracker.acceptRemote(localId, origin, remoteSeq, fromAuth, snap)) {
                        MarketAPI updated = applyColonySnapshot(sector, snap, localId);
                        if (updated != null) {
                            colonyTracker.recordAppliedSignature(captureColony(updated, localId, MultiplayerSession.localPlayerDisplayName()));
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying incoming market economy message " + msg.type, e);
        } finally {
            applyingRemote = false;
        }
    }

    private void applyMarketTx(SectorAPI sector, MarketTxEvent ev, boolean allowPrivateRiderStorage, boolean unlockStorage) {
        EconomyAPI econ = sector.getEconomy();
        if (econ == null) return;
        MarketAPI market = econ.getMarket(ev.marketId);
        if (market == null) return;
        if (!allowPrivateRiderStorage && MarketEconomyProtocol.isPrivateSubmarket(ev.submarketId)) return;
        SubmarketAPI sub = market.getSubmarket(ev.submarketId);
        if (sub == null) return;
        if (unlockStorage && sub.getPlugin() instanceof com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin) {
            ((com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin) sub.getPlugin()).setPlayerPaidToUnlock(true);
        }
        // 0.9.0: Only generate lazy submarket stock if it was never created on this game. Calling
        // updateCargoPrePlayerInteraction() on already-stocked markets re-runs the market's own
        // restock/decay for the time since it was last opened, which changed the stock on top of the
        // remote buy/sell and made the two games disagree.
        CargoAPI cargo = sub.getCargoNullOk();
        if (cargo == null) {
            try {
                if (sub.getPlugin() != null && !sub.getPlugin().isFreeTransfer()) {
                    sub.getPlugin().updateCargoPrePlayerInteraction();
                }
            } catch (RuntimeException ignored) {}
            cargo = sub.getCargo();
        }
        if (cargo == null) return;

        // Player bought from submarket -> remove from submarket stock (clamped at 0).
        for (CargoDelta d : ev.boughtCargo) {
            removeCargoClamped(cargo, d);
        }
        // Player sold to submarket -> add to submarket stock.
        for (CargoDelta d : ev.soldCargo) {
            addCargoSafe(cargo, d);
        }
        // Ships bought from submarket -> remove matching ship from mothballed fleet.
        FleetDataAPI ships = cargo.getMothballedShips();
        if (ships != null) {
            for (ShipDelta sd : ev.shipsBought) {
                removeMatchingShip(ships, sd);
            }
            for (ShipDelta sd : ev.shipsSold) {
                addShipSafe(ships, sd);
            }
        }
    }

    private void applyVaultEvent(SectorAPI sector, MultiplayerSession session, VaultEvent v) {
        if (sector == null || v == null) return;
        EconomyAPI econ = sector.getEconomy();
        if (econ == null) return;
        MarketAPI market = econ.getMarket(v.tx.marketId);
        if (market == null || !market.isPlayerOwned()) return;
        SubmarketAPI sub = market.getSubmarket(v.tx.submarketId);
        if (sub == null) return;
        CargoAPI cargo = sub.getCargo();
        if (cargo != null) {
            for (CargoDelta d : v.tx.boughtCargo) removeCargoClamped(cargo, d);
            for (CargoDelta d : v.tx.soldCargo) addCargoSafe(cargo, d);
            FleetDataAPI ships = cargo.getMothballedShips();
            if (ships != null) {
                for (ShipDelta sd : v.tx.shipsBought) removeMatchingShip(ships, sd);
                for (ShipDelta sd : v.tx.shipsSold) addShipSafe(ships, sd);
            }
        }
        if (session != null && v.summary != null && !v.summary.isEmpty()) {
            session.addSystemChatLine(v.summary);
        }
    }

    private static String buildVaultSummary(String playerName, String colonyName, MarketTxEvent ev) {
        String who = (playerName == null || playerName.trim().isEmpty()) ? "A player" : playerName.trim();
        String col = (colonyName == null || colonyName.trim().isEmpty()) ? "the colony" : colonyName.trim();
        int depItems = ev.soldCargo.size() + ev.shipsSold.size();
        int witItems = ev.boughtCargo.size() + ev.shipsBought.size();
        if (depItems > 0 && witItems > 0) {
            return who + " updated items in the " + col + " shared vault.";
        } else if (depItems > 0) {
            return who + " deposited items into the " + col + " shared vault.";
        } else if (witItems > 0) {
            return who + " withdrew items from the " + col + " shared vault.";
        }
        return "";
    }

    private static void removeCargoClamped(CargoAPI cargo, CargoDelta d) {
        if (d == null || d.id == null || d.id.isEmpty() || d.qty <= 0f) return;
        try {
            if (MarketEconomyProtocol.CARGO_RESOURCE.equals(d.type)) {
                float avail = cargo.getCommodityQuantity(d.id);
                float take = Math.min(avail, d.qty);
                if (take > 0f) cargo.removeCommodity(d.id, take);
            } else if (MarketEconomyProtocol.CARGO_WEAPON.equals(d.type)) {
                int avail = cargo.getNumWeapons(d.id);
                int take = Math.min(avail, Math.max(1, Math.round(d.qty)));
                if (take > 0) cargo.removeWeapons(d.id, take);
            } else if (MarketEconomyProtocol.CARGO_FIGHTER.equals(d.type)) {
                int avail = cargo.getNumFighters(d.id);
                int take = Math.min(avail, Math.max(1, Math.round(d.qty)));
                if (take > 0) cargo.removeFighters(d.id, take);
            } else if (MarketEconomyProtocol.CARGO_SPECIAL.equals(d.type)) {
                SpecialItemData spec = new SpecialItemData(d.id, d.data.isEmpty() ? null : d.data);
                float avail = cargo.getQuantity(CargoItemType.SPECIAL, spec);
                float take = Math.min(avail, d.qty);
                if (take > 0f) cargo.removeItems(CargoItemType.SPECIAL, spec, take);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void addCargoSafe(CargoAPI cargo, CargoDelta d) {
        if (d == null || d.id == null || d.id.isEmpty() || d.qty <= 0f) return;
        try {
            if (MarketEconomyProtocol.CARGO_RESOURCE.equals(d.type)) {
                cargo.addCommodity(d.id, d.qty);
            } else if (MarketEconomyProtocol.CARGO_WEAPON.equals(d.type)) {
                int cnt = Math.max(1, Math.round(d.qty));
                cargo.addWeapons(d.id, cnt);
            } else if (MarketEconomyProtocol.CARGO_FIGHTER.equals(d.type)) {
                int cnt = Math.max(1, Math.round(d.qty));
                cargo.addFighters(d.id, cnt);
            } else if (MarketEconomyProtocol.CARGO_SPECIAL.equals(d.type)) {
                SpecialItemData spec = new SpecialItemData(d.id, d.data.isEmpty() ? null : d.data);
                cargo.addSpecial(spec, d.qty);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void removeMatchingShip(FleetDataAPI ships, ShipDelta sd) {
        if (sd == null) return;
        List<FleetMemberAPI> copy = ships.getMembersListCopy();
        FleetMemberAPI hullFallback = null;
        for (FleetMemberAPI m : copy) {
            if (m == null) continue;
            String vid = m.getVariant() != null ? m.getVariant().getHullVariantId() : "";
            String hid = m.getHullId() != null ? m.getHullId() : "";
            if (!sd.variantId.isEmpty() && sd.variantId.equals(vid)) {
                ships.removeFleetMember(m);
                return;
            }
            if (hullFallback == null && !sd.hullId.isEmpty() && sd.hullId.equals(hid)) {
                hullFallback = m;
            }
        }
        if (hullFallback != null) {
            ships.removeFleetMember(hullFallback);
        }
    }

    private static void addShipSafe(FleetDataAPI ships, ShipDelta sd) {
        if (sd == null) return;
        String id = !sd.variantId.isEmpty() ? sd.variantId : sd.hullId;
        if (id.isEmpty()) return;
        try {
            FleetMemberAPI member = Global.getFactory().createFleetMember(FleetMemberType.SHIP, id);
            if (member != null) {
                ships.addFleetMember(member);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private MarketAPI applyColonySnapshot(SectorAPI sector, ColonySnapshot snap, String localPeerId) {
        EconomyAPI econ = sector.getEconomy();
        if (econ == null) return null;
        MarketAPI market = econ.getMarket(snap.marketId);

        // Handle colony founding on an uncolonized planet whose market wasn't in the economy yet.
        if (market == null && !snap.planetEntityId.isEmpty()) {
            SectorEntityToken planet = sector.getEntityById(snap.planetEntityId);
            if (planet != null && planet.getMarket() != null) {
                market = planet.getMarket();
                if (!snap.decivilized && market.isPlanetConditionMarketOnly()) {
                    market.setPlanetConditionMarketOnly(false);
                    if (snap.size > 0) market.setSize(snap.size);
                    if (!snap.factionId.isEmpty()) {
                        market.setFactionId(snap.factionId);
                        planet.setFaction(snap.factionId);
                    }
                    market.setPlayerOwned(snap.playerOwned);
                    econ.addMarket(market, false);
                    // 0.9.0: Bootstrap default submarkets so newly colonized markets are immediately usable.
                    ensureDefaultSubmarkets(market);
                }
            }
        }
        if (market == null) return null;

        // Handle decivilization generically.
        if (snap.decivilized && market.isInEconomy()) {
            try {
                econ.removeMarket(market);
                market.setPlanetConditionMarketOnly(true);
                market.setPlayerOwned(false);
                if (market.getPrimaryEntity() != null) {
                    market.getPrimaryEntity().setFaction("neutral");
                }
            } catch (RuntimeException ignored) {
            }
            return market;
        }

        if (!snap.factionId.isEmpty() && !snap.factionId.equals(market.getFactionId())) {
            market.setFactionId(snap.factionId);
            if (market.getPrimaryEntity() != null) {
                market.getPrimaryEntity().setFaction(snap.factionId);
            }
        }
        if (snap.size > 0 && market.getSize() != snap.size) {
            market.setSize(snap.size);
        }
        if (market.isFreePort() != snap.freePort) {
            market.setFreePort(snap.freePort);
        }
        if (market.isPlayerOwned() != snap.playerOwned) {
            market.setPlayerOwned(snap.playerOwned);
        }
        if (market.isImmigrationIncentivesOn() != snap.immigrationIncentives) {
            market.setImmigrationIncentivesOn(Boolean.valueOf(snap.immigrationIncentives));
        }
        if (market.isImmigrationClosed() != snap.immigrationClosed) {
            market.setImmigrationClosed(snap.immigrationClosed);
        }
        // 0.10.0: MarketConditionAPI reconciliation (non-parameterized + unrest/disruption params + safe parameterized crisis conditions)
        applyConditions(market, snap.conditions);
        applyConditionParams(market, snap);
        applyParameterizedCrisisConditions(market, snap.conditions);

        // Stability alignment via temporary stat mod (cleaned on save/disconnect).
        if (market.getStability() != null) {
            market.getStability().unmodify(STAT_MOD_ID);
            float targetStab = snap.stability10 / 10f;
            float diff = targetStab - market.getStabilityValue();
            if (Math.abs(diff) >= 0.4f) {
                market.getStability().modifyFlat(STAT_MOD_ID, diff, "Multiplayer sync");
                modifiedMarkets.add(market.getId());
            }
        }

        // 0.10.0: Hazard rating alignment via temporary stat mod (cleaned on save/disconnect).
        if (market.getHazard() != null && snap.hazard100 > 0) {
            market.getHazard().unmodify(STAT_MOD_ID);
            float targetHaz = snap.hazard100 / 100f;
            float hDiff = targetHaz - market.getHazardValue();
            if (Math.abs(hDiff) >= 0.01f) {
                market.getHazard().modifyFlat(STAT_MOD_ID, hDiff, "Multiplayer sync");
                modifiedMarkets.add(market.getId());
            }
        }

        // Admin / governor sync (per-player colony governor caps!).
        applyAdmin(sector, market, snap, localPeerId);

        // Industry list reconciliation (add/remove/building/upgrading/disrupted/AI core/special item).
        applyIndustries(market, snap.industries);
        return market;
    }

    /**
     * 0.10.1: Submarkets a newly colonized market needs. The four vanilla colony submarkets are always
     * included; any other registered submarket (including modded ones) is included when its plugin is
     * one of those four vanilla colony submarket plugins or a subclass. Military, player-trade and
     * other special submarkets are never added this way.
     */
    public static java.util.List<String> defaultColonySubmarketIds(java.util.List<com.fs.starfarer.api.campaign.econ.SubmarketSpecAPI> specs) {
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<String>();
        ids.add(com.fs.starfarer.api.impl.campaign.ids.Submarkets.SUBMARKET_OPEN);
        ids.add(com.fs.starfarer.api.impl.campaign.ids.Submarkets.SUBMARKET_BLACK);
        ids.add(com.fs.starfarer.api.impl.campaign.ids.Submarkets.SUBMARKET_STORAGE);
        ids.add(com.fs.starfarer.api.impl.campaign.ids.Submarkets.LOCAL_RESOURCES);
        if (specs == null) return new java.util.ArrayList<String>(ids);
        for (com.fs.starfarer.api.campaign.econ.SubmarketSpecAPI spec : specs) {
            if (spec == null || spec.getId() == null || spec.getId().isEmpty()) continue;
            if (PlayerTradeSubmarketPlugin.SUBMARKET_ID.equals(spec.getId())) continue;
            if (isColonySubmarketPluginClass(spec.getScriptClass())) ids.add(spec.getId());
        }
        return new java.util.ArrayList<String>(ids);
    }

    /** Pure: true when the submarket script class is (named as) a vanilla colony submarket plugin or subclass. */
    public static boolean isColonySubmarketPluginClass(String scriptClass) {
        if (scriptClass == null) return false;
        String c = scriptClass.trim();
        if (c.isEmpty()) return false;
        String simple = c.substring(c.lastIndexOf('.') + 1);
        return simple.equals("OpenMarketPlugin") || simple.equals("BlackMarketPlugin")
                || simple.equals("StoragePlugin") || simple.equals("LocalResourcesSubmarketPlugin")
                || simple.endsWith("OpenMarketPlugin") || simple.endsWith("BlackMarketPlugin")
                || simple.endsWith("LocalResourcesSubmarketPlugin");
    }

    private static void ensureDefaultSubmarkets(MarketAPI market) {
        if (market == null) return;
        java.util.List<com.fs.starfarer.api.campaign.econ.SubmarketSpecAPI> specs = null;
        try {
            specs = Global.getSettings().getAllSubmarketSpecs();
        } catch (RuntimeException ignored) {}
        for (String sm : defaultColonySubmarketIds(specs)) {
            try {
                if (!market.hasSubmarket(sm)) market.addSubmarket(sm);
            } catch (RuntimeException ignored) {}
        }
    }

    private static final Set<String> UNSAFE_PARAM_CONDITIONS = new java.util.HashSet<String>(java.util.Arrays.asList(
            // Bytecode-audited parameterized / intel-backed MarketConditionPlugins (override setParam / require non-null Intel):
            "pirate_activity", "pather_cells", "hostile_activity", "blockaded",
            "event_food_shortage", "event_bounty",
            // Transient / structure-derived conditions managed locally by Starsector economy/industries:
            "event_trade_disruption", "event_smuggling",
            "dissident", "comm_relay", "stealth_minefields",
            "orbital_station", "battlestation", "starfortress", "rogue_ai_core",
            "ai_core_admin", "frontier", "regional_capital", "piracy_respite"
    ));

    /**
     * Pure check: rejects parameterized/intel-backed conditions that crash if added with null param.
     * Allows safe non-parameterized conditions including recent_unrest, shipping_disruption,
     * decivilized_subpop, luddic_majority, and orbital_burns.
     */
    public static boolean isSafeSyncableCondition(String cid) {
        if (cid == null || cid.isEmpty()) return false;
        String lower = cid.toLowerCase(java.util.Locale.ROOT);
        if (UNSAFE_PARAM_CONDITIONS.contains(lower)) return false;
        if (lower.startsWith("event_") || lower.contains("activity")) return false;
        if (lower.contains("disruption") && !"shipping_disruption".equals(lower)) return false;
        return true;
    }

    private static void applyConditions(MarketAPI market, List<String> desired) {
        if (market == null || desired == null || desired.isEmpty()) return;
        Set<String> want = new LinkedHashSet<String>();
        for (String cid : desired) {
            if (isSafeSyncableCondition(cid)) want.add(cid);
        }
        Set<String> have = new LinkedHashSet<String>();
        try {
            for (com.fs.starfarer.api.campaign.econ.MarketConditionAPI mc : new ArrayList<com.fs.starfarer.api.campaign.econ.MarketConditionAPI>(market.getConditions())) {
                if (mc == null || mc.getId() == null) continue;
                String id = mc.getId();
                have.add(id);
                if (!isSafeSyncableCondition(id)) continue;
                if (!want.contains(id)) {
                    try { market.removeCondition(id); } catch (RuntimeException ignored) {}
                }
            }
            boolean changed = false;
            for (String cid : want) {
                if (!have.contains(cid)) {
                    try {
                        market.addCondition(cid);
                        changed = true;
                    } catch (RuntimeException ignored) {}
                }
            }
            if (changed) {
                try { market.reapplyConditions(); } catch (RuntimeException ignored) {}
            }
        } catch (RuntimeException ignored) {}
    }

    private static void applyConditionParams(MarketAPI market, ColonySnapshot snap) {
        if (market == null || snap == null) return;
        try {
            if (snap.recentUnrestPenalty > 0) {
                RecentUnrest ru = RecentUnrest.get(market, true);
                if (ru != null && ru.getPenalty() != snap.recentUnrestPenalty) {
                    ru.setPenalty(snap.recentUnrestPenalty);
                }
            }
            if (snap.shippingDisruptionDays10 > 0) {
                ShippingDisruption sd = ShippingDisruption.getDisruption(market);
                if (sd != null) {
                    float wantDays = snap.shippingDisruptionDays10 / 10f;
                    if (Math.abs(sd.getDisruptionTimeLeft() - wantDays) >= 1.0f) {
                        sd.setDisruptionTimeLeft(wantDays);
                    }
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /**
     * Safely reconciles parameterized crisis conditions (hostile_activity, pirate_activity,
     * pather_cells, blockaded) using their required non-null Intel objects — never null!
     */
    private static void applyParameterizedCrisisConditions(MarketAPI market, List<String> desired) {
        if (market == null || desired == null) return;
        Set<String> want = new LinkedHashSet<String>(desired);
        try {
            // 1. hostile_activity (requires HostileActivityEventIntel)
            if (want.contains(Conditions.HOSTILE_ACTIVITY)) {
                if (!market.hasCondition(Conditions.HOSTILE_ACTIVITY)) {
                    HostileActivityEventIntel ha = HostileActivityEventIntel.get();
                    if (ha != null) market.addCondition(Conditions.HOSTILE_ACTIVITY, ha);
                }
            } else if (market.hasCondition(Conditions.HOSTILE_ACTIVITY)) {
                market.removeCondition(Conditions.HOSTILE_ACTIVITY);
            }
            // 2. pirate_activity (requires PirateBaseIntel / PirateActivityIntel)
            if (want.contains(Conditions.PIRATE_ACTIVITY)) {
                if (!market.hasCondition(Conditions.PIRATE_ACTIVITY) && market.getStarSystem() != null) {
                    PirateBaseIntel pb = PirateBaseIntel.getIntelFor(market.getStarSystem());
                    if (pb != null) market.addCondition(Conditions.PIRATE_ACTIVITY, pb);
                }
            } else if (market.hasCondition(Conditions.PIRATE_ACTIVITY)) {
                market.removeCondition(Conditions.PIRATE_ACTIVITY);
            }
            // 3. pather_cells (managed via LuddicPathCellsIntel)
            if (want.contains(Conditions.PATHER_CELLS)) {
                if (!market.hasCondition(Conditions.PATHER_CELLS)) {
                    new LuddicPathCellsIntel(market, false);
                }
            } else if (market.hasCondition(Conditions.PATHER_CELLS)) {
                market.removeCondition(Conditions.PATHER_CELLS);
            }
            // 4. blockaded (never add with null param; safely clear if ended on authority)
            if (!want.contains(Conditions.BLOCKADED) && market.hasCondition(Conditions.BLOCKADED)) {
                market.removeCondition(Conditions.BLOCKADED);
            }
        } catch (RuntimeException ignored) {}
    }

    private static void applyAdmin(SectorAPI sector, MarketAPI market, ColonySnapshot snap, String localPeerId) {
        try {
            PersonAPI cur = market.getAdmin();
            // 0.10.0: Per-player Colony Governor cap (baseMaxOutposts).
            // Only assign the local player's PersonAPI when THIS player is the governor.
            // For another player governing a colony, assign a non-player stand-in displaying their name/portrait
            // so it does NOT count against the local player's personal governor cap!
            if (!snap.governorPeerId.isEmpty()) {
                if (MarketEconomyProtocol.isLocalPlayerGovernor(snap.governorPeerId, localPeerId)) {
                    PersonAPI me = sector == null ? null : sector.getPlayerPerson();
                    if (me != null && cur != me) market.setAdmin(me);
                    return;
                }
                String standInId = "mp_gov_" + snap.governorPeerId;
                boolean sameStandIn = cur != null && !cur.isPlayer() && standInId.equals(cur.getId());
                PersonAPI gov = sameStandIn ? cur : Global.getFactory().createPerson();
                if (!sameStandIn) gov.setId(standInId);
                String gName = snap.governorPlayerName.isEmpty() ? snap.adminName : snap.governorPlayerName;
                if (!gName.isEmpty()) {
                    int sp = gName.indexOf(' ');
                    String first = sp > 0 ? gName.substring(0, sp) : gName;
                    String last = sp > 0 ? gName.substring(sp + 1) : "";
                    gov.setName(new FullName(first, last, FullName.Gender.ANY));
                }
                if (!snap.adminPortrait.isEmpty()) gov.setPortraitSprite(HumanPortraitBadgeController.unwrapOriginalPath(snap.adminPortrait));
                if (!snap.factionId.isEmpty()) gov.setFaction(snap.factionId);
                if (!sameStandIn) market.setAdmin(gov);
                return;
            }
            if (snap.adminId.isEmpty()) {
                // 0.9.0: Handle unassigning an admin!
                if (cur != null && cur.getId() != null && !cur.getId().isEmpty()) {
                    market.setAdmin(null);
                }
                return;
            }
            boolean sameId = cur != null && snap.adminId.equals(cur.getId());
            PersonAPI admin = sameId ? cur : Global.getFactory().createPerson();
            if (!sameId) admin.setId(snap.adminId);
            if (!snap.adminName.isEmpty()) {
                int sp = snap.adminName.indexOf(' ');
                String first = sp > 0 ? snap.adminName.substring(0, sp) : snap.adminName;
                String last = sp > 0 ? snap.adminName.substring(sp + 1) : "";
                admin.setName(new FullName(first, last, FullName.Gender.ANY));
            }
            if (!snap.adminRank.isEmpty()) admin.setRankId(snap.adminRank);
            if (!snap.adminPortrait.isEmpty()) admin.setPortraitSprite(HumanPortraitBadgeController.unwrapOriginalPath(snap.adminPortrait));
            if (!snap.adminAiCoreId.isEmpty()) admin.setAICoreId(snap.adminAiCoreId);
            else if (sameId && admin.getAICoreId() != null) admin.setAICoreId(null);
            if (!snap.factionId.isEmpty()) admin.setFaction(snap.factionId);
            if (!snap.adminSkills.isEmpty() && admin.getStats() != null) {
                for (Map.Entry<String, Float> sk : MarketEconomyProtocol.decodeAdminSkills(snap.adminSkills).entrySet()) {
                    admin.getStats().setSkillLevel(sk.getKey(), sk.getValue().floatValue());
                }
            }
            if (!sameId) market.setAdmin(admin);
        } catch (RuntimeException ignored) {
        }
    }

    private static void applyIndustries(MarketAPI market, List<ColonyIndustry> desired) {
        Map<String, ColonyIndustry> wantById = new LinkedHashMap<String, ColonyIndustry>();
        for (ColonyIndustry ci : desired) {
            if (ci != null && ci.id != null && !ci.id.isEmpty()) {
                wantById.put(ci.id, ci);
            }
        }
        // Remove industries no longer present on the remote colony.
        List<Industry> existing = new ArrayList<Industry>(market.getIndustries());
        for (Industry ind : existing) {
            if (ind != null && !wantById.containsKey(ind.getId())) {
                try {
                    market.removeIndustry(ind.getId(), null, false);
                } catch (RuntimeException ignored) {
                }
            }
        }
        // Add or update desired industries.
        for (ColonyIndustry ci : wantById.values()) {
            try {
                if (!market.hasIndustry(ci.id)) {
                    market.addIndustry(ci.id);
                }
                Industry ind = market.getIndustry(ci.id);
                if (ind == null) continue;
                if (ci.building && !ind.isBuilding()) {
                    ind.startBuilding();
                } else if (ci.upgrading && !ind.isUpgrading()) {
                    ind.startUpgrading();
                } else if (!ci.building && !ci.upgrading && (ind.isBuilding() || ind.isUpgrading())) {
                    ind.finishBuildingOrUpgrading();
                }
                if (ind.isImproved() != ci.improved) {
                    ind.setImproved(ci.improved);
                }
                if (ci.disrupted && ci.disruptedDays > 0f) {
                    if (!ind.isDisrupted() || Math.abs(ind.getDisruptedDays() - ci.disruptedDays) >= 1f) {
                        ind.setDisrupted(ci.disruptedDays);
                    }
                } else if (!ci.disrupted && ind.isDisrupted()) {
                    ind.setDisrupted(0f);
                }
                String curCore = ind.getAICoreId() == null ? "" : ind.getAICoreId();
                if (!curCore.equals(ci.aiCoreId)) {
                    ind.setAICoreId(ci.aiCoreId.isEmpty() ? null : ci.aiCoreId);
                }
                SpecialItemData curSpec = ind.getSpecialItem();
                String curSpecId = curSpec == null || curSpec.getId() == null ? "" : curSpec.getId();
                String curSpecData = curSpec == null || curSpec.getData() == null ? "" : curSpec.getData();
                if (!curSpecId.equals(ci.specialItemId) || !curSpecData.equals(ci.specialItemData)) {
                    if (ci.specialItemId.isEmpty()) {
                        ind.setSpecialItem(null);
                    } else {
                        ind.setSpecialItem(new SpecialItemData(ci.specialItemId,
                                ci.specialItemData.isEmpty() ? null : ci.specialItemData));
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        try {
            market.reapplyIndustries();
        } catch (RuntimeException ignored) {
        }
    }

    // ------------------------------------------------------------------ Capture helpers

    private static void extractCargoDeltas(CargoAPI cargo, List<CargoDelta> out) {
        if (cargo == null) return;
        for (CargoStackAPI st : cargo.getStacksCopy()) {
            if (st == null || st.getSize() <= 0f) continue;
            if (st.isCommodityStack() && st.getCommodityId() != null) {
                out.add(new CargoDelta(MarketEconomyProtocol.CARGO_RESOURCE, st.getCommodityId(), "", st.getSize()));
            } else if (st.isWeaponStack() && st.getWeaponSpecIfWeapon() != null) {
                out.add(new CargoDelta(MarketEconomyProtocol.CARGO_WEAPON, st.getWeaponSpecIfWeapon().getWeaponId(), "", st.getSize()));
            } else if (st.isFighterWingStack() && st.getFighterWingSpecIfWing() != null) {
                out.add(new CargoDelta(MarketEconomyProtocol.CARGO_FIGHTER, st.getFighterWingSpecIfWing().getId(), "", st.getSize()));
            } else if (st.isSpecialStack() && st.getSpecialDataIfSpecial() != null) {
                SpecialItemData sd = st.getSpecialDataIfSpecial();
                out.add(new CargoDelta(MarketEconomyProtocol.CARGO_SPECIAL,
                        sd.getId() == null ? "" : sd.getId(),
                        sd.getData() == null ? "" : sd.getData(),
                        st.getSize()));
            }
        }
    }

    private static void extractShipDeltas(List<ShipSaleInfo> list, List<ShipDelta> out) {
        if (list == null) return;
        for (ShipSaleInfo info : list) {
            if (info == null || info.getMember() == null) continue;
            FleetMemberAPI m = info.getMember();
            String vid = m.getVariant() != null && m.getVariant().getHullVariantId() != null
                    ? m.getVariant().getHullVariantId() : "";
            String hid = m.getHullId() != null ? m.getHullId() : "";
            if (!vid.isEmpty() || !hid.isEmpty()) {
                out.add(new ShipDelta(vid, hid));
            }
        }
    }

    private List<ColonySnapshot> captureAllColonies(SectorAPI sector, MultiplayerSession session) {
        List<ColonySnapshot> out = new ArrayList<ColonySnapshot>();
        EconomyAPI econ = sector.getEconomy();
        if (econ == null) return out;
        Set<String> activeNow = new LinkedHashSet<String>();
        for (MarketAPI m : econ.getMarketsCopy()) {
            if (m == null || m.isHidden() || m.isPlanetConditionMarketOnly()) continue;
            ColonySnapshot snap = captureColony(m, localPeerId(session), MultiplayerSession.localPlayerDisplayName());
            if (snap != null) {
                out.add(snap);
                activeNow.add(snap.marketId);
                knownActiveMarkets.put(snap.marketId, snap.planetEntityId);
            }
        }
        // 0.9.0: Detect markets that just decivilized (left EconomyAPI) and emit decivilized=true!
        List<String> decived = new ArrayList<String>();
        for (Map.Entry<String, String> e : knownActiveMarkets.entrySet()) {
            if (!activeNow.contains(e.getKey())) {
                ColonySnapshot ds = new ColonySnapshot();
                ds.marketId = e.getKey();
                ds.planetEntityId = e.getValue();
                ds.decivilized = true;
                out.add(ds);
                decived.add(e.getKey());
            }
        }
        for (String id : decived) knownActiveMarkets.remove(id);
        return out;
    }

    private static ColonySnapshot captureColony(MarketAPI m, String localPeerId, String localPlayerName) {
        if (m == null || m.getId() == null || m.getId().isEmpty()) return null;
        ColonySnapshot c = new ColonySnapshot();
        c.marketId = m.getId();
        c.planetEntityId = m.getPrimaryEntity() != null && m.getPrimaryEntity().getId() != null
                ? m.getPrimaryEntity().getId() : "";
        c.factionId = m.getFactionId() == null ? "" : m.getFactionId();
        c.size = m.getSize();
        c.freePort = m.isFreePort();
        c.playerOwned = m.isPlayerOwned();
        c.immigrationIncentives = m.isImmigrationIncentivesOn();
        c.immigrationClosed = m.isImmigrationClosed();
        c.stability10 = Math.round(m.getStabilityValue() * 10f);
        try {
            for (com.fs.starfarer.api.campaign.econ.MarketConditionAPI mc : m.getConditions()) {
                if (mc != null && mc.getId() != null && !mc.getId().isEmpty()) {
                    c.conditions.add(mc.getId());
                }
            }
            java.util.Collections.sort(c.conditions);
        } catch (RuntimeException ignored) {}
        c.hazard100 = Math.round(m.getHazardValue() * 100f);
        try {
            c.recentUnrestPenalty = RecentUnrest.getPenalty(m);
            ShippingDisruption sd = ShippingDisruption.getDisruption(m);
            c.shippingDisruptionDays10 = sd != null ? Math.round(sd.getDisruptionTimeLeft() * 10f) : 0;
        } catch (RuntimeException ignored) {}
        c.decivilized = !m.isInEconomy();
        PersonAPI admin = m.getAdmin();
        if (admin != null) {
            c.adminId = admin.getId() == null ? "" : admin.getId();
            c.adminName = admin.getNameString() == null ? "" : admin.getNameString();
            if (admin.isPlayer()) {
                c.governorPeerId = localPeerId == null ? "" : localPeerId;
                c.governorPlayerName = localPlayerName == null ? c.adminName : localPlayerName;
            } else if (c.adminId.startsWith("mp_gov_")) {
                c.governorPeerId = c.adminId.substring("mp_gov_".length());
                c.governorPlayerName = c.adminName;
            }
            c.adminRank = admin.getRankId() == null ? "" : admin.getRankId();
            c.adminAiCoreId = admin.getAICoreId() == null ? "" : admin.getAICoreId();
            c.adminPortrait = HumanPortraitBadgeController.originalPath(admin) == null ? "" : HumanPortraitBadgeController.originalPath(admin);
            if (admin.getStats() != null && admin.getStats().getSkillsCopy() != null) {
                Map<String, Integer> skillsMap = new LinkedHashMap<String, Integer>();
                for (com.fs.starfarer.api.characters.MutableCharacterStatsAPI.SkillLevelAPI sl : admin.getStats().getSkillsCopy()) {
                    if (sl != null && sl.getSkill() != null && sl.getLevel() > 0f) {
                        skillsMap.put(sl.getSkill().getId(), Integer.valueOf((int) sl.getLevel()));
                    }
                }
                c.adminSkills = MarketEconomyProtocol.encodeAdminSkills(skillsMap);
            }
        }
        for (Industry ind : m.getIndustries()) {
            if (ind == null || ind.getId() == null) continue;
            ColonyIndustry ci = new ColonyIndustry();
            ci.id = ind.getId();
            ci.building = ind.isBuilding();
            ci.upgrading = ind.isUpgrading();
            ci.disrupted = ind.isDisrupted();
            ci.disruptedDays = ind.isDisrupted() ? ind.getDisruptedDays() : 0f;
            ci.aiCoreId = ind.getAICoreId() == null ? "" : ind.getAICoreId();
            ci.improved = ind.isImproved();
            SpecialItemData sp = ind.getSpecialItem();
            if (sp != null) {
                ci.specialItemId = sp.getId() == null ? "" : sp.getId();
                ci.specialItemData = sp.getData() == null ? "" : sp.getData();
            }
            c.industries.add(ci);
        }
        return c;
    }

    private static String localPeerId(MultiplayerSession session) {
        if (session == null) return "";
        if (session.isHostSide()) return MultiplayerSession.HOST_PEER_ID;
        String id = session.getMyPeerId();
        return id == null ? "" : id;
    }
}
