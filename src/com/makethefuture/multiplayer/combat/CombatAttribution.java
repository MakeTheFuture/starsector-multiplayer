package com.makethefuture.multiplayer.combat;

import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import org.apache.log4j.Logger;

/** Unified player-facing notices and forensic logs for shared combat actions. */
public final class CombatAttribution {
    public static final String LOG_TAG = "[MP-COMBAT-EVENT]";
    public static final int MAX_NAME_LENGTH = 48;
    public static final int MAX_ID_LENGTH = 128;
    public static final int MAX_DETAIL_LENGTH = 160;
    public static final int MAX_TRACKED = 1024;

    private static final Pattern SECRET = Pattern.compile(
            "(?i)(password|passwd|passphrase|secret|token|private[ _-]?key|api[ _-]?key|authorization|credential|serial[ _-]?key)");
    private static final Pattern MARKER = Pattern.compile("(?i)(MP[-_ ]*COMBAT[-_ ]*(EVENT|ACTION))");

    public enum Action {
        PAUSE_TOGGLE,
        FULL_RETREAT,
        CLAIM_VICTORY,
        CONCEDE,
        REINFORCEMENT_DEPLOY,
        SHIP_TRANSFER,
        TACTICAL_ORDER
    }

    /** Returns the server-known display name, or null when the peer is not authenticated or known. */
    public interface Lookup {
        String nameOf(String peerId);
    }

    public interface Sink {
        void log(String line);
    }

    public static final class Event {
        public final Action action;
        public final String actorPeerId;
        public final String actorName;
        public final String message;
        public final String logLine;

        Event(Action action, String actorPeerId, String actorName, String message, String logLine) {
            this.action = action;
            this.actorPeerId = actorPeerId;
            this.actorName = actorName;
            this.message = message;
            this.logLine = logLine;
        }
    }

    private static final Sink DEFAULT_SINK = new Sink() {
        @Override public void log(String line) {
            Logger.getLogger(CombatAttribution.class).info(line);
        }
    };

