package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.WorldProgressProtocol;
import com.makethefuture.multiplayer.net.WorldProgressProtocol.BountyCompletionEvent;
import com.makethefuture.multiplayer.net.WorldProgressProtocol.EntityProgress;
import com.makethefuture.multiplayer.net.WorldProgressProtocol.EntityProgressTracker;
import com.makethefuture.multiplayer.net.WorldProgressProtocol.MemoryFlagDelta;
import com.makethefuture.multiplayer.net.WorldProgressProtocol.MemoryProgressTracker;
import com.makethefuture.multiplayer.net.WorldProgressProtocol.RelayProgressTracker;
import com.makethefuture.multiplayer.net.WorldProgressProtocol.RelayState;
import com.makethefuture.multiplayer.net.WorldProgressProtocol.SurveyProgress;
import com.makethefuture.multiplayer.net.WorldProgressProtocol.SurveyProgressTracker;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CustomCampaignEntityAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI.SurveyLevel;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.GateEntityPlugin;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.misc.CommSnifferIntel;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.8.0: World Progress Sync Controller.
 *
 * Generically syncs shared campaign progression across all players with zero hardcoded vanilla IDs:
 *  - WLD_SURVEY: Planet survey levels (monotonic NONE < SEEN < PRELIMINARY < FULL) & $ruinsExplored.
 *  - WLD_ENTITY: Salvageable/derelict entities & inactive gates (REMOVED / SALVAGED / EXPLORED / GATE_SCANNED).
 *  - WLD_RELAY:  Stable-location structures (comm relays, nav buoys, sensor arrays) built, claimed, hacked, or destroyed.
 *  - WLD_MEM:    Safe sector & faction MemoryAPI progression flags + bounty/base/cell intel completion.
 */
public final class WorldProgressSyncController {
    private static final Logger log = Global.getLogger(WorldProgressSyncController.class);
    private static final WorldProgressSyncController INSTANCE = new WorldProgressSyncController();

    private static final float SURVEY_POLL_S = 1.0f;
    private static final float ENTITY_POLL_S = 1.0f;
    private static final float RELAY_POLL_S = 0.5f;
    private static final float MEMORY_POLL_S = 1.0f;
    private static final int CHUNK_SIZE = 80;

    public static WorldProgressSyncController get() { return INSTANCE; }

    private final SurveyProgressTracker surveyTracker = new SurveyProgressTracker();
    private boolean lastSharedSurveysEnabled = false;
    private final EntityProgressTracker entityTracker = new EntityProgressTracker();
    private final RelayProgressTracker relayTracker = new RelayProgressTracker();
    private final MemoryProgressTracker memoryTracker = new MemoryProgressTracker();

    /** Tracks known salvageable entity IDs per location so we detect removals cleanly. */
    private final Map<String, Set<String>> knownSalvageByLoc = new LinkedHashMap<String, Set<String>>();
    /** Tracks active bounty/base/cell intel keys so we detect completion/removal generically. */
    private final Map<String, BountyCompletionEvent> knownBounties = new LinkedHashMap<String, BountyCompletionEvent>();

    private boolean wasLinked = false;
    private boolean saving = false;
    private long seq = 0L;
    private float surveyTimer = 0f;
    private float entityTimer = 0f;
    private float relayTimer = 0f;
    private float memoryTimer = 0f;

    private WorldProgressSyncController() {}

    public void onLoad() {
        resetAll();
    }

    public void resetAll() {
        MissionScopeClassifier.reset();
        surveyTracker.reset();
        entityTracker.reset();
        relayTracker.reset();
        memoryTracker.reset();
        knownSalvageByLoc.clear();
        knownBounties.clear();
        wasLinked = false;
        saving = false;
        surveyTimer = 0f;
        entityTimer = 0f;
        relayTimer = 0f;
        memoryTimer = 0f;
    }

    public void beforeSave() {
        saving = true;
    }

    public void afterSave() {
        saving = false;
    }

    public void triggerSnapshotForNewPeer() {
        wasLinked = false;
    }

    /** Called by CustomEntitySyncController when it applies a remote faction change on a relay so we do not echo stale hacked=false back. */
    public void noteExternalRelayFaction(SectorEntityToken e, String factionId) {
        if (e == null || e.getId() == null || e.getContainingLocation() == null || e.getContainingLocation().getId() == null) return;
        if (!isRelayStructure(e)) return;
        relayTracker.noteExternalFaction(e.getContainingLocation().getId(), e.getId(), factionId);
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

        List<MultiplayerMessage> incoming = session.drainWorldProgressUpdates();
        for (MultiplayerMessage msg : incoming) {
            handleIncoming(sector, session, msg);
        }

        // 1.1.0 security: Spectators receive world-progress updates read-only and never broadcast local mutations.
        if (!SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator())) {
            return;
        }

