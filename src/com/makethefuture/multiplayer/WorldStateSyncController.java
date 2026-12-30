package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.WorldStateProtocol;
import com.makethefuture.multiplayer.net.WorldStateProtocol.AdminState;
import com.makethefuture.multiplayer.net.WorldStateProtocol.CrisisState;
import com.makethefuture.multiplayer.net.WorldStateProtocol.CrisisTracker;
import com.makethefuture.multiplayer.net.WorldStateProtocol.FlagEntry;
import com.makethefuture.multiplayer.net.WorldStateProtocol.StockConsistencyGuard;
import com.makethefuture.multiplayer.net.WorldStateProtocol.FlagTracker;
import com.makethefuture.multiplayer.net.WorldStateProtocol.IndustryState;
import com.makethefuture.multiplayer.net.WorldStateProtocol.IntelTracker;
import com.makethefuture.multiplayer.net.WorldStateProtocol.MarketState;
import com.makethefuture.multiplayer.net.WorldStateProtocol.MarketTracker;
import com.makethefuture.multiplayer.net.WorldStateProtocol.StockEntry;
import com.makethefuture.multiplayer.net.WorldStateProtocol.StockTracker;
import com.makethefuture.multiplayer.net.WorldStateProtocol.SurveyEntry;
import com.makethefuture.multiplayer.net.WorldStateProtocol.SurveyTracker;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoAPI.CargoItemType;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.impl.campaign.intel.events.BaseEventIntel;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.campaign.econ.EconomyAPI;
import com.fs.starfarer.api.campaign.econ.Industry;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;

/**
 * 0.5.0 World State Sync Controller:
 *  - Planet Surveys (two-way, higher survey level wins)
 *  - Markets & Colonies (ownership, size, stability, tariff, industries, AI cores, special items)
 *  - Submarket Cargo & Colony Storage (authoritative snapshots + two-way trade/storage deltas)
 *  - Missions, Bounties & Story Progress (non-transient sector memory flags + completed bounty/mission intel)
 */
public final class WorldStateSyncController {
    private static final Logger log = Global.getLogger(WorldStateSyncController.class);
    private static final WorldStateSyncController INSTANCE = new WorldStateSyncController();

    public static final String STAT_MOD_ID = "coop_world_sync";
    private static final float STOCK_POLL_S = 1.0f;
    private static final float FLAG_POLL_S = 1.5f;
    private static final float MARKET_POLL_S = 2.0f;
    private static final float SURVEY_POLL_S = 2.0f;
    private static final int MARKET_CHUNK_SIZE = 40;
    private static final int SURVEY_CHUNK_SIZE = 120;
    private static final int FLAG_CHUNK_SIZE = 80;

    public static WorldStateSyncController get() { return INSTANCE; }

    private final SurveyTracker surveyTracker = new SurveyTracker();
    private final com.makethefuture.multiplayer.net.MultiplayerQolProtocol.SystemDiscoveryTracker systemDiscoveryTracker =
            new com.makethefuture.multiplayer.net.MultiplayerQolProtocol.SystemDiscoveryTracker();
    private boolean lastSharedSurveysEnabled = false;
    private final MarketTracker marketTracker = new MarketTracker();
    private final StockTracker stockTracker = new StockTracker();
    private final FlagTracker flagTracker = new FlagTracker();
    private final IntelTracker intelTracker = new IntelTracker();
    /** Tracked intel removals the local side may broadcast; guests still track Host story intel to receive its removal. */
    private final java.util.Set<String> broadcastableIntel = new java.util.HashSet<String>();
    private final CrisisTracker crisisTracker = new CrisisTracker();
    private final StockConsistencyGuard stockGuard = new StockConsistencyGuard();
    private long txCounter = 0;

    private final Set<String> modifiedStatMarketIds = new LinkedHashSet<String>();
    private boolean wasLinked = false;
    private boolean saving = false;
    private String lastLocationId = "";
    private long seq = 0;

    private float stockTimer = 0f;
    private float flagTimer = 0f;
    private float marketTimer = 0f;
    private float surveyTimer = 0f;

    private WorldStateSyncController() {}

    public void onLoad() {
        resetAll();
    }

    public void resetAll() {
        clearStatMods();
        surveyTracker.reset();
        systemDiscoveryTracker.reset();
        lastSharedSurveysEnabled = false;
        marketTracker.reset();
        stockTracker.reset();
        flagTracker.reset();
        intelTracker.reset();
        crisisTracker.clear();
        stockGuard.clear();
        wasLinked = false;
        saving = false;
        lastLocationId = "";
        stockTimer = 0f;
        flagTimer = 0f;
        marketTimer = 0f;
        surveyTimer = 0f;
    }

    public void beforeSave() {
        saving = true;
        clearStatMods();
    }

    public void afterSave() {
        saving = false;
    }

    private void clearStatMods() {
        if (modifiedStatMarketIds.isEmpty()) return;
        try {
            SectorAPI sector = Global.getSector();
            EconomyAPI econ = sector == null ? null : sector.getEconomy();
            if (econ != null) {
                for (String mid : modifiedStatMarketIds) {
                    MarketAPI m = econ.getMarket(mid);
                    if (m != null) {
                        if (m.getStability() != null) m.getStability().unmodify(STAT_MOD_ID);
                        if (m.getTariff() != null) m.getTariff().unmodify(STAT_MOD_ID);
                        if (m.getAccessibilityMod() != null) m.getAccessibilityMod().unmodify(STAT_MOD_ID);
                    }
                }
            }
        } catch (RuntimeException e) {
            // Never break save/reset.
        }
        modifiedStatMarketIds.clear();
    }

    /** 0.7.1: Called when any new peer (Player 3..8) joins so they get the full world snapshot. */
    public void triggerSnapshotForNewPeer() {
        wasLinked = false;
    }

    public void advance(float amount, MultiplayerSession session) {
        if (saving || session == null) return;
        SectorAPI sector = Global.getSector();
        if (sector == null) return;

        boolean linked = session.isLinked();
        if (!linked) {
            if (wasLinked) resetAll();
            return;
        }

        boolean isCommander = MultiplayerConfig.ROLE_COMMANDER.equals(session.getActiveRole());

        if (!wasLinked) {
            wasLinked = true;
            onLinkEstablished(sector, session, isCommander);
        }

        // 1. Drain and apply all incoming world-state messages first.
        List<MultiplayerMessage> incoming = session.drainWorldStateUpdates();
        for (MultiplayerMessage msg : incoming) {
            handleIncoming(sector, session, msg, isCommander);
        }

        // 1.1.0 security: Spectators receive world updates read-only and never broadcast local world/market/survey mutations.
        if (!SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator())) {
            return;
        }

        // 2. Periodic local polling (anti-loop trackers emit only genuine local changes).
        float dt = amount > 0f ? amount : 0.016f;
        stockTimer += dt;
        flagTimer += dt;
        marketTimer += dt;
        surveyTimer += dt;

