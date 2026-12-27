package com.makethefuture.multiplayer.net;

import java.util.Locale;
import org.apache.log4j.Logger;

/** Shared numeric encoding and decoding for the multiplayer wire protocol. */
public final class WireCodec {
    private static final Logger log = com.fs.starfarer.api.Global.getLogger(WireCodec.class);

    private WireCodec() {}

    /** Full finite float precision for unit ratios; non-finite values encode as "0". */
    public static String ratio(float f) {
        if (Float.isNaN(f) || Float.isInfinite(f)) return "0";
        if (f == Math.floor(f) && Math.abs(f) < 1e9f) return Integer.toString((int) f);
        return Float.toString(f);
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

    /** One-decimal encoding used for NPC and hyperspace coordinates; non-finite values become zero. */
    public static String fixedTenths(float v) {
        if (Float.isNaN(v) || Float.isInfinite(v)) v = 0f;
        long t = Math.round(v * 10.0);
        boolean neg = t < 0;
        if (neg) t = -t;
        String s = (t / 10) + "." + (t % 10);
        return neg && t != 0 ? "-" + s : s;
    }

    /** Parses an integer without trimming; returns def when the text is malformed. */
    public static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            log.debug("Multiplayer: invalid integer on the wire");
            return def;
        }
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
}
