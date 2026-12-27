package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One protocol message: a type plus string key/value fields.
 *
 * Wire format (one message per line, UTF-8):
 *   TYPE|key=value|key=value
 * Values escape '\', '|', '=', '\n' and '\r' with a backslash.
 * No JSON, no serialization, no reflection: only plain text, so it is safe
 * inside the Starsector script sandbox.
 */
public final class MultiplayerMessage {
    public final String type;
    private final Map<String, String> fields = new LinkedHashMap<String, String>();

    public MultiplayerMessage(String type) {
        this.type = type;
    }

    public MultiplayerMessage put(String key, String value) {
        fields.put(key, value == null ? "" : value);
        return this;
    }

    public MultiplayerMessage put(String key, float value) {
        return put(key, Float.toString(value));
    }

    public MultiplayerMessage put(String key, int value) {
        return put(key, Integer.toString(value));
    }

    public MultiplayerMessage put(String key, long value) {
        return put(key, Long.toString(value));
    }

    public MultiplayerMessage put(String key, boolean value) {
        return put(key, value ? "1" : "0");
    }

    public MultiplayerMessage remove(String key) {
        fields.remove(key);
        return this;
    }

    public String get(String key) {
        return fields.get(key);
    }

    public String get(String key, String def) {
        String v = fields.get(key);
        return v == null ? def : v;
    }

    public int getInt(String key, int def) {
        try {
            String v = fields.get(key);
            return v == null ? def : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public long getLong(String key, long def) {
        try {
            String v = fields.get(key);
            return v == null ? def : Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public float getFloat(String key, float def) {
        try {
            String v = fields.get(key);
            if (v == null) return def;
            float f = Float.parseFloat(v.trim());
            return (Float.isNaN(f) || Float.isInfinite(f)) ? def : f;
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * 1.1.0 security: parses a float and rejects NaN / Infinity (which Float.parseFloat accepts) with
     * NumberFormatException, so callers' existing fallbacks apply.
     */
    public static float parseFiniteFloat(String s) {
        float f = Float.parseFloat(s == null ? "" : s.trim());
        if (Float.isNaN(f) || Float.isInfinite(f)) throw new NumberFormatException("non-finite number");
        return f;
    }

    /** 1.1.0 security: parses a double and rejects NaN / Infinity with NumberFormatException. */
    public static double parseFiniteDouble(String s) {
        double d = Double.parseDouble(s == null ? "" : s.trim());
        if (Double.isNaN(d) || Double.isInfinite(d)) throw new NumberFormatException("non-finite number");
        return d;
    }

    /** 1.1.0 security: finite float, or def when missing, malformed, NaN or infinite. */
    public static float parseFiniteFloat(String s, float def) {
        try {
            return parseFiniteFloat(s);
        } catch (RuntimeException e) {
            return def;
        }
    }

    public boolean getBool(String key, boolean def) {
        String v = fields.get(key);
        if (v == null) return def;
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    /** Field names present in this message (read-only copy). */
    public java.util.Set<String> keys() {
        return new java.util.LinkedHashSet<String>(fields.keySet());
    }

    public boolean is(String t) {
        return type.equals(t);
    }

    public String encode() {
        StringBuilder sb = new StringBuilder();
        sb.append(escape(type));
        for (Map.Entry<String, String> e : fields.entrySet()) {
            sb.append('|').append(escape(e.getKey())).append('=').append(escape(e.getValue()));
        }
        return sb.toString();
    }

    /** Parses one line. Returns null for empty or malformed lines. */
    public static MultiplayerMessage decode(String line) {
        if (line == null) return null;
        if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
        if (line.trim().isEmpty()) return null;
        List<String> parts = splitUnescaped(line, '|');
        String type = unescape(parts.get(0)).trim();
        if (type.isEmpty()) return null;
        MultiplayerMessage m = new MultiplayerMessage(type);
        for (int i = 1; i < parts.size(); i++) {
            String p = parts.get(i);
            int eq = indexOfUnescaped(p, '=');
            if (eq < 0) continue;
            m.fields.put(unescape(p.substring(0, eq)), unescape(p.substring(eq + 1)));
        }
        return m;
    }

    static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '|': sb.append("\\|"); break;
                case '=': sb.append("\\="); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    static String unescape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                switch (n) {
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    default: sb.append(n);
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static List<String> splitUnescaped(String s, char sep) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                cur.append(c);
                esc = false;
            } else if (c == '\\') {
                cur.append(c);
                esc = true;
            } else if (c == sep) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }

    private static int indexOfUnescaped(String s, char ch) {
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) { esc = false; continue; }
            if (c == '\\') { esc = true; continue; }
            if (c == ch) return i;
        }
        return -1;
    }

    @Override
    public String toString() {
        return encode();
    }
}
