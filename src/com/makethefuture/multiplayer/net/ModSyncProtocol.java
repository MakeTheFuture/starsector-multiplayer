package com.makethefuture.multiplayer.net;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict wire protocol for the opt-in v1 MultiplayerSyncAPI (MOD_SYNC / MOD_SYNC_HELLO).
 * Never uses CB_* message types; enforces channel naming, reserved namespaces, canonical Base64,
 * hard payload caps, and strict key/segment validation.
 */
public final class ModSyncProtocol {
    public static final int API_VERSION = 1;
    public static final String MOD_SYNC = "MOD_SYNC";
    public static final String MOD_SYNC_HELLO = "MOD_SYNC_HELLO";

    public static final int MAX_PAYLOAD_BYTES = 8 * 1024;
    public static final int MAX_CHANNELS_PER_MOD = 16;
    public static final int MAX_TOTAL_CHANNELS = 64;
    public static final int MAX_WIRE_LINE_CHARS = 16 * 1024;

    private static final Pattern CHANNEL_PATTERN =
            Pattern.compile("^[a-z][a-z0-9_-]{0,31}:[a-z][a-z0-9_.-]{0,31}$");

    private static final Set<String> RESERVED_NAMESPACES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("mp", "multiplayer", "makethefuture", "cb", "vanilla")));

    private static final Set<String> ALLOWED_DATA_KEYS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("ch", "v", "r", "to", "bid", "ep", "p", "from", "peer")));

    public enum Route {
        HOST_ONLY,
        ALL_PEERS,
        TARGET_PEER,
        BATTLE_AUTHORITY;

        public static Route parseStrict(String raw) {
            if (raw == null || raw.isEmpty()) return null;
            for (Route r : values()) {
                if (r.name().equals(raw)) return r;
            }
            return null;
        }
    }

    public static final class DecodedPacket {
        public final String channel;
        public final int version;
        public final Route route;
        public final String from;
        public final String targetPeer;
        public final String battleId;
        public final long epoch;
        public final byte[] payload;

        public DecodedPacket(String channel, int version, Route route, String from,
                             String targetPeer, String battleId, long epoch, byte[] payload) {
            this.channel = channel;
            this.version = version;
            this.route = route;
            this.from = from == null ? "" : from;
            this.targetPeer = targetPeer == null ? "" : targetPeer;
            this.battleId = battleId == null ? "" : battleId;
            this.epoch = epoch;
            this.payload = payload == null ? new byte[0] : payload;
        }
    }

    private ModSyncProtocol() {}

    public static boolean isModSyncMessage(String type) {
        return MOD_SYNC.equals(type) || MOD_SYNC_HELLO.equals(type);
    }

    public static boolean isValidChannelName(String channel) {
        if (channel == null || channel.isEmpty()) return false;
        if (!CHANNEL_PATTERN.matcher(channel).matches()) return false;
        String ns = namespaceOf(channel);
        return !isReservedNamespace(ns);
    }

    public static String namespaceOf(String channel) {
        if (channel == null) return "";
        int idx = channel.indexOf(':');
        return idx > 0 ? channel.substring(0, idx) : "";
    }

    public static boolean isReservedNamespace(String namespace) {
        if (namespace == null || namespace.isEmpty()) return true;
        return RESERVED_NAMESPACES.contains(namespace.toLowerCase(java.util.Locale.ROOT));
    }

    public static MultiplayerMessage encodeDataMessage(String channel, int version, Route route,
                                                       String from, String targetPeer,
                                                       String battleId, long epoch, byte[] payload) {
        if (!isValidChannelName(channel) || version < 1 || route == null) return null;
        byte[] data = payload == null ? new byte[0] : payload;
        if (data.length > MAX_PAYLOAD_BYTES) return null;
        MultiplayerMessage m = new MultiplayerMessage(MOD_SYNC);
        m.put("ch", channel);
        m.put("v", version);
        m.put("r", route.name());
        if (from != null && !from.isEmpty()) m.put("from", from);
        if (route == Route.TARGET_PEER && targetPeer != null && !targetPeer.isEmpty()) {
            m.put("to", targetPeer);
        }
        if (route == Route.BATTLE_AUTHORITY) {
            if (battleId != null && !battleId.isEmpty()) m.put("bid", battleId);
            m.put("ep", epoch);
        }
        m.put("p", WireCodec.encodeBase64Canonical(data));
        return m;
    }

    /** Encodes a MOD_SYNC message into a raw wire line for strict wire-level round-trip testing. */
    public static String encodeRawLine(MultiplayerMessage m) {
        if (m == null || !MOD_SYNC.equals(m.type)) return null;
        StringBuilder sb = new StringBuilder();
        sb.append(MOD_SYNC);
        for (String k : m.keys()) {
            sb.append('|').append(k).append('=').append(m.get(k, ""));
        }
        return sb.toString();
    }

    /**
     * Strict raw wire-line decoder for MOD_SYNC.
     * Rejects duplicate keys, malformed segments, unknown fields, invalid Base64, or payloads > maxPayloadBytes.
     */
    public static DecodedPacket decodeStrictRawLine(String rawLine, int maxPayloadBytes) {
        if (rawLine == null || rawLine.isEmpty() || rawLine.length() > MAX_WIRE_LINE_CHARS) return null;
        String[] parts = rawLine.split("\\|", -1);
        if (parts.length < 2 || !MOD_SYNC.equals(parts[0])) return null;
        Map<String, String> seen = new LinkedHashMap<String, String>();
        for (int i = 1; i < parts.length; i++) {
            String seg = parts[i];
            int eq = seg.indexOf('=');
            if (eq <= 0) return null;
            String k = seg.substring(0, eq);
            String v = seg.substring(eq + 1);
            if (!ALLOWED_DATA_KEYS.contains(k)) return null;
            if (seen.containsKey(k)) return null; // Reject duplicate keys
            seen.put(k, v);
        }
        return decodeFieldsStrict(seen, maxPayloadBytes);
    }

    /** Strict decoder for an already-parsed MultiplayerMessage. Rejects unknown keys, bad Base64, or oversized payload. */
    public static DecodedPacket decodeStrictMessage(MultiplayerMessage m, int maxPayloadBytes) {
        if (m == null || !MOD_SYNC.equals(m.type)) return null;
        Map<String, String> copy = new LinkedHashMap<String, String>();
        for (String k : m.keys()) {
            if (!ALLOWED_DATA_KEYS.contains(k)) return null;
            copy.put(k, m.get(k, ""));
        }
        return decodeFieldsStrict(copy, maxPayloadBytes);
    }

    private static DecodedPacket decodeFieldsStrict(Map<String, String> f, int maxPayloadBytes) {
        int cap = Math.min(MAX_PAYLOAD_BYTES, Math.max(0, maxPayloadBytes));
        String ch = f.get("ch");
        if (!isValidChannelName(ch)) return null;
        String vStr = f.get("v");
        if (vStr == null || vStr.isEmpty()) return null;
        int version;
        try {
            version = Integer.parseInt(vStr);
        } catch (NumberFormatException e) {
            return null;
        }
        if (version < 1) return null;

        Route route = Route.parseStrict(f.get("r"));
        if (route == null) return null;

        String from = f.containsKey("from") ? f.get("from") : "";
        String to = f.containsKey("to") ? f.get("to") : "";
        String bid = f.containsKey("bid") ? f.get("bid") : "";
        long ep = -1L;
        if (route == Route.BATTLE_AUTHORITY) {
            if (bid == null || bid.isEmpty()) return null;
            String epStr = f.get("ep");
            if (epStr == null || epStr.isEmpty()) return null;
            try {
                ep = Long.parseLong(epStr);
            } catch (NumberFormatException e) {
                return null;
            }
            if (ep < 0L) return null;
        } else if (f.containsKey("ep") || f.containsKey("bid")) {
            return null;
        }

        if (route != Route.TARGET_PEER && f.containsKey("to") && !to.isEmpty()) {
            return null;
        }

        String pStr = f.get("p");
        if (pStr == null) return null;
        byte[] payload = WireCodec.decodeBase64Strict(pStr, cap);
        if (payload == null) return null;

        return new DecodedPacket(ch, version, route, from, to, bid, ep, payload);
    }

    public static MultiplayerMessage encodeHelloMessage(boolean enabled, Map<String, Integer> channels) {
        MultiplayerMessage m = new MultiplayerMessage(MOD_SYNC_HELLO);
        m.put("api", API_VERSION);
        m.put("en", enabled ? "1" : "0");
        StringBuilder sb = new StringBuilder();
        if (enabled && channels != null) {
            int count = 0;
            for (Map.Entry<String, Integer> e : channels.entrySet()) {
                if (count >= MAX_TOTAL_CHANNELS) break;
                String ch = e.getKey();
                Integer ver = e.getValue();
                if (!isValidChannelName(ch) || ver == null || ver.intValue() < 1) continue;
                if (count > 0) sb.append(',');
                sb.append(ch).append('@').append(ver.intValue());
                count++;
            }
        }
        m.put("ch", sb.toString());
        return m;
    }

    /** Decodes bounded channel->version map from MOD_SYNC_HELLO. Returns null if malformed or disabled. */
    public static Map<String, Integer> decodeHelloChannels(MultiplayerMessage m) {
        if (m == null || !MOD_SYNC_HELLO.equals(m.type)) return null;
        if (!"1".equals(m.get("en", "0"))) return Collections.emptyMap();
        String raw = m.get("ch", "");
        Map<String, Integer> out = new LinkedHashMap<String, Integer>();
        if (raw == null || raw.isEmpty()) return out;
        String[] entries = raw.split(",", -1);
        if (entries.length > MAX_TOTAL_CHANNELS) return null;
        for (String entry : entries) {
            if (entry.isEmpty()) return null;
            int at = entry.indexOf('@');
            if (at <= 0 || at >= entry.length() - 1) return null;
            String ch = entry.substring(0, at);
            if (!isValidChannelName(ch) || out.containsKey(ch)) return null;
            try {
                int ver = Integer.parseInt(entry.substring(at + 1));
                if (ver < 1) return null;
                out.put(ch, Integer.valueOf(ver));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }
}