        if (stockTimer >= STOCK_POLL_S) {
            stockTimer = 0f;
            pollStocks(sector, session, isCommander);
        }
        if (flagTimer >= FLAG_POLL_S) {
            flagTimer = 0f;
            pollFlagsAndIntel(sector, session);
        }
        if (marketTimer >= MARKET_POLL_S) {
            marketTimer = 0f;
            pollMarkets(sector, session, isCommander);
            pollCrises(sector, session, isCommander);
        }
        boolean sharedSurveysNow = session.isSessionSharedSurveys();
        if (sharedSurveysNow && !lastSharedSurveysEnabled) {
            surveyTracker.reset();
            systemDiscoveryTracker.reset();
            List<SurveyEntry> snapSurveys = surveyTracker.snapshotAndSeed(readAllSurveys(sector));
            sendSurveysChunked(session, snapSurveys);
            List<String> snapSystems = systemDiscoveryTracker.snapshotAndSeed(readVisitedSystems(sector));
            if (!snapSystems.isEmpty()) session.send(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.systemDiscoveryMessage(snapSystems));
        }
        lastSharedSurveysEnabled = sharedSurveysNow;
        if (surveyTimer >= SURVEY_POLL_S) {
            surveyTimer = 0f;
            if (sharedSurveysNow) {
                pollSurveys(sector, session);
                pollVisitedSystems(sector, session);
            }
        }
    }

    private void onLinkEstablished(SectorAPI sector, MultiplayerSession session, boolean isCommander) {
        surveyTracker.reset();
        marketTracker.reset();
        stockTracker.reset();
        flagTracker.reset();
        intelTracker.reset();
        lastLocationId = currentLocationId(sector);

        // Both sides send their surveyed planets & charted star systems when Shared Surveys is enabled
        // (Spectators seed local trackers read-only without transmitting).
        boolean canMutate = SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator());
        boolean sharedSurveys = session.isSessionSharedSurveys();
        lastSharedSurveysEnabled = sharedSurveys;
        if (sharedSurveys) {
            List<SurveyEntry> surveys = surveyTracker.snapshotAndSeed(readAllSurveys(sector));
            if (canMutate) sendSurveysChunked(session, surveys);
            List<String> visited = systemDiscoveryTracker.snapshotAndSeed(readVisitedSystems(sector));
            if (canMutate && !visited.isEmpty()) session.send(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.systemDiscoveryMessage(visited));
        }

        // Markets & colonies: Commander sends authoritative snapshot; Officer seeds local state.
        List<MarketState> markets = readAllMarkets(sector, false);
        if (isCommander) {
            marketTracker.pollChanges(markets);
            sendMarketsChunked(session, markets);
        } else {
            marketTracker.pollChanges(markets);
        }

        // Submarket stocks: Commander sends snapshot for active system + player colonies; Officer seeds.
        List<MarketAPI> watched = watchedMarkets(sector);
        for (MarketAPI m : watched) {
            syncMarketSubmarketsInitial(session, m, isCommander);
        }

        // Story flags: Commander sends initial snapshot; Officer seeds baseline.
        Map<String, FlagEntry> flags = readSyncableFlags(sector);
        List<FlagEntry> seededFlags = flagTracker.seedAndSnapshot(flags);
        if (isCommander) {
            sendFlagsChunked(session, filterOutgoingFlags(sector, session, seededFlags));
        }

        // Intel tracker: seed active bounty/mission intel keys.
        intelTracker.pollRemoved(readBountyMissionIntelKeys(sector, session).keySet());
    }

    // ------------------------------------------------------------------ incoming dispatch

    private void handleIncoming(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg, boolean isCommander) {
        if (msg == null || msg.type == null) return;
        try {
            if (WorldStateProtocol.SURVEY_SYNC.equals(msg.type)) {
                if (!session.isSessionSharedSurveys()) return;
                List<SurveyEntry> remote = WorldStateProtocol.decodeSurveys(msg.get("s", ""));
                List<SurveyEntry> toApply = surveyTracker.applyRemote(remote);
                if (!toApply.isEmpty()) applySurveys(sector, toApply);
            } else if (WorldStateProtocol.MARKET_STATE.equals(msg.type)) {
                List<MarketState> remote = WorldStateProtocol.decodeMarkets(msg.get("m", ""));
                List<MarketState> toApply = marketTracker.applyRemote(remote);
                for (MarketState ms : toApply) {
                    // Commander only accepts Officer updates for player-owned colonies.
                    if (isCommander && !ms.playerOwned) continue;
                    applyMarketState(sector, ms);
                }
            } else if (WorldStateProtocol.STOCK_SYNC.equals(msg.type)) {
                if (MarketStockSync.excludesLegacy(sector, msg.get("mk", ""), msg.get("sm", ""))) return;
                if (isCommander) return; // Commander is authoritative for full stock snapshots.
                String mk = msg.get("mk", "");
                String sm = msg.get("sm", "");
                List<StockEntry> items = WorldStateProtocol.decodeStock(msg.get("st", ""));
                applyStockSnapshot(sector, mk, sm, items);
                stockTracker.seedBaseline(mk, sm, items);
            } else if (WorldStateProtocol.STOCK_DELTA.equals(msg.type)) {
                String mk = msg.get("mk", "");
                String sm = msg.get("sm", "");
                if (MarketStockSync.excludesLegacy(sector, mk, sm)) return;
                String txId = msg.get("tx", "");
                List<StockEntry> deltas = WorldStateProtocol.decodeStock(msg.get("d", ""));
                if (!deltas.isEmpty()) {
                    if (isCommander) {
                        StockConsistencyGuard.ClaimResult res = stockGuard.validateAndApplyDelta(mk, sm, txId, deltas);
                        if (res.duplicateTx) return;
                        if (!res.accepted.isEmpty()) {
                            applyStockDeltas(sector, mk, sm, res.accepted);
                            stockTracker.applyRemoteDeltas(mk, sm, res.accepted);
                        }
                        if (res.hadConflict && session != null) {
                            // Broadcast authoritative stock snapshot so no peer keeps duplicated items.
                            session.sendFleetState(WorldStateProtocol.stockSyncMessage(++seq, mk, sm, res.authoritativeSnapshot));
                        }
                    } else {
                        applyStockDeltas(sector, mk, sm, deltas);
                        stockTracker.applyRemoteDeltas(mk, sm, deltas);
                    }
                    forceColonyStockpileRefresh(sector, mk);
                }
            } else if (WorldStateProtocol.CRISIS_SYNC.equals(msg.type)) {
                if (isCommander) return; // Commander/Host is authoritative for colony crisis progress.
                List<CrisisState> remote = WorldStateProtocol.decodeCrises(msg.get("c", ""));
                List<CrisisState> toApply = crisisTracker.applyRemote(remote);
                if (!toApply.isEmpty()) applyCrises(sector, toApply);
            } else if (WorldStateProtocol.STORY_FLAGS.equals(msg.type)) {
                msg = MissionFlagFilter.filter(sector, session, msg);
                if (msg == null) return;
                List<FlagEntry> remote = WorldStateProtocol.decodeFlags(msg.get("f", ""));
                List<FlagEntry> toApply = flagTracker.applyRemote(remote);
                if (!toApply.isEmpty()) applyFlags(sector, toApply);
            } else if (WorldStateProtocol.INTEL_SYNC.equals(msg.type)) {
                msg = MissionFlagFilter.filter(sector, session, msg);
                if (msg == null) return;
                List<String> removed = WorldStateProtocol.decodeKeyList(msg.get("rm", ""));
                List<String> toRemove = intelTracker.applyRemoteRemoved(removed);
                if (!toRemove.isEmpty()) applyRemovedIntel(sector, toRemove);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer WorldStateSync: error handling " + msg.type + ": " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 1. Planet Surveys

    private void pollSurveys(SectorAPI sector, MultiplayerSession session) {
        try {
            List<SurveyEntry> changed = surveyTracker.pollLocal(readAllSurveys(sector));
            if (!changed.isEmpty()) sendSurveysChunked(session, changed);
        } catch (RuntimeException e) {
            // Skip tick on transient error.
        }
    }

    private void sendSurveysChunked(MultiplayerSession session, List<SurveyEntry> entries) {
        if (entries == null || entries.isEmpty()) return;
        for (int i = 0; i < entries.size(); i += SURVEY_CHUNK_SIZE) {
            int end = Math.min(entries.size(), i + SURVEY_CHUNK_SIZE);
            session.sendFleetState(WorldStateProtocol.surveyMessage(++seq, entries.subList(i, end)));
        }
    }

    private Map<String, Integer> readAllSurveys(SectorAPI sector) {
        Map<String, Integer> out = new LinkedHashMap<String, Integer>();
        List<StarSystemAPI> systems = sector.getStarSystems();
        if (systems == null) return out;
        for (StarSystemAPI sys : systems) {
            if (sys == null) continue;
            List<PlanetAPI> planets = sys.getPlanets();
            if (planets == null) continue;
            for (PlanetAPI p : planets) {
                if (p == null || p.isStar()) continue;
                MarketAPI m = p.getMarket();
                if (m == null || m.getId() == null || m.getSurveyLevel() == null) continue;
                out.put(m.getId(), Integer.valueOf(m.getSurveyLevel().ordinal()));
            }
        }
        return out;
    }

    private void applySurveys(SectorAPI sector, List<SurveyEntry> entries) {
        Map<String, MarketAPI> byId = new LinkedHashMap<String, MarketAPI>();
        List<StarSystemAPI> systems = sector.getStarSystems();
        if (systems != null) {
            for (StarSystemAPI sys : systems) {
                if (sys == null) continue;
                List<PlanetAPI> planets = sys.getPlanets();
                if (planets == null) continue;
                for (PlanetAPI p : planets) {
                    if (p == null || p.isStar()) continue;
                    MarketAPI m = p.getMarket();
                    if (m != null && m.getId() != null) byId.put(m.getId(), m);
                }
            }
        }
        MarketAPI.SurveyLevel[] levels = MarketAPI.SurveyLevel.values();
        for (SurveyEntry e : entries) {
            MarketAPI m = byId.get(e.marketId);
            if (m == null || e.level < 0 || e.level >= levels.length) continue;
            MarketAPI.SurveyLevel cur = m.getSurveyLevel();
            if (cur == null || cur.ordinal() < e.level) {
                MarketAPI.SurveyLevel target = levels[e.level];
                m.setSurveyLevel(target);
                if (target == MarketAPI.SurveyLevel.FULL) {
                    try {
                        List<com.fs.starfarer.api.campaign.econ.MarketConditionAPI> conds = m.getConditions();
                        if (conds != null) {
                            for (com.fs.starfarer.api.campaign.econ.MarketConditionAPI c : conds) {
                                if (c != null && c.requiresSurveying()) c.setSurveyed(true);
                            }
                        }
                        m.reapplyConditions();
                    } catch (RuntimeException ignored) {}
                }
            }
        }
    }

    private boolean systemsWasLinked = false;
    private float systemTimer = 0f;

    /**
     * Called every frame from the campaign loop: shares newly charted star systems while the Host allows
     * Shared Surveys. When the Host turns Shared Surveys back on, everything charted so far is shared.
     */
    public void advanceSystemDiscoveries(float amount, MultiplayerSession session) {
        if (saving || session == null) return;
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        if (!session.isLinked()) {
            if (systemsWasLinked) {
                systemDiscoveryTracker.reset();
                lastSharedSurveysEnabled = false;
                systemsWasLinked = false;
            }
            return;
        }
        try {
            boolean sharedNow = session.isSessionSharedSurveys();
            if (!systemsWasLinked || (sharedNow && !lastSharedSurveysEnabled)) {
                systemsWasLinked = true;
                systemDiscoveryTracker.reset();
                if (sharedNow) {
                    List<String> snap = systemDiscoveryTracker.snapshotAndSeed(readVisitedSystems(sector));
                    if (!snap.isEmpty()) session.send(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.systemDiscoveryMessage(snap));
                }
            }
            lastSharedSurveysEnabled = sharedNow;
            systemTimer += amount > 0f ? amount : 0.016f;
            if (systemTimer >= SURVEY_POLL_S) {
                systemTimer = 0f;
                if (sharedNow) pollVisitedSystems(sector, session);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not share charted star systems", e);
        }
    }

    private void pollVisitedSystems(SectorAPI sector, MultiplayerSession session) {
        try {
            List<String> newlyVisited = systemDiscoveryTracker.pollLocal(readVisitedSystems(sector));
            if (!newlyVisited.isEmpty()) {
                session.send(com.makethefuture.multiplayer.net.MultiplayerQolProtocol.systemDiscoveryMessage(newlyVisited));
            }
        } catch (RuntimeException ignored) {}
    }

    public void onRemoteSystemDiscoveries(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg) {
        if (sector == null || session == null || msg == null || !session.isSessionSharedSurveys()) return;
        List<String> ids = com.makethefuture.multiplayer.net.MultiplayerQolProtocol.decodeSystemDiscoveries(msg);
        List<String> toApply = systemDiscoveryTracker.applyRemote(ids);
        if (toApply.isEmpty()) return;
        Map<String, StarSystemAPI> byId = new LinkedHashMap<String, StarSystemAPI>();
        List<StarSystemAPI> systems = sector.getStarSystems();
        if (systems != null) {
            for (StarSystemAPI sys : systems) {
                if (sys != null && sys.getId() != null) byId.put(sys.getId(), sys);
            }
        }
        int newlyCharted = 0;
        String lastName = "";
        for (String id : toApply) {
            StarSystemAPI sys = byId.get(id);
            if (sys == null) continue;
            if (!sys.isEnteredByPlayer()) {
                sys.setEnteredByPlayer(true);
                newlyCharted++;
                lastName = sys.getName() != null ? sys.getName() : id;
            }
        }
        if (newlyCharted > 0 && newlyCharted <= 3) {
            try {
                com.fs.starfarer.api.campaign.CampaignUIAPI ui = sector.getCampaignUI();
                if (ui != null) {
                    String text = newlyCharted == 1
                            ? "Shared exploration: " + lastName + " charted"
                            : "Shared exploration: " + newlyCharted + " star systems charted";
                    MultiplayerChatUI.recordSystemNotice(text);
                    ui.addMessage(text, com.fs.starfarer.api.util.Misc.getHighlightColor());
                }
            } catch (RuntimeException ignored) {}
        }
    }

    private List<String> readVisitedSystems(SectorAPI sector) {
        List<String> out = new ArrayList<String>();
        List<StarSystemAPI> systems = sector.getStarSystems();
        if (systems == null) return out;
        for (StarSystemAPI sys : systems) {
            if (sys == null || sys.getId() == null) continue;
            if (sys.isEnteredByPlayer()) out.add(sys.getId());
        }
        return out;
    }

    // ------------------------------------------------------------------ 2. Markets & Colonies

    private void pollMarkets(SectorAPI sector, MultiplayerSession session, boolean isCommander) {
        try {
            List<MarketState> current = readAllMarkets(sector, !isCommander);
            List<MarketState> changed = marketTracker.pollChanges(current);
            if (!changed.isEmpty()) sendMarketsChunked(session, changed);
        } catch (RuntimeException e) {
            // Skip tick.
        }
    }

    private void sendMarketsChunked(MultiplayerSession session, List<MarketState> markets) {
        if (markets == null || markets.isEmpty()) return;
        for (int i = 0; i < markets.size(); i += MARKET_CHUNK_SIZE) {
            int end = Math.min(markets.size(), i + MARKET_CHUNK_SIZE);
            session.sendFleetState(WorldStateProtocol.marketStateMessage(++seq, markets.subList(i, end)));
        }
    }

    private List<MarketState> readAllMarkets(SectorAPI sector, boolean playerOwnedOnly) {
        List<MarketState> out = new ArrayList<MarketState>();
        EconomyAPI econ = sector.getEconomy();
        if (econ == null) return out;
        List<MarketAPI> markets = econ.getMarketsCopy();
        if (markets == null) return out;
        for (MarketAPI m : markets) {
            if (m == null || m.isPlanetConditionMarketOnly() || m.getId() == null) continue;
            if (playerOwnedOnly && !m.isPlayerOwned()) continue;
            out.add(snapshotMarket(m));
        }
        return out;
    }

    private MarketState snapshotMarket(MarketAPI m) {
        List<IndustryState> inds = new ArrayList<IndustryState>();
        List<Industry> list = m.getIndustries();
        if (list != null) {
            for (Industry ind : list) {
                if (ind == null || ind.getId() == null) continue;
                SpecialItemData sp = ind.getSpecialItem();
                inds.add(new IndustryState(
                        ind.getId(),
                        ind.getAICoreId(),
                        sp == null ? "" : sp.getId(),
                        sp == null ? "" : sp.getData(),
                        ind.isBuilding(),
                        ind.isUpgrading(),
                        ind.isImproved(),
                        ind.isDisrupted() ? ind.getDisruptedDays() : 0f));
            }
        }
        float stab = m.getStabilityValue();
        float tariff = m.getTariff() == null ? 0.3f : m.getTariff().getModifiedValue();
        SectorEntityToken primary = m.getPrimaryEntity();
        String primaryId = primary == null || primary.getId() == null ? "" : primary.getId();
        String colName = m.getName() == null ? "" : m.getName();
        float popGrowth = m.getPopulation() == null ? 0f : m.getPopulation().getWeightValue();
        float hazard = m.getHazardValue();
        float access = m.getAccessibilityMod() == null ? 0f : m.getAccessibilityMod().computeEffective(0f);
        boolean freePort = m.isFreePort();
        boolean incentives = m.isImmigrationIncentivesOn();
        float incCredits = m.getIncentiveCredits();
        AdminState admin = snapshotAdmin(m.getAdmin());
        return new MarketState(m.getId(), m.getFactionId(), m.isPlayerOwned(), m.getSize(), stab, tariff, inds,
                primaryId, colName, popGrowth, hazard, access, freePort, incentives, incCredits, admin);
    }

    private AdminState snapshotAdmin(PersonAPI p) {
        if (p == null) return AdminState.NONE;
        String id = p.getId() == null ? "" : p.getId();
        String name = p.getNameString() == null ? "" : p.getNameString();
        String aiCore = p.getAICoreId() == null ? "" : p.getAICoreId();
        String portrait = HumanPortraitBadgeController.originalPath(p) == null ? "" : HumanPortraitBadgeController.originalPath(p);
        Map<String, Float> skillsMap = new LinkedHashMap<String, Float>();
        try {
            MutableCharacterStatsAPI stats = p.getStats();
            if (stats != null && stats.getSkillsCopy() != null) {
                for (MutableCharacterStatsAPI.SkillLevelAPI sl : stats.getSkillsCopy()) {
                    if (sl == null || sl.getSkill() == null || sl.getLevel() <= 0f) continue;
                    skillsMap.put(sl.getSkill().getId(), Float.valueOf(sl.getLevel()));
                }
            }
        } catch (RuntimeException ignored) {}
        return new AdminState(id, name, aiCore, portrait, WorldStateProtocol.encodeAdminSkills(skillsMap), p.isPlayer(), p.isDefault());
    }

    private MarketAPI findOrFoundColonyMarket(SectorAPI sector, EconomyAPI econ, MarketState ms) {
        MarketAPI m = econ.getMarket(ms.marketId);
        if (m != null && !m.isPlanetConditionMarketOnly()) return m;
        if (!ms.playerOwned) return null;
        // 0.7.4: Colony founding sync — locate planet/entity and convert condition-only market into a live colony.
        SectorEntityToken target = null;
        if (!ms.primaryEntityId.isEmpty()) {
            target = sector.getEntityById(ms.primaryEntityId);
        }
        if (target == null) {
            List<StarSystemAPI> systems = sector.getStarSystems();
            if (systems != null) {
                for (StarSystemAPI sys : systems) {
                    if (sys == null) continue;
                    for (PlanetAPI p : sys.getPlanets()) {
                        if (p == null) continue;
                        if (ms.primaryEntityId.equals(p.getId())
                                || (p.getMarket() != null && ms.marketId.equals(p.getMarket().getId()))) {
                            target = p;
                            break;
                        }
                    }
                    if (target != null) break;
                }
            }
        }
        if (target == null || target.getMarket() == null) return null;
        MarketAPI founded = target.getMarket();
        founded.setPlanetConditionMarketOnly(false);
        founded.setPlayerOwned(true);
        if (!ms.factionId.isEmpty() && sector.getFaction(ms.factionId) != null) {
            founded.setFactionId(ms.factionId);
        }
        if (!ms.colonyName.isEmpty()) founded.setName(ms.colonyName);
        founded.setSize(Math.max(3, ms.size));
        if (econ.getMarket(founded.getId()) == null) {
            econ.addMarket(founded, true);
        }
        return founded;
    }

    private void applyMarketState(SectorAPI sector, MarketState ms) {
        EconomyAPI econ = sector.getEconomy();
        if (econ == null) return;
        MarketAPI m = findOrFoundColonyMarket(sector, econ, ms);
        if (m == null || m.isPlanetConditionMarketOnly()) return;

        if (!ms.colonyName.isEmpty() && !ms.colonyName.equals(m.getName())) {
            m.setName(ms.colonyName);
        }

        if (!ms.factionId.isEmpty() && !ms.factionId.equals(m.getFactionId()) && sector.getFaction(ms.factionId) != null) {
            m.setFactionId(ms.factionId);
        }
        if (m.isPlayerOwned() != ms.playerOwned) {
            m.setPlayerOwned(ms.playerOwned);
        }
        if (ms.size > 0 && m.getSize() != ms.size) {
            m.setSize(ms.size);
        }

        // Align stability and tariff cleanly via tagged flat modifiers (cleared on save/disconnect).
        if (m.getStability() != null) {
            m.getStability().unmodify(STAT_MOD_ID);
            float stabDiff = ms.stability - m.getStabilityValue();
            if (Math.abs(stabDiff) > 0.15f) {
                m.getStability().modifyFlat(STAT_MOD_ID, stabDiff, "Multiplayer sync");
                modifiedStatMarketIds.add(m.getId());
            }
        }
        if (m.getTariff() != null) {
            m.getTariff().unmodify(STAT_MOD_ID);
            float tariffDiff = ms.tariff - m.getTariff().getModifiedValue();
            if (Math.abs(tariffDiff) > 0.005f) {
                m.getTariff().modifyFlat(STAT_MOD_ID, tariffDiff, "Multiplayer sync");
                modifiedStatMarketIds.add(m.getId());
            }
        }
        // 0.7.4: Deep colony toggles, population growth, accessibility & administrator sync.
        if (m.isPlayerOwned()) {
            if (m.isFreePort() != ms.freePort) m.setFreePort(ms.freePort);
            if (m.isImmigrationIncentivesOn() != ms.immigrationIncentives) {
                m.setImmigrationIncentivesOn(Boolean.valueOf(ms.immigrationIncentives));
            }
            if (Math.abs(m.getIncentiveCredits() - ms.incentiveCredits) > 1f) {
                m.setIncentiveCredits(ms.incentiveCredits);
            }
            if (m.getPopulation() != null && ms.populationGrowth > 0f
                    && Math.abs(m.getPopulation().getWeightValue() - ms.populationGrowth) > 0.5f) {
                m.getPopulation().setWeight(ms.populationGrowth);
            }
            applyAdmin(sector, m, ms.admin);
        }
        if (m.getAccessibilityMod() != null && ms.accessibility != 0f) {
            m.getAccessibilityMod().unmodify(STAT_MOD_ID);
            float accDiff = ms.accessibility - m.getAccessibilityMod().computeEffective(0f);
            if (Math.abs(accDiff) > 0.02f) {
                m.getAccessibilityMod().modifyFlat(STAT_MOD_ID, accDiff, "Multiplayer sync");
                modifiedStatMarketIds.add(m.getId());
            }
        }

        // Industries / buildings sync.
        boolean industriesChanged = false;
        Set<String> wantedIds = new LinkedHashSet<String>();
        for (IndustryState is : ms.industries) {
            if (is.id.isEmpty()) continue;
            wantedIds.add(is.id);
            if (!m.hasIndustry(is.id)) {
                if (Global.getSettings() != null && Global.getSettings().getIndustrySpec(is.id) != null) {
                    m.addIndustry(is.id);
                    industriesChanged = true;
                }
            }
            Industry ind = m.getIndustry(is.id);
            if (ind != null) {
                String curCore = ind.getAICoreId() == null ? "" : ind.getAICoreId();
                if (!curCore.equals(is.aiCoreId)) {
                    ind.setAICoreId(is.aiCoreId.isEmpty() ? null : is.aiCoreId);
                    industriesChanged = true;
                }
                SpecialItemData curSp = ind.getSpecialItem();
                String curSpId = curSp == null || curSp.getId() == null ? "" : curSp.getId();
                String curSpData = curSp == null || curSp.getData() == null ? "" : curSp.getData();
                if (!curSpId.equals(is.specialItemId) || !curSpData.equals(is.specialItemData)) {
                    ind.setSpecialItem(is.specialItemId.isEmpty()
                            ? null
                            : new SpecialItemData(is.specialItemId, is.specialItemData.isEmpty() ? null : is.specialItemData));
                    industriesChanged = true;
                }
                if (ind.isImproved() != is.improved) {
                    ind.setImproved(is.improved);
                    industriesChanged = true;
                }
                if (is.upgrading && !ind.isUpgrading() && ind.canUpgrade()) {
                    ind.startUpgrading();
                    industriesChanged = true;
                } else if (!is.upgrading && ind.isUpgrading()) {
                    if (is.building) ind.cancelUpgrade();
                    else ind.finishBuildingOrUpgrading();
                    industriesChanged = true;
                } else if (!is.building && ind.isBuilding()) {
                    ind.finishBuildingOrUpgrading();
                    industriesChanged = true;
                }
                if (is.disruptedDays > 0.5f && !ind.isDisrupted()) {
                    ind.setDisrupted(is.disruptedDays);
                    industriesChanged = true;
                }
            }
        }
        List<String> toRemove = new ArrayList<String>();
        for (Industry existing : m.getIndustries()) {
            if (existing != null && existing.getId() != null && !wantedIds.contains(existing.getId())) {
                toRemove.add(existing.getId());
            }
        }
        for (String rid : toRemove) {
            m.removeIndustry(rid, MarketAPI.MarketInteractionMode.REMOTE, false);
            industriesChanged = true;
        }
        if (industriesChanged) {
            m.reapplyIndustries();
        }

        // Re-record actual post-apply state so our own tracker never echoes differences back.
        marketTracker.recordApplied(snapshotMarket(m));
    }

    // ------------------------------------------------------------------ 3. Submarket Stock & Colony Storage

    private void pollStocks(SectorAPI sector, MultiplayerSession session, boolean isCommander) {
        try {
            String locId = currentLocationId(sector);
            boolean locationChanged = !locId.equals(lastLocationId);
            if (locationChanged) lastLocationId = locId;

            List<MarketAPI> watched = watchedMarkets(sector);
            for (MarketAPI m : watched) {
                List<SubmarketAPI> subs = m.getSubmarketsCopy();
                if (subs == null) continue;
                for (SubmarketAPI sm : subs) {
                    if (sm == null || sm.getSpecId() == null) continue;
                    if (MarketStockSync.excludesLegacy(sector, m, sm)) continue;
                    CargoAPI cargo = sm.getCargoNullOk();
                    if (cargo == null) continue;
                    List<StockEntry> cur = readStock(cargo);
                    if (isCommander && (locationChanged || !stockTracker.hasBaseline(m.getId(), sm.getSpecId()))) {
                        stockTracker.seedBaseline(m.getId(), sm.getSpecId(), cur);
                        stockGuard.seed(m.getId(), sm.getSpecId(), cur);
                        session.sendFleetState(WorldStateProtocol.stockSyncMessage(++seq, m.getId(), sm.getSpecId(), cur));
                    } else {
                        List<StockEntry> deltas = stockTracker.pollDeltas(m.getId(), sm.getSpecId(), cur);
                        if (!deltas.isEmpty()) {
                            String txId = session.getLocalPeerId() + "-" + (++txCounter);
                            if (isCommander) stockGuard.validateAndApplyDelta(m.getId(), sm.getSpecId(), txId, deltas);
                            session.sendFleetState(WorldStateProtocol.stockDeltaMessage(++seq, m.getId(), sm.getSpecId(), deltas, txId));
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            // Skip tick.
        }
    }

    private void syncMarketSubmarketsInitial(MultiplayerSession session, MarketAPI m, boolean isCommander) {
        List<SubmarketAPI> subs = m.getSubmarketsCopy();
        if (subs == null) return;
        for (SubmarketAPI sm : subs) {
            if (sm == null || sm.getSpecId() == null) continue;
            if (MarketStockSync.excludesLegacy(Global.getSector(), m, sm)) continue;
            CargoAPI cargo = sm.getCargoNullOk();
            if (cargo == null) continue;
            List<StockEntry> cur = readStock(cargo);
            stockTracker.seedBaseline(m.getId(), sm.getSpecId(), cur);
            if (isCommander) {
                stockGuard.seed(m.getId(), sm.getSpecId(), cur);
                session.sendFleetState(WorldStateProtocol.stockSyncMessage(++seq, m.getId(), sm.getSpecId(), cur));
            }
        }
    }

    private List<MarketAPI> watchedMarkets(SectorAPI sector) {
        List<MarketAPI> out = new ArrayList<MarketAPI>();
        Set<String> seen = new LinkedHashSet<String>();
        EconomyAPI econ = sector.getEconomy();
        if (econ == null) return out;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        LocationAPI loc = pf == null ? null : pf.getContainingLocation();
        if (loc != null) {
            List<MarketAPI> locMarkets = econ.getMarkets(loc);
            if (locMarkets != null) {
                for (MarketAPI m : locMarkets) {
                    if (m != null && !m.isPlanetConditionMarketOnly() && m.getId() != null && seen.add(m.getId())) {
                        out.add(m);
                    }
                }
            }
        }
        List<MarketAPI> all = econ.getMarketsCopy();
        if (all != null) {
            for (MarketAPI m : all) {
                if (m != null && m.isPlayerOwned() && !m.isPlanetConditionMarketOnly()
                        && m.getId() != null && seen.add(m.getId())) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    private List<StockEntry> readStock(CargoAPI cargo) {
        Map<String, StockEntry> agg = new LinkedHashMap<String, StockEntry>();
        List<CargoStackAPI> stacks = cargo.getStacksCopy();
        if (stacks != null) {
            for (CargoStackAPI st : stacks) {
                if (st == null || st.isNull() || st.getType() == null) continue;
                int qty = Math.round(st.getSize());
                if (qty <= 0) continue;
                String type = st.getType().name();
                String id = "";
                String data = "";
                if (st.isCommodityStack()) {
                    id = st.getCommodityId();
                } else if (st.isSpecialStack()) {
                    SpecialItemData sp = st.getSpecialDataIfSpecial();
                    if (sp != null) {
                        id = sp.getId();
                        data = sp.getData() == null ? "" : sp.getData();
                    }
                } else if (st.getData() instanceof String) {
                    id = (String) st.getData();
                }
                if (id == null || id.isEmpty()) continue;
                StockEntry e = new StockEntry('i', type, id, data, qty);
                StockEntry prev = agg.get(e.key());
                if (prev == null) agg.put(e.key(), e);
                else agg.put(e.key(), new StockEntry('i', type, id, data, prev.qty + qty));
            }
        }
        FleetDataAPI ships = cargo.getMothballedShips();
        if (ships != null) {
            List<FleetMemberAPI> members = ships.getMembersListCopy();
            if (members != null) {
                for (FleetMemberAPI fm : members) {
                    if (fm == null || fm.isFighterWing()) continue;
                    String vid = fm.getVariant() == null ? "" : fm.getVariant().getHullVariantId();
                    String hid = fm.getHullId() == null ? "" : fm.getHullId();
                    if (vid.isEmpty() && hid.isEmpty()) continue;
                    StockEntry e = new StockEntry('s', vid, hid, "", 1);
                    StockEntry prev = agg.get(e.key());
                    if (prev == null) agg.put(e.key(), e);
                    else agg.put(e.key(), new StockEntry('s', vid, hid, "", prev.qty + 1));
                }
            }
        }
        return new ArrayList<StockEntry>(agg.values());
    }

    private void applyStockSnapshot(SectorAPI sector, String marketId, String submarketId, List<StockEntry> items) {
        SubmarketAPI sm = findSubmarket(sector, marketId, submarketId);
        if (sm == null) return;
        CargoAPI cargo = sm.getCargo();
        if (cargo == null) return;
        cargo.clear();
        FleetDataAPI ships = cargo.getMothballedShips();
        if (ships != null) {
            for (FleetMemberAPI fm : new ArrayList<FleetMemberAPI>(ships.getMembersListCopy())) {
                ships.removeFleetMember(fm);
            }
        }
        for (StockEntry e : items) {
            if (e.qty > 0) applySingleStockDelta(cargo, e);
        }
    }

    private void applyStockDeltas(SectorAPI sector, String marketId, String submarketId, List<StockEntry> deltas) {
        SubmarketAPI sm = findSubmarket(sector, marketId, submarketId);
        if (sm == null) return;
        CargoAPI cargo = sm.getCargo();
        if (cargo == null) return;
        for (StockEntry d : deltas) {
            applySingleStockDelta(cargo, d);
        }
    }

    private void applySingleStockDelta(CargoAPI cargo, StockEntry e) {
        try {
            if (e.kind == 'i') {
                CargoItemType type = CargoItemType.valueOf(e.type);
                Object data = (type == CargoItemType.SPECIAL)
                        ? new SpecialItemData(e.id, e.data.isEmpty() ? null : e.data)
                        : e.id;
                if (e.qty > 0) {
                    cargo.addItems(type, data, e.qty);
                } else if (e.qty < 0) {
                    cargo.removeItems(type, data, -e.qty);
                }
            } else if (e.kind == 's') {
                FleetDataAPI ships = cargo.getMothballedShips();
                if (ships == null) return;
                if (e.qty > 0) {
                    String variantId = e.type.isEmpty() ? (e.id + "_Hull") : e.type;
                    for (int i = 0; i < e.qty; i++) {
                        try {
                            FleetMemberAPI fm = Global.getFactory().createFleetMember(FleetMemberType.SHIP, variantId);
                            if (fm != null) ships.addFleetMember(fm);
                        } catch (RuntimeException ignored) {
                            break;
                        }
                    }
                } else if (e.qty < 0) {
                    int toRemove = -e.qty;
                    for (FleetMemberAPI fm : new ArrayList<FleetMemberAPI>(ships.getMembersListCopy())) {
                        if (toRemove <= 0) break;
                        String vid = fm.getVariant() == null ? "" : fm.getVariant().getHullVariantId();
                        String hid = fm.getHullId() == null ? "" : fm.getHullId();
                        if ((!e.type.isEmpty() && e.type.equals(vid)) || (!e.id.isEmpty() && e.id.equals(hid))) {
                            ships.removeFleetMember(fm);
                            toRemove--;
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Unknown modded item/ship; safely skip.
        }
    }

    private SubmarketAPI findSubmarket(SectorAPI sector, String marketId, String submarketId) {
        EconomyAPI econ = sector.getEconomy();
        if (econ == null || marketId == null || marketId.isEmpty()) return null;
        MarketAPI m = econ.getMarket(marketId);
        return m == null ? null : m.getSubmarket(submarketId);
    }

    // ------------------------------------------------------------------ 4. Story Flags & Bounty/Mission Intel

    private void pollFlagsAndIntel(SectorAPI sector, MultiplayerSession session) {
        try {
            MissionScopeClassifier.refresh(sector);
            List<FlagEntry> changedFlags = flagTracker.pollChanges(readSyncableFlags(sector));
            if (session != null) changedFlags = filterOutgoingFlags(sector, session, changedFlags);
            if (!changedFlags.isEmpty()) sendFlagsChunked(session, changedFlags);

            List<String> removedIntel = intelTracker.pollRemoved(readBountyMissionIntelKeys(sector, session).keySet());
            if (session != null) removedIntel.removeIf(key -> !broadcastableIntel.contains(key));
            if (!removedIntel.isEmpty()) {
                session.sendFleetState(WorldStateProtocol.intelSyncMessage(++seq, removedIntel));
            }
        } catch (RuntimeException e) {
            // Skip tick.
        }
    }

    /** Same rules the receiver applies to STORY_FLAGS, so rejected flags are never sent. */
    private static List<FlagEntry> filterOutgoingFlags(SectorAPI sector, MultiplayerSession session, List<FlagEntry> flags) {
        boolean hostSide = session.isHostSide();
        List<FlagEntry> allowed = new ArrayList<FlagEntry>();
        for (FlagEntry f : flags) {
            if (f == null) continue;
            if (!MissionFlagFilter.allowedFlag(sector, "sector", f.key, hostSide)) continue;
            if (hostSide && MissionScopeClassifier.isGateUnlock(f.key)) continue;
            allowed.add(f);
        }
        return allowed;
    }

    private void sendFlagsChunked(MultiplayerSession session, List<FlagEntry> flags) {
        if (flags == null || flags.isEmpty()) return;
        for (int i = 0; i < flags.size(); i += FLAG_CHUNK_SIZE) {
            int end = Math.min(flags.size(), i + FLAG_CHUNK_SIZE);
            session.sendFleetState(WorldStateProtocol.storyFlagsMessage(++seq, flags.subList(i, end)));
        }
    }

    private Map<String, FlagEntry> readSyncableFlags(SectorAPI sector) {
        Map<String, FlagEntry> out = new LinkedHashMap<String, FlagEntry>();
        MemoryAPI mem = sector.getMemoryWithoutUpdate();
        if (mem == null) return out;
        Collection<String> keys = mem.getKeys();
        if (keys == null) return out;
        for (String key : keys) {
            if (!WorldStateProtocol.isSyncableMemoryKey(key)) continue;
            float exp = mem.getExpire(key);
            // Skip short-lived transient rule flags (0..1 day); keep persistent (<0) or multi-day (>1) flags.
            if (exp >= 0f && exp <= 1f) continue;
            Object val = mem.get(key);
            if (val == null) continue;
            if (val instanceof Boolean) {
                out.put(key, new FlagEntry(key, 'b', ((Boolean) val).booleanValue() ? "1" : "0"));
            } else if (val instanceof Integer || val instanceof Long) {
                out.put(key, new FlagEntry(key, 'i', String.valueOf(((Number) val).longValue())));
            } else if (val instanceof Float || val instanceof Double) {
                double d = ((Number) val).doubleValue();
                if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                    out.put(key, new FlagEntry(key, 'f', String.valueOf((float) d)));
                }
            } else if (val instanceof String) {
                String s = (String) val;
                if (s.length() <= 128) {
                    out.put(key, new FlagEntry(key, 's', s));
                }
            }
        }
        return out;
    }

    private void applyFlags(SectorAPI sector, List<FlagEntry> entries) {
        MemoryAPI mem = sector.getMemoryWithoutUpdate();
        if (mem == null) return;
        for (FlagEntry e : entries) {
            try {
                if (e.type == 'u') {
                    mem.unset(e.key);
                } else if (e.type == 'b') {
                    mem.set(e.key, Boolean.valueOf("1".equals(e.value) || "true".equalsIgnoreCase(e.value)));
                } else if (e.type == 'i') {
                    mem.set(e.key, Long.valueOf(Long.parseLong(e.value)));
                } else if (e.type == 'f') {
                    mem.set(e.key, Float.valueOf(com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(e.value)));
                } else if (e.type == 's') {
                    mem.set(e.key, e.value);
                }
            } catch (RuntimeException ignored) {
                // Skip malformed entry.
            }
        }
    }

    private Map<String, IntelInfoPlugin> readBountyMissionIntelKeys(SectorAPI sector) {
        return readBountyMissionIntelKeys(sector, null);
    }

    /**
     * With a session, tracks intel that either the local side or the Host may remove, so a guest still applies
     * the Host's story intel removals. Null reads every entry for applying an incoming, already filtered removal.
     */
    private Map<String, IntelInfoPlugin> readBountyMissionIntelKeys(SectorAPI sector, MultiplayerSession session) {
        Map<String, IntelInfoPlugin> out = new LinkedHashMap<String, IntelInfoPlugin>();
        IntelManagerAPI im = sector.getIntelManager();
        if (im == null) return out;
        List<IntelInfoPlugin> all = im.getIntel();
        if (all == null) return out;
        for (IntelInfoPlugin info : all) {
            if (info == null || info.isHidden() || info.shouldRemoveIntel()) continue;
            if (info instanceof PartnerIntelPlugin) continue;
            Set<String> tags = info.getIntelTags(null);
            if (tags == null) continue;
            boolean relevant = tags.contains("Bounties") || tags.contains("Missions") || tags.contains("Accepted");
            if (!relevant) continue;
            // allowedRemoval also excludes SharedMissionIntelPlugin and PartnerIntelPlugin.
            boolean broadcastable = false;
            if (session != null) {
                broadcastable = MissionFlagFilter.allowedRemoval(sector, info, session.isHostSide());
                if (!broadcastable && !MissionFlagFilter.allowedRemoval(sector, info, true)) continue;
            }
            String factionId = info.getFactionForUIColors() == null ? "" : info.getFactionForUIColors().getId();
            String key = info.getClass().getSimpleName() + "|" + factionId + "|" + tags.size();
            if (!out.containsKey(key)) {
                out.put(key, info);
                if (session != null) {
                    if (broadcastable) broadcastableIntel.add(key);
                    else broadcastableIntel.remove(key);
                }
            }
        }
        return out;
    }

    private void applyRemovedIntel(SectorAPI sector, List<String> keys) {
        IntelManagerAPI im = sector.getIntelManager();
        if (im == null) return;
        Map<String, IntelInfoPlugin> current = readBountyMissionIntelKeys(sector);
        for (String k : keys) {
            IntelInfoPlugin info = current.get(k);
            if (info != null) {
                im.removeIntel(info);
            }
        }
    }

    private String currentLocationId(SectorAPI sector) {
        CampaignFleetAPI pf = sector.getPlayerFleet();
        LocationAPI loc = pf == null ? null : pf.getContainingLocation();
        return loc == null || loc.getId() == null ? "" : loc.getId();
    }

    private void applyAdmin(SectorAPI sector, MarketAPI m, AdminState as) {
        if (as == null || (as.isDefault && as.id.isEmpty() && as.aiCoreId.isEmpty() && !as.isPlayer)) return;
        try {
            if (as.isPlayer) {
                // 0.10.0: Per-player Colony Governor cap is handled by MarketEconomySyncController
                // using governorPeerId so a remote player's colony never counts against our cap.
                return;
            }
            PersonAPI cur = m.getAdmin();
            if (cur != null && !as.id.isEmpty() && as.id.equals(cur.getId())) {
                syncAdminSkills(cur, as);
                return;
            }
            // Reuse existing matching officer/admin if already present to prevent character duplication.
            PersonAPI reuse = null;
            if (!as.id.isEmpty() && sector.getCharacterData() != null
                    && sector.getCharacterData().getAdmins() != null) {
                for (com.fs.starfarer.api.characters.AdminData ad : sector.getCharacterData().getAdmins()) {
                    if (ad != null && ad.getPerson() != null && as.id.equals(ad.getPerson().getId())) {
                        reuse = ad.getPerson();
                        break;
                    }
                }
            }
            if (reuse == null && Global.getFactory() != null) {
                reuse = Global.getFactory().createPerson();
                if (!as.id.isEmpty()) reuse.setId(as.id);
                if (!as.name.isEmpty()) {
                    int sp = as.name.indexOf(' ');
                    String first = sp > 0 ? as.name.substring(0, sp) : as.name;
                    String last = sp > 0 ? as.name.substring(sp + 1) : "";
                    reuse.setName(new FullName(first, last, FullName.Gender.ANY));
                }
                if (!as.aiCoreId.isEmpty()) reuse.setAICoreId(as.aiCoreId);
                if (!as.portrait.isEmpty()) reuse.setPortraitSprite(HumanPortraitBadgeController.unwrapOriginalPath(as.portrait));
                if (m.getFactionId() != null) reuse.setFaction(m.getFactionId());
            }
            if (reuse != null) {
                syncAdminSkills(reuse, as);
                m.setAdmin(reuse);
            }
        } catch (RuntimeException ignored) {}
    }

    private void syncAdminSkills(PersonAPI p, AdminState as) {
        if (p == null || as == null || as.skills.isEmpty()) return;
        MutableCharacterStatsAPI stats = p.getStats();
        if (stats == null) return;
        for (Map.Entry<String, Float> e : WorldStateProtocol.decodeAdminSkills(as.skills).entrySet()) {
            String skillId = e.getKey();
            float lvl = e.getValue().floatValue();
            if (Math.abs(stats.getSkillLevel(skillId) - lvl) > 0.1f) {
                stats.setSkillLevel(skillId, lvl);
            }
        }
    }

    private void forceColonyStockpileRefresh(SectorAPI sector, String marketId) {
        try {
            EconomyAPI econ = sector.getEconomy();
            if (econ == null || marketId == null || marketId.isEmpty()) return;
            MarketAPI m = econ.getMarket(marketId);
            if (m != null && m.isPlayerOwned()) {
                econ.forceStockpileUpdate(m);
            }
        } catch (RuntimeException ignored) {}
    }

    /** 0.7.4: Colony patrol fleets follow Per-Region Authority so they never double-spawn. */
    public static boolean isColonyPatrolAuthority(MultiplayerSession session, String locationId) {
        if (session == null || !session.isLinked()) return true;
        return session.isRegionAuthorityForLocation(locationId);
    }

    private void pollCrises(SectorAPI sector, MultiplayerSession session, boolean isCommander) {
        if (!isCommander) return;
        try {
            List<CrisisState> current = readActiveCrises(sector);
            List<CrisisState> changed = crisisTracker.pollChanges(current);
            if (!changed.isEmpty()) {
                session.sendFleetState(WorldStateProtocol.crisisSyncMessage(++seq, changed));
            }
        } catch (RuntimeException ignored) {}
    }

    private List<CrisisState> readActiveCrises(SectorAPI sector) {
        List<CrisisState> out = new ArrayList<CrisisState>();
        IntelManagerAPI im = sector.getIntelManager();
        if (im == null) return out;
        List<IntelInfoPlugin> all = im.getIntel();
        if (all == null) return out;
        for (IntelInfoPlugin info : all) {
            if (!(info instanceof BaseEventIntel)) continue;
            BaseEventIntel ev = (BaseEventIntel) info;
            if (ev.isEnded() || ev.isEnding()) continue;
            String id = ev.getClass().getSimpleName();
            int prog = ev.getProgress();
            int max = Math.max(1, ev.getMaxProgress());
            String stage = ev.getLastActiveStage(true) == null ? "" : String.valueOf(ev.getLastActiveStage(true).id);
            String title = ev.getSmallDescriptionTitle();
            out.add(new CrisisState(id, prog, max, stage, true, title == null || title.isEmpty() ? id : title));
        }
        return out;
    }

    private void applyCrises(SectorAPI sector, List<CrisisState> crises) {
        IntelManagerAPI im = sector.getIntelManager();
        if (im == null) return;
        List<IntelInfoPlugin> all = im.getIntel();
        if (all == null) return;
        for (CrisisState cs : crises) {
            for (IntelInfoPlugin info : all) {
                if (!(info instanceof BaseEventIntel)) continue;
                BaseEventIntel ev = (BaseEventIntel) info;
                if (cs.eventId.equals(ev.getClass().getSimpleName())) {
                    if (ev.getProgress() != cs.progress) {
                        ev.setProgress(cs.progress);
                    }
                    break;
                }
            }
        }
    }
}