    private Sink sink;
    private final LinkedHashMap<String, String> seen = new LinkedHashMap<String, String>() {
        private static final long serialVersionUID = 1L;
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_TRACKED;
        }
    };

    public CombatAttribution() { this(DEFAULT_SINK); }

    public CombatAttribution(Sink sink) {
        this.sink = sink == null ? DEFAULT_SINK : sink;
    }

    public synchronized void setSink(Sink next) {
        sink = next == null ? DEFAULT_SINK : next;
    }

    /**
     * Records an accepted action. The untrusted client name is deliberately ignored.
     * Returns null for an unknown actor, invalid input, or a duplicate.
     */
    public synchronized Event record(Action action, String battleId, long epoch, String authenticatedPeerId,
                                     Lookup trusted, String untrustedClientName, String detail, String slot) {
        return recordDistinct(action, battleId, epoch, authenticatedPeerId, trusted, untrustedClientName,
                detail, slot, "");
    }

    /** Records an action whose displayed detail may match another action on a different object. */
    public synchronized Event recordDistinct(Action action, String battleId, long epoch, String authenticatedPeerId,
                                             Lookup trusted, String untrustedClientName, String detail, String slot,
                                             String discriminator) {
        if (action == null || battleId == null || battleId.isEmpty() || authenticatedPeerId == null
                || authenticatedPeerId.isEmpty() || authenticatedPeerId.length() > MAX_ID_LENGTH || trusted == null) {
            return null;
        }
        String known;
        try {
            known = trusted.nameOf(authenticatedPeerId);
        } catch (RuntimeException e) {
            return null;
        }
        if (known == null) return null;
        String name = sanitize(known, MAX_NAME_LENGTH);
        if (name.isEmpty()) name = "A player";
        String battle = sanitize(battleId, MAX_ID_LENGTH);
        String peer = sanitize(authenticatedPeerId, MAX_ID_LENGTH);
        String cleanDetail = sanitize(detail, MAX_DETAIL_LENGTH);

        String key = key(battleId, slot == null || slot.isEmpty() ? action.name() : slot);
        String signature = action.name() + "\u0000" + authenticatedPeerId + "\u0000" + cleanDetail
                + "\u0000" + (discriminator == null ? "" : discriminator);
        if (signature.equals(seen.get(key))) return null;
        seen.remove(key);
        seen.put(key, signature);

        String message = format(action, name, cleanDetail);
        String line = LOG_TAG + " battleId=\"" + battle + "\" action=" + action.name()
                + " actorPeerId=\"" + peer + "\" actorName=\"" + name
                + "\" detail=\"" + cleanDetail + "\" epoch=" + epoch;
        try {
            sink.log(line);
        } catch (RuntimeException e) {
            // Diagnostics must never interrupt a battle.
            Logger.getLogger(CombatAttribution.class).warn("Multiplayer: could not write combat attribution log", e);
        }
        return new Event(action, authenticatedPeerId, name, message, line);
    }

    public static String format(Action action, String name, String detail) {
        String d = detail == null ? "" : detail;
        switch (action) {
            case PAUSE_TOGGLE:
                return name + ("resumed".equals(d) ? " resumed combat." : " paused combat.");
            case FULL_RETREAT:
                return name + " ordered a fleet-wide full retreat.";
            case CLAIM_VICTORY:
                return name + " claimed victory.";
            case CONCEDE:
                return name + " conceded the battle.";
            case REINFORCEMENT_DEPLOY:
                return d.isEmpty() ? name + " deployed reinforcements." : name + " deployed " + d + " as a reinforcement.";
            case SHIP_TRANSFER:
                return d.isEmpty() ? name + " transferred to another ship." : name + " transferred to " + d + ".";
            case TACTICAL_ORDER:
                return d.isEmpty() ? name + " issued a tactical order." : name + " issued a tactical order: " + d + ".";
            default:
                throw new IllegalArgumentException("Unknown combat action");
        }
    }

    /** Plain-English name of an encoded tactical order ("TYPE|target"). */
    public static String orderName(String order) {
        if (order == null || order.isEmpty()) return "Cancel orders";
        int bar = order.indexOf('|');
        String type = bar < 0 ? order : order.substring(0, bar);
        if ("FULL_ASSAULT_ON".equals(type)) return "Full assault";
        if ("FULL_ASSAULT_OFF".equals(type)) return "End full assault";
        String words = sanitize(type, 64).replace('_', ' ').toLowerCase(Locale.ROOT).trim();
        if (words.isEmpty()) return "Direct order";
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }

    public static String sanitize(String raw, int maxLength) {
        if (raw == null || raw.isEmpty() || maxLength <= 0) return "";
        // Bound the work done on untrusted input.
        String input = raw.length() > 2048 ? raw.substring(0, 2048) : raw;
        String normalized = Normalizer.normalize(input, Normalizer.Form.NFKC);
        if (SECRET.matcher(normalized).find()) return "(redacted)";
        StringBuilder sb = new StringBuilder(normalized.length());
        boolean space = false;
        for (int i = 0; i < normalized.length();) {
            int cp = normalized.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (type == Character.FORMAT || type == Character.SURROGATE || type == Character.PRIVATE_USE
                    || type == Character.UNASSIGNED) {
                continue;
            }
            if (Character.isISOControl(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp)
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                    || cp == '=' || cp == '"' || cp == '\\' || cp == '[' || cp == ']') {
                if (!space && sb.length() > 0) sb.append(' ');
                space = true;
                continue;
            }
            sb.appendCodePoint(cp);
            space = false;
        }
        String out = sb.toString();
        String previous;
        do {
            previous = out;
            out = MARKER.matcher(out).replaceAll("");
        } while (!previous.equals(out));
        out = out.trim();
        if (out.codePointCount(0, out.length()) > maxLength) {
            out = out.substring(0, out.offsetByCodePoints(0, maxLength)).trim();
        }
        return out;
    }

    private static String key(String battleId, String slot) {
        return (battleId == null ? "" : battleId) + "\u0000" + slot;
    }

    /** Allows the next occurrence in this slot to be announced, for example after a retreat ends. */
    public synchronized void forget(String battleId, String slot) {
        seen.remove(key(battleId, slot));
    }

    public synchronized void clear() { seen.clear(); }

    public synchronized int trackedCount() { return seen.size(); }
}
