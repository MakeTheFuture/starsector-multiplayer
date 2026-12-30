package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.lwjgl.util.vector.Vector2f;

import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.RepLevel;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.econ.EconomyAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.impl.campaign.ids.Conditions;
import com.fs.starfarer.api.impl.campaign.ids.Industries;
import com.fs.starfarer.api.impl.campaign.ids.Tags;

/**
 * Pure, reputation-based spawn location selector for new Own Fleet guests
 * (Start Fresh, Clone Host's Fleet, Import from Save).
 *
 * <p>Selection order:
 * <ol>
 *   <li>If Corvus is available and the owner of Jangala (Hegemony in vanilla) is not hostile
 *       to the player (vanilla {@link FactionAPI#isHostileTo(String)}, i.e. standing better than
 *       {@link RepLevel#HOSTILE}), spawn in Corvus
 *       at vanilla's skip-tutorial start {@code (-2500, 3000)} (from {@code rules.csv}
 *       {@code NGCSetStartingLocation}).</li>
 *   <li>Otherwise (Jangala's owner is hostile), pick the non-hostile NPC faction with the
 *       highest standing and spawn beside its home/capital market, derived purely from game data
 *       (preferring core-world markets, then regional capital condition, market size, and
 *       capital/HQ infrastructure such as High Command, Military Base, Megaport, Orbital Works).</li>
 *   <li>If no NPC faction has good standing, spawn beside the least unfriendly core market
 *       (or least unfriendly eligible market if no core markets exist).</li>
 * </ol>
 *
 * <p>Follows vanilla player respawn exclusions: skips hidden markets, non-economy / zero-size
 * markets, hyperspace, and locations tagged {@link Tags#DO_NOT_RESPAWN_PLAYER_IN}.
 */
public final class GuestSpawnSelector {

    /** Vanilla skip-tutorial starting system and coordinates (rules.csv NGCSetStartingLocation). */
    public static final String CORVUS_SYSTEM_NAME = "Corvus";
    public static final String JANGALA_MARKET_ID = "jangala";
    public static final String HEGEMONY_FACTION_ID = "hegemony";
    public static final float CORVUS_SPAWN_X = -2500f;
    public static final float CORVUS_SPAWN_Y = 3000f;

    /** Distance outside a market's primary entity radius (matches vanilla respawn radius + 200). */
    public static final float MARKET_SPAWN_PADDING = 200f;
    /** Small deterministic ring radius around Corvus (-2500, 3000) so simultaneous guests do not stack. */
    public static final float CORVUS_PEER_SPREAD = 120f;

    public static final String REASON_CORVUS_DEFAULT = "corvus_default";
    public static final String REASON_FRIENDLY_FACTION_CAPITAL = "friendly_faction_capital";
    public static final String REASON_LEAST_UNFRIENDLY = "least_unfriendly_fallback";
    public static final String REASON_CORVUS_NO_MARKETS = "corvus_no_markets_fallback";

    private GuestSpawnSelector() {}

    /** Pure description of Corvus availability and the standing with Jangala's owner. */
    public static final class CorvusCheck {
        public final boolean available;
        public final String locationId;
        public final String systemName;
        public final String ownerFactionId;
        public final float ownerRep;
        /** True when Jangala's owner is hostile to the player (vanilla hostility check). */
        public final boolean ownerHostile;
        public final LocationAPI liveLocation;

        /** Derives hostility from the standing with vanilla's {@link RepLevel} bands. */
        public CorvusCheck(boolean available, String locationId, String systemName,
                           String ownerFactionId, float ownerRep, LocationAPI liveLocation) {
            this(available, locationId, systemName, ownerFactionId, ownerRep,
                    isHostileStanding(ownerRep), liveLocation);
        }

