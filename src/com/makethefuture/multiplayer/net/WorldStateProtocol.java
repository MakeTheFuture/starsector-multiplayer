package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java wire protocol and anti-loop state trackers for 0.5.0 World State Sync:
 *  - Planet Surveys (SURVEY_SYNC): two-way, higher survey level wins (never downgrades).
 *  - Markets & Colonies (MARKET_STATE): ownership, size, stability, tariff, industries/buildings,
 *    AI cores, special items, improvements, disruption.
 *  - Submarket Cargo & Colony Storage (STOCK_SYNC, STOCK_DELTA): authoritative snapshots +
 *    two-way trade/storage deltas (including Officer market purchases/sales and colony storage).
 *  - Missions, Bounties & Story Progress (STORY_FLAGS, INTEL_SYNC): non-transient sector memory
 *    progression flags and completed bounty/mission intel sync.
 */
public final class WorldStateProtocol {
    public static final String SURVEY_SYNC = "SURVEY_SYNC";
    public static final String MARKET_STATE = "MARKET_STATE";
    public static final String STOCK_SYNC = "STOCK_SYNC";
    public static final String STOCK_DELTA = "STOCK_DELTA";
    public static final String STORY_FLAGS = "STORY_FLAGS";
    public static final String INTEL_SYNC = "INTEL_SYNC";
    public static final String CRISIS_SYNC = "CRISIS_SYNC";

    public static final int MAX_SURVEYS = 512;
    public static final int MAX_MARKETS = 128;
    public static final int MAX_INDUSTRIES = 32;
    public static final int MAX_STOCK_ITEMS = 512;
    public static final int MAX_FLAGS = 256;
    public static final int MAX_INTEL_KEYS = 128;
    public static final int MAX_CRISES = 32;

    private static final String[] BLOCKED_FLAG_PREFIXES = {
        "$coop", "$mp_", "$mp", "$ui_", "$menu", "$tooltip", "$render",
        "$debug", "$cache", "$tmp", "$temp", "$lastframe", "$lasttick",
        "$rng", "$seed", "$dialog", "$option", "$selected", "$shown"
    };

    private WorldStateProtocol() {}

    public static boolean isWorldStateMessage(String type) {
        return SURVEY_SYNC.equals(type)
                || MARKET_STATE.equals(type)
                || STOCK_SYNC.equals(type)
                || STOCK_DELTA.equals(type)
                || STORY_FLAGS.equals(type)
                || INTEL_SYNC.equals(type)
                || CRISIS_SYNC.equals(type);
    }

    // ------------------------------------------------------------------ data models

    public static final class SurveyEntry {
        public final String marketId;
        public final int level; // 0=NONE, 1=SEEN, 2=PRELIMINARY, 3=FULL

        public SurveyEntry(String marketId, int level) {
            this.marketId = safe(marketId);
            this.level = clampInt(level, 0, 3);
        }
    }

    public static final class IndustryState {
        public final String id;
        public final String aiCoreId;
        public final String specialItemId;
        public final String specialItemData;
        public final boolean building;
        public final boolean upgrading;
        public final boolean improved;
        public final float disruptedDays;

        public IndustryState(String id, String aiCoreId, String specialItemId, String specialItemData,
                boolean building, boolean upgrading, boolean improved, float disruptedDays) {
            this.id = safe(id);
            this.aiCoreId = safe(aiCoreId);
            this.specialItemId = safe(specialItemId);
            this.specialItemData = safe(specialItemData);
            this.building = building;
            this.upgrading = upgrading;
            this.improved = improved;
            this.disruptedDays = Float.isNaN(disruptedDays) || Float.isInfinite(disruptedDays) || disruptedDays < 0f
                    ? 0f : disruptedDays;
        }

        public String signature() {
            return id + "|" + aiCoreId + "|" + specialItemId + "|" + specialItemData
                    + "|" + (building ? "1" : "0") + (upgrading ? "1" : "0") + (improved ? "1" : "0")
                    + "|" + Math.round(disruptedDays);
        }
    }

    /** 0.7.4: Colony administrator snapshot (player, hired officer, or AI core). */
    public static final class AdminState {
        public static final AdminState NONE = new AdminState("", "", "", "", "", false, true);

        public final String id;
        public final String name;
        public final String aiCoreId;
        public final String portrait;
        public final String skills; // skillId=level separated by '~'
        public final boolean isPlayer;
        public final boolean isDefault;

        public AdminState(String id, String name, String aiCoreId, String portrait,
                String skills, boolean isPlayer, boolean isDefault) {
            this.id = safe(id);
            this.name = safe(name);
            this.aiCoreId = safe(aiCoreId);
            this.portrait = safe(portrait);
            this.skills = safe(skills);
            this.isPlayer = isPlayer;
            this.isDefault = isDefault;
        }

        public String signature() {
            return id + "|" + name + "|" + aiCoreId + "|" + portrait + "|" + skills
                    + "|" + (isPlayer ? "1" : "0") + (isDefault ? "1" : "0");
        }

