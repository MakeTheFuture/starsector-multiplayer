package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared Radar wire format (pure Java, no game calls).
 *
 * RADAR_CONTACTS carries what one player currently sees in one location:
 *   loc  - location id (star system id or "hyperspace")
 *   c    - detected fleets/entities: "id:level;id:level" (level 1 = sensor contact,
 *          2 = composition details, 3 = composition and faction details)
 *   d    - discovered anomalies/derelicts: "id;id"
 */
public final class SharedRadarProtocol {
    public static final String RADAR_CONTACTS = "RADAR_CONTACTS";
    /** Key used in HELLO / HELLO_ACK / ROSTER for the Host's session setting. */
    public static final String SESSION_KEY = "sr";
    /** Scan and send interval (about 2 times per second). */
    public static final long SEND_INTERVAL_MS = 500L;
    /** Unchanged sightings are re-sent this often so late joiners catch up. */
    public static final long RESEND_INTERVAL_MS = 3000L;
    public static final int MAX_ENTRIES = 150;

    public static final int LEVEL_NONE = 0;
    public static final int LEVEL_CONTACT = 1;
    public static final int LEVEL_COMPOSITION = 2;
    public static final int LEVEL_FULL = 3;

    private SharedRadarProtocol() {}

    public static boolean isRadarMessage(String type) {
        return RADAR_CONTACTS.equals(type);
    }

    /** Pure: Shared Radar is applied locally only when the session allows it and this player has not opted out. */
    public static boolean effective(boolean sessionSharedRadar, boolean personalSharedRadar) {
        return sessionSharedRadar && personalSharedRadar;
    }

    /** One player's sightings in one location. */
    public static final class Sightings {
        public String peer = "";
        public String loc = "";
        public final Map<String, Integer> contacts = new LinkedHashMap<String, Integer>();
        public final List<String> discovered = new ArrayList<String>();
    }

    static boolean safeId(String id) {
        return id != null && !id.isEmpty() && id.indexOf(':') < 0 && id.indexOf(';') < 0;
    }

    public static String encodeContacts(Map<String, Integer> contacts) {
        StringBuilder sb = new StringBuilder();
        if (contacts == null) return "";
        int n = 0;
        for (Map.Entry<String, Integer> e : contacts.entrySet()) {
            if (!safeId(e.getKey()) || e.getValue() == null || e.getValue().intValue() <= LEVEL_NONE) continue;
            if (n >= MAX_ENTRIES) break;
            if (n > 0) sb.append(';');
            sb.append(e.getKey()).append(':').append(Math.min(LEVEL_FULL, e.getValue().intValue()));
            n++;
        }
        return sb.toString();
    }

    public static Map<String, Integer> decodeContacts(String s) {
        Map<String, Integer> out = new LinkedHashMap<String, Integer>();
        if (s == null || s.isEmpty()) return out;
        for (String part : s.split(";")) {
            int c = part.lastIndexOf(':');
            if (c <= 0) continue;
            String id = part.substring(0, c);
            try {
                int lvl = Integer.parseInt(part.substring(c + 1).trim());
                if (lvl > LEVEL_NONE) out.put(id, Integer.valueOf(Math.min(LEVEL_FULL, lvl)));
            } catch (NumberFormatException ignored) {
                // skip malformed entry
            }
        }
        return out;
    }

    public static String encodeIds(List<String> ids) {
        StringBuilder sb = new StringBuilder();
        if (ids == null) return "";
        int n = 0;
        for (String id : ids) {
            if (!safeId(id)) continue;
            if (n >= MAX_ENTRIES) break;
            if (n > 0) sb.append(';');
            sb.append(id);
            n++;
        }
        return sb.toString();
    }

    public static List<String> decodeIds(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null || s.isEmpty()) return out;
        for (String part : s.split(";")) {
            String id = part.trim();
            if (!id.isEmpty() && !out.contains(id)) out.add(id);
        }
        return out;
    }

    public static MultiplayerMessage build(String loc, Map<String, Integer> contacts, List<String> discovered) {
        MultiplayerMessage m = new MultiplayerMessage(RADAR_CONTACTS);
        m.put("loc", loc == null ? "" : loc);
        m.put("c", encodeContacts(contacts));
        m.put("d", encodeIds(discovered));
        return m;
    }

    public static Sightings parse(MultiplayerMessage m) {
        Sightings s = new Sightings();
        if (m == null) return s;
        s.peer = m.get("peer", "");
        s.loc = m.get("loc", "");
        s.contacts.putAll(decodeContacts(m.get("c", "")));
        s.discovered.addAll(decodeIds(m.get("d", "")));
        return s;
    }

    /** Pure rate limit: send when the interval passed and (content changed or the re-send interval passed). */
    public static boolean shouldSend(long nowMs, long lastSentMs, boolean changed) {
        if (lastSentMs <= 0L) return true;
        long since = nowMs - lastSentMs;
        if (since < SEND_INTERVAL_MS) return false;
        return changed || since >= RESEND_INTERVAL_MS;
    }

    /** Pure: remote sightings older than this are forgotten (sender left or moved away). */
    public static final long REMOTE_EXPIRY_MS = 8000L;
}
