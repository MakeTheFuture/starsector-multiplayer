package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import org.apache.log4j.Logger;

/**
 * Shared wire escaping, splitting, numeric formatting, and strict finite parsing
 * for the multiplayer wire protocol.
 */
public final class WireCodec {
    private static final Logger log = com.fs.starfarer.api.Global.getLogger(WireCodec.class);

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private WireCodec() {}

    // ------------------------------------------------------------------ backslash escaping & splitting

    /**
     * Escapes backslashes and every character in {@code charsToEscape} with a leading backslash.
     * When {@code newlinesToSpace} is true, CR/LF are replaced with a single space.
     * Null encodes as empty string.
     */
    public static String escapeBackslash(String s, String charsToEscape, boolean newlinesToSpace) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length() + 2);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (newlinesToSpace && (c == '\n' || c == '\r')) {
                sb.append(' ');
                continue;
            }
            if (c == '\\' || (charsToEscape != null && charsToEscape.indexOf(c) >= 0)) {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /** Escapes backslashes and {@code charsToEscape} without rewriting newlines. */
    public static String escapeBackslash(String s, String charsToEscape) {
        return escapeBackslash(s, charsToEscape, false);
    }

    /**
     * Splits on unescaped {@code sep} while preserving backslash escapes for nested splits
     * or a later unescape pass. Keeps a trailing lone backslash and returns a 1-element list
     * containing {@code ""} for an empty string.
     */
    public static List<String> splitBackslashRaw(String s, char sep) {
        List<String> out = new ArrayList<String>();
        if (s == null) return out;
        StringBuilder cur = new StringBuilder();
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                cur.append('\\').append(c);
                esc = false;
            } else if (c == '\\') {
                esc = true;
            } else if (c == sep) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (esc) cur.append('\\');
        out.add(cur.toString());
        return out;
    }

    /**
     * Splits on unescaped {@code sep} and unescapes backslash sequences in one pass.
     * Returns an empty list for null or empty input; drops a trailing lone backslash.
     */
    public static List<String> splitBackslashUnescape(String s, char sep) {
        List<String> out = new ArrayList<String>();
        if (s == null || s.isEmpty()) return out;
        StringBuilder cur = new StringBuilder();
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                cur.append(c);
                esc = false;
            } else if (c == '\\') {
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

    /**
     * Removes backslash escapes from a field, preserving a trailing lone backslash
     * (matches CombatProtocol/TradeProtocol wire semantics).
     */
    public static String unescapeBackslash(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                sb.append(s.charAt(++i));
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * Removes backslash escapes from a field, dropping a trailing lone backslash
     * (matches FactionRepProtocol/NpcMirrorProtocol/HyperspaceProtocol wire semantics).
     */
    public static String unescapeBackslashField(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length());
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) {
                sb.append(c);
                esc = false;
            } else if (c == '\\') {
                esc = true;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ percent escaping & plain splitting

    /**
     * Percent-encodes {@code '%'} and every ASCII character in {@code charsToEscape} as {@code %XX}.
     * Null or empty encodes as empty string.
     */
    public static String escapePercent(String s, String charsToEscape) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' || (charsToEscape != null && charsToEscape.indexOf(c) >= 0)) {
                sb.append('%').append(HEX[(c >> 4) & 0xF]).append(HEX[c & 0xF]);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Single-pass percent-unescape for {@code '%'} and every ASCII character in {@code charsToUnescape}.
     * Unknown or malformed {@code %} sequences are kept verbatim. Null decodes as empty string.
     */
    public static String unescapePercent(String s, String charsToUnescape) {
        if (s == null) return "";
        if (s.indexOf('%') < 0) return s;
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                int hi = hexDigit(s.charAt(i + 1));
                int lo = hexDigit(s.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    char decoded = (char) ((hi << 4) | lo);
                    if (decoded == '%' || (charsToUnescape != null && charsToUnescape.indexOf(decoded) >= 0)) {
                        sb.append(decoded);
                        i += 2;
                        continue;
                    }
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        return -1;
    }

    /**
     * Splits on literal {@code sep}, preserving trailing empty fields (equivalent to {@code split(sep, -1)}).
     * Returns an empty list for null, and a 1-element list {@code [""]} for an empty string.
     */
    public static List<String> splitChar(String s, char sep) {
        List<String> out = new ArrayList<String>();
        if (s == null) return out;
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

    // ------------------------------------------------------------------ domain-typed numeric formatters

    /** Full finite float precision for unit ratios; non-finite values encode as "0". */
    public static String ratio(float f) {
        if (Float.isNaN(f) || Float.isInfinite(f)) return "0";
        if (f == Math.floor(f) && Math.abs(f) < 1e9f) return Integer.toString((int) f);
        return Float.toString(f);
    }

    /** Full finite float precision for unit ratios clamped to [0, 1]; non-finite values encode as "0". */
    public static String clampedRatio(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return "0";
        float c = v < 0f ? 0f : (v > 1f ? 1f : v);
        if (c == Math.floor(c)) return Integer.toString((int) c);
        return Float.toString(c);
    }

    /** Full-precision ratio encoding that always writes a decimal point or exponent. */
    public static String decimalRatio(float f) {
        if (Float.isNaN(f) || Float.isInfinite(f)) return "0";
        return Float.toString(f);
    }

    /** World coordinates, angles, velocities and timers, rounded to two decimals. Never use for ratios. */
    public static String coord(float f) {
        if (Float.isNaN(f) || Float.isInfinite(f)) return "0";
        float r = Math.round(f * 100f) / 100f;
        if (r == Math.floor(r) && Math.abs(r) < 1e9f) return Integer.toString((int) r);
        return Float.toString(r);
    }

    /** Locale-independent fixed decimal formatting. */
    public static String fixed(double value, int decimals) {
        return String.format(Locale.ROOT, "%." + decimals + "f", value);
    }

    public static String fixed(float value, int decimals) {
        return String.format(Locale.ROOT, "%." + decimals + "f", value);
    }

    /** Two-decimal fixed formatting with an explicit fallback for NaN/Infinity. */
    public static String fixed2(float v, String nonFiniteFallback) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return nonFiniteFallback;
        return fixed(v, 2);
    }

    /** One-decimal encoding used for NPC and hyperspace coordinates; non-finite values become zero. */
    public static String fixedTenths(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) v = 0f;
        long t = Math.round(v * 10.0);
        boolean neg = t < 0;
        if (neg) t = -t;
        String s = (t / 10) + "." + (t % 10);
        return neg && t != 0 ? "-" + s : s;
    }

    /** Four-decimal encoding used for faction reputation standings/deltas; no "-0.0000". */
    public static String reputation(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) v = 0f;
        long t = Math.round(v * 10000.0);
        boolean neg = t < 0;
        if (neg) t = -t;
        long whole = t / 10000;
        long frac = t % 10000;
        StringBuilder sb = new StringBuilder();
        if (neg && t != 0) sb.append('-');
        sb.append(whole).append('.');
        if (frac < 1000) sb.append('0');
        if (frac < 100) sb.append('0');
        if (frac < 10) sb.append('0');
        sb.append(frac);
        return sb.toString();
    }

    /** Compact economy float: integer if within 0.001 of whole number, else 2 decimals; non-finite -> "0". */
    public static String compactFixed2(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return "0";
        if (Math.abs(v - Math.round(v)) < 0.001f) return Integer.toString(Math.round(v));
        return fixed(v, 2);
    }

    /** Compact progress float: integer if within 0.01 of whole number, else 1 decimal; non-finite -> "0". */
    public static String compactFixed1(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) return "0";
        if (Math.abs(v - Math.round(v)) < 0.01f) return Integer.toString(Math.round(v));
        return fixed(v, 1);
    }

    /** Cargo/trade quantity formatting: whole doubles < 1e15 emit as integer, else Double.toString; non-finite -> "0". */
    public static String quantity(double d) {
        if (Double.isNaN(d) || Double.isInfinite(d)) return "0";
        if (d == Math.floor(d) && Math.abs(d) < 1e15) return Long.toString((long) d);
        return Double.toString(d);
    }

    /** Rounded integer string for coarse coordinates/radii; non-finite -> "0". */
    public static String roundedInt(float f) {
        if (Float.isNaN(f) || Float.isInfinite(f)) return "0";
        return Integer.toString(Math.round(f));
    }

    // ------------------------------------------------------------------ numeric parsers

    /** Parses an integer without trimming; returns def when the text is malformed. */
    public static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            log.debug("Multiplayer: invalid integer on the wire");
            return def;
        }
    }

    /** Parses a trimmed integer; throws NumberFormatException when null, blank or malformed. */
    public static int parseStrictInt(String s) {
        return Integer.parseInt(s == null ? "" : s.trim());
    }

    /** Parses a trimmed integer; returns def when the text is missing or malformed. */
    public static int parseOptionalInt(String s, int def) {
        if (s == null || s.isEmpty()) return def;
        return parseInt(s.trim(), def);
    }

    /** Parses a long without trimming; returns def when the text is malformed. */
    public static long parseLong(String s, long def) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            log.debug("Multiplayer: invalid long on the wire");
            return def;
        }
    }

    /** Parses a trimmed long; throws NumberFormatException when null, blank or malformed. */
    public static long parseStrictLong(String s) {
        return Long.parseLong(s == null ? "" : s.trim());
    }

    /** Parses a trimmed finite float; returns def when missing, malformed, NaN or infinite. */
    public static float parseFloat(String s, float def) {
        if (s == null) return def;
        try {
            return parseFiniteFloat(s);
        } catch (NumberFormatException e) {
            log.debug("Multiplayer: invalid float on the wire");
            return def;
        }
    }

    /** Parses a trimmed finite double; returns def when missing, malformed, NaN or infinite. */
    public static double parseDouble(String s, double def) {
        if (s == null) return def;
        try {
            return parseFiniteDouble(s);
        } catch (NumberFormatException e) {
            log.debug("Multiplayer: invalid double on the wire");
            return def;
        }
    }

    public static float parseFiniteFloat(String s) {
        float f = Float.parseFloat(s == null ? "" : s.trim());
        if (Float.isNaN(f) || Float.isInfinite(f)) throw new NumberFormatException("non-finite number");
        return f;
    }

    public static double parseFiniteDouble(String s) {
        double d = Double.parseDouble(s == null ? "" : s.trim());
        if (Double.isNaN(d) || Double.isInfinite(d)) throw new NumberFormatException("non-finite number");
        return d;
    }

    /** Encodes raw bytes as standard canonical Base64 (RFC 4648, no line breaks). */
    public static String encodeBase64Canonical(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * Decodes strict canonical Base64 with a hard decoded-byte cap.
     * Rejects null, whitespace, non-canonical padding/trailing bits, malformed characters,
     * and any payload exceeding {@code maxDecodedBytes}. Returns null on rejection.
     */
    public static byte[] decodeBase64Strict(String encoded, int maxDecodedBytes) {
        if (encoded == null || maxDecodedBytes < 0) return null;
        if (encoded.isEmpty()) return new byte[0];
        if ((encoded.length() & 3) != 0) return null;
        long maxEncodedLen = ((long) maxDecodedBytes + 2L) / 3L * 4L;
        if (encoded.length() > maxEncodedLen) return null;
        try {
            byte[] decoded = Base64.getDecoder().decode(encoded);
            if (decoded.length > maxDecodedBytes) return null;
            if (!Base64.getEncoder().encodeToString(decoded).equals(encoded)) return null;
            return decoded;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
