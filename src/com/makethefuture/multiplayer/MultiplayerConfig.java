package com.makethefuture.multiplayer;

import java.util.HashSet;
import java.util.Set;

import org.apache.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;

/**
 * Settings for Multiplayer.
 *
 * Load order (later overrides earlier):
 *  1. data/config/multiplayer_defaults.json in the mod folder (via SettingsAPI.loadJSON)
 *  2. saves/common/multiplayer_config.json (via SettingsAPI.readJSONFromCommon)
 *  3. saves/common/multiplayer_config_<user>.json
 *     where <user> is the Java
 *     "user.name" system property with unsafe characters removed. Two copies of
 *     the game started by the SAME Windows user share one common folder, so for
 *     that case use role "auto" or change the role in game with the hotkey.
 *
 * Never touches the file classes the script sandbox blocks.
 */
public final class MultiplayerConfig {
    public static final String ROLE_AUTO = "auto";
    public static final String ROLE_COMMANDER = "commander";
    public static final String ROLE_OFFICER = "officer";

    public static final String DEFAULTS_PATH = "data/config/multiplayer_defaults.json";
    public static final String COMMON_FILE = "multiplayer_config.json";

    private static final Logger log = Global.getLogger(MultiplayerConfig.class);
    private static MultiplayerConfig instance;

    public String role = ROLE_AUTO;
    public String hostAddress = "127.0.0.1";
    public int port = 19420;
    public String callsign = "";
    public boolean autoConnect = true;
    public boolean combatLockdown = true;
    public boolean showStatusBanner = true;
    public int updatesPerSecond = 10;
    public final Set<String> cosmeticMods = new HashSet<String>();
    /**
     * While linked, keep campaign time running continuously (no pausing with Space, and no
     * automatic pause when you click into the other game's window), except while a dialog or
     * menu is open. On by default since 0.1.5.
     */
    public boolean keepUnpausedWhileLinked = true;
    /**
     * Partner visibility. true (default): the partner's fleet is always visible on the map
     * and marked on the system and sector maps. false: normal Starsector sensor range.
     */
    public boolean alwaysShowPartner = true;
    public boolean showHudPanel = true;
    /** 0.7.2: whether the Player List HUD is minimized to a compact square. */
    public boolean hudMinimized = false;
    public boolean enterToChat = true;
    /** 0.9.0: Rebindable in-game chat hotkey ("ENTER", "T", "Y", "C", "SLASH", "OFF"). */
    public String chatHotkey = "ENTER";
    public boolean showConnectionQuality = true;
    /** Milestone H: give each player their own colour in the Players panel and chat (default on). */
    public boolean colorCodePlayers = true;
    private Boolean colorCodePlayersOverride = null;
    /** 0.10.1: optional extra diagnostic logging in starsector.log (default off; works without LunaLib). */
    public boolean verboseLogging = false;
    private Boolean verboseLoggingOverride = null;
    /** 1.1.0: PvP fleet strength bars and balance-of-forces slider (default on). */
    public boolean showPvpFleetStrength = true;
    private Boolean showPvpFleetStrengthOverride = null;
    /** 1.1.0: Opt-in toggle to show teammates' personal contracts as read-only Intel cards (default off). */
    public boolean showTeammateContracts = false;
    private Boolean showTeammateContractsOverride = null;
    /**
     * Optional room password (0.1.6). On the Host, a non-empty password means only Guests who
     * enter the same password can join. On the Guest, this is the password sent to the Host.
     * Never written to the log.
     */
    public String roomPassword = "";
    /** Fixed game rules: consent-based duels, shared co-op loot, and shared surveys. */
    public static final boolean DUELS_ALLOWED = true;
    public static final boolean SHARED_LOOT = true;
    public static final boolean SHARED_SURVEYS = true;
    public final boolean pvpEnabled = DUELS_ALLOWED;
    /** 0.7.0: max players for a hosted game (default 4, allowed 2..8). */
    public int maxPlayers = 4;
    /** 0.7.0: display name of the hosted or joined lobby. */
    public String lobbyName = "";
    /** 0.7.0: pre-join starting fleet choice ("fresh", "import", "clone", "rider", or ""). */
    public String guestStartChoice = "";
    /** 0.7.0: local save folder name when guestStartChoice is "import". */
    public String guestImportSave = "";
    /** Optional preferred ship size/id when guestStartChoice is "rider" (empty = auto Host escort). */
    public String guestRiderShip = "";
    /** 1.1.0: selected rules.csv starter preset optionId when guestStartChoice is "fresh" (empty = first preset). */
    public String guestStarterPreset = "";
    /** Local port the game uses to talk to Multiplayer Helper. Change it only to run a second game + helper on the same PC. */
    public int helperPort = 19421;
    /** Host setting: whether Shared Radar is enabled in games this player hosts (on by default). */
    public boolean hostSharedRadar = true;
    /** Planet surveys and star system discoveries are shared in every game. */
    public final boolean hostSharedSurveys = SHARED_SURVEYS;
    /** Co-op battle bounties and salvage are split among teammates in every game. */
    public final boolean hostLootSplit = SHARED_LOOT;

