package com.makethefuture.multiplayer;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Talks to the local Multiplayer Helper (a small program running next to Starsector) on 127.0.0.1:19421.
 *
 * Every call runs on a background daemon thread, so the game's UI thread never waits for the network.
 * Results are published as immutable snapshots that the Multiplayer window reads while drawing.
 * Uses only standard Java networking and the game's bundled org.json; no file or reflection APIs.
 */
public final class MultiplayerHelperClient {
    public static final int DEFAULT_PORT = 19421;
    /** Local ports automatically probed and claimed across up to 4 Starsector windows on one PC. */
    public static final int[] AUTO_PORTS = {19421, 19422, 19423, 19424};
    private static final String WINDOW_ID = "win-" + java.util.UUID.randomUUID().toString();
    private static volatile String lastKnownNodeId = "";

    /** 0.9.0: Returns this player's local iroh node ID if known from the Helper, or a stable per-window ID fallback. */
    public static String getLocalNodeId() {
        String n = lastKnownNodeId;
        return (n != null && !n.isEmpty()) ? n : WINDOW_ID;
    }

    /** 0.9.0: Returns only the real iroh node ID from the Helper, or "" if Helper is not running. */
    public static String getHelperNodeId() {
        String n = lastKnownNodeId;
        return n == null ? "" : n;
    }

    /** 0.9.0: Tells the local Helper (when hosting) to block an iroh node ID for the rest of this session. */
    public static void blockNodeAsync(final String nodeId) {
        blockNodeAsync(nodeId, null);
    }

    /** M4.5: Tells the local Helper (when hosting) to block an iroh node ID with validated display metadata. */
    public static void blockNodeAsync(final String nodeId, final MultiplayerMetadata.BlockedMeta meta) {
        if (nodeId == null || nodeId.trim().isEmpty()) return;
        final String clean = nodeId.trim();
        extras().submit(new Runnable() {
            public void run() {
                try {
                    JSONObject o = new JSONObject();
                    o.put("nodeId", clean);
                    if (meta != null) o.put("metadata", meta.toJson());
                    request(MultiplayerConfig.get().helperPort, "POST", "/host/block", o.toString(), READ_TIMEOUT_MS);
                } catch (Exception ignored) {
                    // Best effort when Helper is not running (e.g., direct LAN).
                }
            }
        });
    }
    /** M4.3: Tells the local Helper (when hosting) to lift a session rejoin block for an iroh node ID. */
    public static void unblockNodeAsync(final String nodeId) {
        if (nodeId == null || nodeId.trim().isEmpty()) return;
        final String clean = nodeId.trim();
        extras().submit(new Runnable() {
            public void run() {
                try {
                    JSONObject o = new JSONObject();
                    o.put("nodeId", clean);
                    Response r = request(MultiplayerConfig.get().helperPort, "POST", "/host/unblock", o.toString(), READ_TIMEOUT_MS);
                    if (r != null && r.code >= 400) {
                        org.apache.log4j.Logger.getLogger(MultiplayerHelperClient.class).warn(
                                "Multiplayer: helper did not lift the rejoin block (HTTP " + r.code + ")");
                    }
                } catch (Exception e) {
                    // Best effort when the Helper is not running (e.g., direct LAN); the Java block list is already updated.
                    org.apache.log4j.Logger.getLogger(MultiplayerHelperClient.class).warn(
                            "Multiplayer: could not reach the helper to lift a rejoin block: " + e);
                }
            }
        });
    }
    /** M4.4: result of saving a debug bundle. On success pathOrMessage is the saved .zip path. */
    public interface DebugBundleCallback {
        void done(boolean ok, String pathOrMessage);
    }

    /** M4.4: Asks the local Helper to write a sanitized debug bundle (including 1.1.0 Crash Forensics) and reports the saved path. */
    public static void saveDebugBundleAsync(final String sessionSummary, final DebugBundleCallback callback) {
        saveDebugBundleAsync(sessionSummary, CrashForensicsRecorder.get().exportJsonl(), null, callback);
    }

    /** 1.1.0: Asks the local Helper to write a sanitized debug bundle with an explicit forensics timeline and optional output filename. */
    public static void saveDebugBundleAsync(final String sessionSummary, final String forensicsTimeline,
                                            final String outputName, final DebugBundleCallback callback) {
        final String summary = sessionSummary == null ? "" : sessionSummary;
        final String timeline = forensicsTimeline == null ? "" : forensicsTimeline;
        extras().submit(new Runnable() {
            public void run() {
                boolean ok = false;
                String result;
                try {
                    JSONObject o = new JSONObject();
                    o.put("sessionSummary", summary);
                    if (!timeline.isEmpty()) o.put("forensicsTimeline", timeline);
                    if (outputName != null && !outputName.isEmpty()) o.put("outputName", outputName);
                    Response r = request(MultiplayerConfig.get().helperPort, "POST", "/debug/bundle", o.toString(), 30 * 1000);
                    JSONObject body = new JSONObject(r.body == null || r.body.isEmpty() ? "{}" : r.body);
                    String path = body.optString("path", "");
                    if (r.code == 200 && body.optBoolean("ok", false) && !path.isEmpty()) {
                        ok = true;
                        result = path;
                    } else {
                        result = "Could not save the debug bundle. Please try again.";
                        org.apache.log4j.Logger.getLogger(MultiplayerHelperClient.class).warn(
                                "Multiplayer: helper did not save the debug bundle (HTTP " + r.code + ")");
                    }
                } catch (Exception e) {
                    result = "Could not save the debug bundle. Make sure Multiplayer Helper is running and try again.";
                    org.apache.log4j.Logger.getLogger(MultiplayerHelperClient.class).warn(
                            "Multiplayer: could not reach the helper to save a debug bundle: " + e);
                }
                if (callback != null) {
                    try {
                        callback.done(ok, result);
                    } catch (RuntimeException e) {
                        org.apache.log4j.Logger.getLogger(MultiplayerHelperClient.class).warn(
                                "Multiplayer: debug bundle result could not be shown: " + e);
                    }
                }
            }
        });
    }

    public static final int CONNECT_TIMEOUT_MS = 600;
    public static final int READ_TIMEOUT_MS = 1500;
    /** Joining waits for the host's save to be copied, which can take a while on slow connections. */
    public static final int JOIN_READ_TIMEOUT_MS = 10 * 60 * 1000;
    public static final int HOST_READ_TIMEOUT_MS = 60 * 1000;
    private static final int MAX_RESPONSE_CHARS = 4 * 1024 * 1024;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private MultiplayerHelperClient() {}

    // ------------------------------------------------------------------ data

    /** One public running game. */
    public static final class Lobby {
        public final String roomId, roomCode, roomName, hostName, starsectorVersion, modListHash, campaignId;
        public final boolean hasPassword;
        public final boolean pvpEnabled;
        public final boolean sharedRadar;
        public final boolean sharedSurveys;
        public final boolean lootSplit;
        public final int playerCount, maxPlayers;
        /** Ping in ms, or -1 if unknown. */
        public final int pingMs;
        /** Validated Host portrait path, or the Multiplayer emblem when missing/invalid. */
        public final String hostPortrait;
        /** Optional advertised enabled mod IDs from the lobby's modProfile (empty if not provided). */
        public final List<String> enabledMods;
        /** Host-configured look-only mod IDs allowed to differ for this lobby (empty when none). */
        public final java.util.Set<String> cosmeticMods;
        public final String advertisedGameVersion;
        public final String advertisedModVersion;

