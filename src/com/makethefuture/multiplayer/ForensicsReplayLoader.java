package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Pure, deterministic offline parser and timeline reconstructor for
 * 1.1.0 Crash Forensics JSONL bundles (forensics-timeline.jsonl).
 *
 * Zero Starsector runtime dependencies; safe for offline post-mortem tools
 * and unit tests.
 */
public final class ForensicsReplayLoader {
    private ForensicsReplayLoader() {}

    public static final class ForensicsEvent {
        public final long seq;
        public final long tsMs;
        public final String kind;
        public final String dir;
        public final String type;
        public final String peer;
        public final int epoch;
        public final String detail;

        public ForensicsEvent(long seq, long tsMs, String kind, String dir,
                              String type, String peer, int epoch, String detail) {
            this.seq = seq;
            this.tsMs = tsMs;
            this.kind = kind == null ? "" : kind;
            this.dir = dir == null ? "" : dir;
            this.type = type == null ? "" : type;
            this.peer = peer == null ? "" : peer;
            this.epoch = epoch;
            this.detail = detail == null ? "" : detail;
        }
    }

    public static final class ForensicsTimeline {
        public final String format;
        public final int capacity;
        public final long totalRecorded;
        public final int retained;
        public final long exportedAtMs;
        public final List<ForensicsEvent> events;

        public ForensicsTimeline(String format, int capacity, long totalRecorded,
                                 int retained, long exportedAtMs, List<ForensicsEvent> events) {
            this.format = format == null ? "" : format;
            this.capacity = capacity;
            this.totalRecorded = totalRecorded;
            this.retained = retained;
            this.exportedAtMs = exportedAtMs;
            this.events = Collections.unmodifiableList(events);
        }

        public List<ForensicsEvent> packets() { return filterByKind("PACKET"); }
        public List<ForensicsEvent> snapshots() { return filterByKind("SNAPSHOT"); }
        public List<ForensicsEvent> screenTransitions() { return filterByKind("SCREEN"); }
        public List<ForensicsEvent> combatPhases() { return filterByKind("COMBAT"); }
        public List<ForensicsEvent> errors() { return filterByKind("ERROR"); }

        private List<ForensicsEvent> filterByKind(String k) {
            List<ForensicsEvent> out = new ArrayList<ForensicsEvent>();
            for (ForensicsEvent e : events) {
                if (k.equals(e.kind)) out.add(e);
            }
            return Collections.unmodifiableList(out);
        }

        public String formatHumanSummary() {
            StringBuilder sb = new StringBuilder();
            sb.append("Forensics Timeline (").append(format.isEmpty() ? "unknown" : format)
              .append(") | retained=").append(events.size())
              .append(" total=").append(totalRecorded)
              .append(" capacity=").append(capacity).append('\n');
            for (ForensicsEvent e : events) {
                sb.append('#').append(e.seq).append(" [").append(e.kind).append(']');
                if (!e.dir.isEmpty()) sb.append(' ').append(e.dir);
                if (!e.type.isEmpty()) sb.append(' ').append(e.type);
                if (!e.peer.isEmpty()) sb.append(" peer=").append(e.peer);
                if (e.epoch > 0) sb.append(" epoch=").append(e.epoch);
                if (!e.detail.isEmpty()) sb.append(" | ").append(e.detail);
                sb.append('\n');
            }
            return sb.toString();
        }
    }

    /**
     * Deterministically parses a forensics JSONL payload and reconstructs the
     * seq-ordered timeline. Malformed or adversarial lines are skipped safely.
     */
    public static ForensicsTimeline parseForensicsBundle(String jsonl) {
        String format = "";
        int capacity = 0;
        long totalRecorded = 0L;
        int retained = 0;
        long exportedAtMs = 0L;
        List<ForensicsEvent> parsed = new ArrayList<ForensicsEvent>();

        if (jsonl == null || jsonl.isEmpty()) {
            return new ForensicsTimeline(format, capacity, totalRecorded, retained, exportedAtMs, parsed);
        }

        String[] lines = jsonl.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty() || !line.startsWith("{")) continue;
            if (line.length() > 16 * 1024) continue;
            try {
                JSONObject o = new JSONObject(line);
                if (o.has("format") && !o.has("kind")) {
                    format = o.optString("format", "");
                    capacity = o.optInt("capacity", 0);
                    totalRecorded = o.optLong("totalRecorded", 0L);
                    retained = o.optInt("retained", 0);
                    exportedAtMs = o.optLong("exportedAtMs", 0L);
                    continue;
                }
                if (!o.has("kind")) continue;
                parsed.add(new ForensicsEvent(
                        o.optLong("seq", 0L),
                        o.optLong("tsMs", 0L),
                        o.optString("kind", ""),
                        o.optString("dir", ""),
                        o.optString("type", ""),
                        o.optString("peer", ""),
                        o.optInt("epoch", 0),
                        o.optString("detail", "")
                ));
            } catch (JSONException ignored) {
                // Skip corrupt/malformed lines deterministically
            } catch (RuntimeException ignored) {
                // Skip corrupt/malformed lines deterministically
            }
        }

        Collections.sort(parsed, new Comparator<ForensicsEvent>() {
            public int compare(ForensicsEvent a, ForensicsEvent b) {
                int c = Long.compare(a.seq, b.seq);
                if (c != 0) return c;
                return Long.compare(a.tsMs, b.tsMs);
            }
        });

        if (retained <= 0) retained = parsed.size();
        return new ForensicsTimeline(format, capacity, totalRecorded, retained, exportedAtMs, parsed);
    }
}