    /** Runtime override for keeping the campaign running; survives settings reloads. Null = use the settings file. */
    private static Boolean keepUnpausedOverride = null;

    /** Runtime override for partner visibility; survives settings reloads. Null = use the settings file. */
    private static Boolean alwaysShowPartnerOverride = null;

    /** Runtime-only role override; null means use {@link #role}. */
    private String roleOverride = null;

    public static synchronized MultiplayerConfig get() {
        if (instance == null) instance = load();
        return instance;
    }

    public static synchronized MultiplayerConfig reload() {
        instance = load();
        return instance;
    }

    // ------------------------------------------------------------------ per-window choice (0.6.0)
    //
    // Two copies of the game on the same PC share saves/common/multiplayer_config.json. When this
    // window starts Hosting or Joining from the Multiplayer screen, its choice is kept in memory for
    // this window only, so loading a campaign (which re-reads the shared file) cannot switch this
    // window to the role the other window saved. The choice is still written to the file for
    // single-window convenience, and a new choice made on this window's Multiplayer screen replaces it.

    private static boolean windowPinned = false;
    private static String pinnedRole = ROLE_AUTO;
    private static boolean windowConnectionPinned = false;

    public static synchronized boolean isWindowConnectionPinned() { return windowConnectionPinned; }
    private static String pinnedHostAddress = "127.0.0.1";
    private static int pinnedPort = 19420;
    private static String pinnedRoomPassword = "";
    private static Integer pinnedMaxPlayers = null;
    private static String pinnedLobbyName = null;
    private static String pinnedGuestStartChoice = null;
    private static String pinnedGuestImportSave = null;
    private static String pinnedGuestRiderShip = null;
    private static String pinnedGuestStarterPreset = null;
    private static String pinnedCallsign = null;

    /** Keeps this window's Host/Join choice (role, address, port, room password) for this window only. */
    /** Remembers this window's maximum player count across reloads. */
    public static synchronized void pinMaxPlayers(int maxPlayers) {
        int clamped = Math.max(2, Math.min(8, maxPlayers));
        pinnedMaxPlayers = Integer.valueOf(clamped);
        if (instance != null) instance.maxPlayers = clamped;
    }

    /** Remembers this window's lobby name across reloads. */
    public static synchronized void pinLobbyMeta(String lobbyName) {
        pinnedLobbyName = lobbyName == null ? "" : lobbyName.trim();
        if (instance != null) {
            instance.lobbyName = pinnedLobbyName;
        }
    }

    /** Sanitizes a player display name (trimmed, max 24 chars, bracket-free). */
    public static String sanitizePlayerName(String name) {
        if (name == null) return "";
        String s = name.trim();
        if (s.length() > 24) s = s.substring(0, 24).trim();
        return s.replace('[', '(').replace(']', ')');
    }

    /** Remembers this window's Player Name across reloads (so two windows on one PC keep separate names). */
    public static synchronized void pinPlayerName(String name) {
        pinnedCallsign = sanitizePlayerName(name);
        if (instance != null) instance.callsign = pinnedCallsign;
    }

    /** Saves the Player Name to the settings file and pins it for this window. */
    public static synchronized boolean savePlayerName(String name) {
        String clean = sanitizePlayerName(name);
        MultiplayerConfig cur = get();
        cur.callsign = clean;
        pinnedCallsign = clean;
        String target = saveTargetFile();
        JSONObject existing = readCommon(target);
        if (existing == null) existing = new JSONObject();
        try { existing.put("callsign", clean); } catch (org.json.JSONException ignored) {}
        String text = buildSavedSettings(existing, cur.role, cur.hostAddress, cur.port, cur.roomPassword, cur);
        try {
            Global.getSettings().writeTextFileToCommon(target, text);
            return true;
        } catch (Exception e) {
            log.warn("Multiplayer: could not save Player Name: " + e);
            return false;
        }
    }

    /** 0.7.0: remembers the joiner's pre-join starting fleet choice across reloads. */
    public static synchronized void pinGuestStartChoice(String choice, String importSave) {
        pinGuestStartChoice(choice, importSave, pinnedGuestRiderShip == null ? "" : pinnedGuestRiderShip,
                pinnedGuestStarterPreset == null ? "" : pinnedGuestStarterPreset);
    }

    /** Remembers the joiner's pre-join starting fleet choice and optional rider ship preference across reloads. */
    public static synchronized void pinGuestStartChoice(String choice, String importSave, String riderShip) {
        pinGuestStartChoice(choice, importSave, riderShip,
                pinnedGuestStarterPreset == null ? "" : pinnedGuestStarterPreset);
    }