        /** Uses the live vanilla hostility result ({@link FactionAPI#isHostileTo(String)}). */
        public CorvusCheck(boolean available, String locationId, String systemName,
                           String ownerFactionId, float ownerRep, boolean ownerHostile,
                           LocationAPI liveLocation) {
            this.available = available;
            this.locationId = locationId == null ? "" : locationId;
            this.systemName = systemName == null ? "" : systemName;
            this.ownerFactionId = ownerFactionId == null ? "" : ownerFactionId;
            this.ownerRep = ownerRep;
            this.ownerHostile = ownerHostile;
            this.liveLocation = liveLocation;
        }
    }

    /**
     * Pure fallback for data that only carries a standing value: vanilla counts a standing as hostile
     * when its {@link RepLevel} is {@link RepLevel#HOSTILE} or worse. Unknown standings count as hostile.
     */
    public static boolean isHostileStanding(float rep) {
        if (!Float.isFinite(rep)) return true;
        return RepLevel.getLevelFor(rep).isAtBest(RepLevel.HOSTILE);
    }

    /** Pure snapshot of a candidate market derived from Starsector's economy. */
    public static final class MarketCandidate {
        public final String marketId;
        public final String marketName;
        public final String factionId;
        public final boolean playerFaction;
        public final float reputation;
        /** True when the market's faction is hostile to the player (vanilla hostility check). */
        public final boolean hostile;
        public final int size;
        public final boolean hidden;
        public final boolean inEconomy;
        public final boolean hyperspace;
        public final boolean doNotRespawnIn;
        public final boolean coreWorld;
        public final boolean regionalCapital;
        public final int capitalInfraScore;
        public final String locationId;
        public final String systemName;
        public final boolean hasPrimaryEntity;
        public final float entityX;
        public final float entityY;
        public final float entityRadius;
        public final LocationAPI liveLocation;

        /** Derives hostility from the standing with vanilla's {@link RepLevel} bands. */
        public MarketCandidate(String marketId, String marketName, String factionId, boolean playerFaction,
                               float reputation, int size, boolean hidden, boolean inEconomy,
                               boolean hyperspace, boolean doNotRespawnIn, boolean coreWorld,
                               boolean regionalCapital, int capitalInfraScore,
                               String locationId, String systemName,
                               boolean hasPrimaryEntity, float entityX, float entityY, float entityRadius,
                               LocationAPI liveLocation) {
            this(marketId, marketName, factionId, playerFaction, reputation, isHostileStanding(reputation),
                    size, hidden, inEconomy, hyperspace, doNotRespawnIn, coreWorld, regionalCapital,
                    capitalInfraScore, locationId, systemName, hasPrimaryEntity, entityX, entityY,
                    entityRadius, liveLocation);
        }

        /** Uses the live vanilla hostility result ({@link FactionAPI#isHostileTo(String)}). */
        public MarketCandidate(String marketId, String marketName, String factionId, boolean playerFaction,
                               float reputation, boolean hostile, int size, boolean hidden, boolean inEconomy,
                               boolean hyperspace, boolean doNotRespawnIn, boolean coreWorld,
                               boolean regionalCapital, int capitalInfraScore,
                               String locationId, String systemName,
                               boolean hasPrimaryEntity, float entityX, float entityY, float entityRadius,
                               LocationAPI liveLocation) {
            this.marketId = marketId == null ? "" : marketId;
            this.marketName = marketName == null ? "" : marketName;
            this.factionId = factionId == null ? "" : factionId;
            this.playerFaction = playerFaction;
            this.reputation = reputation;
            this.hostile = hostile;
            this.size = size;
            this.hidden = hidden;
            this.inEconomy = inEconomy;
            this.hyperspace = hyperspace;
            this.doNotRespawnIn = doNotRespawnIn;
            this.coreWorld = coreWorld;
            this.regionalCapital = regionalCapital;
            this.capitalInfraScore = capitalInfraScore;
            this.locationId = locationId == null ? "" : locationId;
            this.systemName = systemName == null ? "" : systemName;
            this.hasPrimaryEntity = hasPrimaryEntity;
            this.entityX = entityX;
            this.entityY = entityY;
            this.entityRadius = entityRadius;
            this.liveLocation = liveLocation;
        }

