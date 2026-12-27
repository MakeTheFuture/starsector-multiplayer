package com.makethefuture.multiplayer;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Validated, bounded metadata helpers for lobby host portraits, blocked-player records,
 * and plain-English timestamps. Untrusted values never leak raw node IDs or invalid paths
 * into the Multiplayer UI.
 */
public final class MultiplayerMetadata {
    public static final String EMBLEM = MultiplayerMenuUI.EMBLEM_SPRITE;
    public static final int MAX_REASON_CHARS = 60;
    public static final String DEFAULT_BLOCKED_NAME = "Blocked player";

    private MultiplayerMetadata() {}

    /**
     * Validates an untrusted portrait value (String or arbitrary JSON value).
     * Returns the verified vanilla portrait path, or {@link #EMBLEM} when missing or rejected.
     */
    public static String validatePortraitOrEmblem(Object raw) {
        if (!(raw instanceof String)) return EMBLEM;
        String s = (String) raw;
        if (s.length() > 160) return EMBLEM;
        if (PlayerProfileConfig.isAllowedPortrait(s)) {
            return s;
        }
        return EMBLEM;
    }

    /** True when a string looks like a raw iroh node ID / hex hash that must never be shown as a player name. */
    public static boolean looksLikeRawNodeId(String s) {
        if (s == null) return false;
        String t = s.trim();
        if (t.length() < 32) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    /** Sanitizes a blocked player's display name so raw node IDs and control chars never appear. */
    public static String sanitizeBlockedName(Object raw) {
        if (!(raw instanceof String)) return DEFAULT_BLOCKED_NAME;
        String s = ((String) raw).trim();
        if (s.isEmpty() || looksLikeRawNodeId(s)) return DEFAULT_BLOCKED_NAME;
        String clean = PlayerProfileConfig.cleanDisplayName(s);
        if (clean.isEmpty() || looksLikeRawNodeId(clean)) return DEFAULT_BLOCKED_NAME;
        return clean;
    }

    /** Sanitizes an optional short kick/block reason (single-line, trimmed, max 60 chars). */
    public static String sanitizeReason(Object raw) {
        if (!(raw instanceof String)) return "";
        String s = (String) raw;
        StringBuilder sb = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) {
                if (sb.length() > 0) space = true;
                continue;
            }
            if (Character.isISOControl(cp) || cp == 0x200B || cp == 0xFEFF) continue;
            int need = Character.charCount(cp) + (space ? 1 : 0);
            if (sb.length() + need > MAX_REASON_CHARS) break;
            if (space) sb.append(' ');
            sb.appendCodePoint(cp);
            space = false;
        }
        return sb.toString().trim();
    }

    /** Clamps a blocked timestamp (epoch ms) to >= 0. */
    public static long sanitizeBlockedAt(Object raw) {
        if (raw instanceof Number) {
            long v = ((Number) raw).longValue();
            return v > 0L ? v : 0L;
        }
        return 0L;
    }

    /** Friendly human-readable date/time for a blocked player row (e.g. "Blocked Dec 27 at 4:40 PM"). */
    public static String formatBlockedTime(long blockedAtMs) {
        if (blockedAtMs <= 0L) return "Blocked this session";
        try {
            SimpleDateFormat fmt = new SimpleDateFormat("MMM d 'at' h:mm a", Locale.US);
            return "Blocked " + fmt.format(new Date(blockedAtMs));
        } catch (RuntimeException e) {
            return "Blocked this session";
        }
    }

    /** Immutable, validated metadata for one blocked player entry. */
    public static final class BlockedMeta {
        public final String name;
        public final String portrait;
        public final long blockedAt;
        public final String reason;

        public BlockedMeta(String name, String portrait, long blockedAt, String reason) {
            this.name = sanitizeBlockedName(name);
            this.portrait = validatePortraitOrEmblem(portrait);
            this.blockedAt = blockedAt > 0L ? blockedAt : 0L;
            this.reason = sanitizeReason(reason);
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("name", name);
                o.put("portrait", portrait);
                o.put("blockedAt", blockedAt);
                o.put("reason", reason);
            } catch (JSONException ignored) {}
            return o;
        }
    }

    /** Parses and validates blocked-player metadata from untrusted JSON. */
    public static BlockedMeta blockedFromJson(JSONObject o) {
        if (o == null) return new BlockedMeta(DEFAULT_BLOCKED_NAME, EMBLEM, 0L, "");
        String name = sanitizeBlockedName(o.opt("name"));
        String portrait = validatePortraitOrEmblem(o.opt("portrait"));
        long blockedAt = sanitizeBlockedAt(o.opt("blockedAt"));
        String reason = sanitizeReason(o.opt("reason"));
        return new BlockedMeta(name, portrait, blockedAt, reason);
    }
}
