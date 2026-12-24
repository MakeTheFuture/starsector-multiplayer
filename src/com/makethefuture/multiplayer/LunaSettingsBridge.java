package com.makethefuture.multiplayer;

import lunalib.lunaSettings.LunaSettings;

/**
 * Strictly optional bridge to LunaLib Mod Settings (0.6.0).
 *
 * This class is ONLY ever referenced after checking
 * {@code Global.getSettings().getModManager().isModEnabled("lunalib")}.
 * When LunaLib is not installed, the JVM never loads this class and pure vanilla
 * Starsector runs with zero dependency on LunaLib.
 */
final class LunaSettingsBridge {
    private static final String MOD_ID = "multiplayer";

    private LunaSettingsBridge() {}

    static boolean getBoolean(String fieldId, boolean fallback) {
        try {
            Boolean v = LunaSettings.getBoolean(MOD_ID, fieldId);
            return v != null ? v.booleanValue() : fallback;
        } catch (Throwable t) {
            return fallback;
        }
    }
}