    /** Remembers the joiner's pre-join starting fleet choice, optional rider ship preference, and starter preset across reloads. */
    public static synchronized void pinGuestStartChoice(String choice, String importSave, String riderShip, String starterPreset) {
        pinnedGuestStartChoice = choice == null ? "" : choice.trim().toLowerCase();
        pinnedGuestImportSave = importSave == null ? "" : importSave.trim();
        pinnedGuestRiderShip = riderShip == null ? "" : riderShip.trim();
        pinnedGuestStarterPreset = starterPreset == null ? "" : starterPreset.trim();
        if (instance != null) {
            instance.guestStartChoice = pinnedGuestStartChoice;
            instance.guestImportSave = pinnedGuestImportSave;
            instance.guestRiderShip = pinnedGuestRiderShip;
            instance.guestStarterPreset = pinnedGuestStarterPreset;
        }
    }

    private static final long PENDING_GUEST_CHOICE_MS = 30L * 60L * 1000L;
    private static String pendingGuestChoiceFile = null;

    private static String guestChoiceFile() {
        return "multiplayer_guest_start_" + MultiplayerHelperClient.activePort() + ".json";
    }

    /** Carries this window's explicit pre-join choice across loading the downloaded campaign. */
    public static synchronized void persistGuestStartChoice() {
        try {
            MultiplayerConfig c = get();
            JSONObject o = new JSONObject();
            o.put("choice", c.guestStartChoice == null ? "" : c.guestStartChoice);
            o.put("importSave", c.guestImportSave == null ? "" : c.guestImportSave);
            o.put("riderShip", c.guestRiderShip == null ? "" : c.guestRiderShip);
            o.put("starterPreset", c.guestStarterPreset == null ? "" : c.guestStarterPreset);
            o.put("created", System.currentTimeMillis());
            o.put("pending", true);
            pendingGuestChoiceFile = guestChoiceFile();
            Global.getSettings().writeTextFileToCommon(pendingGuestChoiceFile, o.toString());
        } catch (Exception e) {
            log.warn("Multiplayer: could not save pre-join fleet choice; keeping it in memory", e);
        }
    }

    /** Restores a pending pre-join choice if the campaign load lost this window's in-memory choice. */
    public static synchronized void restoreGuestStartChoice() {
        MultiplayerConfig c = get();
        if (pinnedGuestStartChoice != null) {
            c.guestStartChoice = pinnedGuestStartChoice;
            if (pinnedGuestImportSave != null) c.guestImportSave = pinnedGuestImportSave;
            if (pinnedGuestRiderShip != null) c.guestRiderShip = pinnedGuestRiderShip;
            if (pinnedGuestStarterPreset != null) c.guestStarterPreset = pinnedGuestStarterPreset;
            return;
        }
        if (c.guestStartChoice != null && !c.guestStartChoice.trim().isEmpty()) return;
        try {
            String file = guestChoiceFile();
            SettingsAPI s = Global.getSettings();
            if (s == null || !s.fileExistsInCommon(file)) return;
            JSONObject o = s.readJSONFromCommon(file, false);
            if (o == null || !o.optBoolean("pending", false)) return;
            long age = System.currentTimeMillis() - o.optLong("created", 0L);
            if (age < 0L || age > PENDING_GUEST_CHOICE_MS) return;
            String choice = o.optString("choice", "").trim();
            if (choice.isEmpty()) return;
            pinGuestStartChoice(choice, o.optString("importSave", ""),
                    o.optString("riderShip", ""), o.optString("starterPreset", ""));
            pendingGuestChoiceFile = file;
            log.info("Multiplayer: restored pre-join fleet choice | choice=" + choice);
        } catch (Exception e) {
            log.warn("Multiplayer: could not restore pre-join fleet choice", e);
        }
    }

    public static synchronized void consumeGuestStartChoice() {
        try {
            String file = pendingGuestChoiceFile != null ? pendingGuestChoiceFile : guestChoiceFile();
            SettingsAPI s = Global.getSettings();
            if (s != null && s.fileExistsInCommon(file)) {
                JSONObject o = s.readJSONFromCommon(file, false);
                if (o != null && o.optBoolean("pending", false)) {
                    o.put("pending", false);
                    s.writeTextFileToCommon(file, o.toString());
                }
            }
        } catch (Exception e) {
            log.warn("Multiplayer: could not clear saved pre-join fleet choice", e);
        }
        pendingGuestChoiceFile = null;
    }

    public static synchronized void pinWindowConnection(String role, String hostAddress, int port, String roomPassword) {
        windowPinned = true;
        pinnedRole = normalizeRole(role);
        windowConnectionPinned = true;
        pinnedHostAddress = hostAddress == null || hostAddress.trim().isEmpty() ? "127.0.0.1" : hostAddress.trim();
        pinnedPort = port;
        pinnedRoomPassword = roomPassword == null ? "" : roomPassword.trim();
        if (instance != null) applyWindowPin(instance);
    }

    /** Forgets this window's kept choice, so the settings file decides again. */
    public static synchronized void clearWindowPin() {
        windowPinned = false;
        pinnedMaxPlayers = null;
        pinnedLobbyName = null;
        pinnedGuestStartChoice = null;
        pinnedGuestImportSave = null;
        pinnedGuestStarterPreset = null;
        pinnedCallsign = null;
    }