        Lobby(JSONObject o) {
            roomId = o.optString("roomId", "");
            roomCode = o.optString("roomCode", "");
            roomName = o.optString("roomName", "");
            hostName = o.optString("hostName", "");
            starsectorVersion = o.optString("starsectorVersion", "");
            modListHash = o.optString("modListHash", "");
            campaignId = o.optString("campaignId", "");
            hasPassword = o.optBoolean("hasPassword", false);
            pvpEnabled = o.optBoolean("pvpEnabled", true);
            sharedRadar = o.optBoolean("sharedRadar", true);
            sharedSurveys = o.optBoolean("sharedSurveys", true);
            lootSplit = o.optBoolean("lootSplit", true);
            playerCount = o.optInt("playerCount", 0);
            maxPlayers = o.optInt("maxPlayers", 2);
            pingMs = o.has("pingMs") && !o.isNull("pingMs") ? o.optInt("pingMs", -1) : -1;
            hostPortrait = MultiplayerMetadata.validatePortraitOrEmblem(o.opt("hostPortrait"));
            List<String> mods = new ArrayList<String>();
            List<String> rawCosmetic = new ArrayList<String>();
            String gv = "";
            String mv = "";
            JSONObject mp = o.optJSONObject("modProfile");
            if (mp != null) {
                gv = mp.optString("gameVersion", "");
                mv = mp.optString("modVersion", "");
                JSONArray arr = mp.optJSONArray("enabledMods");
                if (arr != null) {
                    int lim = Math.min(arr.length(), 256);
                    for (int i = 0; i < lim; i++) {
                        String s = arr.optString(i, "").trim();
                        if (!s.isEmpty() && s.length() <= 160) mods.add(s);
                    }
                }
                JSONArray carr = mp.optJSONArray("cosmeticMods");
                if (carr != null) {
                    int lim = Math.min(carr.length(), com.makethefuture.multiplayer.net.MultiplayerProtocol.MAX_COSMETIC_MODS);
                    for (int i = 0; i < lim; i++) {
                        String s = carr.optString(i, "").trim();
                        if (!s.isEmpty()) rawCosmetic.add(s);
                    }
                }
            }
            enabledMods = Collections.unmodifiableList(mods);
            cosmeticMods = com.makethefuture.multiplayer.net.MultiplayerProtocol.normalizeCosmeticMods(rawCosmetic);
            advertisedGameVersion = gv;
            advertisedModVersion = mv;
        }

        Lobby(String roomId, String roomCode, String roomName, String hostName, boolean hasPassword,
              int playerCount, int maxPlayers) {
            this(roomId, roomCode, roomName, hostName, hasPassword, true, playerCount, maxPlayers, -1);
        }

        Lobby(String roomId, String roomCode, String roomName, String hostName, boolean hasPassword,
              boolean pvpEnabled, int playerCount, int maxPlayers, int pingMs) {
            this(roomId, roomCode, roomName, hostName, hasPassword, pvpEnabled, true, true, true, playerCount, maxPlayers, pingMs);
        }

        Lobby(String roomId, String roomCode, String roomName, String hostName, boolean hasPassword,
              boolean pvpEnabled, boolean sharedRadar, boolean sharedSurveys, boolean lootSplit,
              int playerCount, int maxPlayers, int pingMs) {
            this.roomId = roomId;
            this.roomCode = roomCode;
            this.roomName = roomName;
            this.hostName = hostName;
            this.starsectorVersion = "";
            this.modListHash = "";
            this.hasPassword = hasPassword;
            this.pvpEnabled = pvpEnabled;
            this.sharedRadar = sharedRadar;
            this.sharedSurveys = sharedSurveys;
            this.lootSplit = lootSplit;
            this.playerCount = playerCount;
            this.maxPlayers = maxPlayers;
            this.pingMs = pingMs;
            this.campaignId = "";
            this.hostPortrait = MultiplayerMetadata.EMBLEM;
            this.enabledMods = Collections.emptyList();
            this.cosmeticMods = Collections.emptySet();
            this.advertisedGameVersion = "";
            this.advertisedModVersion = "";
        }

        public Lobby(String roomId, String roomCode, String roomName, String hostName,
                     String modListHash, List<String> enabledMods, boolean hasPassword,
                     int playerCount, int maxPlayers, int pingMs) {
            this(roomId, roomCode, roomName, hostName, modListHash, enabledMods, null, hasPassword, playerCount, maxPlayers, pingMs);
        }

        public Lobby(String roomId, String roomCode, String roomName, String hostName,
                     String modListHash, List<String> enabledMods, java.util.Collection<String> cosmeticMods,
                     boolean hasPassword, int playerCount, int maxPlayers, int pingMs) {
            this.roomId = roomId == null ? "" : roomId;
            this.roomCode = roomCode == null ? "" : roomCode;
            this.roomName = roomName == null ? "" : roomName;
            this.hostName = hostName == null ? "" : hostName;
            this.starsectorVersion = "";
            this.modListHash = modListHash == null ? "" : modListHash;
            this.hasPassword = hasPassword;
            this.pvpEnabled = true;
            this.sharedRadar = true;
            this.sharedSurveys = true;
            this.lootSplit = true;
            this.playerCount = playerCount;
            this.maxPlayers = maxPlayers;
            this.pingMs = pingMs;
            this.campaignId = "";
            this.hostPortrait = MultiplayerMetadata.EMBLEM;
            this.enabledMods = enabledMods == null
                    ? Collections.<String>emptyList()
                    : Collections.unmodifiableList(new ArrayList<String>(enabledMods));
            this.cosmeticMods = com.makethefuture.multiplayer.net.MultiplayerProtocol.normalizeCosmeticMods(cosmeticMods);
            this.advertisedGameVersion = "";
            this.advertisedModVersion = "";
        }
    }

    /** One Starsector save on this computer, as listed by the Multiplayer Helper. */
    public static final class Save {
        public final String name;
        public final long lastModified, sizeBytes;
        public final boolean valid;
        /** 0.6.0: details from the save's descriptor.xml (empty when the Multiplayer Helper is older). */
        public final String characterName, saveDateUtc, portrait, difficulty, gameVersion;
        /** In-game clock timestamp in ms, or Long.MIN_VALUE when unknown. */
        public final long gameDateTimestamp;
        /** Number of ships in the player's fleet, or 0 if unknown. */
        public final int shipCount;
        public final String campaignId;
        public final boolean temporaryHostSave;

        Save(JSONObject o) {
            name = o.optString("name", "");
            temporaryHostSave = o.optBoolean("temporaryHostSave", false);
            lastModified = o.optLong("lastModified", 0L);
            sizeBytes = o.optLong("sizeBytes", 0L);
            valid = o.optBoolean("valid", true);
            characterName = o.optString("characterName", "");
            saveDateUtc = o.optString("saveDateUtc", "");
            portrait = o.optString("portrait", "");
            difficulty = o.optString("difficulty", "");
            gameVersion = o.optString("gameVersion", "");
            gameDateTimestamp = o.has("gameDateTimestamp") ? o.optLong("gameDateTimestamp", Long.MIN_VALUE) : Long.MIN_VALUE;
            shipCount = o.optInt("shipCount", 0);
            campaignId = o.optString("campaignId", "");
        }
    }