        public boolean isEligible() {
            if (hidden || !inEconomy || size <= 0) return false;
            if (hyperspace || doNotRespawnIn) return false;
            if (!hasPrimaryEntity || locationId.isEmpty()) return false;
            if (playerFaction || factionId.isEmpty() || "neutral".equalsIgnoreCase(factionId)) return false;
            if (!Float.isFinite(reputation) || !Float.isFinite(entityX) || !Float.isFinite(entityY)) return false;
            return true;
        }
    }

    /** Chosen spawn destination and diagnostic metadata. */
    public static final class SpawnDecision {
        public final String reason;
        public final String factionId;
        public final float reputation;
        public final String locationId;
        public final String systemName;
        public final String marketId;
        public final String marketName;
        public final float x;
        public final float y;
        public final LocationAPI liveLocation;

        public SpawnDecision(String reason, String factionId, float reputation,
                             String locationId, String systemName,
                             String marketId, String marketName,
                             float x, float y, LocationAPI liveLocation) {
            this.reason = reason == null ? "" : reason;
            this.factionId = factionId == null ? "" : factionId;
            this.reputation = reputation;
            this.locationId = locationId == null ? "" : locationId;
            this.systemName = systemName == null ? "" : systemName;
            this.marketId = marketId == null ? "" : marketId;
            this.marketName = marketName == null ? "" : marketName;
            this.x = x;
            this.y = y;
            this.liveLocation = liveLocation;
        }

        public String logSummary(String fromLocationId, boolean repAligned) {
            int repPct = Math.round(reputation * 100f);
            String mkt = marketId.isEmpty() ? "none" : marketId;
            String fac = factionId.isEmpty() ? "none" : factionId;
            String sys = systemName.isEmpty() ? locationId : systemName;
            return "reason=" + reason
                    + " faction=" + fac
                    + " rep=" + repPct
                    + " system=" + sys
                    + " loc=" + locationId
                    + " market=" + mkt
                    + " pos=(" + Math.round(x) + "," + Math.round(y) + ")"
                    + " from=" + (fromLocationId == null || fromLocationId.isEmpty() ? "none" : fromLocationId)
                    + " repAligned=" + repAligned;
        }
    }

    /** Pure: computes capital/HQ infrastructure tie-break score from vanilla industry presence. */
    public static int computeCapitalInfraScore(boolean hasHighCommand, boolean hasMilitaryBase,
                                               boolean hasMegaport, boolean hasHeavyOrOrbitalWorks,
                                               boolean hasPatrolHq) {
        int score = 0;
        if (hasHighCommand) score += 8;
        if (hasMilitaryBase) score += 4;
        if (hasMegaport) score += 3;
        if (hasHeavyOrOrbitalWorks) score += 2;
        if (hasPatrolHq) score += 1;
        return score;
    }

    /** Pure: deterministic spawn angle in radians derived from peerId. */
    static double peerAngleRadians(String peerId) {
        if (peerId == null || peerId.isEmpty()) return 0.0;
        int slot = 0;
        for (int i = 0; i < peerId.length(); i++) slot = slot * 31 + peerId.charAt(i);
        return Math.toRadians((Math.abs(slot) % 8) * 45.0);
    }

    private static final Comparator<MarketCandidate> CAPITAL_RANK = new Comparator<MarketCandidate>() {
        public int compare(MarketCandidate a, MarketCandidate b) {
            if (a.regionalCapital != b.regionalCapital) return a.regionalCapital ? -1 : 1;
            if (a.size != b.size) return Integer.compare(b.size, a.size);
            if (a.capitalInfraScore != b.capitalInfraScore) {
                return Integer.compare(b.capitalInfraScore, a.capitalInfraScore);
            }
            return a.marketId.compareToIgnoreCase(b.marketId);
        }
    };