        public String encode() {
            if (isDefault && id.isEmpty() && aiCoreId.isEmpty() && !isPlayer) return "";
            int flags = (isPlayer ? 1 : 0) | (isDefault ? 2 : 0);
            return escape(id) + ":" + escape(name) + ":" + escape(aiCoreId) + ":"
                    + escape(portrait) + ":" + escape(skills) + ":" + flags;
        }

        public static AdminState decode(String raw) {
            if (raw == null || raw.isEmpty()) return NONE;
            List<String> f = split(raw, ':');
            if (f.size() < 6) return NONE;
            int flags = parseIntSafe(f.get(5), 0);
            return new AdminState(
                    unescape(f.get(0)),
                    unescape(f.get(1)),
                    unescape(f.get(2)),
                    unescape(f.get(3)),
                    unescape(f.get(4)),
                    (flags & 1) != 0,
                    (flags & 2) != 0);
        }
    }

    public static final class MarketState {
        public final String marketId;
        public final String factionId;
        public final boolean playerOwned;
        public final int size;
        public final float stability;
        public final float tariff;
        public final List<IndustryState> industries;
        // 0.7.4 deep colony & economy fields
        public final String primaryEntityId;
        public final String colonyName;
        public final float populationGrowth;
        public final float hazard;
        public final float accessibility;
        public final boolean freePort;
        public final boolean immigrationIncentives;
        public final float incentiveCredits;
        public final AdminState admin;

        public MarketState(String marketId, String factionId, boolean playerOwned,
                int size, float stability, float tariff, List<IndustryState> industries) {
            this(marketId, factionId, playerOwned, size, stability, tariff, industries,
                    "", "", 0f, 1f, 0f, false, false, 0f, AdminState.NONE);
        }

        public MarketState(String marketId, String factionId, boolean playerOwned,
                int size, float stability, float tariff, List<IndustryState> industries,
                String primaryEntityId, String colonyName, float populationGrowth,
                float hazard, float accessibility, boolean freePort,
                boolean immigrationIncentives, float incentiveCredits, AdminState admin) {
            this.marketId = safe(marketId);
            this.factionId = safe(factionId);
            this.playerOwned = playerOwned;
            this.size = clampInt(size, 1, 20);
            this.stability = clampFloat(stability, 0f, 10f);
            this.tariff = clampFloat(tariff, 0f, 5f);
            this.industries = industries == null
                    ? Collections.<IndustryState>emptyList()
                    : Collections.unmodifiableList(new ArrayList<IndustryState>(industries));
            this.primaryEntityId = safe(primaryEntityId);
            this.colonyName = safe(colonyName);
            this.populationGrowth = clampFloat(populationGrowth, 0f, 100000f);
            this.hazard = clampFloat(hazard, 0f, 10f);
            this.accessibility = clampFloat(accessibility, -5f, 10f);
            this.freePort = freePort;
            this.immigrationIncentives = immigrationIncentives;
            this.incentiveCredits = clampFloat(incentiveCredits, 0f, 10000000f);
            this.admin = admin == null ? AdminState.NONE : admin;
        }

        public String signature() {
            StringBuilder sb = new StringBuilder();
            sb.append(marketId).append('|').append(factionId).append('|')
                    .append(playerOwned ? '1' : '0').append('|').append(size).append('|')
                    .append(fmt1(stability)).append('|').append(fmt3(tariff)).append('|')
                    .append(primaryEntityId).append('|').append(colonyName).append('|')
                    .append(fmt1(populationGrowth)).append('|').append(fmt3(hazard)).append('|')
                    .append(fmt3(accessibility)).append('|')
                    .append(freePort ? '1' : '0').append(immigrationIncentives ? '1' : '0').append('|')
                    .append(Math.round(incentiveCredits)).append('|')
                    .append(admin.signature());
            for (IndustryState ind : industries) {
                sb.append('#').append(ind.signature());
            }
            return sb.toString();
        }
    }

    /** 0.7.4: Generic colony crisis / hostile activity progress snapshot. */
    public static final class CrisisState {
        public final String eventId;
        public final int progress;
        public final int maxProgress;
        public final String stage;
        public final boolean active;
        public final String summary;

        public CrisisState(String eventId, int progress, int maxProgress,
                String stage, boolean active, String summary) {
            this.eventId = safe(eventId);
            this.progress = Math.max(0, progress);
            this.maxProgress = Math.max(1, maxProgress);
            this.stage = safe(stage);
            this.active = active;
            this.summary = safe(summary);
        }

        public String signature() {
            return eventId + "|" + progress + "|" + maxProgress + "|" + stage
                    + "|" + (active ? "1" : "0") + "|" + summary;
        }
    }

    public static final class StockEntry {
        public final char kind;     // 'i' = cargo item, 's' = mothballed ship
        public final String type;   // CargoItemType name (for 'i') or variantId (for 's')
        public final String id;     // commodity/weapon/wing/special id (for 'i') or hullId (for 's')
        public final String data;   // special item data (for 'i') or "" (for 's')
        public final int qty;       // absolute quantity (STOCK_SYNC) or signed delta (STOCK_DELTA)

