package com.makethefuture.multiplayer;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/** Bounded per-peer history of connection measurements over the last 30 seconds. */
public final class ConnectionHistory {
    public static final long WINDOW_MS = 30000L;
    private static final long SAMPLE_INTERVAL_MS = 250L;
    private static final int MAX_SAMPLES = 256;

    private static final class Sample {
        final long time;
        final int ping;
        final float loss;
        Sample(long time, int ping, float loss) {
            this.time = time;
            this.ping = ping;
            this.loss = loss;
        }
    }

    private final Map<String, ArrayDeque<Sample>> peers = new HashMap<String, ArrayDeque<Sample>>();

    public synchronized void record(String peerId, long now, int ping, float loss) {
        if (peerId == null) return;
        if (!Float.isFinite(loss) || loss < 0f) loss = -1f;
        else loss = Math.min(100f, loss);
        ArrayDeque<Sample> q = peers.get(peerId);
        if (q == null) {
            q = new ArrayDeque<Sample>();
            peers.put(peerId, q);
        }
        prune(q, now);
        Sample last = q.peekLast();
        if (last != null && now - last.time < SAMPLE_INTERVAL_MS
                && ping <= last.ping && loss <= last.loss) {
            return;
        }
        q.addLast(new Sample(now, Math.max(-1, ping), loss));
        while (q.size() > MAX_SAMPLES) q.removeFirst();
    }

    private static void prune(ArrayDeque<Sample> q, long now) {
        if (!q.isEmpty() && now < q.peekLast().time) {
            q.clear();
            return;
        }
        while (!q.isEmpty() && now - q.peekFirst().time > WINDOW_MS) q.removeFirst();
    }

    public synchronized void pruneAll(long now) {
        for (ArrayDeque<Sample> q : peers.values()) prune(q, now);
    }

    public synchronized int peakPing(String peerId, long now) {
        ArrayDeque<Sample> q = peers.get(peerId);
        int peak = -1;
        if (q != null) {
            prune(q, now);
            for (Sample s : q) peak = Math.max(peak, s.ping);
        }
        return peak;
    }

    public synchronized float peakLoss(String peerId, long now) {
        ArrayDeque<Sample> q = peers.get(peerId);
        float peak = -1f;
        if (q != null) {
            prune(q, now);
            for (Sample s : q) peak = Math.max(peak, s.loss);
        }
        return peak;
    }

    public synchronized int sampleCount(String peerId) {
        ArrayDeque<Sample> q = peers.get(peerId);
        return q == null ? 0 : q.size();
    }

    public synchronized void retainPeers(Set<String> ids) {
        Iterator<String> it = peers.keySet().iterator();
        while (it.hasNext()) {
            if (!ids.contains(it.next())) it.remove();
        }
    }

    public synchronized void clear() {
        peers.clear();
    }
}