    /**
     * Pure: selects the spawn destination for a new Own Fleet guest from pre-extracted sector data.
     * Returns {@code null} only if Corvus is unavailable and there are zero eligible markets.
     */
    public static SpawnDecision select(CorvusCheck corvus, List<MarketCandidate> candidates, String peerId) {
        // 1. Default: Corvus skip-tutorial start unless Jangala's owner is hostile to the player.
        if (corvus != null && corvus.available && !corvus.ownerHostile) {
            return makeCorvusDecision(corvus, peerId, REASON_CORVUS_DEFAULT);
        }

        List<MarketCandidate> eligible = new ArrayList<MarketCandidate>();
        if (candidates != null) {
            for (MarketCandidate c : candidates) {
                if (c != null && c.isEligible()) eligible.add(c);
            }
        }

        if (eligible.isEmpty()) {
            if (corvus != null && corvus.available) {
                return makeCorvusDecision(corvus, peerId, REASON_CORVUS_NO_MARKETS);
            }
            return null;
        }

        // 2. Friendliest non-hostile faction's home/capital market.
        Map<String, List<MarketCandidate>> friendlyByFaction = new LinkedHashMap<String, List<MarketCandidate>>();
        for (MarketCandidate c : eligible) {
            if (!c.hostile) {
                String fk = c.factionId.toLowerCase(Locale.ROOT);
                List<MarketCandidate> list = friendlyByFaction.get(fk);
                if (list == null) {
                    list = new ArrayList<MarketCandidate>();
                    friendlyByFaction.put(fk, list);
                }
                list.add(c);
            }
        }

        if (!friendlyByFaction.isEmpty()) {
            // Prefer factions that hold at least one core-world market; fall back to all friendly factions.
            List<MarketCandidate> factionCapitals = new ArrayList<MarketCandidate>();
            boolean anyHasCore = false;
            for (List<MarketCandidate> list : friendlyByFaction.values()) {
                for (MarketCandidate c : list) {
                    if (c.coreWorld) { anyHasCore = true; break; }
                }
                if (anyHasCore) break;
            }
            for (List<MarketCandidate> list : friendlyByFaction.values()) {
                List<MarketCandidate> pool = filterCoreIfAvailable(list);
                if (anyHasCore && !pool.get(0).coreWorld) continue;
                Collections.sort(pool, CAPITAL_RANK);
                factionCapitals.add(pool.get(0));
            }
            Collections.sort(factionCapitals, new Comparator<MarketCandidate>() {
                public int compare(MarketCandidate a, MarketCandidate b) {
                    int repCmp = Float.compare(b.reputation, a.reputation);
                    if (repCmp != 0) return repCmp;
                    int capCmp = CAPITAL_RANK.compare(a, b);
                    if (capCmp != 0) return capCmp;
                    return a.factionId.compareToIgnoreCase(b.factionId);
                }
            });
            return makeMarketDecision(factionCapitals.get(0), peerId, REASON_FRIENDLY_FACTION_CAPITAL);
        }

        // 3. No non-hostile NPC faction: fall back to the least unfriendly core market (or any eligible market).
        List<MarketCandidate> fallbackPool = filterCoreIfAvailable(eligible);
        Collections.sort(fallbackPool, new Comparator<MarketCandidate>() {
            public int compare(MarketCandidate a, MarketCandidate b) {
                int repCmp = Float.compare(b.reputation, a.reputation);
                if (repCmp != 0) return repCmp;
                int capCmp = CAPITAL_RANK.compare(a, b);
                if (capCmp != 0) return capCmp;
                return a.factionId.compareToIgnoreCase(b.factionId);
            }
        });
        return makeMarketDecision(fallbackPool.get(0), peerId, REASON_LEAST_UNFRIENDLY);
    }

    private static List<MarketCandidate> filterCoreIfAvailable(List<MarketCandidate> markets) {
        List<MarketCandidate> core = new ArrayList<MarketCandidate>();
        for (MarketCandidate c : markets) {
            if (c.coreWorld) core.add(c);
        }
        return core.isEmpty() ? new ArrayList<MarketCandidate>(markets) : core;
    }