        public StockEntry(char kind, String type, String id, String data, int qty) {
            this.kind = (kind == 's') ? 's' : 'i';
            this.type = safe(type);
            this.id = safe(id);
            this.data = safe(data);
            this.qty = qty;
        }

        public String key() {
            return kind + "|" + type + "|" + id + "|" + data;
        }
    }

    public static final class FlagEntry {
        public final String key;
        public final char type;     // 'b' boolean, 'i' long/int, 'f' float, 's' string, 'u' unset
        public final String value;

        public FlagEntry(String key, char type, String value) {
            this.key = safe(key);
            this.type = type;
            this.value = safe(value);
        }

        public boolean sameAs(FlagEntry other) {
            return other != null && key.equals(other.key) && type == other.type && value.equals(other.value);
        }
    }

    // ------------------------------------------------------------------ survey codec

    public static MultiplayerMessage surveyMessage(long seq, List<SurveyEntry> entries) {
        MultiplayerMessage m = new MultiplayerMessage(SURVEY_SYNC);
        m.put("seq", seq);
        m.put("s", encodeSurveys(entries));
        return m;
    }

    public static String encodeSurveys(List<SurveyEntry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (SurveyEntry e : entries) {
            if (e == null || e.marketId.isEmpty()) continue;
            if (count >= MAX_SURVEYS) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(escape(e.marketId)).append(',').append(e.level);
        }
        return sb.toString();
    }

