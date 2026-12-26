package com.makethefuture.multiplayer;

import java.util.Locale;

import com.makethefuture.multiplayer.net.TradeProtocol.Entry;

/**
 * Player-facing label for a ship in trade notifications and live offer summaries:
 * "<Ship Name> (<Hull Class>)", e.g. "ISS Midnight (Wolf-class)".
 * Display-only: reads the ship name (Entry.data) and hull ID (Entry.id) already carried on the wire.
 */
public final class ShipTradeLabel {
    private ShipTradeLabel() {}

    /** Formats one ship trade entry. Never returns null or an empty string. */
    public static String format(Entry e) {
        if (e == null) return "ship";
        String name = e.data == null ? "" : e.data.trim();
        String hullClass = hullClass(e.id);
        if (name.isEmpty()) return hullClass.isEmpty() ? "ship" : hullClass;
        if (hullClass.isEmpty()) return name;
        if (sameLabel(name, hullClass)) return hullClass;
        return name + " (" + hullClass + ")";
    }

    /**
     * Hull class for a hull ID in vanilla's own style ("Wolf-class"), via ShipHullSpecAPI.getHullNameWithDashClass().
     * Falls back to a label derived from the hull ID when settings are unavailable (outside the game) or the hull is unknown.
     */
    static String hullClass(String hullId) {
        String id = hullId == null ? "" : hullId.trim();
        if (id.isEmpty()) return "";
        try {
            com.fs.starfarer.api.SettingsAPI settings = com.fs.starfarer.api.Global.getSettings();
            if (settings != null) {
                com.fs.starfarer.api.combat.ShipHullSpecAPI spec = settings.getHullSpec(id);
                if (spec != null) {
                    String c = spec.getHullNameWithDashClass();
                    if (c != null && !c.trim().isEmpty()) return c.trim();
                    String n = spec.getHullName();
                    if (n != null && !n.trim().isEmpty()) return withDashClass(n.trim());
                }
            }
        } catch (Throwable ignored) {
            // Settings not initialised (tests / outside the game): fall through to the hull-ID label.
        }
        return hullClassFromId(id);
    }

    /** "wolf" -> "Wolf-class", "buffalo_mk2" -> "Buffalo Mk2-class", "wolf_d" -> "Wolf-class". */
    static String hullClassFromId(String id) {
        String s = id.trim();
        String[] parts = s.replace('_', ' ').trim().split("\\s+");
        StringBuilder out = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            // Drop the D-hull suffix; the base hull name is what players recognise.
            if ("d".equalsIgnoreCase(p) && out.length() > 0) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(p.charAt(0)));
            if (p.length() > 1) out.append(p.substring(1));
        }
        return out.length() == 0 ? "" : withDashClass(out.toString());
    }

    private static String withDashClass(String hullName) {
        return hullName.toLowerCase(Locale.ROOT).endsWith("-class") ? hullName : hullName + "-class";
    }

    /** True when the ship name already is the hull class (e.g. "Wolf-class"), ignoring case. */
    private static boolean sameLabel(String name, String hullClass) {
        return name.equalsIgnoreCase(hullClass);
    }
}