    /** What the Multiplayer Helper is doing right now. */
    public static final class Status {
        public final String state, message;
        public final String roomCode, saveName;
        public final int peerCount;
        public final long bytesTransferred, totalBytes;
        public final int localGamePort;
        /** 0.5.0: "direct", "relayed" or "none" for the online link through the helper. */
        public final String connectionType;
        /** 0.5.0: ping of the online link in ms, or -1 if unknown. */
        public final int pingMs;
        /** 1.1.0: rolling QUIC packet-loss percentage (0..100), or -1f when unknown/disconnected. */
        public final float packetLossPct;
        /** 0.9.0: Helper version & pre-join mod mismatch details. */
        public final String helperVersion;
        public final String hostGameVersion, clientGameVersion, hostModVersion, clientModVersion;
        public final List<String> hostMods, clientMods;
        public final java.util.Set<String> hostCosmeticMods;

        Status(JSONObject o) {
            state = o.optString("state", "idle");
            message = o.optString("message", "");
            roomCode = o.isNull("roomCode") ? "" : o.optString("roomCode", "");
            saveName = o.isNull("saveName") ? "" : o.optString("saveName", "");
            peerCount = o.optInt("peerCount", 0);
            bytesTransferred = o.optLong("bytesTransferred", 0L);
            totalBytes = o.optLong("totalBytes", 0L);
            localGamePort = o.isNull("localGamePort") ? 0 : o.optInt("localGamePort", 0);
            connectionType = o.isNull("connectionType") ? "" : o.optString("connectionType", "");
            pingMs = o.isNull("pingMs") ? -1 : o.optInt("pingMs", -1);
            packetLossPct = (o.has("packetLossPct") && !o.isNull("packetLossPct"))
                    ? (float) o.optDouble("packetLossPct", -1.0) : -1f;
            helperVersion = o.isNull("helperVersion") ? "" : o.optString("helperVersion", "");
            hostGameVersion = o.isNull("hostGameVersion") ? "" : o.optString("hostGameVersion", "");
            clientGameVersion = o.isNull("clientGameVersion") ? "" : o.optString("clientGameVersion", "");
            hostModVersion = o.isNull("hostModVersion") ? "" : o.optString("hostModVersion", "");
            clientModVersion = o.isNull("clientModVersion") ? "" : o.optString("clientModVersion", "");
            hostMods = parseStringList(o.optJSONArray("hostMods"));
            clientMods = parseStringList(o.optJSONArray("clientMods"));
            hostCosmeticMods = com.makethefuture.multiplayer.net.MultiplayerProtocol.normalizeCosmeticMods(
                    parseStringList(o.optJSONArray("hostCosmeticMods")));
        }

