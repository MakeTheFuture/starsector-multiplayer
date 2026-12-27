package com.makethefuture.multiplayer;

import org.json.JSONObject;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;

/**
 * Persists lightweight UI conveniences locally in Starsector's common folder:
 * - Last played room code & room name (NEVER passwords!)
 * - Last chosen play mode ("own" or "ride")
 * - Whether the one-time first-join campaign feed tip has been shown
 */
public final class MultiplayerMenuStorage {
    public static final String FILE = "multiplayer_ui_prefs.json";
    public static final String FIRST_JOIN_TIP = "Press Enter to chat - Right-click a teammate's fleet to follow";

    private MultiplayerMenuStorage() {}

    public static final class Prefs {
        public String lastRoomCode = "";
        public String lastRoomName = "";
        public String lastPlayMode = "own";
        public boolean firstJoinTipShown = false;
    }

    public static Prefs load() {
        Prefs p = new Prefs();
        try {
            SettingsAPI s = Global.getSettings();
            if (s == null || !s.fileExistsInCommon(FILE)) return p;
            JSONObject o = s.readJSONFromCommon(FILE, false);
            if (o == null) return p;
            p.lastRoomCode = cleanCode(o.optString("lastRoomCode", ""));
            p.lastRoomName = cleanName(o.optString("lastRoomName", ""));
            String mode = o.optString("lastPlayMode", "own");
            p.lastPlayMode = "ride".equals(mode) ? "ride" : "own";
            p.firstJoinTipShown = o.optBoolean("firstJoinTipShown", false);
        } catch (Exception ignored) {}
        return p;
    }

    public static void save(Prefs p) {
        if (p == null) return;
        try {
            SettingsAPI s = Global.getSettings();
            if (s == null) return;
            JSONObject o = new JSONObject();
            o.put("lastRoomCode", cleanCode(p.lastRoomCode));
            o.put("lastRoomName", cleanName(p.lastRoomName));
            o.put("lastPlayMode", "ride".equals(p.lastPlayMode) ? "ride" : "own");
            o.put("firstJoinTipShown", p.firstJoinTipShown);
            // Security invariant: passwords are NEVER written to multiplayer_ui_prefs.json.
            s.writeTextFileToCommon(FILE, o.toString(2));
        } catch (Exception ignored) {}
    }

    public static void rememberLastRoom(String roomCode, String roomName) {
        String code = cleanCode(roomCode);
        if (code.isEmpty()) return;
        Prefs p = load();
        p.lastRoomCode = code;
        p.lastRoomName = cleanName(roomName);
        if (p.lastRoomName.isEmpty()) p.lastRoomName = code;
        save(p);
    }

    public static void forgetLastRoom() {
        Prefs p = load();
        p.lastRoomCode = "";
        p.lastRoomName = "";
        save(p);
    }

    public static void rememberPlayMode(boolean rideAlong) {
        Prefs p = load();
        p.lastPlayMode = rideAlong ? "ride" : "own";
        save(p);
    }

    /** Shows the one-time first-join tip in the campaign message feed if not yet shown. */
    public static boolean consumeFirstJoinTipIfNeeded() {
        Prefs p = load();
        if (p.firstJoinTipShown) return false;
        p.firstJoinTipShown = true;
        save(p);
        return true;
    }

    private static String cleanCode(String s) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > 32 ? t.substring(0, 32) : t;
    }

    private static String cleanName(String s) {
        if (s == null) return "";
        String t = s.replaceAll("[\r\n\t]+", " ").trim();
        return t.length() > 48 ? t.substring(0, 48) : t;
    }
}