    public static synchronized boolean isWindowPinned() {
        return windowPinned;
    }

    private static void applyWindowPin(MultiplayerConfig c) {
        if (c == null) return;
        if (pinnedMaxPlayers != null) c.maxPlayers = pinnedMaxPlayers.intValue();
        if (pinnedLobbyName != null) c.lobbyName = pinnedLobbyName;
        if (pinnedGuestStartChoice != null) c.guestStartChoice = pinnedGuestStartChoice;
        if (pinnedGuestImportSave != null) c.guestImportSave = pinnedGuestImportSave;
        if (pinnedGuestStarterPreset != null) c.guestStarterPreset = pinnedGuestStarterPreset;
        if (pinnedGuestRiderShip != null) c.guestRiderShip = pinnedGuestRiderShip;
        if (pinnedCallsign != null) c.callsign = pinnedCallsign;
        if (!windowPinned) return;
        c.role = pinnedRole;
        c.roleOverride = null;
        c.hostAddress = pinnedHostAddress;
        c.port = pinnedPort;
        c.roomPassword = pinnedRoomPassword;
        if (pinnedLobbyName != null) c.lobbyName = pinnedLobbyName;
        if (pinnedGuestStartChoice != null) c.guestStartChoice = pinnedGuestStartChoice;
        if (pinnedGuestImportSave != null) c.guestImportSave = pinnedGuestImportSave;
        if (pinnedGuestRiderShip != null) c.guestRiderShip = pinnedGuestRiderShip;
        c.sanitize();
    }

    public String effectiveRoleSetting() {
        return roleOverride != null ? roleOverride : role;
    }

    public void setRoleOverride(String r) {
        roleOverride = r;
    }

    public String getRoleOverride() {
        return roleOverride;
    }

    public static String roleLabel(String role) {
        if (ROLE_COMMANDER.equals(role)) return "Commander (Host)";
        if (ROLE_OFFICER.equals(role)) return "Officer (Join)";
        return "Automatic";
    }

    public static MultiplayerConfig load() {
        MultiplayerConfig c = new MultiplayerConfig();
        SettingsAPI s = Global.getSettings();
        try {
            JSONObject d = s.loadJSON(DEFAULTS_PATH, "multiplayer");
            if (d != null) c.apply(d);
        } catch (Exception e) {
            log.warn("Multiplayer: could not read default settings, using built-in defaults", e);
        }
        JSONObject common = readCommon(COMMON_FILE);
        if (common != null) {
            c.apply(common);
        } else {
            // First launch: write a commented starter file players can edit.
            writeStarterFile();
        }
        String perUser = perUserFile();
        if (perUser != null) {
            JSONObject u = readCommon(perUser);
            if (u != null) c.apply(u);
        }
        c.sanitize();
        applyWindowPin(c);
        return c;
    }

    private static JSONObject readCommon(String name) {
        try {
            SettingsAPI s = Global.getSettings();
            if (!s.fileExistsInCommon(name)) return null;
            return s.readJSONFromCommon(name, false);
        } catch (Exception e) {
            log.warn("Multiplayer: could not read " + name + " from the common folder", e);
            return null;
        }
    }

    public static String perUserFile() {
        String user;
        try {
            user = System.getProperty("user.name");
        } catch (RuntimeException e) {
            return null;
        }
        if (user == null) return null;
        String clean = user.replaceAll("[^A-Za-z0-9_-]", "_");
        if (clean.isEmpty()) return null;
        return "multiplayer_config_" + clean + ".json";
    }