        private static List<String> parseStringList(JSONArray arr) {
            List<String> out = new ArrayList<String>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    String s = arr.optString(i, "");
                    if (!s.isEmpty()) out.add(s);
                }
            }
            return Collections.unmodifiableList(out);
        }
    }

    /** Result of a player action (Host Game, Join Game, Stop Hosting, Leave). */
    public static final class ActionResult {
        public final boolean ok;
        public final String error;
        public final String roomCode;
        public final String saveName;
        public final int localGamePort;

        ActionResult(boolean ok, String error, String roomCode, String saveName, int localGamePort) {
            this.ok = ok;
            this.error = error == null ? "" : error;
            this.roomCode = roomCode == null ? "" : roomCode;
            this.saveName = saveName == null ? "" : saveName;
            this.localGamePort = localGamePort;
        }
    }

    /** Immutable view of everything the Multiplayer window shows about the Multiplayer Helper. */
    public static final class Snapshot {
        public final long version;
        /** True after the first check finished. */
        public final boolean checked;
        public final boolean online;
        public final List<Lobby> lobbies;
        public final List<Save> saves;
        public final Status status;
        /** "host", "join", "stop", "leave" or "cancel" while that action is running; "" otherwise. */
        public final String busyAction;
        /** Counts finished actions, so the window can notice a new result. */
        public final int actionSerial;
        public final String lastAction;
        public final ActionResult lastResult;

        Snapshot(long version, boolean checked, boolean online, List<Lobby> lobbies, List<Save> saves,
                 Status status, String busyAction, int actionSerial, String lastAction, ActionResult lastResult) {
            this.version = version;
            this.checked = checked;
            this.online = online;
            this.lobbies = Collections.unmodifiableList(lobbies);
            this.saves = Collections.unmodifiableList(saves);
            this.status = status;
            this.busyAction = busyAction;
            this.actionSerial = actionSerial;
            this.lastAction = lastAction;
            this.lastResult = lastResult;
        }
    }

    // ------------------------------------------------------------------ parsing (pure)

    public static List<Lobby> parseLobbies(String json) throws JSONException {
        List<Lobby> out = new ArrayList<Lobby>();
        JSONObject root = new JSONObject(json);
        JSONArray arr = root.optJSONArray("lobbies");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Lobby l = new Lobby(o);
            if (!l.roomCode.isEmpty() || !l.roomId.isEmpty()) out.add(l);
        }
        return out;
    }

    public static List<Save> parseSaves(String json) throws JSONException {
        List<Save> out = new ArrayList<Save>();
        JSONObject root = new JSONObject(json);
        JSONArray arr = root.optJSONArray("saves");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Save s = new Save(o);
            if (!s.name.isEmpty()) out.add(s);
        }
        return out;
    }

    public static Status parseStatus(String json) throws JSONException {
        return new Status(new JSONObject(json));
    }

    public static boolean parseHealth(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String nid = o.optString("nodeId", ""); if (nid != null && !nid.trim().isEmpty()) lastKnownNodeId = nid.trim(); return o.optBoolean("ok", false);
        } catch (JSONException e) {
            return false;
        }
    }

    static ActionResult parseAction(String json, int httpCode) {
        try {
            JSONObject o = new JSONObject(json == null ? "" : json);
            boolean ok = o.optBoolean("ok", false) && httpCode >= 200 && httpCode < 300;
            String error = o.optString("error", "");
            if (ok && o.has("left") && !o.optBoolean("left", true)) {
                ok = false;
                if (error.isEmpty()) error = "Could not leave the game.";
            }
            if (!ok && error.isEmpty()) error = "The Multiplayer Helper could not do that";
            return new ActionResult(ok, error, o.isNull("roomCode") ? "" : o.optString("roomCode", ""),
                    o.isNull("saveName") ? "" : o.optString("saveName", ""),
                    o.isNull("localGamePort") ? 0 : o.optInt("localGamePort", 0));
        } catch (JSONException e) {
            return new ActionResult(false, "The Multiplayer Helper sent an answer that could not be read", "", "", 0);
        }
    }

    public static String hostStartBody(String roomName, String hostName, String saveName, boolean isPublic,
                                String password, String starsectorVersion) throws JSONException {
        return hostStartBody(roomName, hostName, saveName, isPublic, password, starsectorVersion, true);
    }

    public static String hostStartBody(String roomName, String hostName, String saveName, boolean isPublic,
                                String password, String starsectorVersion, boolean pvpEnabled) throws JSONException {
        return hostStartBody(roomName, hostName, saveName, isPublic, password, starsectorVersion, pvpEnabled, 4);
    }

    public static String hostStartBody(String roomName, String hostName, String saveName, boolean isPublic,
                                String password, String starsectorVersion, boolean pvpEnabled, int maxPlayers) throws JSONException {
        return hostStartBody(roomName, hostName, saveName, isPublic, password, starsectorVersion, pvpEnabled, maxPlayers,
                true, true, true);
    }

    public static String hostStartBody(String roomName, String hostName, String saveName, boolean isPublic,
                                String password, String starsectorVersion, boolean pvpEnabled, int maxPlayers,
                                boolean sharedRadar, boolean sharedSurveys, boolean lootSplit) throws JSONException {
        return hostStartBody(roomName, hostName, saveName, isPublic, password, starsectorVersion, pvpEnabled, maxPlayers,
                sharedRadar, sharedSurveys, lootSplit, false);
    }

    public static String hostStartBody(String roomName, String hostName, String saveName, boolean isPublic,
                                String password, String starsectorVersion, boolean pvpEnabled, int maxPlayers,
                                boolean sharedRadar, boolean sharedSurveys, boolean lootSplit,
                                boolean holdPublish) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("roomName", roomName == null ? "" : roomName);
        o.put("hostName", hostName == null ? "" : hostName);
        o.put("saveName", saveName == null ? "" : saveName);
        o.put("isPublic", isPublic);
        o.put("password", password == null ? "" : password);
        o.put("modListHash", localModListHash());
        o.put("starsectorVersion", starsectorVersion == null ? "" : starsectorVersion);
        o.put("pvpEnabled", pvpEnabled);
        o.put("sharedRadar", sharedRadar);
        o.put("sharedSurveys", sharedSurveys);
        o.put("lootSplit", lootSplit);
        o.put("maxPlayers", Math.max(2, Math.min(8, maxPlayers)));
        if (holdPublish) o.put("holdPublish", true);
        try {
            PlayerProfileConfig.Profile prof = PlayerProfileConfig.get();
            if (prof != null && PlayerProfileConfig.isAllowedPortrait(prof.portraitPath)) {
                o.put("hostPortrait", prof.portraitPath);
            }
        } catch (RuntimeException ignored) {}
        attachLocalModParityFields(o, starsectorVersion);
        try {
            java.util.Set<String> cosmetic = com.makethefuture.multiplayer.net.MultiplayerProtocol
                    .normalizeCosmeticMods(MultiplayerConfig.get().cosmeticMods);
            if (!cosmetic.isEmpty()) {
                JSONArray carr = new JSONArray();
                for (String id : cosmetic) carr.put(id);
                o.put("cosmeticMods", carr);
            }
        } catch (RuntimeException | org.json.JSONException e) {
            org.apache.log4j.Logger.getLogger(MultiplayerHelperClient.class).warn("Multiplayer helper: could not add host cosmeticMods to the host start request", e);
        }
        return o.toString();
    }

    public static String joinBody(String roomCode, String password) throws JSONException {
        return joinBody(roomCode, password, false, null);
    }

    public static String joinBody(String roomCode, String password, boolean riderRequested, String playerName) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("roomCode", roomCode == null ? "" : roomCode.trim());
        o.put("password", password == null ? "" : password);
        o.put("modListHash", localModListHash());
        attachLocalModParityFields(o, null);
        if (riderRequested) {
            o.put("riderRequested", true);
            o.put("playerName", PlayerProfileConfig.cleanDisplayName(playerName));
        }
        return o.toString();
    }

    /** Deterministic, sandbox-safe 128-bit hex hash of sorted, lowercased enabled mod IDs. */
    public static String computeModListHash(List<String> enabledMods) {
        if (enabledMods == null || enabledMods.isEmpty()) return "";
        List<String> clean = new ArrayList<String>();
        for (String raw : enabledMods) {
            if (raw == null) continue;
            String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
            if (!s.isEmpty() && !clean.contains(s)) clean.add(s);
        }
        if (clean.isEmpty()) return "";
        Collections.sort(clean);
        long h1 = 0xcbf29ce484222325L;
        long h2 = 0x84222325cbf29ce4L;
        for (String mod : clean) {
            for (int i = 0; i < mod.length(); i++) {
                long c = mod.charAt(i) & 0xffffL;
                h1 ^= c;
                h1 *= 0x100000001b3L;
                h2 ^= (c + 31L * (i + 1));
                h2 *= 0x9e3779b97f4a7c15L;
            }
            h1 ^= 0x1fL;
            h1 *= 0x100000001b3L;
            h2 ^= 0x1fL;
            h2 *= 0x9e3779b97f4a7c15L;
        }
        return String.format(java.util.Locale.ROOT, "%016x%016x", h1, h2);
    }

    /** Returns the deterministic hash of this client's currently enabled mods, or "" if unavailable. */
    public static String localModListHash() {
        try {
            List<String> mods = MultiplayerSession.localModList();
            if (mods != null && !mods.isEmpty()) return computeModListHash(mods);
        } catch (RuntimeException ignored) {}
        return computeModListHash(MultiplayerMenuShared.localEnabledModIds());
    }

    private static void attachLocalModParityFields(JSONObject o, String fallbackGameVer) throws JSONException {
        String gv = "";
        List<String> mods = null;
        try {
            gv = MultiplayerSession.localGameVersion();
            mods = MultiplayerSession.localModList();
        } catch (RuntimeException ignored) {}
        if ((gv == null || gv.isEmpty()) && fallbackGameVer != null) gv = fallbackGameVer;
        o.put("gameVersion", gv == null ? "" : gv);
        o.put("modVersion", MultiplayerModPlugin.MOD_VERSION);
        JSONArray arr = new JSONArray();
        if (mods != null) {
            for (String entry : mods) {
                if (entry != null && !entry.trim().isEmpty()) arr.put(entry.trim());
            }
        }
        o.put("enabledMods", arr);
    }

    // ------------------------------------------------------------------ HTTP

    static final class Response {
        final int code;
        final String body;
        Response(int code, String body) { this.code = code; this.body = body; }
    }

    static Response request(int port, String method, String path, String body, int readTimeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("http", "127.0.0.1", port, path).openConnection();
        try {
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(readTimeoutMs);
            c.setRequestMethod(method);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("Connection", "close");
            if (body != null) {
                byte[] bytes = body.getBytes(UTF8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                c.setFixedLengthStreamingMode(bytes.length);
                OutputStream out = c.getOutputStream();
                try {
                    out.write(bytes);
                    out.flush();
                } finally {
                    out.close();
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            return new Response(code, in == null ? "" : readAll(in));
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        Reader r = new InputStreamReader(in, UTF8);
        try {
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) >= 0) {
                sb.append(buf, 0, n);
                if (sb.length() > MAX_RESPONSE_CHARS) throw new IOException("answer too large");
            }
            return sb.toString();
        } finally {
            r.close();
        }
    }

    // ------------------------------------------------------------------ background worker

    /** Background state for one Multiplayer window session. All fields guarded by {@code lock}. */
    public static final class Session {
        private final int port;
        private final Object lock = new Object();
        private final ExecutorService actions;
        private final ExecutorService cancels;
        private final ExecutorService polls;
        private volatile boolean closed = false;
        private volatile Snapshot snapshot;
        private volatile boolean pollRunning = false;
        private volatile boolean pollAgain = false;

        private long version = 0;
        private boolean checked = false;
        private boolean online = false;
        private List<Lobby> lobbies = new ArrayList<Lobby>();
        private List<Save> saves = new ArrayList<Save>();
        private Status status = null;
        private String busyAction = "";
        private int actionSerial = 0;
        private String lastAction = "";
        private ActionResult lastResult = null;
        private long actionGeneration = 0L;
        private long cancelledGeneration = 0L;

        public Session(int port) {
            this.port = port;
            this.actions = Executors.newSingleThreadExecutor(daemonFactory("Multiplayer-HelperActions"));
            this.cancels = Executors.newSingleThreadExecutor(daemonFactory("Multiplayer-HelperCancel"));
            this.polls = Executors.newSingleThreadExecutor(daemonFactory("Multiplayer-HelperRefresh"));
            publish();
        }

        private static ThreadFactory daemonFactory(final String name) {
            return new ThreadFactory() {
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, name);
                    t.setDaemon(true);
                    return t;
                }
            };
        }

        /** Latest immutable snapshot. Never blocks on the network. */
        public Snapshot snapshot() {
            return snapshot;
        }

        public int port() {
            return port;
        }

        private void publish() {
            synchronized (lock) {
                version++;
                snapshot = new Snapshot(version, checked, online, new ArrayList<Lobby>(lobbies),
                        new ArrayList<Save>(saves), status, busyAction, actionSerial, lastAction, lastResult);
            }
        }

        /** Refreshes the Multiplayer Helper status, public games and saves in the background. */
        public void refresh() {
            if (closed) return;
            if (pollRunning) { pollAgain = true; return; }
            pollRunning = true;
            try {
                polls.execute(new Runnable() {
                    public void run() {
                        try {
                            do {
                                pollAgain = false;
                                pollOnce();
                            } while (pollAgain && !closed);
                        } finally {
                            pollRunning = false;
                        }
                    }
                });
            } catch (RuntimeException e) {
                pollRunning = false;
            }
        }

        /**
         * Re-reads this computer's save list from the Multiplayer Helper right now (localhost, short timeout)
         * and returns it, so a save deleted since the last background refresh is not offered or loaded.
         * Returns the last known list when the helper cannot be reached.
         */
        public List<Save> refreshSavesNow() {
            refreshSavesNow(null);
            synchronized (lock) {
                return new ArrayList<Save>(saves);
            }
        }

        /**
         * Like {@link #refreshSavesNow()}, and sets {@code fresh[0]} to true only when the helper answered
         * with a fresh save list, so callers can tell a deleted save from an unreachable helper.
         */
        public List<Save> refreshSavesNow(boolean[] fresh) {
            boolean got = false;
            try {
                Response r = request(port, "GET", "/saves", null, READ_TIMEOUT_MS);
                if (r.code == 200) {
                    got = true;
                    List<Save> parsed = parseSaves(r.body);
                    synchronized (lock) {
                        saves = parsed;
                    }
                    publish();
                }
            } catch (Exception e) {
                // keep the last known list
            }
            if (fresh != null && fresh.length > 0) fresh[0] = got;
            synchronized (lock) {
                return new ArrayList<Save>(saves);
            }
        }

        /**
         * Reads the actual saves on disk, including downloaded Host saves, to verify a join.
         * Does not change the cached list offered by the Host and local-save import pickers.
         */
        public List<Save> savesForJoinVerification(boolean[] fresh) {
            try {
                Response r = request(port, "GET", "/saves?include_temp=1", null, READ_TIMEOUT_MS);
                if (r.code == 200) {
                    List<Save> parsed = parseSaves(r.body);
                    if (fresh != null && fresh.length > 0) fresh[0] = true;
                    return parsed;
                }
            } catch (Exception e) {
                // keep the last known list
            }
            if (fresh != null && fresh.length > 0) fresh[0] = false;
            synchronized (lock) {
                return new ArrayList<Save>(saves);
            }
        }

        private void pollOnce() {
            boolean ok = false;
            try {
                Response h = request(port, "GET", "/health", null, READ_TIMEOUT_MS);
                ok = h.code == 200 && parseHealth(h.body);
            } catch (Exception e) {
                ok = false;
            }
            List<Lobby> newLobbies = new ArrayList<Lobby>();
            List<Save> newSaves = new ArrayList<Save>();
            Status newStatus = null;
            if (ok) {
                try {
                    Response r = request(port, "GET", "/lobbies", null, READ_TIMEOUT_MS);
                    if (r.code == 200) newLobbies = parseLobbies(r.body);
                } catch (Exception e) { /* keep empty list */ }
                try {
                    Response r = request(port, "GET", "/saves", null, READ_TIMEOUT_MS);
                    if (r.code == 200) newSaves = parseSaves(r.body);
                } catch (Exception e) { /* keep empty list */ }
                try {
                    Response r = request(port, "GET", "/status", null, READ_TIMEOUT_MS);
                    if (r.code == 200) newStatus = parseStatus(r.body);
                } catch (Exception e) { /* keep previous */ }
            }
            synchronized (lock) {
                checked = true;
                online = ok;
                if (ok) {
                    lobbies = newLobbies;
                    saves = newSaves;
                    if (newStatus != null) status = newStatus;
                } else {
                    lobbies = new ArrayList<Lobby>();
                    status = null;
                }
            }
            publish();
        }

        private void runAction(final String name, final String path, final String body, final int readTimeout) {
            final long myGen;
            synchronized (lock) {
                if (!busyAction.isEmpty()) return;
                busyAction = name;
                myGen = ++actionGeneration;
            }
            publish();
            try {
                actions.execute(new Runnable() {
                    public void run() {
                        ActionResult result;
                        try {
                            Response r = request(port, "POST", path, body == null ? "{}" : body, readTimeout);
                            result = parseAction(r.body, r.code);
                        } catch (Exception e) {
                            result = new ActionResult(false,
                                    "Could not reach the Multiplayer Helper. Make sure it is running.", "", "", 0);
                        }
                        synchronized (lock) {
                            boolean cancelled = "join".equals(name) && myGen <= cancelledGeneration;
                            if (!cancelled && name.equals(busyAction)) busyAction = "";
                            if (!cancelled) {
                                actionSerial++;
                                lastAction = name;
                                lastResult = result;
                            }
                        }
                        publish();
                        refresh();
                    }
                });
            } catch (RuntimeException e) {
                synchronized (lock) {
                    if (name.equals(busyAction)) busyAction = "";
                }
                publish();
            }
        }

        public void hostStart(String roomName, String hostName, String saveName, boolean isPublic,
                              String password, String starsectorVersion) {
            hostStart(roomName, hostName, saveName, isPublic, password, starsectorVersion, true);
        }

        public void hostStart(String roomName, String hostName, String saveName, boolean isPublic,
                              String password, String starsectorVersion, boolean pvpEnabled) {
            hostStart(roomName, hostName, saveName, isPublic, password, starsectorVersion, pvpEnabled, 4);
        }

        public void hostStart(String roomName, String hostName, String saveName, boolean isPublic,
                              String password, String starsectorVersion, boolean pvpEnabled, int maxPlayers) {
            hostStart(roomName, hostName, saveName, isPublic, password, starsectorVersion, pvpEnabled, maxPlayers, true, true, true);
        }

        public void hostStart(String roomName, String hostName, String saveName, boolean isPublic,
                              String password, String starsectorVersion, boolean pvpEnabled, int maxPlayers,
                              boolean sharedRadar, boolean sharedSurveys, boolean lootSplit) {
            String body;
            try {
                body = hostStartBody(roomName, hostName, saveName, isPublic, password, starsectorVersion, pvpEnabled, maxPlayers,
                        sharedRadar, sharedSurveys, lootSplit);
            } catch (JSONException e) {
                body = "{}";
            }
            runAction("host", "/host/start", body, HOST_READ_TIMEOUT_MS);
        }

        /** 1.1.0: starts hosting; with holdPublish the room stays unpublished until /host/publish (Host New Game). */
        public void hostStart(String roomName, String hostName, String saveName, boolean isPublic,
                              String password, String starsectorVersion, boolean pvpEnabled, int maxPlayers,
                              boolean sharedRadar, boolean sharedSurveys, boolean lootSplit, boolean holdPublish) {
            String body;
            try {
                body = hostStartBody(roomName, hostName, saveName, isPublic, password, starsectorVersion, pvpEnabled, maxPlayers,
                        sharedRadar, sharedSurveys, lootSplit, holdPublish);
            } catch (JSONException e) {
                body = "{}";
            }
            runAction("host", "/host/start", body, HOST_READ_TIMEOUT_MS);
        }

        public void hostStop() {
            runAction("stop", "/host/stop", "{}", READ_TIMEOUT_MS * 4);
        }

        public void join(String roomCode, String password) {
            String body;
            try {
                body = joinBody(roomCode, password);
            } catch (JSONException e) {
                body = "{}";
            }
            runAction("join", "/join", body, JOIN_READ_TIMEOUT_MS);
        }

        /** 1.1.0: joins; a rider asks the Host for approval before the save is downloaded. */
        public void join(String roomCode, String password, boolean riderRequested, String playerName) {
            String body;
            try {
                body = joinBody(roomCode, password, riderRequested, playerName);
            } catch (JSONException e) {
                body = "{}";
            }
            runAction("join", "/join", body, JOIN_READ_TIMEOUT_MS);
        }

        /** Cancels an in-progress join on a dedicated thread so it is never blocked by /join. */
        public void cancelJoin() {
            synchronized (lock) {
                if ("cancel".equals(busyAction)) return;
                cancelledGeneration = actionGeneration;
                busyAction = "cancel";
            }
            publish();
            try {
                cancels.execute(new Runnable() {
                    public void run() {
                        ActionResult result;
                        Status updatedStatus = null;
                        try {
                            Response r = request(port, "POST", "/leave", "{}", READ_TIMEOUT_MS * 4);
                            result = parseAction(r.body, r.code);
                            if (result.ok) {
                                try {
                                    Response sr = request(port, "GET", "/status", null, READ_TIMEOUT_MS);
                                    if (sr.code == 200) updatedStatus = parseStatus(sr.body);
                                } catch (Exception ignored) {
                                    // refresh() below will pick up the updated status
                                }
                            }
                        } catch (Exception e) {
                            result = new ActionResult(false,
                                    "Could not reach the Multiplayer Helper. Make sure it is running.", "", "", 0);
                        }
                        synchronized (lock) {
                            if (updatedStatus != null) status = updatedStatus;
                            if ("cancel".equals(busyAction)) busyAction = "";
                            actionSerial++;
                            lastAction = "cancel";
                            lastResult = result;
                        }
                        publish();
                        refresh();
                    }
                });
            } catch (RuntimeException e) {
                synchronized (lock) {
                    if ("cancel".equals(busyAction)) busyAction = "";
                }
                publish();
            }
        }

        public void leave() {
            boolean joiningNow;
            synchronized (lock) {
                joiningNow = "join".equals(busyAction);
            }
            if (joiningNow) {
                cancelJoin();
                return;
            }
            runAction("leave", "/leave", "{}", READ_TIMEOUT_MS * 4);
        }

        /** Stops background work. A join already under way in the Multiplayer Helper keeps going. */
        public void close() {
            closed = true;
            actions.shutdownNow();
            cancels.shutdownNow();
            polls.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ 0.5.0 local services

    /** Result of copying text to the clipboard through the Multiplayer Helper. */
    public interface CopyCallback {
        void done(boolean ok);
    }

    /** Result of loading a kept Guest fleet or reading a fleet from a save. */
    public interface FleetCallback {
        /** fleet is the kept fleet text, or "" when none was found. */
        void done(boolean ok, boolean found, String fleet);
    }

    private static ExecutorService extras() {
        ExecutorService e = extraPool;
        if (e == null) {
            synchronized (MultiplayerHelperClient.class) {
                if (extraPool == null) {
                    extraPool = Executors.newSingleThreadExecutor(new ThreadFactory() {
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "Multiplayer-HelperExtras");
                            t.setDaemon(true);
                            return t;
                        }
                    });
                }
                e = extraPool;
            }
        }
        return e;
    }

    private static volatile ExecutorService extraPool;

    /** 1.1.0 callback for background helper calls. */
    public interface SimpleCallback {
        void done(boolean ok);
    }

    private static void postBackground(final String path, final String body, final SimpleCallback cb) {
        final int port = activePort();
        try {
            extras().execute(new Runnable() {
                public void run() {
                    boolean ok = false;
                    try {
                        Response r = request(port, "POST", path, body == null ? "{}" : body, HOST_READ_TIMEOUT_MS);
                        ok = r.code >= 200 && r.code < 300 && new JSONObject(r.body).optBoolean("ok", false);
                    } catch (Exception e) {
                        ok = false;
                    }
                    if (cb != null) cb.done(ok);
                }
            });
        } catch (RuntimeException e) {
            if (cb != null) cb.done(false);
        }
    }

    static String saveNameBody(String saveName) {
        try {
            JSONObject o = new JSONObject();
            if (saveName != null && !saveName.trim().isEmpty()) o.put("saveName", saveName.trim());
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    /** 1.1.0: publishes a held room (Host New Game flow) with the newest save. */
    public static void publishHeldRoomAsync(SimpleCallback cb) {
        postBackground("/host/publish", saveNameBody(null), cb);
    }

    /** 1.1.0: refreshes the shared save_zip after the Host saves. */
    public static void refreshHostedSaveAsync() {
        postBackground("/host/refresh-save", saveNameBody(null), null);
    }

    /** 1.1.0: stops hosting (used to clear a held room after a cancelled New Game). */
    public static void stopHostingAsync() {
        postBackground("/host/stop", "{}", null);
    }

    /** 1.1.0: one rider waiting for the Host's approval before downloading the save. */
    public static final class PendingRiderApproval {
        public final long requestId;
        public final String nodeId;
        public final String playerName;
        public PendingRiderApproval(long requestId, String nodeId, String playerName) {
            this.requestId = requestId;
            this.nodeId = nodeId == null ? "" : nodeId;
            this.playerName = playerName == null ? "" : playerName;
        }
    }

    public interface PendingApprovalsCallback {
        void done(boolean ok, List<PendingRiderApproval> pending);
    }

    public interface PendingApprovalsWithNodesCallback {
        void done(boolean ok, List<PendingRiderApproval> pending, java.util.Set<String> connectedNodeIds);
    }

    /** 1.1.0: parses live helper-connected guest node IDs from /host/pending-rider-approvals. */
    public static java.util.Set<String> parseConnectedNodeIds(String json) {
        java.util.Set<String> out = new java.util.LinkedHashSet<String>();
        try {
            JSONObject o = new JSONObject(json == null ? "" : json);
            JSONArray arr = o.optJSONArray("connectedNodeIds");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                String n = arr.optString(i, "").trim();
                if (!n.isEmpty()) out.add(n);
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static List<PendingRiderApproval> parsePendingApprovals(String json) throws JSONException {
        List<PendingRiderApproval> out = new ArrayList<PendingRiderApproval>();
        JSONObject o = new JSONObject(json == null ? "" : json);
        JSONArray arr = o.optJSONArray("pending");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.optJSONObject(i);
            if (p == null) continue;
            String node = p.optString("nodeId", "").trim();
            if (node.isEmpty()) continue;
            out.add(new PendingRiderApproval(p.optLong("requestId", 0L), node, p.optString("playerName", "")));
        }
        return out;
    }

    /** 1.1.0: polls riders waiting for approval before the save download (GET /host/pending-rider-approvals). */
    public static void fetchPendingRiderApprovalsAsync(final PendingApprovalsCallback cb) {
        fetchPendingRiderApprovalsAsync(new PendingApprovalsWithNodesCallback() {
            public void done(boolean ok, List<PendingRiderApproval> pending, java.util.Set<String> connectedNodeIds) {
                if (cb != null) cb.done(ok, pending);
            }
        });
    }

    /** 1.1.0: polls pending rider approvals plus live connected guest node IDs for immediate disconnect cleanup. */
    public static void fetchPendingRiderApprovalsAsync(final PendingApprovalsWithNodesCallback cb) {
        final int port = activePort();
        try {
            extras().execute(new Runnable() {
                public void run() {
                    boolean ok = false;
                    List<PendingRiderApproval> list = new ArrayList<PendingRiderApproval>();
                    java.util.Set<String> connected = new java.util.LinkedHashSet<String>();
                    try {
                        Response r = request(port, "GET", "/host/pending-rider-approvals", null, READ_TIMEOUT_MS);
                        if (r.code == 200) {
                            list = parsePendingApprovals(r.body);
                            connected = parseConnectedNodeIds(r.body);
                            ok = true;
                        }
                    } catch (Exception e) {
                        ok = false;
                    }
                    if (cb != null) cb.done(ok, list, connected);
                }
            });
        } catch (RuntimeException e) {
            if (cb != null) cb.done(false, new ArrayList<PendingRiderApproval>(), new java.util.LinkedHashSet<String>());
        }
    }

    public static String riderDecisionBody(String nodeId, boolean allow) {
        try {
            JSONObject o = new JSONObject();
            o.put("nodeId", nodeId == null ? "" : nodeId.trim());
            o.put("allow", allow);
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    /** 1.1.0: sends the Host's allow/deny decision for a rider waiting before the save download. */
    public static void sendRiderApprovalDecisionAsync(String nodeId, boolean allow) {
        postBackground("/host/rider-approval-decision", riderDecisionBody(nodeId, allow), null);
    }

    static String textBody(String key, String value) {
        try {
            JSONObject o = new JSONObject();
            o.put(key, value == null ? "" : value);
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    static String fleetSaveBody(String key, String fleet) {
        try {
            JSONObject o = new JSONObject();
            o.put("key", key == null ? "" : key);
            o.put("fleet", fleet == null ? "" : fleet);
            return o.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    /** Copies text to the operating system clipboard (POST /clipboard). Runs in the background. */
    public static void copyToClipboard(final String text, final CopyCallback cb) {
        final int port = activePort();
        try {
            extras().execute(new Runnable() {
                public void run() {
                    boolean ok = false;
                    try {
                        Response r = request(port, "POST", "/clipboard", textBody("text", text), READ_TIMEOUT_MS * 2);
                        ok = r.code == 200 && new JSONObject(r.body).optBoolean("ok", false);
                    } catch (Exception e) {
                        ok = false;
                    }
                    if (cb != null) cb.done(ok);
                }
            });
        } catch (RuntimeException e) {
            if (cb != null) cb.done(false);
        }
    }

    /** Keeps the Guest fleet for one session (POST /guest-fleet/save). Runs in the background. */
    public static void saveGuestFleet(final String key, final String fleet) {
        final int port = activePort();
        try {
            extras().execute(new Runnable() {
                public void run() {
                    try {
                        request(port, "POST", "/guest-fleet/save", fleetSaveBody(key, fleet), READ_TIMEOUT_MS * 2);
                    } catch (Exception e) {
                        // the helper is not running; nothing to keep
                    }
                }
            });
        } catch (RuntimeException e) {
            // ignore
        }
    }

    /** Loads the kept Guest fleet for one session (POST /guest-fleet/load). Runs in the background. */
    public static void loadGuestFleet(final String key, final FleetCallback cb) {
        postFleet(key, "/guest-fleet/load", textBody("key", key), cb);
    }

    /** Diagnostic details for one saved-fleet read. */
    public static final class SaveReadResult {
        public final String saveName;
        public final String path;
        public final String reason;

        SaveReadResult(String saveName, String path, String reason) {
            this.saveName = saveName == null ? "" : saveName;
            this.path = path == null || path.isEmpty()
                    ? "saves/" + this.saveName + "/campaign.xml" : path;
            this.reason = reason == null ? "" : reason;
        }

        public String logFields(String overrideReason) {
            return "save=" + logValue(saveName) + " path=" + logValue(path)
                    + " reason=" + logValue(overrideReason == null ? reason : overrideReason);
        }
    }

    public interface SaveFleetCallback extends FleetCallback {
        void details(SaveReadResult result);
    }

    public static String logValue(String value) {
        if (value == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < value.length() && sb.length() < 1000; i++) {
            char c = value.charAt(i);
            if (c == '"' ) sb.append('\\').append('"');
            else if (Character.isISOControl(c)) sb.append(' ');
            else sb.append(c);
        }
        return sb.append('"').toString();
    }

    /** Reads the player fleet from one of this computer's saves (POST /save-fleet). Runs in the background. */
    public static void readSaveFleet(final String saveName, final FleetCallback cb) {
        postFleet(saveName, "/save-fleet", textBody("saveName", saveName), cb);
    }

    private static void postFleet(final String what, final String path, final String body, final FleetCallback cb) {
        final int port = activePort();
        try {
            extras().execute(new Runnable() {
                public void run() {
                    boolean ok = false, found = false;
                    String fleet = "";
                    String reason = "";
                    String file = "";
                    try {
                        Response r = request(port, "POST", path, body, READ_TIMEOUT_MS * 4);
                        JSONObject o;
                        try {
                            o = new JSONObject(r.body);
                        } catch (JSONException e) {
                            throw new IOException("Multiplayer Helper returned an unreadable response (HTTP " + r.code + "): " + e.getMessage(), e);
                        }
                        ok = r.code == 200 && o.optBoolean("ok", false);
                        found = ok && o.optBoolean("found", false);
                        fleet = found ? o.optString("fleet", "") : "";
                        file = o.optString("path", "");
                        if (!ok || !found) {
                            reason = o.optString("reason", "");
                            if (reason.isEmpty()) reason = o.optString("error", "");
                            if (reason.isEmpty()) reason = ok ? "Multiplayer Helper did not find the saved fleet"
                                    : "Multiplayer Helper rejected the request";
                            reason = "HTTP " + r.code + ": " + reason;
                        }
                    } catch (Exception e) {
                        ok = false;
                        reason = e.toString();
                        if (e.getCause() != null) reason += "; caused by " + e.getCause().toString();
                    }
                    if (cb instanceof SaveFleetCallback) ((SaveFleetCallback) cb).details(new SaveReadResult(what, file, reason));
                    if (cb != null) cb.done(ok, found, fleet);
                }
            });
        } catch (RuntimeException e) {
            if (cb instanceof SaveFleetCallback) ((SaveFleetCallback) cb).details(
                    new SaveReadResult(what, "", "could not start reading the save: " + e.toString()));
            if (cb != null) cb.done(false, false, "");
        }
    }

    /** Asks the Multiplayer Helper for its status in the background (used for Direct/Relayed while in game). */
    public static void fetchStatus(final StatusCallback cb) {
        final int port = activePort();
        try {
            extras().execute(new Runnable() {
                public void run() {
                    Status st = null;
                    try {
                        Response r = request(port, "GET", "/status", null, READ_TIMEOUT_MS);
                        if (r.code == 200) st = parseStatus(r.body);
                    } catch (Exception e) {
                        st = null;
                    }
                    if (cb != null) cb.done(st);
                }
            });
        } catch (RuntimeException e) {
            if (cb != null) cb.done(null);
        }
    }

    public interface StatusCallback {
        void done(Status status);
    }

    private static volatile Session current;

    /** The session used by the Multiplayer window; created on first use. */
    private static volatile boolean autoProbeStarted = false;
    private static volatile long lastRediscoverMs = 0L;

    public static synchronized Session session() {
        if (portOverride <= 0 && !explicitPortPinned && !autoProbeStarted) {
            autoProbeStarted = true;
            extras().execute(new Runnable() {
                public void run() {
                    discoverAndClaimPort(configuredPort);
                }
            });
        }
        if (current == null || current.closed) current = new Session(activePort());
        return current;
    }

    private static volatile int portOverride = 0;
    private static volatile int configuredPort = DEFAULT_PORT;
    private static volatile boolean explicitPortPinned = false;
    private static volatile boolean claimHeartbeatStarted = false;
    /** Renews our helper port claim every 10 seconds so the 30-second helper lease never expires while playing. */
    public static final long CLAIM_HEARTBEAT_MS = 10_000L;

    /**
     * Probes local ports 19421..19424 and claims the first running, unclaimed Multiplayer Helper
     * for this Starsector window. Returns the claimed port, or preferredPort if none answered.
     */
    /** 0.7.2: Re-probes local helper ports (19421..19424) asynchronously when the current helper is offline. */
    public static void rediscoverPortAsync() {
        if (portOverride > 0) return;
        long now = System.currentTimeMillis();
        if (now - lastRediscoverMs < 1500L) return;
        lastRediscoverMs = now;
        try {
            extras().execute(new Runnable() {
                public void run() {
                    discoverAndClaimPort(configuredPort);
                }
            });
        } catch (RuntimeException ignored) {}
    }

    public static int discoverAndClaimPort(int preferredPort) {
        if (portOverride > 0) return portOverride;
        if ((explicitPortPinned || preferredPort != DEFAULT_PORT) && preferredPort >= 1024 && preferredPort <= 65535) {
            if (tryClaimPort(preferredPort)) {
                setConfiguredPortInternal(preferredPort);
                ensureClaimHeartbeatStarted();
                return preferredPort;
            }
        }
        for (int p : AUTO_PORTS) {
            if (tryClaimPort(p)) {
                setConfiguredPortInternal(p);
                ensureClaimHeartbeatStarted();
                return p;
            }
        }
        return preferredPort >= 1024 && preferredPort <= 65535 ? preferredPort : DEFAULT_PORT;
    }

    private static synchronized void ensureClaimHeartbeatStarted() {
        if (claimHeartbeatStarted) return;
        claimHeartbeatStarted = true;
        Thread hb = new Thread(new Runnable() {
            public void run() {
                while (true) {
                    try {
                        Thread.sleep(CLAIM_HEARTBEAT_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                    int p = activePort();
                    if (p >= 1024 && p <= 65535 && portOverride <= 0) {
                        tryClaimPort(p);
                    }
                }
            }
        }, "Multiplayer-HelperClaimHeartbeat");
        hb.setDaemon(true);
        hb.start();
    }

    /** Sends POST /claim to a local helper port. Returns true if reachable and claimed by this window. */
    public static boolean tryClaimPort(int port) {
        try {
            Response r = request(port, "POST", "/claim", textBody("windowId", WINDOW_ID), CONNECT_TIMEOUT_MS);
            if (r.code == 200) {
                JSONObject o = new JSONObject(r.body);
                return o.optBoolean("ok", false) && o.optBoolean("claimed", true);
            }
            // Older helper without /claim: fall back to /health
            if (r.code == 404) {
                Response h = request(port, "GET", "/health", null, CONNECT_TIMEOUT_MS);
                return h.code == 200 && parseHealth(h.body);
            }
        } catch (Exception ignored) {
            // port not running
        }
        return false;
    }

    private static synchronized void setConfiguredPortInternal(int port) {
        if (port < 1024 || port > 65535) port = DEFAULT_PORT;
        if (port == configuredPort) return;
        configuredPort = port;
        if (portOverride <= 0 && current != null) {
            current.close();
            current = null;
        }
    }

    /** Returns the active/claimed helper port for this Starsector window. */
    public static int activePort() {
        return portOverride > 0 ? portOverride : configuredPort;
    }

    /**
     * Applies the port from shared config on startup without pinning it, so Windows 2..4
     * always auto-claim the first unclaimed helper in 19421..19424 instead of sharing Window 1/2's port.
     */
    public static synchronized void setDefaultPortFromConfig(int port) {
        if (explicitPortPinned) return;
        if (port < 1024 || port > 65535) port = DEFAULT_PORT;
        if (configuredPort == DEFAULT_PORT && !claimHeartbeatStarted) {
            setConfiguredPortInternal(port);
        }
    }

    /**
     * Explicitly sets and pins the local port of Multiplayer Helper (from the Advanced tab).
     */
    public static synchronized void setConfiguredPort(int port) {
        if (port < 1024 || port > 65535) port = DEFAULT_PORT;
        explicitPortPinned = (port != DEFAULT_PORT);
        setConfiguredPortInternal(port);
        if (explicitPortPinned && portOverride <= 0) {
            ensureClaimHeartbeatStarted();
        }
    }

    public static int configuredPort() {
        return configuredPort;
    }

    /** For tests: talk to a Multiplayer Helper (or a stand-in) on another local port. */
    public static synchronized void setPortForTests(int port) {
        portOverride = port;
        if (current != null) current.close();
        current = null;
    }

}
