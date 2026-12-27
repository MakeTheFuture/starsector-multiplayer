package com.makethefuture.multiplayer;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

import com.makethefuture.multiplayer.net.CombatProtocol.ShipState;

/**
 * Per-ship interpolation buffer for remotely controlled combat ships.
 *
 * Each CB_SHIPS packet carries the sender's wall-clock timestamp ("t"). Samples are stored per ship key on
 * the sender's timeline, with a smoothed clock offset to the local clock. The rendered pose is taken about
 * {@link #RENDER_DELAY_MS} behind the newest sample, interpolating between the two surrounding samples with a
 * smoothstep ease. When the render time runs past the newest sample, the pose is extrapolated along the
 * reported velocity for at most {@link #MAX_EXTRAPOLATION_MS}.
 *
 * Samples are stored AFTER the PvP 180-degree Authority-frame transform, so interpolation happens entirely in
 * the local frame and the rotation stays exact.
 */
public final class CombatInterpolationBuffer {
    public static final long RENDER_DELAY_MS = 25L;
    public static final long MAX_EXTRAPOLATION_MS = 120L;
    private static final int MAX_SAMPLES = 12;
    private static final long STALE_MS = 5000L;
    private static final float OFFSET_SMOOTHING = 0.1f;

    private static final class Sample {
        final long t;
        final float x, y, facing, vx, vy, angVel;
        Sample(long t, ShipState s) {
            this.t = t;
            this.x = s.x; this.y = s.y; this.facing = s.facing;
            this.vx = s.vx; this.vy = s.vy; this.angVel = s.angVel;
        }
    }

    private static final class Clock {
        boolean has;
        float offset; // local receive time - sender time
    }

    private final Map<String, Deque<Sample>> samples = new LinkedHashMap<String, Deque<Sample>>();
    private final Map<String, Clock> clocks = new LinkedHashMap<String, Clock>();
    private final Map<String, Long> lastSeenLocal = new LinkedHashMap<String, Long>();

    /** Records one received pose for a ship. senderKey identifies the sending peer's clock; senderT is its "t". */
    public void addSample(String senderKey, String shipKey, long senderT, long localReceiveMs, ShipState localFrameState) {
        if (shipKey == null || shipKey.isEmpty() || localFrameState == null) return;
        String ck = senderKey == null ? "" : senderKey;
        long t;
        if (senderT > 0L) {
            Clock c = clocks.get(ck);
            if (c == null) { c = new Clock(); clocks.put(ck, c); }
            float sampleOffset = (float) (localReceiveMs - senderT);
            if (!c.has) { c.offset = sampleOffset; c.has = true; }
            else if (sampleOffset < c.offset) c.offset = c.offset + (sampleOffset - c.offset) * 0.5f; // follow best (least delayed) path quickly
            else c.offset = c.offset + (sampleOffset - c.offset) * OFFSET_SMOOTHING;
            t = senderT;
        } else {
            t = localReceiveMs;
            Clock c = clocks.get(ck);
            if (c == null) { c = new Clock(); clocks.put(ck, c); }
            c.offset = 0f; c.has = true;
        }
        Deque<Sample> q = samples.get(shipKey);
        if (q == null) { q = new ArrayDeque<Sample>(); samples.put(shipKey, q); }
        Sample last = q.peekLast();
        if (last != null && t <= last.t) {
            if (t < last.t - 2000L) q.clear(); // sender clock restarted
            else return; // duplicate / out-of-order
        }
        q.addLast(new Sample(t, localFrameState));
        while (q.size() > MAX_SAMPLES) q.removeFirst();
        lastSeenLocal.put(shipKey, Long.valueOf(localReceiveMs));
    }

    /**
     * Returns a copy of {@code latest} whose kinematics are the interpolated pose at localNowMs, or a copy of
     * {@code latest} unchanged when no samples exist.
     */
    public ShipState interpolate(String senderKey, String shipKey, ShipState latest, long localNowMs) {
        if (latest == null) return null;
        ShipState out = latest.copy();
        Deque<Sample> q = shipKey == null ? null : samples.get(shipKey);
        if (q == null || q.isEmpty()) return out;
        Clock c = clocks.get(senderKey == null ? "" : senderKey);
        float offset = c != null && c.has ? c.offset : 0f;
        double renderT = (double) localNowMs - offset - RENDER_DELAY_MS;

        Sample[] arr = q.toArray(new Sample[q.size()]);
        Sample first = arr[0];
        Sample last = arr[arr.length - 1];
        if (renderT <= first.t) {
            set(out, first.x, first.y, first.facing, first.vx, first.vy, first.angVel);
            return out;
        }
        if (renderT >= last.t) {
            double extraMs = Math.min(MAX_EXTRAPOLATION_MS, renderT - last.t);
            double effectiveMs = extraMs <= 60.0 ? extraMs : 60.0 + (extraMs - 60.0) * 0.65;
            float dt = (float) (effectiveMs / 1000.0);
            set(out, last.x + last.vx * dt, last.y + last.vy * dt,
                    normalizeAngle(last.facing + last.angVel * dt), last.vx, last.vy, last.angVel);
            return out;
        }
        for (int i = 0; i < arr.length - 1; i++) {
            Sample a = arr[i], b = arr[i + 1];
            if (renderT >= a.t && renderT <= b.t) {
                float alpha = b.t == a.t ? 1f : (float) ((renderT - a.t) / (double) (b.t - a.t));
                if (alpha < 0f) alpha = 0f;
                if (alpha > 1f) alpha = 1f;
                set(out, lerp(a.x, b.x, alpha), lerp(a.y, b.y, alpha), lerpAngle(a.facing, b.facing, alpha),
                        lerp(a.vx, b.vx, alpha), lerp(a.vy, b.vy, alpha), lerp(a.angVel, b.angVel, alpha));
                return out;
            }
        }
        return out;
    }

    public void remove(String shipKey) {
        if (shipKey == null) return;
        samples.remove(shipKey);
        lastSeenLocal.remove(shipKey);
    }

    /** Drops ships that have not been updated for a while. */
    public void prune(long localNowMs) {
        java.util.Iterator<Map.Entry<String, Long>> it = lastSeenLocal.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            if (localNowMs - e.getValue().longValue() > STALE_MS) {
                samples.remove(e.getKey());
                it.remove();
            }
        }
    }

    public void clear() {
        samples.clear();
        clocks.clear();
        lastSeenLocal.clear();
    }

    public int trackedShips() { return samples.size(); }

    private static void set(ShipState s, float x, float y, float facing, float vx, float vy, float angVel) {
        s.x = x; s.y = y; s.facing = facing; s.vx = vx; s.vy = vy; s.angVel = angVel;
    }

    public static float smoothstep(float a) {
        if (a <= 0f) return 0f;
        if (a >= 1f) return 1f;
        return a * a * (3f - 2f * a);
    }

    private static float lerp(float a, float b, float t) { return a + (b - a) * t; }

    public static float lerpAngle(float a, float b, float t) {
        float d = b - a;
        while (d > 180f) d -= 360f;
        while (d < -180f) d += 360f;
        return normalizeAngle(a + d * t);
    }

    public static float normalizeAngle(float a) {
        while (a < 0f) a += 360f;
        while (a >= 360f) a -= 360f;
        return a;
    }
}