    private static boolean existsInCommon(String name) {
        try {
            return name != null && Global.getSettings().fileExistsInCommon(name);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void writeStarterFile() {
        try {
            String text = "{\n"
                    + "  \"role\": \"auto\",\n"
                    + "  \"hostAddress\": \"127.0.0.1\",\n"
                    + "  \"port\": 19420,\n"
                    + "  \"callsign\": \"\",\n"
                    + "  \"autoConnect\": true,\n"
                    + "  \"combatLockdown\": true,\n"
                    + "  \"showStatusBanner\": true,\n"
                    + "  \"updatesPerSecond\": 10,\n"
                    + "  \"cosmeticMods\": [],\n"
                    + "  \"keepUnpausedWhileLinked\": true,\n"
                    + "  \"alwaysShowPartner\": true,\n"
                    + "  \"roomPassword\": \"\"\n"
                    + "}\n";
            Global.getSettings().writeTextFileToCommon(COMMON_FILE, text);
        } catch (Exception e) {
            log.info("Multiplayer: could not create starter settings file: " + e);
        }
    }

    private void apply(JSONObject o) {
        role = o.optString("role", role).trim().toLowerCase();
        hostAddress = o.optString("hostAddress", hostAddress).trim();
        port = o.optInt("port", port);
        callsign = o.optString("callsign", callsign).trim();
        roomPassword = o.optString("roomPassword", roomPassword).trim();
        helperPort = o.optInt("helperPort", helperPort);
        autoConnect = o.optBoolean("autoConnect", autoConnect);
        combatLockdown = o.optBoolean("combatLockdown", combatLockdown);
        keepUnpausedWhileLinked = o.optBoolean("keepUnpausedWhileLinked", keepUnpausedWhileLinked);
        alwaysShowPartner = o.optBoolean("alwaysShowPartner", alwaysShowPartner);
        showHudPanel = o.optBoolean("showHudPanel", showHudPanel);
        hudMinimized = o.optBoolean("hudMinimized", hudMinimized);
        enterToChat = o.optBoolean("enterToChat", enterToChat);
        chatHotkey = normalizeChatHotkey(o.optString("chatHotkey", chatHotkey));
        showConnectionQuality = o.optBoolean("showConnectionQuality", showConnectionQuality);
        colorCodePlayers = o.optBoolean("colorCodePlayers", colorCodePlayers);
        verboseLogging = o.optBoolean("verboseLogging", verboseLogging);
        showPvpFleetStrength = o.optBoolean("showPvpFleetStrength", showPvpFleetStrength);
        showTeammateContracts = o.optBoolean("showTeammateContracts", showTeammateContracts);
        hostSharedRadar = o.optBoolean("hostSharedRadar", hostSharedRadar);
        // Retired game-rule keys in older settings files are ignored; those rules are always enabled.
        showStatusBanner = o.optBoolean("showStatusBanner", showStatusBanner);
        updatesPerSecond = o.optInt("updatesPerSecond", updatesPerSecond);
        if (o.has("maxPlayers")) {
            // Hosted game capacity (allowed 2..8, same clamp as pinMaxPlayers). A Host screen choice still wins in applyWindowPin.
            maxPlayers = Math.max(2, Math.min(8, o.optInt("maxPlayers", maxPlayers)));
        }
        JSONArray arr = o.optJSONArray("cosmeticMods");
        if (arr != null) {
            java.util.List<String> raw = new java.util.ArrayList<String>();
            int lim = Math.min(arr.length(), com.makethefuture.multiplayer.net.MultiplayerProtocol.MAX_COSMETIC_MODS * 4);
            for (int i = 0; i < lim; i++) {
                String id = arr.optString(i, "").trim();
                if (!id.isEmpty()) raw.add(id);
            }
            cosmeticMods.clear();
            cosmeticMods.addAll(com.makethefuture.multiplayer.net.MultiplayerProtocol.normalizeCosmeticMods(raw));
        }
    }

    private void sanitize() {
        if (ROLE_COMMANDER.equals(role) || "host".equals(role)) role = ROLE_COMMANDER;
        else if (ROLE_OFFICER.equals(role) || "join".equals(role)) role = ROLE_OFFICER;
        else role = ROLE_AUTO;
        if (port < 1024 || port > 65535) port = 19420;
        if (helperPort < 1024 || helperPort > 65535) helperPort = 19421;
        if (hostAddress.isEmpty()) hostAddress = "127.0.0.1";
        if (updatesPerSecond < 1) updatesPerSecond = 1;
        if (updatesPerSecond > 20) updatesPerSecond = 20;
        if (callsign.length() > 24) callsign = callsign.substring(0, 24);
        // Keep the callsign free of characters that would confuse labels.
        callsign = callsign.replace('[', '(').replace(']', ')');
        if (roomPassword.length() > MAX_PASSWORD_CHARS) roomPassword = roomPassword.substring(0, MAX_PASSWORD_CHARS);
    }

    public static final int MAX_PASSWORD_CHARS = 64;

    // ------------------------------------------------------------------ saving from the Multiplayer screen (0.1.6)

    /** The settings file the Multiplayer screen saves to, and that wins when settings are loaded. */
    public static String saveTargetFile() {
        String perUser = perUserFile();
        // A per-user file means this player uses per-user settings: save to the per-user file name.
        if (perUser != null && existsInCommon(perUser)) return perUser;
        return COMMON_FILE;
    }

    /** Pure: role value written to the settings file ("auto", "commander" or "officer"). */
    public static String normalizeRole(String r) {
        if (r == null) return ROLE_AUTO;
        String v = r.trim().toLowerCase();
        if (ROLE_COMMANDER.equals(v) || "host".equals(v)) return ROLE_COMMANDER;
        if (ROLE_OFFICER.equals(v) || "join".equals(v) || "guest".equals(v)) return ROLE_OFFICER;
        return ROLE_AUTO;
    }

    /** Short player-facing role name for the Multiplayer screen: Auto, Host or Guest. */
    public static String menuRoleLabel(String r) {
        String v = normalizeRole(r);
        if (ROLE_COMMANDER.equals(v)) return "Host";
        if (ROLE_OFFICER.equals(v)) return "Guest";
        return "Auto";
    }

    private static String jsonString(String v) {
        if (v == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c == '"' || c == '\\') sb.append('\\').append(c);
            else if (c < 0x20) sb.append(' ');
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    /**
     * Pure: builds the settings file text with the Multiplayer screen values applied on top of
     * whatever is already saved (existing), so other settings the player changed are kept.
     */
    public static String buildSavedSettings(JSONObject existing, String role, String hostAddress, int port,
                                            String roomPassword, MultiplayerConfig current) {
        JSONObject o;
        try {
            o = existing == null ? new JSONObject() : new JSONObject(existing.toString());
        } catch (org.json.JSONException e) {
            o = new JSONObject();
        }
        try {
            if (current != null) {
                if (!o.has("callsign")) o.put("callsign", current.callsign);
                if (!o.has("autoConnect")) o.put("autoConnect", current.autoConnect);
                if (!o.has("combatLockdown")) o.put("combatLockdown", current.combatLockdown);
                if (!o.has("showStatusBanner")) o.put("showStatusBanner", current.showStatusBanner);
                if (!o.has("updatesPerSecond")) o.put("updatesPerSecond", current.updatesPerSecond);
                if (!o.has("keepUnpausedWhileLinked")) o.put("keepUnpausedWhileLinked", current.keepUnpausedWhileLinked);
                if (!o.has("alwaysShowPartner")) o.put("alwaysShowPartner", current.alwaysShowPartner);
                if (!o.has("hostSharedRadar")) o.put("hostSharedRadar", current.hostSharedRadar);
                o.remove("hostSharedSurveys");
                o.remove("hostLootSplit");
                o.remove("pvpEnabled");
                o.put("hudMinimized", current.hudMinimized);
                if (!o.has("cosmeticMods")) {
                    JSONArray a = new JSONArray();
                    for (String id : current.cosmeticMods) a.put(id);
                    o.put("cosmeticMods", a);
                }
            }
            o.put("role", normalizeRole(role));
            o.put("hostAddress", hostAddress == null || hostAddress.trim().isEmpty() ? "127.0.0.1" : hostAddress.trim());
            o.put("port", port);
            o.put("roomPassword", roomPassword == null ? "" : roomPassword.trim());
            o.put("helperPort", current != null ? current.helperPort : 19421);
            o.put("chatHotkey", current != null ? normalizeChatHotkey(current.chatHotkey) : "ENTER");
        } catch (org.json.JSONException e) {
            // JSONObject.put only fails for NaN numbers, which cannot happen here
        }
        StringBuilder sb = new StringBuilder("{\n");
        String[] order = {"role", "hostAddress", "port", "callsign", "roomPassword", "helperPort", "autoConnect", "combatLockdown",
                "showStatusBanner", "updatesPerSecond", "cosmeticMods", "keepUnpausedWhileLinked", "alwaysShowPartner"};
        java.util.List<String> keys = new java.util.ArrayList<String>();
        for (String k : order) if (o.has(k)) keys.add(k);
        java.util.Iterator<?> it = o.keys();
        while (it.hasNext()) {
            String k = String.valueOf(it.next());
            if (!keys.contains(k)) keys.add(k);
        }
        for (int i = 0; i < keys.size(); i++) {
            String k = keys.get(i);
            Object v = o.opt(k);
            sb.append("  ").append(jsonString(k)).append(": ");
            if (v instanceof String) sb.append(jsonString((String) v));
            else if (v instanceof JSONArray || v instanceof JSONObject) sb.append(v.toString());
            else sb.append(String.valueOf(v));
            sb.append(i + 1 < keys.size() ? ",\n" : "\n");
        }
        sb.append("}\n");
        return sb.toString();
    }

    /**
     * Saves the Multiplayer screen values and applies them straight away.
     * Returns true if the settings file was written.
     */
    public static synchronized boolean saveMenuSettings(String role, String hostAddress, int port, String roomPassword) {
        return saveMenuSettings(role, hostAddress, port, roomPassword, get().helperPort);
    }

    /** Same as {@link #saveMenuSettings(String, String, int, String)}, also saving the Multiplayer Helper port. */
    public static synchronized boolean saveMenuSettings(String role, String hostAddress, int port, String roomPassword,
                                                        int helperPort) {
        MultiplayerConfig cur = get();
        String target = saveTargetFile();
        JSONObject existing = readCommon(target);
        cur.helperPort = helperPort;
        String text = buildSavedSettings(existing, role, hostAddress, port, roomPassword, cur);
        boolean written = false;
        try {
            Global.getSettings().writeTextFileToCommon(target, text);
            written = true;
        } catch (Exception e) {
            log.warn("Multiplayer: could not save Multiplayer settings: " + e);
        }
        cur.role = normalizeRole(role);
        cur.roleOverride = null;
        cur.hostAddress = hostAddress == null || hostAddress.trim().isEmpty() ? "127.0.0.1" : hostAddress.trim();
        cur.port = port;
        cur.roomPassword = roomPassword == null ? "" : roomPassword.trim();
        cur.helperPort = helperPort;
        cur.sanitize();
        // A choice made on this window's Multiplayer screen replaces this window's kept choice.
        if (windowPinned) {
            pinnedRole = cur.role;
            pinnedHostAddress = cur.hostAddress;
            pinnedPort = cur.port;
            pinnedRoomPassword = cur.roomPassword;
        }
        return written;
    }

    public boolean isKeepUnpausedWhileLinked() {
        Boolean o = keepUnpausedOverride;
        return o != null ? o.booleanValue() : keepUnpausedWhileLinked;
    }

    /** Flips the live setting and returns the new value. */
    public boolean toggleKeepUnpausedWhileLinked() {
        boolean next = !isKeepUnpausedWhileLinked();
        keepUnpausedOverride = Boolean.valueOf(next);
        return next;
    }

    /** True only when the optional LunaLib mod is installed and enabled. Safe on pure vanilla Starsector. */
    public static boolean isLunaLibEnabled() {
        try {
            if (Global.getSettings() == null || Global.getSettings().getModManager() == null) return false;
            return Global.getSettings().getModManager().isModEnabled("lunalib");
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean lunaBool(String fieldId, boolean fallback) {
        if (!isLunaLibEnabled()) return fallback;
        return LunaSettingsBridge.getBoolean(fieldId, fallback);
    }

    public boolean isAlwaysShowPartner() {
        Boolean o = alwaysShowPartnerOverride;
        if (o != null) return o.booleanValue();
        return lunaBool("mp_alwaysShowPartner", alwaysShowPartner);
    }



    /** Saves one boolean setting to the settings file, keeping everything else already saved. */
    private static boolean saveBooleanSetting(String key, boolean value) {
        MultiplayerConfig cur = get();
        try {
            String target = saveTargetFile();
            JSONObject existing = readCommon(target);
            if (existing == null) existing = new JSONObject();
            existing.put(key, value);
            String text = buildSavedSettings(existing, cur.role, cur.hostAddress, cur.port, cur.roomPassword, cur);
            Global.getSettings().writeTextFileToCommon(target, text);
            return true;
        } catch (Throwable t) {
            log.warn("Multiplayer: could not save setting " + key + ": " + t);
            return false;
        }
    }

    /** Sets and saves the Host's Shared Radar session setting. */
    public static synchronized boolean setHostSharedRadar(boolean on) {
        get().hostSharedRadar = on;
        return saveBooleanSetting("hostSharedRadar", on);
    }

    public boolean isShowHudPanel() {
        return lunaBool("mp_showHudPanel", showHudPanel);
    }

    public boolean isEnterToChatEnabled() {
        return lunaBool("mp_enterToChat", enterToChat);
    }

    public static final String[] CHAT_HOTKEY_OPTIONS = {"ENTER", "T", "Y", "C", "SLASH", "OFF"};

    public static String normalizeChatHotkey(String raw) {
        if (raw == null) return "ENTER";
        String u = raw.trim().toUpperCase(java.util.Locale.ROOT);
        for (String opt : CHAT_HOTKEY_OPTIONS) {
            if (opt.equals(u)) return opt;
        }
        if ("/".equals(u)) return "SLASH";
        return "ENTER";
    }

    public String effectiveChatHotkey() {
        String base = normalizeChatHotkey(chatHotkey);
        try {
            if (Global.getSettings().getModManager().isModEnabled("lunalib")) {
                String v = lunalib.lunaSettings.LunaSettings.getString("multiplayer", "mp_chatHotkey");
                if (v != null && !v.trim().isEmpty()) return normalizeChatHotkey(v);
            }
        } catch (Throwable ignored) {}
        return base;
    }

    public int chatHotkeyCode() {
        String hk = effectiveChatHotkey();
        if ("OFF".equals(hk) || !isEnterToChatEnabled()) return -1;
        if ("T".equals(hk)) return org.lwjgl.input.Keyboard.KEY_T;
        if ("Y".equals(hk)) return org.lwjgl.input.Keyboard.KEY_Y;
        if ("C".equals(hk)) return org.lwjgl.input.Keyboard.KEY_C;
        if ("SLASH".equals(hk)) return org.lwjgl.input.Keyboard.KEY_SLASH;
        return org.lwjgl.input.Keyboard.KEY_RETURN;
    }

    public String chatHotkeyLabel() {
        String hk = effectiveChatHotkey();
        if ("OFF".equals(hk) || !isEnterToChatEnabled()) return "Off";
        if ("ENTER".equals(hk)) return "Enter";
        if ("SLASH".equals(hk)) return "/";
        return hk;
    }

    public static String cycleChatHotkey() {
        MultiplayerConfig c = get();
        String cur = normalizeChatHotkey(c.chatHotkey);
        int idx = 0;
        for (int i = 0; i < CHAT_HOTKEY_OPTIONS.length; i++) {
            if (CHAT_HOTKEY_OPTIONS[i].equals(cur)) { idx = i; break; }
        }
        String next = CHAT_HOTKEY_OPTIONS[(idx + 1) % CHAT_HOTKEY_OPTIONS.length];
        c.chatHotkey = next;
        try {
            String target = saveTargetFile();
            JSONObject existing = readCommon(target);
            if (existing == null) existing = new JSONObject();
            existing.put("chatHotkey", next);
            String text = buildSavedSettings(existing, c.role, c.hostAddress, c.port, c.roomPassword, c);
            Global.getSettings().writeTextFileToCommon(target, text);
        } catch (Throwable ignored) {}
        return next;
    }

    public boolean isShowConnectionQuality() {
        return lunaBool("mp_showConnectionQuality", showConnectionQuality);
    }

    /** Milestone H: player colour-coding (optional Mod Settings toggle, default on; works without LunaLib). */
    public boolean isColorCodePlayers() {
        Boolean o = colorCodePlayersOverride;
        if (o != null) return o.booleanValue();
        return lunaBool("mp_colorCodePlayers", colorCodePlayers);
    }

    /** Test/runtime override for player colour-coding (null = use settings). */
    public void setColorCodePlayersOverride(Boolean on) {
        colorCodePlayersOverride = on;
    }

    /** 0.10.1: optional verbose diagnostic logging (Mod Settings toggle, default off; works without LunaLib). */
    public boolean isVerboseLogging() {
        Boolean o = verboseLoggingOverride;
        if (o != null) return o.booleanValue();
        return lunaBool("mp_verboseLogging", verboseLogging);
    }

    /** Test/runtime override for verbose diagnostic logging (null = use settings). */
    public void setVerboseLoggingOverride(Boolean on) {
        verboseLoggingOverride = on;
    }

    /** PvP fleet strength bars and balance slider (Mod Settings toggle, default on; works without LunaLib). */
    public boolean isShowPvpFleetStrength() {
        Boolean o = showPvpFleetStrengthOverride;
        if (o != null) return o.booleanValue();
        return lunaBool("mp_showPvpFleetStrength", showPvpFleetStrength);
    }

    /** Test/runtime override for the PvP fleet strength overlay (null = use settings). */
    public void setShowPvpFleetStrengthOverride(Boolean on) {
        showPvpFleetStrengthOverride = on;
    }

    /** Opt-in toggle to show teammates' personal contracts as read-only Intel cards (default off). */
    public boolean isShowTeammateContracts() {
        Boolean o = showTeammateContractsOverride;
        if (o != null) return o.booleanValue();
        return lunaBool("mp_showTeammateContracts", showTeammateContracts);
    }

    /** Test/runtime override for the teammate contracts Intel toggle (null = use settings). */
    public void setShowTeammateContractsOverride(Boolean on) {
        showTeammateContractsOverride = on;
    }

    /** Updates and persists the local teammate contracts Intel preference. */
    public static synchronized void setShowTeammateContracts(boolean show) {
        MultiplayerConfig cur = get();
        cur.showTeammateContracts = show;
        cur.showTeammateContractsOverride = Boolean.valueOf(show);
        try {
            String target = saveTargetFile();
            JSONObject existing = readCommon(target);
            if (existing == null) existing = new JSONObject();
            existing.put("showTeammateContracts", show);
            String text = buildSavedSettings(existing, cur.role, cur.hostAddress, cur.port, cur.roomPassword, cur);
            Global.getSettings().writeTextFileToCommon(target, text);
        } catch (Exception e) {
            log.debug("Multiplayer: could not persist showTeammateContracts preference: " + e.getMessage());
        }
    }

    /** Flips the live partner-visibility setting and returns the new value. */
    public boolean toggleAlwaysShowPartner() {
        boolean next = !isAlwaysShowPartner();
        alwaysShowPartnerOverride = Boolean.valueOf(next);
        return next;
    }

    /**
     * Pure decision: should the campaign be unpaused right now?
     * Only while the option is on, the link is connected, the campaign is paused,
     * and no dialog, menu or battle is open (so menus and dialogs still work normally).
     */
    public static boolean shouldKeepUnpaused(boolean enabled, boolean linked, boolean paused,
                                             boolean showingDialog, boolean showingMenu, boolean inCombat) {
        return enabled && linked && paused && !showingDialog && !showingMenu && !inCombat;
    }

    public boolean isHudMinimized() {
        return hudMinimized;
    }

    public static synchronized void setHudMinimized(boolean minimized) {
        MultiplayerConfig cur = get();
        if (cur.hudMinimized == minimized) return;
        cur.hudMinimized = minimized;
        try {
            String target = saveTargetFile();
            JSONObject existing = readCommon(target);
            if (existing == null) existing = new JSONObject();
            existing.put("hudMinimized", minimized);
            String text = buildSavedSettings(existing, cur.role, cur.hostAddress, cur.port, cur.roomPassword, cur);
            Global.getSettings().writeTextFileToCommon(target, text);
        } catch (Throwable ignored) {}
    }
}
