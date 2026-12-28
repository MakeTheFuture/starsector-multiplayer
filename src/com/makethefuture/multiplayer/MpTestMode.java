package com.makethefuture.multiplayer;

import org.apache.log4j.Logger;

/**
 * Fail-loud test mode hook ({@code -Dmp.testMode=true}).
 *
 * In normal gameplay, caught UI/mirroring/screen-refresh/portrait-badge exceptions are logged
 * and gameplay continues safely. In automated test runs ({@code -Dmp.testMode=true}), the same
 * hook throws an {@link AssertionError} immediately so silent failures never pass a build.
 */
public final class MpTestMode {
    private static final Logger log = Logger.getLogger(MpTestMode.class);

    private MpTestMode() {}

    public static boolean isEnabled() {
        return Boolean.getBoolean("mp.testMode");
    }

    public static void onCaughtError(String area, Throwable t) {
        if (t == null) return;
        String tag = (area == null || area.isEmpty()) ? "unknown" : area;
        log.warn("Multiplayer: [" + tag + "] caught error: " + t, t);
        if (isEnabled()) {
            if (t instanceof AssertionError) throw (AssertionError) t;
            throw new AssertionError("Multiplayer testMode fail-loud [" + tag + "]: " + t, t);
        }
    }
}
