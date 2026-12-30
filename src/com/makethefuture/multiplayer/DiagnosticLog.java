package com.makethefuture.multiplayer;

import java.util.HashMap;
import java.util.Map;

import com.fs.starfarer.api.Global;

/** Rate-limited diagnostic logging for recoverable failures, including failures on per-frame paths. */
final class DiagnosticLog {
    private static final long INTERVAL_MS = 30000L;
    private static final Map<String, Long> lastLogged = new HashMap<String, Long>();

    private DiagnosticLog() {}

    static synchronized void warn(Class<?> source, String operation, Throwable error) {
        if (error instanceof VirtualMachineError) throw (VirtualMachineError) error;
        String key = source.getName() + ":" + operation;
        long now = System.currentTimeMillis();
        Long last = lastLogged.get(key);
        if (last == null || now - last.longValue() >= INTERVAL_MS || now < last.longValue()) {
            lastLogged.put(key, Long.valueOf(now));
            Global.getLogger(source).warn("Multiplayer: " + operation + " failed | error=" + error);
        }
    }
}
