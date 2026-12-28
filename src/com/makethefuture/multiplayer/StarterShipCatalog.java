package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;

/**
 * Discovers the starter ships offered by the new-game rules (vanilla plus any mods that merge
 * rows into data/campaign/rules.csv).
 *
 * Each AddNewGameChoices row lists dialog options as "order:optionId:label" lines. The matching
 * NewGameOptionSelected row (condition "$option == optionId") adds the starting ships with
 * "NGCAddShip variantId" commands; the first one is the ship the player commands.
 */
public final class StarterShipCatalog {
    private static final Logger log = Global.getLogger(StarterShipCatalog.class);

    public static final String RULES_PATH = "data/campaign/rules.csv";
    public static final String CORE_MOD_ID = "starfarer-core";
    /** Used only when the rules yield no valid starter variant. */
    public static final String FALLBACK_VARIANT = "wolf_Starting";
    /** Vanilla BeginNewGameCreation base credits when rules.csv omits NGCAddCredits. */
    public static final long DEFAULT_BASE_CREDITS = 2000L;

    private static final Pattern OPTION_CONDITION = Pattern.compile("\\$option\\s*==\\s*\"?([A-Za-z0-9_.-]+)\"?");
    private static final Pattern ADD_SHIP = Pattern.compile("^NGCAddShip\\s+(.+)$");
    private static final Pattern ADD_CREDITS = Pattern.compile("^NGCAddCredits\\s+(-?\\d+)(?:\\s+.*)?$");

    private StarterShipCatalog() {}

    /** One starter fleet preset: dialog option, label, ships (first = flagship), and total starting credits. */
    public static final class StarterShip {
        public final String optionId;
        public final String label;
        public final int order;
        public final List<String> variantIds;
        public final long startingCredits;

        public StarterShip(String optionId, String label, int order, List<String> variantIds) {
            this(optionId, label, order, variantIds, DEFAULT_BASE_CREDITS);
        }

        public StarterShip(String optionId, String label, int order, List<String> variantIds, long startingCredits) {
            this.optionId = optionId == null ? "" : optionId;
            this.label = label == null ? "" : label;
            this.order = order;
            this.variantIds = Collections.unmodifiableList(new ArrayList<String>(variantIds));
            this.startingCredits = Math.max(0L, startingCredits);
        }

        /** The ship the player commands for this start (first NGCAddShip). */
        public String flagshipVariantId() { return variantIds.isEmpty() ? "" : variantIds.get(0); }

        /** Concise player-facing preset title derived from the rules.csv dialog label. */
        public String shortTitle() {
            return formatShortTitle(label, optionId);
        }

        /** Concise player-facing ship summary (e.g. "Wolf-class frigate" or "Apogee-class cruiser + 4 ships"). */
        public String shipSummary() {
            return formatShipSummary(variantIds);
        }

        /** Player-facing starting credits label (e.g. "20,000 credits"). */
        public String creditsText() {
            return String.format(Locale.US, "%,d credits", startingCredits);
        }

        @Override public String toString() {
            return optionId + " [" + order + "] \"" + label + "\" " + variantIds + " (" + startingCredits + " cr)";
        }
    }

    /** Returns true when the variant id exists in the loaded game data. */
    public interface VariantCheck {
        boolean exists(String variantId);
    }

    // ------------------------------------------------------------------ pure parsing (unit-testable)