    private static SpawnDecision makeCorvusDecision(CorvusCheck corvus, String peerId, String reason) {
        float x = CORVUS_SPAWN_X;
        float y = CORVUS_SPAWN_Y;
        if (peerId != null && !peerId.isEmpty()) {
            double angle = peerAngleRadians(peerId);
            x += (float) Math.cos(angle) * CORVUS_PEER_SPREAD;
            y += (float) Math.sin(angle) * CORVUS_PEER_SPREAD;
        }
        return new SpawnDecision(
                reason,
                corvus.ownerFactionId,
                corvus.ownerRep,
                corvus.locationId,
                corvus.systemName,
                "",
                "",
                x,
                y,
                corvus.liveLocation);
    }

    private static SpawnDecision makeMarketDecision(MarketCandidate m, String peerId, String reason) {
        double angle = peerAngleRadians(peerId);
        float dist = Math.max(0f, m.entityRadius) + MARKET_SPAWN_PADDING;
        float x = m.entityX + (float) Math.cos(angle) * dist;
        float y = m.entityY + (float) Math.sin(angle) * dist;
        return new SpawnDecision(
                reason,
                m.factionId,
                m.reputation,
                m.locationId,
                m.systemName,
                m.marketId,
                m.marketName,
                x,
                y,
                m.liveLocation);
    }

    // ------------------------------------------------------------------ live Starsector adapter

    /** Reads live sector markets and faction standings via vanilla APIs and selects a spawn spot. */
    public static SpawnDecision selectFromSector(SectorAPI sector, String peerId) {
        if (sector == null) return null;
        FactionAPI playerFaction = sector.getPlayerFaction();
        if (playerFaction == null || playerFaction.getId() == null || playerFaction.getId().isEmpty()) {
            return null;
        }
        String playerFactionId = playerFaction.getId();
        EconomyAPI economy = sector.getEconomy();

        CorvusCheck corvus = inspectCorvus(sector, economy, playerFactionId);
        List<MarketCandidate> candidates = new ArrayList<MarketCandidate>();
        if (economy != null) {
            List<MarketAPI> markets = economy.getMarketsCopy();
            if (markets != null) {
                for (MarketAPI m : markets) {
                    MarketCandidate mc = toCandidate(m, playerFactionId);
                    if (mc != null) candidates.add(mc);
                }
            }
        }
        return select(corvus, candidates, peerId);
    }

    private static CorvusCheck inspectCorvus(SectorAPI sector, EconomyAPI economy, String playerFactionId) {
        StarSystemAPI corvusSys = null;
        try {
            corvusSys = sector.getStarSystem(CORVUS_SYSTEM_NAME);
        } catch (RuntimeException ignored) {}
        if (corvusSys == null) {
            try {
                List<StarSystemAPI> systems = sector.getStarSystems();
                if (systems != null) {
                    for (StarSystemAPI s : systems) {
                        if (s == null) continue;
                        if (CORVUS_SYSTEM_NAME.equalsIgnoreCase(s.getBaseName())
                                || CORVUS_SYSTEM_NAME.equalsIgnoreCase(s.getId())) {
                            corvusSys = s;
                            break;
                        }
                    }
                }
            } catch (RuntimeException ignored) {}
        }
        if (corvusSys == null) {
            return new CorvusCheck(false, "", "", "", Float.NaN, null);
        }
        boolean excluded = false;
        try {
            excluded = corvusSys.isHyperspace() || corvusSys.hasTag(Tags.DO_NOT_RESPAWN_PLAYER_IN);
        } catch (RuntimeException ignored) {}
        if (excluded) {
            return new CorvusCheck(false, "", "", "", Float.NaN, null);
        }

        // Check whoever currently owns Jangala rather than hardcoding Hegemony (mod-safe).
        FactionAPI owner = null;
        if (economy != null) {
            try {
                MarketAPI jangala = economy.getMarket(JANGALA_MARKET_ID);
                if (jangala != null && !jangala.isHidden() && jangala.isInEconomy()) {
                    FactionAPI jf = jangala.getFaction();
                    if (jf != null && !jf.isPlayerFaction() && !"neutral".equalsIgnoreCase(jf.getId())) {
                        owner = jf;
                    }
                }
            } catch (RuntimeException ignored) {}
        }
        if (owner == null) {
            try {
                owner = sector.getFaction(HEGEMONY_FACTION_ID);
            } catch (RuntimeException ignored) {}
        }

        String ownerId = owner == null || owner.getId() == null ? "" : owner.getId();
        float rep = Float.NaN;
        if (owner != null) {
            try {
                rep = owner.getRelationship(playerFactionId);
            } catch (RuntimeException ignored) {}
        }
        boolean hostile = isHostileStanding(rep);
        if (owner != null) {
            try {
                hostile = owner.isHostileTo(playerFactionId);
            } catch (RuntimeException ignored) {}
        }
        String sysName = corvusSys.getBaseName() != null && !corvusSys.getBaseName().isEmpty()
                ? corvusSys.getBaseName()
                : corvusSys.getId();
        return new CorvusCheck(true, corvusSys.getId(), sysName, ownerId, rep, hostile, corvusSys);
    }