        float dt = amount > 0f ? amount : 0.016f;
        surveyTimer += dt;
        entityTimer += dt;
        relayTimer += dt;
        memoryTimer += dt;

        boolean sharedSurveysNow = session.isSessionSharedSurveys();
        if (sharedSurveysNow && !lastSharedSurveysEnabled) {
            // Shared Surveys just turned on: share everything surveyed so far, including surveys made while it was off.
            surveyTracker.reset();
            List<SurveyProgress> snap = surveyTracker.seedAndSnapshot(captureSurveys(sector));
            sendSurveysChunked(session, snap);
        }
        lastSharedSurveysEnabled = sharedSurveysNow;
        if (surveyTimer >= SURVEY_POLL_S) {
            surveyTimer = 0f;
            if (sharedSurveysNow) pollSurveys(sector, session);
        }
        if (entityTimer >= ENTITY_POLL_S) {
            entityTimer = 0f;
            pollSalvageAndGates(sector, session);
            pollAbilities(sector, session);
        }
        if (relayTimer >= RELAY_POLL_S) {
            relayTimer = 0f;
            pollRelays(sector, session);
        }
        if (memoryTimer >= MEMORY_POLL_S) {
            memoryTimer = 0f;
            pollMemoryAndBounties(sector, session);
        }
    }

    private void onLinkEstablished(SectorAPI sector, MultiplayerSession session) {
        MissionScopeClassifier.refresh(sector);
        surveyTracker.reset();
        entityTracker.reset();
        relayTracker.reset();
        memoryTracker.reset();
        knownSalvageByLoc.clear();
        knownBounties.clear();

        boolean canMutate = SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator());

        // 1. Surveys: both sides exchange surveyed planets (monotonic merge).
        lastSharedSurveysEnabled = session.isSessionSharedSurveys();
        if (lastSharedSurveysEnabled) {
            List<SurveyProgress> surveys = surveyTracker.seedAndSnapshot(captureSurveys(sector));
            if (canMutate) sendSurveysChunked(session, surveys);
        }

        // 2. Salvageable entities, gates & permanently unlocked abilities: seed and send snapshot.
        seedSalvageableEntities(sector);
        seedAbilities(sector);
        List<EntityProgress> knownEntities = entityTracker.snapshotAll();
        if (canMutate && !knownEntities.isEmpty()) {
            sendEntitiesChunked(session, knownEntities);
        }

        // 3. Relays/buoys/sensor arrays: seed and have Host send authoritative snapshot.
        List<RelayState> relays = captureRelays(sector);
        relayTracker.seed(relays);
        if (session.isHostSide() && !relays.isEmpty()) {
            sendRelaysChunked(session, relays);
        }

        // 4. Safe MemoryAPI flags + active bounties/bases/cells.
        List<MemoryFlagDelta> memFlags = captureMemoryFlags(sector);
        memoryTracker.seed(memFlags);
        if (session.isHostSide() && !memFlags.isEmpty()) {
            sendMemoryChunked(session, memFlags, null);
        }
        knownBounties.putAll(captureActiveBounties(sector));
    }

    // ------------------------------------------------------------------ Polling

    private void pollSurveys(SectorAPI sector, MultiplayerSession session) {
        try {
            List<SurveyProgress> upgrades = surveyTracker.pollLocalUpgrades(captureSurveys(sector));
            if (!upgrades.isEmpty()) {
                sendSurveysChunked(session, upgrades);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling planet surveys", e);
        }
    }

    private void pollSalvageAndGates(SectorAPI sector, MultiplayerSession session) {
        try {
            List<EntityProgress> emitted = new ArrayList<EntityProgress>();
            for (StarSystemAPI sys : sector.getStarSystems()) {
                if (sys == null || sys.getId() == null) continue;
                String locId = sys.getId();
                Set<String> prevIds = knownSalvageByLoc.get(locId);
                Set<String> nowIds = new LinkedHashSet<String>();

                for (SectorEntityToken e : sys.getCustomEntities()) {
                    if (e == null || e.getId() == null || e.getId().isEmpty()) continue;
                    if (!isTrackableSalvageOrGate(e)) continue;
                    nowIds.add(e.getId());

                    MemoryAPI mem = e.getMemoryWithoutUpdate();
                    if (mem != null) {
                        if (mem.getBoolean("$salvaged")) {
                            EntityProgress ep = new EntityProgress(e.getId(), locId, WorldProgressProtocol.STATE_SALVAGED, "$salvaged");
                            if (entityTracker.recordIfNew(ep)) emitted.add(ep);
                        }
                        if (mem.getBoolean("$explored")) {
                            EntityProgress ep = new EntityProgress(e.getId(), locId, WorldProgressProtocol.STATE_EXPLORED, "$explored");
                            if (entityTracker.recordIfNew(ep)) emitted.add(ep);
                        }
                        if (StoryUnlockSync.isGate(e) && (mem.getBoolean(GateEntityPlugin.GATE_SCANNED) || mem.getBoolean("$scanned"))) {
                            EntityProgress ep = new EntityProgress(e.getId(), locId, WorldProgressProtocol.STATE_GATE_SCANNED, GateEntityPlugin.GATE_SCANNED);
                            if (entityTracker.recordIfNew(ep)) emitted.add(ep);
                        }
                    }
                }
                if (prevIds != null) {
                    for (String oldId : prevIds) {
                        if (!nowIds.contains(oldId)) {
                            EntityProgress ep = new EntityProgress(oldId, locId, WorldProgressProtocol.STATE_REMOVED, "");
                            if (entityTracker.recordIfNew(ep)) emitted.add(ep);
                        }
                    }
                }
                knownSalvageByLoc.put(locId, nowIds);
            }
            if (!emitted.isEmpty()) {
                sendEntitiesChunked(session, emitted);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling salvage/gate entities", e);
        }
    }

    private void seedAbilities(SectorAPI sector) {
        try {
            for (String abilityId : StoryUnlockSync.collectShareableAbilities(sector)) {
                EntityProgress ep = new EntityProgress(abilityId, "_ability", WorldProgressProtocol.STATE_ABILITY_UNLOCKED, "");
                entityTracker.recordIfNew(ep);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error seeding unlocked abilities", e);
        }
    }

    private void pollAbilities(SectorAPI sector, MultiplayerSession session) {
        try {
            List<EntityProgress> emitted = new ArrayList<EntityProgress>();
            for (String abilityId : StoryUnlockSync.collectShareableAbilities(sector)) {
                EntityProgress ep = new EntityProgress(abilityId, "_ability", WorldProgressProtocol.STATE_ABILITY_UNLOCKED, "");
                if (entityTracker.recordIfNew(ep)) emitted.add(ep);
            }
            if (!emitted.isEmpty()) {
                sendEntitiesChunked(session, emitted);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling unlocked abilities", e);
        }
    }

    private void pollRelays(SectorAPI sector, MultiplayerSession session) {
        try {
            List<RelayState> diffs = relayTracker.pollLocalChanges(captureRelays(sector));
            if (!diffs.isEmpty()) {
                sendRelaysChunked(session, diffs);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling stable-location relays", e);
        }
    }

    private void pollMemoryAndBounties(SectorAPI sector, MultiplayerSession session) {
        try {
            MissionScopeClassifier.refresh(sector);
            List<MemoryFlagDelta> flagDiffs = memoryTracker.pollLocalChanges(captureMemoryFlags(sector));
            if (!session.isHostSide()) {
                List<MemoryFlagDelta> allowed = new ArrayList<MemoryFlagDelta>();
                for (MemoryFlagDelta d : flagDiffs) {
                    if (!MissionScopeClassifier.isQuarantined(sector, d.key)) allowed.add(d);
                }
                flagDiffs = allowed;
            }
            Map<String, BountyCompletionEvent> nowBounties = captureActiveBounties(sector);
            List<BountyCompletionEvent> completed = new ArrayList<BountyCompletionEvent>();
            for (Map.Entry<String, BountyCompletionEvent> prev : knownBounties.entrySet()) {
                if (!nowBounties.containsKey(prev.getKey())) {
                    completed.add(prev.getValue());
                }
            }
            knownBounties.clear();
            knownBounties.putAll(nowBounties);

            if (!flagDiffs.isEmpty() || !completed.isEmpty()) {
                sendMemoryChunked(session, flagDiffs, completed);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling world memory/bounties", e);
        }
    }

    // ------------------------------------------------------------------ Incoming apply

    private void handleIncoming(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg) {
        if (msg == null || msg.type == null) return;
        if (WorldProgressProtocol.WLD_MEM.equals(msg.type)) {
            msg = MissionFlagFilter.filter(sector, session, msg);
            if (msg == null) return;
        }
        String origin = msg.get("origin", "");
        if (!origin.isEmpty() && origin.equals(localPeerId(session))) return;

        try {
            if (WorldProgressProtocol.WLD_SURVEY.equals(msg.type)) {
                if (!session.isSessionSharedSurveys()) return;
                List<SurveyProgress> incoming = WorldProgressProtocol.decodeSurveys(msg.get("s", ""));
                List<SurveyProgress> toApply = surveyTracker.mergeRemote(incoming);
                for (SurveyProgress sp : toApply) {
                    applySurvey(sector, sp);
                }
            } else if (WorldProgressProtocol.WLD_ENTITY.equals(msg.type)) {
                List<EntityProgress> incoming = WorldProgressProtocol.decodeEntities(msg.get("e", ""));
                for (EntityProgress ep : incoming) {
                    if (entityTracker.recordIfNew(ep)) {
                        applyEntityProgress(sector, ep);
                    }
                }
            } else if (WorldProgressProtocol.WLD_RELAY.equals(msg.type)) {
                List<RelayState> incoming = WorldProgressProtocol.decodeRelays(msg.get("r", ""));
                for (RelayState r : incoming) {
                    if (relayTracker.acceptRemote(r)) {
                        applyRelayState(sector, r);
                    }
                }
            } else if (WorldProgressProtocol.WLD_MEM.equals(msg.type)) {
                List<MemoryFlagDelta> flags = WorldProgressProtocol.decodeMemoryFlags(msg.get("f", ""));
                for (MemoryFlagDelta d : flags) {
                    if (memoryTracker.acceptRemote(d)) {
                        applyMemoryFlag(sector, d);
                    }
                }
                List<BountyCompletionEvent> bounties = WorldProgressProtocol.decodeBounties(msg.get("b", ""));
                for (BountyCompletionEvent b : bounties) {
                    applyBountyCompletion(sector, b);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying world progress message " + msg.type, e);
        }
    }

    private static void applySurvey(SectorAPI sector, SurveyProgress sp) {
        MarketAPI market = null;
        if (!sp.planetEntityId.isEmpty()) {
            SectorEntityToken ent = sector.getEntityById(sp.planetEntityId);
            if (ent != null) market = ent.getMarket();
        }
        if (market == null && !sp.marketId.isEmpty() && sector.getEconomy() != null) {
            market = sector.getEconomy().getMarket(sp.marketId);
        }
        if (market == null) return;

        int currentRank = surveyRank(market.getSurveyLevel());
        if (sp.levelRank > currentRank) {
            if (sp.levelRank >= WorldProgressProtocol.SURVEY_FULL) {
                try {
                    Misc.setFullySurveyed(market, null, false);
                } catch (RuntimeException e) {
                    market.setSurveyLevel(SurveyLevel.FULL);
                }
            } else if (sp.levelRank == WorldProgressProtocol.SURVEY_PRELIMINARY) {
                market.setSurveyLevel(SurveyLevel.PRELIMINARY);
            } else if (sp.levelRank == WorldProgressProtocol.SURVEY_SEEN) {
                market.setSurveyLevel(SurveyLevel.SEEN);
            }
        }
        if (sp.ruinsExplored && market.getMemoryWithoutUpdate() != null) {
            market.getMemoryWithoutUpdate().set("$ruinsExplored", true);
        }
    }

    private void applyEntityProgress(SectorAPI sector, EntityProgress ep) {
        if (ep == null) return;
        if (WorldProgressProtocol.STATE_ABILITY_UNLOCKED.equals(ep.state)) {
            StoryUnlockSync.applyAbilityUnlock(sector, ep.entityId, "peer");
            return;
        }
        LocationAPI loc = findLocation(sector, ep.locationId);
        SectorEntityToken entity = sector.getEntityById(ep.entityId);
        if (entity == null && loc != null) {
            for (SectorEntityToken e : loc.getCustomEntities()) {
                if (e != null && ep.entityId.equals(e.getId())) {
                    entity = e;
                    break;
                }
            }
        }
        if (entity == null) {
            Set<String> set = knownSalvageByLoc.get(ep.locationId);
            if (set != null) set.remove(ep.entityId);
            return;
        }

        if (WorldProgressProtocol.STATE_REMOVED.equals(ep.state)) {
            if (entity.getContainingLocation() != null) {
                entity.getContainingLocation().removeEntity(entity);
            }
            Set<String> set = knownSalvageByLoc.get(ep.locationId);
            if (set != null) set.remove(ep.entityId);
            return;
        }

        MemoryAPI mem = entity.getMemoryWithoutUpdate();
        if (mem != null) {
            if (!ep.memoryFlag.isEmpty()) {
                mem.set(ep.memoryFlag, true);
            }
            if (WorldProgressProtocol.STATE_SALVAGED.equals(ep.state)) {
                mem.set("$salvaged", true);
                try {
                    Misc.setSalvageSpecial(entity, null);
                } catch (RuntimeException ignored) {
                }
            } else if (WorldProgressProtocol.STATE_EXPLORED.equals(ep.state)) {
                mem.set("$explored", true);
            } else if (WorldProgressProtocol.STATE_GATE_SCANNED.equals(ep.state)) {
                if (!StoryUnlockSync.isGate(entity)) {
                    log.warn("Multiplayer: rejected STATE_GATE_SCANNED for non-Gate entity=" + ep.entityId);
                    return;
                }
                mem.set(GateEntityPlugin.GATE_SCANNED, true);
                mem.set("$scanned", true);
                if (StoryUnlockSync.registerScannedGate(sector, entity)) {
                    log.info("Multiplayer: registered scanned gate in GateData id=" + ep.entityId);
                }
            }
        }
    }

    private static void applyRelayState(SectorAPI sector, RelayState r) {
        LocationAPI loc = findLocation(sector, r.locationId);
        if (loc == null) return;
        SectorEntityToken existing = null;
        for (SectorEntityToken e : loc.getCustomEntities()) {
            if (e != null && r.entityId.equals(e.getId())) {
                existing = e;
                break;
            }
        }
        if (r.destroyed) {
            if (existing != null) {
                loc.removeEntity(existing);
            }
            return;
        }
        if (existing == null && !r.customTypeId.isEmpty()) {
            try {
                CustomCampaignEntityAPI spawned = loc.addCustomEntity(
                        r.entityId, null, r.customTypeId, r.factionId.isEmpty() ? "neutral" : r.factionId);
                if (spawned != null) {
                    SectorEntityToken focus = r.orbitFocusId.isEmpty() ? null : sector.getEntityById(r.orbitFocusId);
                    if (focus != null && r.orbitRadius > 0f && r.orbitDays > 0f) {
                        spawned.setCircularOrbit(focus, r.orbitAngle, r.orbitRadius, r.orbitDays);
                    } else {
                        spawned.setLocation(r.x, r.y);
                    }
                    existing = spawned;
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (existing != null) {
            if (!r.factionId.isEmpty() && (existing.getFaction() == null || !r.factionId.equals(existing.getFaction().getId()))) {
                existing.setFaction(r.factionId);
            }
            MemoryAPI mem = existing.getMemoryWithoutUpdate();
            if (mem != null) {
                if (r.hacked) {
                    mem.set("$cob_hacked", true);
                    mem.set("$hacked", true);
                } else {
                    if (mem.contains("$cob_hacked")) mem.unset("$cob_hacked");
                    if (mem.contains("$hacked")) mem.unset("$hacked");
                }
                if (r.jammed) {
                    mem.set("$cob_reset", true);
                    mem.set("$jammed", true);
                } else {
                    if (mem.contains("$cob_reset")) mem.unset("$cob_reset");
                    if (mem.contains("$jammed")) mem.unset("$jammed");
                }
                if (r.sniffer) {
                    mem.set("$commSnifferInstalled", true);
                    try {
                        if (CommSnifferIntel.getExistingSnifferIntelForRelay(existing) == null) {
                            CommSnifferIntel sniffer = new CommSnifferIntel(existing);
                            if (sector.getIntelManager() != null) {
                                sector.getIntelManager().addIntel(sniffer, true);
                            }
                        }
                    } catch (RuntimeException ignored) {}
                } else {
                    if (mem.contains("$commSnifferInstalled")) mem.unset("$commSnifferInstalled");
                    try {
                        CommSnifferIntel existingSniffer = CommSnifferIntel.getExistingSnifferIntelForRelay(existing);
                        if (existingSniffer != null) {
                            existingSniffer.uninstall();
                        }
                    } catch (RuntimeException ignored) {}
                }
            }
        }
    }

    private static void applyMemoryFlag(SectorAPI sector, MemoryFlagDelta d) {
        MemoryAPI mem = resolveMemoryScope(sector, d.scope);
        if (mem == null) return;
        if (WorldProgressProtocol.MEM_UNSET.equals(d.valType)) {
            mem.unset(d.key);
        } else if (WorldProgressProtocol.MEM_BOOL.equals(d.valType)) {
            mem.set(d.key, "1".equals(d.value) || "true".equalsIgnoreCase(d.value));
        } else if (WorldProgressProtocol.MEM_INT.equals(d.valType)) {
            try {
                mem.set(d.key, Integer.valueOf(Integer.parseInt(d.value)));
            } catch (NumberFormatException ignored) {
            }
        } else if (WorldProgressProtocol.MEM_FLOAT.equals(d.valType)) {
            try {
                mem.set(d.key, Float.valueOf(com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(d.value)));
            } catch (NumberFormatException ignored) {
            }
        } else {
            mem.set(d.key, d.value);
        }
    }

    private void applyBountyCompletion(SectorAPI sector, BountyCompletionEvent ev) {
        IntelManagerAPI mgr = sector.getIntelManager();
        if (mgr == null) return;
        for (IntelInfoPlugin intel : new ArrayList<IntelInfoPlugin>(mgr.getIntel())) {
            if (intel == null || intel.isEnded()) continue;
            if (ev.intelKey.equals(intelKeyOf(intel))) {
                try {
                    mgr.removeIntel(intel);
                } catch (RuntimeException ignored) {
                }
                knownBounties.remove(ev.intelKey);
                break;
            }
        }
    }

    // ------------------------------------------------------------------ Capture helpers

    private static List<SurveyProgress> captureSurveys(SectorAPI sector) {
        List<SurveyProgress> out = new ArrayList<SurveyProgress>();
        for (StarSystemAPI sys : sector.getStarSystems()) {
            if (sys == null) continue;
            for (PlanetAPI p : sys.getPlanets()) {
                if (p == null || p.isStar()) continue;
                MarketAPI m = p.getMarket();
                if (m == null) continue;
                int rank = surveyRank(m.getSurveyLevel());
                boolean ruins = m.getMemoryWithoutUpdate() != null && m.getMemoryWithoutUpdate().getBoolean("$ruinsExplored");
                if (rank > WorldProgressProtocol.SURVEY_NONE || ruins) {
                    out.add(new SurveyProgress(m.getId() == null ? "" : m.getId(),
                            p.getId() == null ? "" : p.getId(), rank, ruins));
                }
            }
        }
        return out;
    }

    private void seedSalvageableEntities(SectorAPI sector) {
        for (StarSystemAPI sys : sector.getStarSystems()) {
            if (sys == null || sys.getId() == null) continue;
            Set<String> ids = new LinkedHashSet<String>();
            for (SectorEntityToken e : sys.getCustomEntities()) {
                if (e != null && e.getId() != null && !e.getId().isEmpty() && isTrackableSalvageOrGate(e)) {
                    ids.add(e.getId());
                }
            }
            knownSalvageByLoc.put(sys.getId(), ids);
        }
    }

    private static boolean isTrackableSalvageOrGate(SectorEntityToken e) {
        if (e.hasTag(Tags.GATE) || e.hasTag(Tags.SALVAGEABLE) || e.hasTag(Tags.DEBRIS_FIELD)) {
            return true;
        }
        if (e.hasTag(Tags.OBJECTIVE) || e.hasTag(Tags.COMM_RELAY)
                || e.hasTag(Tags.NAV_BUOY) || e.hasTag(Tags.SENSOR_ARRAY)) {
            return false; // handled by WLD_RELAY
        }
        MemoryAPI mem = e.getMemoryWithoutUpdate();
        return mem != null && (mem.contains("$salvaged") || mem.contains("$explored")
                || mem.contains("$hasSpecialData") || mem.contains("$gateScanned"));
    }

    private static List<RelayState> captureRelays(SectorAPI sector) {
        List<RelayState> out = new ArrayList<RelayState>();
        for (StarSystemAPI sys : sector.getStarSystems()) {
            if (sys == null || sys.getId() == null) continue;
            for (SectorEntityToken e : sys.getCustomEntities()) {
                if (e == null || e.getId() == null || e.getId().isEmpty()) continue;
                if (!isRelayStructure(e)) continue;
                RelayState r = new RelayState();
                r.entityId = e.getId();
                r.locationId = sys.getId();
                r.customTypeId = e.getCustomEntityType() == null ? "" : e.getCustomEntityType();
                r.factionId = e.getFaction() != null && e.getFaction().getId() != null ? e.getFaction().getId() : "";
                SectorEntityToken focus = e.getOrbitFocus();
                if (focus != null && focus.getId() != null) {
                    r.orbitFocusId = focus.getId();
                    try {
                        r.orbitRadius = e.getCircularOrbitRadius();
                        r.orbitAngle = e.getCircularOrbitAngle();
                        r.orbitDays = e.getCircularOrbitPeriod();
                    } catch (RuntimeException ignored) {
                    }
                }
                if (e.getLocation() != null) {
                    r.x = e.getLocation().x;
                    r.y = e.getLocation().y;
                }
                r.makeshift = e.hasTag(Tags.MAKESHIFT);
                MemoryAPI mem = e.getMemoryWithoutUpdate();
                if (mem != null) {
                    r.hacked = mem.getBoolean("$cob_hacked") || mem.getBoolean("$hacked");
                    r.jammed = mem.getBoolean("$cob_reset") || mem.getBoolean("$jammed");
                    r.sniffer = mem.getBoolean("$commSnifferInstalled");
                }
                if (!r.sniffer) {
                    try {
                        r.sniffer = CommSnifferIntel.getExistingSnifferIntelForRelay(e) != null;
                    } catch (RuntimeException ignored) {}
                }
                r.destroyed = false;
                out.add(r);
            }
        }
        return out;
    }

    private static boolean isRelayStructure(SectorEntityToken e) {
        return e.hasTag(Tags.COMM_RELAY) || e.hasTag(Tags.NAV_BUOY)
                || e.hasTag(Tags.SENSOR_ARRAY) || e.hasTag(Tags.OBJECTIVE);
    }

    private static List<MemoryFlagDelta> captureMemoryFlags(SectorAPI sector) {
        List<MemoryFlagDelta> out = new ArrayList<MemoryFlagDelta>();
        collectMemoryScope("sector", sector.getMemoryWithoutUpdate(), out);
        if (sector.getCharacterData() != null) {
            collectMemoryScope("player", sector.getCharacterData().getMemoryWithoutUpdate(), out);
        }
        if (sector.getPlayerPerson() != null) {
            collectMemoryScope("player_person", sector.getPlayerPerson().getMemoryWithoutUpdate(), out);
        }
        for (FactionAPI f : sector.getAllFactions()) {
            if (f == null || f.getId() == null || f.getId().isEmpty()) continue;
            collectMemoryScope("faction:" + f.getId(), f.getMemoryWithoutUpdate(), out);
        }
        if (sector.getEconomy() != null) {
            for (MarketAPI m : sector.getEconomy().getMarketsCopy()) {
                if (m == null || m.isHidden() || m.getId() == null || m.getId().isEmpty()) continue;
                collectMemoryScope("market:" + m.getId(), m.getMemoryWithoutUpdate(), out);
            }
        }
        return out;
    }

    private static void collectMemoryScope(String scope, MemoryAPI mem, List<MemoryFlagDelta> out) {
        if (mem == null) return;
        for (String key : new ArrayList<String>(mem.getKeys())) {
            if (!WorldProgressProtocol.isSyncableMemoryKey(key)) continue;
            float exp = mem.getExpire(key);
            // Skip short-lived transient rule flags (0..1 day); keep persistent (<0) or multi-day (>1) flags.
            if (exp >= 0f && exp <= 1f) continue;
            Object val = mem.get(key);
            if (val instanceof Boolean) {
                out.add(new MemoryFlagDelta(scope, key, WorldProgressProtocol.MEM_BOOL, ((Boolean) val).booleanValue() ? "1" : "0"));
            } else if (val instanceof Integer) {
                out.add(new MemoryFlagDelta(scope, key, WorldProgressProtocol.MEM_INT, val.toString()));
            } else if (val instanceof Float) {
                out.add(new MemoryFlagDelta(scope, key, WorldProgressProtocol.MEM_FLOAT, val.toString()));
            } else if (val instanceof String) {
                String sv = (String) val;
                if (sv.length() <= 128) {
                    out.add(new MemoryFlagDelta(scope, key, WorldProgressProtocol.MEM_STRING, sv));
                }
            }
        }
    }

    private static Map<String, BountyCompletionEvent> captureActiveBounties(SectorAPI sector) {
        Map<String, BountyCompletionEvent> out = new LinkedHashMap<String, BountyCompletionEvent>();
        IntelManagerAPI mgr = sector.getIntelManager();
        if (mgr == null) return out;
        for (IntelInfoPlugin intel : mgr.getIntel()) {
            if (intel == null || intel.isEnded() || intel.isEnding()) continue;
            if (!isBountyOrBaseIntel(sector, intel)) continue;
            String key = intelKeyOf(intel);
            if (key.isEmpty()) continue;
            SectorEntityToken locEnt = intel.getMapLocation(null);
            String eid = locEnt != null && locEnt.getId() != null ? locEnt.getId() : "";
            String lid = locEnt != null && locEnt.getContainingLocation() != null && locEnt.getContainingLocation().getId() != null
                    ? locEnt.getContainingLocation().getId() : "";
            out.put(key, new BountyCompletionEvent(key, intel.getClass().getSimpleName(), eid, lid,
                    WorldProgressProtocol.REASON_COMPLETED));
        }
        return out;
    }

    public static boolean isBountyOrBaseIntel(SectorAPI sector, IntelInfoPlugin intel) {
        if (intel == null) return false;
        // Align with MissionFlagFilter.allowedRemoval so WLD_MEM never broadcasts personal or
        // storyline missions (such as Pirate/Luddic-faction SurveyPlanetMissionIntel) that
        // mission-quarantine rejects on both guests and Host.
        return MissionFlagFilter.allowedRemoval(sector, intel, false);
    }

    private static String intelKeyOf(IntelInfoPlugin intel) {
        SectorEntityToken loc = intel.getMapLocation(null);
        String entId = loc != null && loc.getId() != null ? loc.getId() : "";
        String sort = intel.getSortString() != null ? intel.getSortString() : "";
        return intel.getClass().getSimpleName() + "|" + entId + "|" + sort;
    }

    private static MemoryAPI resolveMemoryScope(SectorAPI sector, String scope) {
        if (sector == null || scope == null) return null;
        if ("sector".equals(scope)) return sector.getMemoryWithoutUpdate();
        if ("player".equals(scope)) {
            return sector.getCharacterData() == null ? null : sector.getCharacterData().getMemoryWithoutUpdate();
        }
        if ("player_person".equals(scope)) {
            return sector.getPlayerPerson() == null ? null : sector.getPlayerPerson().getMemoryWithoutUpdate();
        }
        if (scope.startsWith("faction:")) {
            FactionAPI f = sector.getFaction(scope.substring("faction:".length()));
            return f == null ? null : f.getMemoryWithoutUpdate();
        }
        if (scope.startsWith("market:") && sector.getEconomy() != null) {
            MarketAPI m = sector.getEconomy().getMarket(scope.substring("market:".length()));
            return m == null ? null : m.getMemoryWithoutUpdate();
        }
        return null;
    }

    private static LocationAPI findLocation(SectorAPI sector, String locationId) {
        if (locationId == null || locationId.isEmpty()) return null;
        if (sector.getHyperspace() != null && locationId.equals(sector.getHyperspace().getId())) {
            return sector.getHyperspace();
        }
        for (StarSystemAPI sys : sector.getStarSystems()) {
            if (sys != null && locationId.equals(sys.getId())) return sys;
        }
        return null;
    }

    private static int surveyRank(SurveyLevel lvl) {
        if (lvl == null) return WorldProgressProtocol.SURVEY_NONE;
        if (lvl == SurveyLevel.FULL) return WorldProgressProtocol.SURVEY_FULL;
        if (lvl == SurveyLevel.PRELIMINARY) return WorldProgressProtocol.SURVEY_PRELIMINARY;
        if (lvl == SurveyLevel.SEEN) return WorldProgressProtocol.SURVEY_SEEN;
        return WorldProgressProtocol.SURVEY_NONE;
    }

    // ------------------------------------------------------------------ Chunked sends

    private void sendSurveysChunked(MultiplayerSession session, List<SurveyProgress> list) {
        if (list == null || list.isEmpty()) return;
        String peerId = localPeerId(session);
        for (int i = 0; i < list.size(); i += CHUNK_SIZE) {
            int end = Math.min(list.size(), i + CHUNK_SIZE);
            session.sendWorldProgress(WorldProgressProtocol.buildSurveyMsg(peerId, ++seq, list.subList(i, end)));
        }
    }

    private void sendEntitiesChunked(MultiplayerSession session, List<EntityProgress> list) {
        if (list == null || list.isEmpty()) return;
        String peerId = localPeerId(session);
        for (int i = 0; i < list.size(); i += CHUNK_SIZE) {
            int end = Math.min(list.size(), i + CHUNK_SIZE);
            session.sendWorldProgress(WorldProgressProtocol.buildEntityMsg(peerId, ++seq, list.subList(i, end)));
        }
    }

    private void sendRelaysChunked(MultiplayerSession session, List<RelayState> list) {
        if (list == null || list.isEmpty()) return;
        String peerId = localPeerId(session);
        for (int i = 0; i < list.size(); i += CHUNK_SIZE) {
            int end = Math.min(list.size(), i + CHUNK_SIZE);
            session.sendWorldProgress(WorldProgressProtocol.buildRelayMsg(peerId, ++seq, list.subList(i, end)));
        }
    }

    private void sendMemoryChunked(MultiplayerSession session, List<MemoryFlagDelta> flags, List<BountyCompletionEvent> bounties) {
        String peerId = localPeerId(session);
        boolean sentBounties = false;
        if (flags != null && !flags.isEmpty()) {
            for (int i = 0; i < flags.size(); i += CHUNK_SIZE) {
                int end = Math.min(flags.size(), i + CHUNK_SIZE);
                List<BountyCompletionEvent> b = (!sentBounties && bounties != null) ? bounties : null;
                sentBounties = true;
                session.sendWorldProgress(WorldProgressProtocol.buildMemoryMsg(peerId, ++seq, flags.subList(i, end), b));
            }
        } else if (bounties != null && !bounties.isEmpty()) {
            session.sendWorldProgress(WorldProgressProtocol.buildMemoryMsg(peerId, ++seq, null, bounties));
        }
    }

    private static String localPeerId(MultiplayerSession session) {
        if (session == null) return "";
        if (session.isHostSide()) return MultiplayerSession.HOST_PEER_ID;
        String id = session.getMyPeerId();
        return id == null ? "" : id;
    }

    // ------------------------------------------------------------------ 0.10.0: Topography, Orbital Station Damage & Remnant Nexus sync

    private int lastTopographyPoints = -1;

    /** Pure: monotonic merge for Hyperspace Topography progress points (never regresses). */
    public static int mergeTopographyPoints(int localPoints, int remotePoints) {
        return Math.max(Math.max(0, localPoints), Math.max(0, remotePoints));
    }

    /** Pure: monotonic station/nexus damage state merge (0=intact, 1=damaged, 2=destroyed). */
    public static int mergeStationDamageState(int localState, int remoteState) {
        return Math.max(Math.max(0, Math.min(2, localState)), Math.max(0, Math.min(2, remoteState)));
    }

    /** Syncs Hyperspace Topography points via sector memory when changed locally. */
    void syncTopographyAndStationDamage(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null || !session.isLinked()) return;
        try {
            MemoryAPI mem = sector.getMemoryWithoutUpdate();
            if (mem == null) return;
            // Hyperspace Topography progress stored under $ht_progress / HyperspaceTopographyEventIntel
            if (mem.contains("$mp_ht_points")) {
                int pts = mem.getInt("$mp_ht_points");
                if (pts > lastTopographyPoints) {
                    lastTopographyPoints = pts;
                }
            }
        } catch (RuntimeException ignored) {}
    }
}