    public static List<SurveyEntry> decodeSurveys(String raw) {
        List<SurveyEntry> out = new ArrayList<SurveyEntry>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_SURVEYS) break;
            List<String> f = split(rec, ',');
            if (f.size() < 2) continue;
            String id = unescape(f.get(0));
            if (id.isEmpty()) continue;
            try {
                out.add(new SurveyEntry(id, Integer.parseInt(f.get(1))));
            } catch (NumberFormatException ignored) {
                // Skip malformed entry.
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ market & colony codec

    public static MultiplayerMessage marketStateMessage(long seq, List<MarketState> markets) {
        MultiplayerMessage m = new MultiplayerMessage(MARKET_STATE);
        m.put("seq", seq);
        m.put("m", encodeMarkets(markets));
        return m;
    }

    public static String encodeMarkets(List<MarketState> markets) {
        if (markets == null || markets.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (MarketState ms : markets) {
            if (ms == null || ms.marketId.isEmpty()) continue;
            if (count >= MAX_MARKETS) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(escape(ms.marketId)).append(',')
                    .append(escape(ms.factionId)).append(',')
                    .append(ms.playerOwned ? '1' : '0').append(',')
                    .append(ms.size).append(',')
                    .append(fmt1(ms.stability)).append(',')
                    .append(fmt3(ms.tariff)).append(',');
            int ic = 0;
            for (IndustryState ind : ms.industries) {
                if (ind == null || ind.id.isEmpty()) continue;
                if (ic >= MAX_INDUSTRIES) break;
                if (ic > 0) sb.append('|');
                ic++;
                int flags = (ind.building ? 1 : 0) | (ind.upgrading ? 2 : 0) | (ind.improved ? 4 : 0);
                sb.append(escape(ind.id)).append(':')
                        .append(escape(ind.aiCoreId)).append(':')
                        .append(escape(ind.specialItemId)).append(':')
                        .append(escape(ind.specialItemData)).append(':')
                        .append(flags).append(':')
                        .append(Math.round(ind.disruptedDays));
            }
            int cFlags = (ms.freePort ? 1 : 0) | (ms.immigrationIncentives ? 2 : 0);
            sb.append(',').append(escape(ms.primaryEntityId))
                    .append(',').append(escape(ms.colonyName))
                    .append(',').append(fmt1(ms.populationGrowth))
                    .append(',').append(fmt3(ms.hazard))
                    .append(',').append(fmt3(ms.accessibility))
                    .append(',').append(cFlags)
                    .append(',').append(Math.round(ms.incentiveCredits))
                    .append(',').append(ms.admin.encode());
        }
        return sb.toString();
    }

    public static List<MarketState> decodeMarkets(String raw) {
        List<MarketState> out = new ArrayList<MarketState>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_MARKETS) break;
            List<String> f = split(rec, ',');
            if (f.size() < 7) continue;
            String marketId = unescape(f.get(0));
            if (marketId.isEmpty()) continue;
            String factionId = unescape(f.get(1));
            boolean playerOwned = "1".equals(f.get(2));
            int size;
            float stability;
            float tariff;
            try {
                size = Integer.parseInt(f.get(3));
                stability = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(4));
                tariff = com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(f.get(5));
            } catch (NumberFormatException e) {
                continue;
            }
            List<IndustryState> industries = new ArrayList<IndustryState>();
            String indRaw = f.get(6);
            if (!indRaw.isEmpty()) {
                for (String irec : split(indRaw, '|')) {
                    if (industries.size() >= MAX_INDUSTRIES) break;
                    List<String> inf = split(irec, ':');
                    if (inf.size() < 6) continue;
                    String iid = unescape(inf.get(0));
                    if (iid.isEmpty()) continue;
                    String aiCore = unescape(inf.get(1));
                    String spId = unescape(inf.get(2));
                    String spData = unescape(inf.get(3));
                    int flags = parseIntSafe(inf.get(4), 0);
                    float disrupted = parseFloatSafe(inf.get(5), 0f);
                    industries.add(new IndustryState(
                            iid, aiCore, spId, spData,
                            (flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0,
                            disrupted));
                }
            }
            if (f.size() >= 15) {
                String primaryEntityId = unescape(f.get(7));
                String colonyName = unescape(f.get(8));
                float popGrowth = parseFloatSafe(f.get(9), 0f);
                float hazard = parseFloatSafe(f.get(10), 1f);
                float accessibility = parseFloatSafe(f.get(11), 0f);
                int cFlags = parseIntSafe(f.get(12), 0);
                float incCredits = parseFloatSafe(f.get(13), 0f);
                AdminState admin = AdminState.decode(f.get(14));
                out.add(new MarketState(marketId, factionId, playerOwned, size, stability, tariff, industries,
                        primaryEntityId, colonyName, popGrowth, hazard, accessibility,
                        (cFlags & 1) != 0, (cFlags & 2) != 0, incCredits, admin));
            } else {
                out.add(new MarketState(marketId, factionId, playerOwned, size, stability, tariff, industries));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ stock codec

    public static MultiplayerMessage stockSyncMessage(long seq, String marketId, String submarketId, List<StockEntry> items) {
        MultiplayerMessage m = new MultiplayerMessage(STOCK_SYNC);
        m.put("seq", seq);
        m.put("mk", safe(marketId));
        m.put("sm", safe(submarketId));
        m.put("st", encodeStock(items));
        return m;
    }

    public static MultiplayerMessage stockDeltaMessage(long seq, String marketId, String submarketId, List<StockEntry> deltas) {
        return stockDeltaMessage(seq, marketId, submarketId, deltas, "");
    }

    public static MultiplayerMessage stockDeltaMessage(long seq, String marketId, String submarketId, List<StockEntry> deltas, String txId) {
        MultiplayerMessage m = new MultiplayerMessage(STOCK_DELTA);
        m.put("seq", seq);
        m.put("mk", safe(marketId));
        m.put("sm", safe(submarketId));
        m.put("d", encodeStock(deltas));
        if (txId != null && !txId.isEmpty()) m.put("tx", safe(txId));
        return m;
    }

    // ------------------------------------------------------------------ 0.7.4 colony crisis codec

    public static MultiplayerMessage crisisSyncMessage(long seq, List<CrisisState> crises) {
        MultiplayerMessage m = new MultiplayerMessage(CRISIS_SYNC);
        m.put("seq", seq);
        m.put("c", encodeCrises(crises));
        return m;
    }

    public static String encodeCrises(List<CrisisState> crises) {
        if (crises == null || crises.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (CrisisState c : crises) {
            if (c == null || c.eventId.isEmpty()) continue;
            if (count >= MAX_CRISES) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(escape(c.eventId)).append(',')
                    .append(c.progress).append(',')
                    .append(c.maxProgress).append(',')
                    .append(escape(c.stage)).append(',')
                    .append(c.active ? '1' : '0').append(',')
                    .append(escape(c.summary));
        }
        return sb.toString();
    }

    public static List<CrisisState> decodeCrises(String raw) {
        List<CrisisState> out = new ArrayList<CrisisState>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_CRISES) break;
            List<String> f = split(rec, ',');
            if (f.size() < 6) continue;
            String id = unescape(f.get(0));
            if (id.isEmpty()) continue;
            out.add(new CrisisState(
                    id,
                    parseIntSafe(f.get(1), 0),
                    parseIntSafe(f.get(2), 100),
                    unescape(f.get(3)),
                    "1".equals(f.get(4)),
                    unescape(f.get(5))));
        }
        return out;
    }

    public static String encodeStock(List<StockEntry> entries) {
        if (entries == null || entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (StockEntry e : entries) {
            if (e == null || e.id.isEmpty() || e.qty == 0) continue;
            if (count >= MAX_STOCK_ITEMS) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(e.kind).append(',')
                    .append(escape(e.type)).append(',')
                    .append(escape(e.id)).append(',')
                    .append(escape(e.data)).append(',')
                    .append(e.qty);
        }
        return sb.toString();
    }

    public static List<StockEntry> decodeStock(String raw) {
        List<StockEntry> out = new ArrayList<StockEntry>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_STOCK_ITEMS) break;
            List<String> f = split(rec, ',');
            if (f.size() < 5) continue;
            char kind = f.get(0).isEmpty() ? 'i' : f.get(0).charAt(0);
            String type = unescape(f.get(1));
            String id = unescape(f.get(2));
            String data = unescape(f.get(3));
            if (id.isEmpty()) continue;
            try {
                int qty = Integer.parseInt(f.get(4));
                if (qty != 0) out.add(new StockEntry(kind, type, id, data, qty));
            } catch (NumberFormatException ignored) {
                // Skip malformed entry.
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ story flags & intel codec

    public static boolean isSyncableMemoryKey(String key) {
        if (key == null || key.length() < 2 || key.length() > 96) return false;
        if (key.charAt(0) != '$') return false;
        String lower = key.toLowerCase(Locale.ROOT);
        for (String prefix : BLOCKED_FLAG_PREFIXES) {
            if (lower.startsWith(prefix)) return false;
        }
        return true;
    }

    public static MultiplayerMessage storyFlagsMessage(long seq, List<FlagEntry> flags) {
        MultiplayerMessage m = new MultiplayerMessage(STORY_FLAGS);
        m.put("seq", seq);
        m.put("f", encodeFlags(flags));
        return m;
    }

    public static String encodeFlags(List<FlagEntry> flags) {
        if (flags == null || flags.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (FlagEntry e : flags) {
            if (e == null || !isSyncableMemoryKey(e.key)) continue;
            if (count >= MAX_FLAGS) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(escape(e.key)).append(',').append(e.type).append(',').append(escape(e.value));
        }
        return sb.toString();
    }

    public static List<FlagEntry> decodeFlags(String raw) {
        List<FlagEntry> out = new ArrayList<FlagEntry>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_FLAGS) break;
            List<String> f = split(rec, ',');
            if (f.size() < 3) continue;
            String key = unescape(f.get(0));
            if (!isSyncableMemoryKey(key)) continue;
            char type = f.get(1).isEmpty() ? 's' : f.get(1).charAt(0);
            if (type != 'b' && type != 'i' && type != 'f' && type != 's' && type != 'u') continue;
            String val = unescape(f.get(2));
            out.add(new FlagEntry(key, type, val));
        }
        return out;
    }

    public static MultiplayerMessage intelSyncMessage(long seq, List<String> removedKeys) {
        MultiplayerMessage m = new MultiplayerMessage(INTEL_SYNC);
        m.put("seq", seq);
        m.put("rm", encodeKeyList(removedKeys));
        return m;
    }

    public static String encodeKeyList(List<String> keys) {
        if (keys == null || keys.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (String k : keys) {
            if (k == null || k.isEmpty()) continue;
            if (count >= MAX_INTEL_KEYS) break;
            if (count > 0) sb.append(';');
            count++;
            sb.append(escape(k));
        }
        return sb.toString();
    }

    public static List<String> decodeKeyList(String raw) {
        List<String> out = new ArrayList<String>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (out.size() >= MAX_INTEL_KEYS) break;
            String k = unescape(rec);
            if (!k.isEmpty()) out.add(k);
        }
        return out;
    }

    // ------------------------------------------------------------------ anti-loop trackers

    /** Two-way survey tracker: higher survey level always wins; never downgrades or loops. */
    public static final class SurveyTracker {
        private final Map<String, Integer> known = new LinkedHashMap<String, Integer>();

        public void reset() { known.clear(); }

        public int size() { return known.size(); }

        public int getLevel(String marketId) {
            Integer v = known.get(marketId);
            return v == null ? 0 : v.intValue();
        }

        public List<SurveyEntry> snapshotAndSeed(Map<String, Integer> current) {
            List<SurveyEntry> out = new ArrayList<SurveyEntry>();
            if (current == null) return out;
            for (Map.Entry<String, Integer> e : current.entrySet()) {
                if (e.getKey() == null || e.getKey().isEmpty() || e.getValue() == null) continue;
                int lvl = clampInt(e.getValue().intValue(), 0, 3);
                int prev = getLevel(e.getKey());
                int best = Math.max(prev, lvl);
                known.put(e.getKey(), Integer.valueOf(best));
                if (best > 0) out.add(new SurveyEntry(e.getKey(), best));
            }
            return out;
        }

        public List<SurveyEntry> pollLocal(Map<String, Integer> current) {
            List<SurveyEntry> out = new ArrayList<SurveyEntry>();
            if (current == null) return out;
            for (Map.Entry<String, Integer> e : current.entrySet()) {
                if (e.getKey() == null || e.getKey().isEmpty() || e.getValue() == null) continue;
                int lvl = clampInt(e.getValue().intValue(), 0, 3);
                int prev = getLevel(e.getKey());
                if (lvl > prev) {
                    known.put(e.getKey(), Integer.valueOf(lvl));
                    out.add(new SurveyEntry(e.getKey(), lvl));
                }
            }
            return out;
        }

        public List<SurveyEntry> applyRemote(List<SurveyEntry> remote) {
            List<SurveyEntry> toApply = new ArrayList<SurveyEntry>();
            if (remote == null) return toApply;
            for (SurveyEntry e : remote) {
                if (e == null || e.marketId.isEmpty()) continue;
                int prev = getLevel(e.marketId);
                if (e.level > prev) {
                    known.put(e.marketId, Integer.valueOf(e.level));
                    toApply.add(e);
                }
            }
            return toApply;
        }
    }

    /** Anti-loop tracker for market & colony metadata. */
    public static final class MarketTracker {
        private final Map<String, String> knownSigs = new LinkedHashMap<String, String>();

        public void reset() { knownSigs.clear(); }

        public int size() { return knownSigs.size(); }

        public List<MarketState> pollChanges(List<MarketState> current) {
            List<MarketState> changed = new ArrayList<MarketState>();
            if (current == null) return changed;
            for (MarketState ms : current) {
                if (ms == null || ms.marketId.isEmpty()) continue;
                String sig = ms.signature();
                String prev = knownSigs.get(ms.marketId);
                if (!sig.equals(prev)) {
                    knownSigs.put(ms.marketId, sig);
                    changed.add(ms);
                }
            }
            return changed;
        }

        public List<MarketState> applyRemote(List<MarketState> remote) {
            List<MarketState> toApply = new ArrayList<MarketState>();
            if (remote == null) return toApply;
            for (MarketState ms : remote) {
                if (ms == null || ms.marketId.isEmpty()) continue;
                String sig = ms.signature();
                String prev = knownSigs.get(ms.marketId);
                if (!sig.equals(prev)) {
                    knownSigs.put(ms.marketId, sig);
                    toApply.add(ms);
                }
            }
            return toApply;
        }

        public void recordApplied(MarketState ms) {
            if (ms != null && !ms.marketId.isEmpty()) {
                knownSigs.put(ms.marketId, ms.signature());
            }
        }
    }

    /** Anti-loop tracker for submarket cargo & colony storage stock. */
    public static final class StockTracker {
        private final Map<String, Map<String, StockEntry>> baselines =
                new LinkedHashMap<String, Map<String, StockEntry>>();

        public void reset() { baselines.clear(); }

        public static String submarketKey(String marketId, String submarketId) {
            return safe(marketId) + "|" + safe(submarketId);
        }

        public boolean hasBaseline(String marketId, String submarketId) {
            return baselines.containsKey(submarketKey(marketId, submarketId));
        }

        public void seedBaseline(String marketId, String submarketId, List<StockEntry> items) {
            String key = submarketKey(marketId, submarketId);
            Map<String, StockEntry> map = new LinkedHashMap<String, StockEntry>();
            if (items != null) {
                for (StockEntry e : items) {
                    if (e != null && !e.id.isEmpty() && e.qty > 0) {
                        map.put(e.key(), e);
                    }
                }
            }
            baselines.put(key, map);
        }

        public List<StockEntry> pollDeltas(String marketId, String submarketId, List<StockEntry> current) {
            String key = submarketKey(marketId, submarketId);
            Map<String, StockEntry> curMap = new LinkedHashMap<String, StockEntry>();
            if (current != null) {
                for (StockEntry e : current) {
                    if (e != null && !e.id.isEmpty() && e.qty > 0) {
                        StockEntry existing = curMap.get(e.key());
                        if (existing == null) curMap.put(e.key(), e);
                        else curMap.put(e.key(), new StockEntry(e.kind, e.type, e.id, e.data, existing.qty + e.qty));
                    }
                }
            }
            Map<String, StockEntry> prev = baselines.get(key);
            if (prev == null) {
                baselines.put(key, curMap);
                return Collections.emptyList();
            }
            List<StockEntry> deltas = new ArrayList<StockEntry>();
            Set<String> allKeys = new LinkedHashSet<String>(prev.keySet());
            allKeys.addAll(curMap.keySet());
            for (String k : allKeys) {
                StockEntry p = prev.get(k);
                StockEntry c = curMap.get(k);
                int pq = p == null ? 0 : p.qty;
                int cq = c == null ? 0 : c.qty;
                int diff = cq - pq;
                if (diff != 0) {
                    StockEntry ref = c != null ? c : p;
                    deltas.add(new StockEntry(ref.kind, ref.type, ref.id, ref.data, diff));
                }
            }
            baselines.put(key, curMap);
            return deltas;
        }

        public void applyRemoteDeltas(String marketId, String submarketId, List<StockEntry> deltas) {
            if (deltas == null || deltas.isEmpty()) return;
            String key = submarketKey(marketId, submarketId);
            Map<String, StockEntry> map = baselines.get(key);
            if (map == null) {
                map = new LinkedHashMap<String, StockEntry>();
                baselines.put(key, map);
            }
            for (StockEntry d : deltas) {
                if (d == null || d.id.isEmpty() || d.qty == 0) continue;
                StockEntry prev = map.get(d.key());
                int nextQty = (prev == null ? 0 : prev.qty) + d.qty;
                if (nextQty <= 0) {
                    map.remove(d.key());
                } else {
                    map.put(d.key(), new StockEntry(d.kind, d.type, d.id, d.data, nextQty));
                }
            }
        }
    }

    /** Anti-loop tracker for non-transient sector story/mission/bounty memory flags. */
    public static final class FlagTracker {
        private final Map<String, FlagEntry> known = new LinkedHashMap<String, FlagEntry>();
        private boolean seeded = false;

        public void reset() {
            known.clear();
            seeded = false;
        }

        public boolean isSeeded() { return seeded; }

        public List<FlagEntry> seedAndSnapshot(Map<String, FlagEntry> current) {
            known.clear();
            List<FlagEntry> out = new ArrayList<FlagEntry>();
            if (current != null) {
                for (FlagEntry e : current.values()) {
                    if (e == null || !isSyncableMemoryKey(e.key) || e.type == 'u') continue;
                    known.put(e.key, e);
                    out.add(e);
                }
            }
            seeded = true;
            return out;
        }

        public List<FlagEntry> pollChanges(Map<String, FlagEntry> current) {
            if (!seeded) {
                seedAndSnapshot(current);
                return Collections.emptyList();
            }
            List<FlagEntry> changes = new ArrayList<FlagEntry>();
            Map<String, FlagEntry> cur = current == null ? Collections.<String, FlagEntry>emptyMap() : current;
            for (FlagEntry e : cur.values()) {
                if (e == null || !isSyncableMemoryKey(e.key) || e.type == 'u') continue;
                FlagEntry prev = known.get(e.key);
                if (!e.sameAs(prev)) {
                    known.put(e.key, e);
                    changes.add(e);
                }
            }
            List<String> removed = new ArrayList<String>();
            for (String k : known.keySet()) {
                if (!cur.containsKey(k)) removed.add(k);
            }
            for (String k : removed) {
                known.remove(k);
                changes.add(new FlagEntry(k, 'u', ""));
            }
            return changes;
        }

        public List<FlagEntry> applyRemote(List<FlagEntry> remote) {
            List<FlagEntry> toApply = new ArrayList<FlagEntry>();
            if (remote == null) return toApply;
            for (FlagEntry e : remote) {
                if (e == null || !isSyncableMemoryKey(e.key)) continue;
                if (e.type == 'u') {
                    if (known.remove(e.key) != null) toApply.add(e);
                } else {
                    FlagEntry prev = known.get(e.key);
                    if (!e.sameAs(prev)) {
                        known.put(e.key, e);
                        toApply.add(e);
                    }
                }
            }
            seeded = true;
            return toApply;
        }
    }

    /** Anti-loop tracker for completed/removed shared bounty & mission intel entries. */
    public static final class IntelTracker {
        private final Set<String> active = new LinkedHashSet<String>();
        private boolean seeded = false;

        public void reset() {
            active.clear();
            seeded = false;
        }

        public List<String> pollRemoved(Set<String> currentActive) {
            Set<String> cur = currentActive == null ? Collections.<String>emptySet() : currentActive;
            if (!seeded) {
                active.clear();
                active.addAll(cur);
                seeded = true;
                return Collections.emptyList();
            }
            List<String> removed = new ArrayList<String>();
            for (String k : active) {
                if (!cur.contains(k)) removed.add(k);
            }
            active.clear();
            active.addAll(cur);
            return removed;
        }

        public List<String> applyRemoteRemoved(List<String> removedKeys) {
            List<String> toRemove = new ArrayList<String>();
            if (removedKeys == null) return toRemove;
            for (String k : removedKeys) {
                if (k != null && !k.isEmpty() && active.remove(k)) {
                    toRemove.add(k);
                }
            }
            return toRemove;
        }
    }

    // ------------------------------------------------------------------ formatting & escaping

    /** 0.7.4: Anti-loop tracker for active colony crisis progress snapshots. */
    public static final class CrisisTracker {
        private final Map<String, String> lastSig = new LinkedHashMap<String, String>();

        public List<CrisisState> pollChanges(List<CrisisState> current) {
            List<CrisisState> changed = new ArrayList<CrisisState>();
            if (current == null) return changed;
            for (CrisisState c : current) {
                if (c == null || c.eventId.isEmpty()) continue;
                String sig = c.signature();
                if (!sig.equals(lastSig.get(c.eventId))) {
                    lastSig.put(c.eventId, sig);
                    changed.add(c);
                }
            }
            return changed;
        }

        public List<CrisisState> applyRemote(List<CrisisState> remote) {
            List<CrisisState> toApply = new ArrayList<CrisisState>();
            if (remote == null) return toApply;
            for (CrisisState c : remote) {
                if (c == null || c.eventId.isEmpty()) continue;
                String sig = c.signature();
                if (!sig.equals(lastSig.get(c.eventId))) {
                    lastSig.put(c.eventId, sig);
                    toApply.add(c);
                }
            }
            return toApply;
        }

        public void clear() { lastSig.clear(); }
    }

    /**
     * 0.7.4: Authoritative market & colony stockpile anti-duplication guard.
     * Prevents two peers from buying or withdrawing the same last unit simultaneously.
     */
    public static final class StockConsistencyGuard {
        public static final class ClaimResult {
            public final List<StockEntry> accepted;
            public final List<StockEntry> authoritativeSnapshot;
            public final boolean hadConflict;
            public final boolean duplicateTx;

            public ClaimResult(List<StockEntry> accepted, List<StockEntry> authoritativeSnapshot,
                    boolean hadConflict, boolean duplicateTx) {
                this.accepted = accepted;
                this.authoritativeSnapshot = authoritativeSnapshot;
                this.hadConflict = hadConflict;
                this.duplicateTx = duplicateTx;
            }
        }

        private final Map<String, Map<String, StockEntry>> stocks = new LinkedHashMap<String, Map<String, StockEntry>>();
        private final Set<String> seenTxIds = new LinkedHashSet<String>();
        private static final int MAX_TX_HISTORY = 2048;

        private static String bucketKey(String marketId, String submarketId) {
            return safe(marketId) + "|" + safe(submarketId);
        }

        public synchronized void seed(String marketId, String submarketId, List<StockEntry> entries) {
            Map<String, StockEntry> map = new LinkedHashMap<String, StockEntry>();
            if (entries != null) {
                for (StockEntry e : entries) {
                    if (e == null || e.id.isEmpty() || e.qty <= 0) continue;
                    String k = e.key();
                    StockEntry prev = map.get(k);
                    int q = prev == null ? e.qty : prev.qty + e.qty;
                    map.put(k, new StockEntry(e.kind, e.type, e.id, e.data, q));
                }
            }
            stocks.put(bucketKey(marketId, submarketId), map);
        }

        public synchronized int getQuantity(String marketId, String submarketId, String itemKey) {
            Map<String, StockEntry> map = stocks.get(bucketKey(marketId, submarketId));
            if (map == null) return 0;
            StockEntry e = map.get(itemKey);
            return e == null ? 0 : e.qty;
        }

        public synchronized ClaimResult validateAndApplyDelta(
                String marketId, String submarketId, String txId, List<StockEntry> requested) {
            String bk = bucketKey(marketId, submarketId);
            Map<String, StockEntry> map = stocks.get(bk);
            if (map == null) {
                map = new LinkedHashMap<String, StockEntry>();
                stocks.put(bk, map);
            }
            if (txId != null && !txId.isEmpty()) {
                if (seenTxIds.contains(txId)) {
                    return new ClaimResult(Collections.<StockEntry>emptyList(), snapshotList(map), false, true);
                }
                if (seenTxIds.size() >= MAX_TX_HISTORY) {
                    String oldest = seenTxIds.iterator().next();
                    seenTxIds.remove(oldest);
                }
                seenTxIds.add(txId);
            }
            List<StockEntry> accepted = new ArrayList<StockEntry>();
            boolean conflict = false;
            if (requested != null) {
                for (StockEntry req : requested) {
                    if (req == null || req.id.isEmpty() || req.qty == 0) continue;
                    String k = req.key();
                    StockEntry cur = map.get(k);
                    int have = cur == null ? 0 : cur.qty;
                    int appliedDelta;
                    if (req.qty < 0) {
                        int wantRemove = -req.qty;
                        if (wantRemove > have) {
                            conflict = true;
                            appliedDelta = -have;
                        } else {
                            appliedDelta = req.qty;
                        }
                    } else {
                        appliedDelta = req.qty;
                    }
                    int next = Math.max(0, have + appliedDelta);
                    if (next == 0) {
                        map.remove(k);
                    } else {
                        map.put(k, new StockEntry(req.kind, req.type, req.id, req.data, next));
                    }
                    if (appliedDelta != 0) {
                        accepted.add(new StockEntry(req.kind, req.type, req.id, req.data, appliedDelta));
                    }
                }
            }
            return new ClaimResult(accepted, snapshotList(map), conflict, false);
        }

        private static List<StockEntry> snapshotList(Map<String, StockEntry> map) {
            return new ArrayList<StockEntry>(map.values());
        }

        public synchronized void clear() {
            stocks.clear();
            seenTxIds.clear();
        }
    }


    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static int clampInt(int v, int min, int max) {
        if (v < min) return min;
        if (v > max) return max;
        return v;
    }

    private static float clampFloat(float v, float min, float max) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return min;
        if (v < min) return min;
        if (v > max) return max;
        return v;
    }

    private static int parseIntSafe(String s, int def) {
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return def; }
    }

    private static float parseFloatSafe(String s, float def) {
        try { return com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(s); } catch (NumberFormatException e) { return def; }
    }

    private static String fmt1(float v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static String fmt3(float v) {
        return String.format(Locale.ROOT, "%.3f", v);
    }

    static String escape(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') sb.append("%25");
            else if (c == ';') sb.append("%3B");
            else if (c == ',') sb.append("%2C");
            else if (c == '|') sb.append("%7C");
            else if (c == ':') sb.append("%3A");
            else if (c == '=') sb.append("%3D");
            else if (c == '\n') sb.append("%0A");
            else if (c == '\r') sb.append("%0D");
            else sb.append(c);
        }
        return sb.toString();
    }

    static String unescape(String s) {
        if (s == null || s.indexOf('%') < 0) return s == null ? "" : s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                String hex = s.substring(i + 1, i + 3).toUpperCase(Locale.ROOT);
                if ("25".equals(hex)) { sb.append('%'); i += 2; continue; }
                if ("3B".equals(hex)) { sb.append(';'); i += 2; continue; }
                if ("2C".equals(hex)) { sb.append(','); i += 2; continue; }
                if ("7C".equals(hex)) { sb.append('|'); i += 2; continue; }
                if ("3A".equals(hex)) { sb.append(':'); i += 2; continue; }
                if ("3D".equals(hex)) { sb.append('='); i += 2; continue; }
                if ("0A".equals(hex)) { sb.append('\n'); i += 2; continue; }
                if ("0D".equals(hex)) { sb.append('\r'); i += 2; continue; }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static List<String> split(String s, char sep) {
        List<String> out = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == sep) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }
}