    /**
     * Parses rules.csv rows (column name -> cell text) into starter options, in dialog order.
     * Options whose selection adds no NGCAddShip (randomized starts, difficulty, tutorial) are skipped,
     * as are dev-mode-only options. Commanded-ship variants are deduplicated (first option wins).
     * Never throws; malformed rows are ignored.
     */
    public static List<StarterShip> parse(List<Map<String, String>> rows) {
        List<StarterShip> out = new ArrayList<StarterShip>();
        if (rows == null) return out;
        try {
            long baseCredits = DEFAULT_BASE_CREDITS;
            boolean foundBaseCredits = false;
            Map<String, String[]> choices = new LinkedHashMap<String, String[]>(); // optionId -> {order, label}
            Map<String, List<String>> shipsByOption = new LinkedHashMap<String, List<String>>();
            Map<String, Long> creditsByOption = new LinkedHashMap<String, Long>();
            for (Map<String, String> row : rows) {
                if (row == null) continue;
                String id = cell(row, "id");
                if (id.startsWith("#")) continue; // commented-out rule
                String trigger = cell(row, "trigger");
                if ("BeginNewGameCreation".equals(trigger)) {
                    long sum = 0L;
                    boolean any = false;
                    for (String line : cell(row, "script").split("\\r?\\n")) {
                        Long cr = parseAddCreditsLine(line);
                        if (cr != null) { sum += cr.longValue(); any = true; }
                    }
                    if (any && !foundBaseCredits) {
                        baseCredits = Math.max(0L, sum);
                        foundBaseCredits = true;
                    }
                } else if ("AddNewGameChoices".equals(trigger)) {
                    if (isDevOnly(cell(row, "conditions"))) continue;
                    for (String line : cell(row, "options").split("\\r?\\n")) {
                        String[] opt = parseOptionLine(line);
                        if (opt == null) continue;
                        if (!choices.containsKey(opt[1])) {
                            choices.put(opt[1], new String[] { opt[0], opt[2] });
                        }
                    }
                } else if ("NewGameOptionSelected".equals(trigger)) {
                    Matcher m = OPTION_CONDITION.matcher(cell(row, "conditions"));
                    if (!m.find()) continue;
                    String optionId = m.group(1);
                    List<String> ships = shipsByOption.get(optionId);
                    if (ships == null) {
                        ships = new ArrayList<String>();
                        shipsByOption.put(optionId, ships);
                    }
                    long extraCredits = creditsByOption.containsKey(optionId) ? creditsByOption.get(optionId).longValue() : 0L;
                    for (String line : cell(row, "script").split("\\r?\\n")) {
                        String v = parseAddShipLine(line);
                        if (v != null && !ships.contains(v)) ships.add(v);
                        Long cr = parseAddCreditsLine(line);
                        if (cr != null) extraCredits += cr.longValue();
                    }
                    creditsByOption.put(optionId, Long.valueOf(extraCredits));
                }
            }
            final List<StarterShip> found = new ArrayList<StarterShip>();
            for (Map.Entry<String, String[]> e : choices.entrySet()) {
                List<String> ships = shipsByOption.get(e.getKey());
                if (ships == null || ships.isEmpty()) continue;
                String[] c = e.getValue();
                long bonus = creditsByOption.containsKey(e.getKey()) ? creditsByOption.get(e.getKey()).longValue() : 0L;
                found.add(new StarterShip(e.getKey(), c[1], parseOrder(c[0]), ships, Math.max(0L, baseCredits + bonus)));
            }
            // Stable sort by dialog order (insertion order breaks ties).
            final Map<StarterShip, Integer> seqOf = new HashMap<StarterShip, Integer>();
            for (int i = 0; i < found.size(); i++) seqOf.put(found.get(i), Integer.valueOf(i));
            Collections.sort(found, new Comparator<StarterShip>() {
                public int compare(StarterShip a, StarterShip b) {
                    if (a.order != b.order) return a.order < b.order ? -1 : 1;
                    return seqOf.get(a).intValue() - seqOf.get(b).intValue();
                }
            });
            out.addAll(found);
        } catch (RuntimeException e) {
            out.clear();
        }
        return out;
    }

    /** "0:ngcWolf:A bounty hunter, ..." -> {order, optionId, label}; null if not an option line. */
    static String[] parseOptionLine(String line) {
        if (line == null) return null;
        String s = line.trim();
        if (s.isEmpty() || s.startsWith("#")) return null;
        int c1 = s.indexOf(':');
        if (c1 < 0) return null;
        int c2 = s.indexOf(':', c1 + 1);
        if (c2 < 0) return null;
        String order = s.substring(0, c1).trim();
        String optionId = s.substring(c1 + 1, c2).trim();
        String label = unquote(s.substring(c2 + 1).trim());
        if (optionId.isEmpty()) return null;
        return new String[] { order, optionId, label };
    }

