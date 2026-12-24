package com.makethefuture.multiplayer;

/**
 * Sender-timestamp timeline for campaign-map motion (remote player stand-in fleets and mirrored NPC fleets).
 *
 * Position updates carry the sender's wall-clock time ("t"). Stamping samples with their arrival time folds
 * network arrival jitter straight into the blend fractions, which shows up as rubber-banding. Instead every
 * sample is placed on the sender's timeline, and a smoothed clock offset (local receive time - sender time)
 * maps the local clock onto that timeline. The offset follows the least-delayed path quickly and drifts back
 * slowly, so a late burst of packets does not drag the timeline.
 *
 * The render time sits a small adaptive delay (MIN_DELAY_MS..MAX_DELAY_MS) behind the newest expected sample:
 * the delay grows with measured arrival jitter and shrinks again when the link is steady.
 */
public final class CampaignMotionInterpolator {
    public static final long MIN_DELAY_MS = 80L;
    public static final long MAX_DELAY_MS = 120L;
    /** How far past the newest sample a pose may keep gliding along its velocity. */
    public static final long MAX_EXTRAPOLATION_MS = 200L;
    private static final float OFFSET_SMOOTHING = 0.05f;
    private static final float JITTER_SMOOTHING = 0.1f;
    private static final long CLOCK_RESET_MS = 5000L;

    private boolean hasOffset = false;
    private double offset = 0.0;
    private double jitter = 0.0;
    private boolean senderClocked = false;

    /** Records one received sample and returns the time it should be stored under. */
    public long stamp(long senderT, long localReceiveMs) {
        if (senderT <= 0L) {
            if (senderClocked) {
                // Sender stopped stamping: fall back to arrival time.
                senderClocked = false;
                hasOffset = false;
            }
            return localReceiveMs;
        }
        senderClocked = true;
        double sampleOffset = (double) (localReceiveMs - senderT);
        if (!hasOffset || Math.abs(sampleOffset - offset) > CLOCK_RESET_MS) {
            offset = sampleOffset;
            jitter = 0.0;
            hasOffset = true;
        } else {
            double dev = Math.abs(sampleOffset - offset);
            jitter += (dev - jitter) * JITTER_SMOOTHING;
            if (sampleOffset < offset) offset += (sampleOffset - offset) * 0.5; // least-delayed path
            else offset += (sampleOffset - offset) * OFFSET_SMOOTHING;
        }
        return senderT;
    }

    /** True when samples are stored on the sender's timeline. */
    public boolean usesSenderClock() { return senderClocked && hasOffset; }

    public double clockOffset() { return hasOffset ? offset : 0.0; }

    public double jitterMs() { return jitter; }

    /** Pure: render delay for a given jitter estimate, bounded to [MIN_DELAY_MS, MAX_DELAY_MS]. */
    public static long adaptiveDelayMs(double jitterMs) {
        double d = MIN_DELAY_MS + Math.max(0.0, jitterMs) * 1.5;
        if (d < MIN_DELAY_MS) d = MIN_DELAY_MS;
        if (d > MAX_DELAY_MS) d = MAX_DELAY_MS;
        return Math.round(d);
    }

    public long renderDelayMs() { return adaptiveDelayMs(jitter); }

    /** Render time expressed on the same timeline the samples were stamped with. */
    public double renderTime(long localNowMs) {
        double delay = renderDelayMs();
        if (usesSenderClock()) return (double) localNowMs - offset - delay;
        return (double) localNowMs - delay;
    }

    public void reset() {
        hasOffset = false;
        offset = 0.0;
        jitter = 0.0;
        senderClocked = false;
    }

    /** Pure: bounded extrapolation in seconds past the newest sample (renderT and lastT on the sample timeline). */
    public static float extrapolationSeconds(double renderT, long lastT) {
        double ahead = renderT - lastT;
        if (ahead <= 0.0) return 0f;
        if (ahead > MAX_EXTRAPOLATION_MS) ahead = MAX_EXTRAPOLATION_MS;
        return (float) (ahead / 1000.0);
    }
}