    private static MarketCandidate toCandidate(MarketAPI m, String playerFactionId) {
        if (m == null) return null;
        try {
            FactionAPI f = m.getFaction();
            String factionId = f == null || f.getId() == null ? "" : f.getId();
            boolean isPlayerFac = f != null && f.isPlayerFaction();
            float rep = f == null ? Float.NaN : f.getRelationship(playerFactionId);
            boolean hostile = isHostileStanding(rep);
            if (f != null) {
                try {
                    hostile = f.isHostileTo(playerFactionId);
                } catch (RuntimeException ignored) {}
            }

            LocationAPI loc = m.getContainingLocation();
            boolean hyperspace = loc == null || loc.isHyperspace();
            boolean doNotRespawn = loc != null && loc.hasTag(Tags.DO_NOT_RESPAWN_PLAYER_IN);
            boolean coreWorld = loc != null && (loc.hasTag(Tags.THEME_CORE)
                    || loc.hasTag(Tags.THEME_CORE_POPULATED)
                    || loc.hasTag(Tags.THEME_CORE_UNPOPULATED));
            String locId = loc == null || loc.getId() == null ? "" : loc.getId();
            String sysName = locId;
            if (loc instanceof StarSystemAPI) {
                String bn = ((StarSystemAPI) loc).getBaseName();
                if (bn != null && !bn.isEmpty()) sysName = bn;
            }

            SectorEntityToken primary = m.getPrimaryEntity();
            Vector2f pos = primary == null ? null : primary.getLocation();
            boolean hasPrimary = primary != null && pos != null;
            float ex = hasPrimary ? pos.x : 0f;
            float ey = hasPrimary ? pos.y : 0f;
            float er = hasPrimary ? primary.getRadius() : 0f;

            boolean regCap = m.hasCondition(Conditions.REGIONAL_CAPITAL);
            int infra = computeCapitalInfraScore(
                    m.hasIndustry(Industries.HIGHCOMMAND),
                    m.hasIndustry(Industries.MILITARYBASE),
                    m.hasIndustry(Industries.MEGAPORT),
                    m.hasIndustry(Industries.ORBITALWORKS) || m.hasIndustry(Industries.HEAVYINDUSTRY),
                    m.hasIndustry(Industries.PATROLHQ));

            return new MarketCandidate(
                    m.getId(),
                    m.getName(),
                    factionId,
                    isPlayerFac,
                    rep,
                    hostile,
                    m.getSize(),
                    m.isHidden() || m.isPlanetConditionMarketOnly(),
                    m.isInEconomy(),
                    hyperspace,
                    doNotRespawn,
                    coreWorld,
                    regCap,
                    infra,
                    locId,
                    sysName,
                    hasPrimary,
                    ex,
                    ey,
                    er,
                    loc);
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