    /** "NGCAddShip wolf_Starting" or NGCAddShip "tempest_Starting" -> variant id; null otherwise (comments, NGCAddShipSilent). */
    static String parseAddShipLine(String line) {
        if (line == null) return null;
        String s = line.trim();
        if (s.isEmpty() || s.startsWith("#")) return null;
        Matcher m = ADD_SHIP.matcher(s);
        if (!m.matches()) return null;
        String arg = m.group(1).trim();
        if (arg.startsWith("\"")) {
            int end = arg.indexOf('"', 1);
            arg = end > 0 ? arg.substring(1, end) : arg.substring(1);
        } else {
            int cut = arg.length();
            for (int i = 0; i < arg.length(); i++) {
                char ch = arg.charAt(i);
                if (ch == ' ' || ch == '\t') { cut = i; break; }
            }
            arg = arg.substring(0, cut);
        }
        arg = arg.trim();
        return arg.isEmpty() ? null : arg;
    }

    /** "NGCAddCredits 18000" -> 18000L; null otherwise (comments, other commands). */
    static Long parseAddCreditsLine(String line) {
        if (line == null) return null;
        String s = line.trim();
        if (s.isEmpty() || s.startsWith("#")) return null;
        Matcher m = ADD_CREDITS.matcher(s);
        if (!m.matches()) return null;
        try {
            return Long.valueOf(Long.parseLong(m.group(1)));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Formats a concise player-facing title from a rules.csv starter label. */
    public static String formatShortTitle(String rawLabel, String optionId) {
        String s = rawLabel == null ? "" : rawLabel.trim();
        if (s.isEmpty()) return optionId == null || optionId.isEmpty() ? "Starter Fleet" : optionId;
        String tag = "";
        int openParen = s.lastIndexOf('(');
        int closeParen = s.lastIndexOf(')');
        if (openParen >= 0 && closeParen > openParen && closeParen == s.length() - 1) {
            String inner = s.substring(openParen + 1, closeParen).trim();
            if (!inner.isEmpty() && inner.length() <= 28) {
                tag = " (" + capitalizeFirst(inner) + ")";
            }
            s = s.substring(0, openParen).trim();
        }
        int cut = -1;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == ',' || ch == '.') { cut = i; break; }
        }
        String head = cut > 0 ? s.substring(0, cut).trim() : s;
        String low = head.toLowerCase(Locale.ROOT);
        if (low.startsWith("an ")) head = head.substring(3).trim();
        else if (low.startsWith("a ")) head = head.substring(2).trim();
        if (head.isEmpty()) head = s;
        return capitalizeFirst(head) + tag;
    }

    private static String capitalizeFirst(String s) {
        if (s == null || s.isEmpty()) return "";
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** Concise player-facing ship summary for a preset's ship list. */
    public static String formatShipSummary(List<String> variantIds) {
        if (variantIds == null || variantIds.isEmpty()) return FALLBACK_DISPLAY_NAME;
        String flag = variantIds.get(0);
        String name = displayNameForVariant(flag);
        if (name == null || name.isEmpty()) name = humanizeVariantId(flag);
        if (variantIds.size() == 1) return name;
        int escorts = variantIds.size() - 1;
        return name + " + " + escorts + (escorts == 1 ? " escort" : " escorts");
    }

    /** Headless-safe readable hull name from a variant id (e.g. "apogee_Starting" -> "Apogee"). */
    static String humanizeVariantId(String variantId) {
        if (variantId == null || variantId.trim().isEmpty()) return "Starter Ship";
        String s = variantId.trim();
        int u = s.indexOf('_');
        String base = u > 0 ? s.substring(0, u) : s;
        return capitalizeFirst(base);
    }

    /** Fallback preset used only when rules.csv cannot be read or yields no valid presets. */
    public static StarterShip fallbackPreset() {
        return new StarterShip("ngcWolf", "A bounty hunter, commanding a Wolf-class frigate", 0,
                Collections.singletonList(FALLBACK_VARIANT), DEFAULT_BASE_CREDITS);
    }

    /** Discovered starter presets from rules.csv, or a clean single-ship Wolf fallback if unavailable. */
    public static List<StarterShip> discoverOrFallback() {
        List<StarterShip> found = discover();
        if (found != null && !found.isEmpty()) return found;
        return Collections.singletonList(fallbackPreset());
    }

    /** Resolves a preset by optionId, falling back to the first preset in the list. */
    public static StarterShip findPreset(List<StarterShip> presets, String optionId) {
        if (presets == null || presets.isEmpty()) return null;
        if (optionId != null && !optionId.trim().isEmpty()) {
            String want = optionId.trim();
            for (StarterShip s : presets) {
                if (s != null && want.equalsIgnoreCase(s.optionId)) return s;
            }
        }
        return presets.get(0);
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && s.startsWith("\"")) {
            int end = s.indexOf('"', 1);
            if (end > 0) return (s.substring(1, end) + s.substring(end + 1)).trim();
        }
        return s.replace("\\\"", "\"");
    }

    private static int parseOrder(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return Integer.MAX_VALUE;
        }
    }

    private static boolean isDevOnly(String conditions) {
        for (String line : conditions.split("\\r?\\n")) {
            if (line.trim().equals("$global.isDevMode")) return true;
        }
        return false;
    }

    private static String cell(Map<String, String> row, String key) {
        String v = row.get(key);
        return v == null ? "" : v.trim();
    }

    /** Keeps only options whose commanded ship passes the check; a null check keeps everything. */
    public static List<StarterShip> filterValid(List<StarterShip> options, VariantCheck check) {
        List<StarterShip> out = new ArrayList<StarterShip>();
        if (options == null) return out;
        for (StarterShip s : options) {
            if (s == null) continue;
            String flag = s.flagshipVariantId();
            if (flag.isEmpty()) continue;
            if (check != null) {
                boolean ok;
                try {
                    ok = check.exists(flag);
                } catch (RuntimeException e) {
                    ok = false;
                }
                if (!ok) continue;
            }
            out.add(s);
        }
        return out;
    }

    /** Pure selection: first valid option's commanded ship, or FALLBACK_VARIANT when none. */
    public static String chooseDefault(List<StarterShip> parsed, VariantCheck check) {
        List<StarterShip> valid = filterValid(parsed, check);
        return valid.isEmpty() ? FALLBACK_VARIANT : valid.get(0).flagshipVariantId();
    }

    // ------------------------------------------------------------------ runtime lookup

    /** Reads the merged rules.csv (core + mods). Returns an empty list if it cannot be read. */
    public static List<Map<String, String>> loadMergedRules() {
        List<Map<String, String>> rows = new ArrayList<Map<String, String>>();
        try {
            SettingsAPI settings = Global.getSettings();
            if (settings == null) return rows;
            JSONArray arr = settings.getMergedSpreadsheetDataForMod("id", RULES_PATH, CORE_MOD_ID);
            if (arr == null) return rows;
            String[] cols = { "id", "trigger", "conditions", "script", "text", "options", "notes" };
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Map<String, String> row = new HashMap<String, String>();
                for (String c : cols) row.put(c, o.optString(c, ""));
                rows.add(row);
            }
        } catch (Throwable t) {
            log.warn("Multiplayer: could not read " + RULES_PATH + " for starter ships: " + t);
            rows.clear();
        }
        return rows;
    }

    private static VariantCheck settingsCheck() {
        return new VariantCheck() {
            public boolean exists(String variantId) {
                try {
                    SettingsAPI s = Global.getSettings();
                    return s != null && variantId != null && s.getVariant(variantId) != null;
                } catch (Throwable t) {
                    return false;
                }
            }
        };
    }

    /** Starter options from the loaded rules whose commanded ship variant exists. Never throws. */
    private static List<StarterShip> cachedDiscover = null;
    private static String cachedDisplayName = null;

    /**
     * Starter options from the merged rules.csv, cached after the first successful read so opening the
     * Multiplayer menu or switching tabs never re-parses rules.csv on the UI thread.
     */
    public static synchronized List<StarterShip> discover() {
        if (cachedDiscover != null) return cachedDiscover;
        try {
            if (Global.getSettings() == null) return new ArrayList<StarterShip>();
            List<StarterShip> found = filterValid(parse(loadMergedRules()), settingsCheck());
            if (found != null && !found.isEmpty()) {
                cachedDiscover = Collections.unmodifiableList(new ArrayList<StarterShip>(found));
                return cachedDiscover;
            }
            return found == null ? new ArrayList<StarterShip>() : found;
        } catch (Throwable t) {
            return new ArrayList<StarterShip>();
        }
    }

    /** Reads the starter options once at application load so the first menu open is instant. */
    public static void warmCache() {
        try {
            discover();
            defaultStarterDisplayName();
        } catch (Throwable ignored) {}
    }

    /** Forgets cached starter options (tests). */
    public static synchronized void clearCache() {
        cachedDiscover = null;
        cachedDisplayName = null;
    }

    /**
     * Variant for a fresh start: the commanded ship of the first valid starter option in the rules
     * (wolf_Starting in vanilla), or wolf_Starting if the rules yield no valid starter.
     */
    public static String defaultStarterVariant() {
        String chosen;
        int count = 0;
        try {
            List<StarterShip> valid = discover();
            count = valid.size();
            chosen = valid.isEmpty() ? FALLBACK_VARIANT : valid.get(0).flagshipVariantId();
        } catch (Throwable t) {
            chosen = FALLBACK_VARIANT;
        }
        log.info("Multiplayer: fresh-start ship " + chosen + " (" + count + " starter option(s) found in rules.csv)");
        return chosen;
    }

    /** Shown when the starter ship's name cannot be resolved (outside a live game, or missing hull data). */
    public static final String FALLBACK_DISPLAY_NAME = "Wolf-class frigate";

    /**
     * Player-facing name of the fresh-start ship, in vanilla's own style ("Wolf-class frigate",
     * "Apogee-class cruiser", "Wayfarer-class combat freighter"). Does not log, so UI rebuilds can call it.
     * Falls back to FALLBACK_DISPLAY_NAME when the name cannot be resolved. Never throws.
     */
    public static String defaultStarterDisplayName() {
        synchronized (StarterShipCatalog.class) {
            if (cachedDisplayName != null) return cachedDisplayName;
        }
        String name = computeDefaultStarterDisplayName();
        synchronized (StarterShipCatalog.class) {
            // Only cache once the rules were actually read, so an early call cannot pin the fallback.
            if (cachedDiscover != null) cachedDisplayName = name;
        }
        return name;
    }

    private static String computeDefaultStarterDisplayName() {
        try {
            List<StarterShip> valid = discover();
            String variantId = valid.isEmpty() ? FALLBACK_VARIANT : valid.get(0).flagshipVariantId();
            String name = displayNameForVariant(variantId);
            if (name == null && !FALLBACK_VARIANT.equals(variantId)) name = displayNameForVariant(FALLBACK_VARIANT);
            return name == null ? FALLBACK_DISPLAY_NAME : name;
        } catch (Throwable t) {
            return FALLBACK_DISPLAY_NAME;
        }
    }

    /** Hull name plus "-class" and the lower-case designation (or hull size); null if unavailable. */
    static String displayNameForVariant(String variantId) {
        try {
            SettingsAPI s = Global.getSettings();
            if (s == null || variantId == null || variantId.isEmpty()) return null;
            com.fs.starfarer.api.combat.ShipVariantAPI v = s.getVariant(variantId);
            if (v == null || v.getHullSpec() == null) return null;
            com.fs.starfarer.api.combat.ShipHullSpecAPI hull = v.getHullSpec();
            String hullName = hull.getHullName();
            if (hullName == null || hullName.trim().isEmpty()) return null;
            hullName = hullName.trim();
            String kind = hull.getDesignation();
            if (kind == null || kind.trim().isEmpty()) kind = hullSizeWord(hull.getHullSize());
            String base = hullName.toLowerCase(java.util.Locale.ROOT).endsWith("-class") ? hullName : hullName + "-class";
            if (kind == null || kind.trim().isEmpty()) return base;
            return base + " " + kind.trim().toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String hullSizeWord(com.fs.starfarer.api.combat.ShipAPI.HullSize size) {
        if (size == null) return "";
        switch (size) {
            case FRIGATE: return "frigate";
            case DESTROYER: return "destroyer";
            case CRUISER: return "cruiser";
            case CAPITAL_SHIP: return "capital ship";
            default: return "";
        }
    }
}
