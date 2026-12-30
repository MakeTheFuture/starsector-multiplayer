package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.List;

/**
 * 0.9.0: Wire protocol for:
 *  - Station CommDirectories, Contacts, Quest Givers & Hireable Officers/Admins (COMM_DIR_SYNC)
 *  - Bar Events & Claimed-Event Locks (BAR_EVENT_SYNC)
 *  - Colony Crises / HostileActivityEventIntel (CRISIS_SYNC)
 *  - Host-Authoritative Bounties, Pirate Bases & Luddic Path Bases (WORLD_MGR_SYNC)
 * Pure Java (no Starsector API imports).
 */
public final class ContactsAndWorldProtocol {
    public static final String COMM_DIR_SYNC = "COMM_DIR_SYNC";
    /** Read-only request from a client asking the Host to resend one market's COMM_DIR_SYNC. */
    public static final String COMM_DIR_RESYNC_REQUEST = "COMM_DIR_RESYNC_REQUEST";
    public static final String BAR_EVENT_SYNC = "BAR_EVENT_SYNC";
    public static final String CRISIS_SYNC = "CRISIS_SYNC";
    public static final String WORLD_MGR_SYNC = "WORLD_MGR_SYNC";
    public static final String CONTACT_SYNC = "CONTACT_SYNC";
    public static final String PERSON_REL_SYNC = "PERSON_REL_SYNC";
    public static final int MAX_PERSON_REL_ENTRIES = 1024;

    private ContactsAndWorldProtocol() {}

    public static boolean isContactsOrWorldMgrMessage(String type) {
        return COMM_DIR_SYNC.equals(type) || BAR_EVENT_SYNC.equals(type)
                || CRISIS_SYNC.equals(type) || WORLD_MGR_SYNC.equals(type)
                || CONTACT_SYNC.equals(type) || PERSON_REL_SYNC.equals(type);
    }

    public static boolean isValidPersonRel(float rel) {
        return !Float.isNaN(rel) && !Float.isInfinite(rel) && rel >= -1.0f && rel <= 1.0f;
    }

    public static Float parsePersonRel(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        try {
            float v = WireCodec.parseFiniteFloat(s);
            return isValidPersonRel(v) ? Float.valueOf(v) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static MultiplayerMessage buildPersonRelSyncMsg(String origin, long seq, java.util.Map<String, Float> relByPersonId) {
        MultiplayerMessage m = new MultiplayerMessage(PERSON_REL_SYNC);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        StringBuilder sb = new StringBuilder();
        if (relByPersonId != null) {
            int count = 0;
            for (java.util.Map.Entry<String, Float> e : relByPersonId.entrySet()) {
                if (count >= MAX_PERSON_REL_ENTRIES) break;
                String pid = e.getKey() == null ? "" : e.getKey().trim();
                Float v = e.getValue();
                if (pid.isEmpty() || v == null || !isValidPersonRel(v.floatValue())) continue;
                if (sb.length() > 0) sb.append(';');
                sb.append(esc(pid)).append(',').append(String.format(java.util.Locale.US, "%.4f", v));
                count++;
            }
        }
        m.put("r", sb.toString());
        return m;
    }

    public static java.util.Map<String, Float> decodePersonRelSyncMsg(MultiplayerMessage m) {
        java.util.Map<String, Float> out = new java.util.LinkedHashMap<String, Float>();
        if (m == null) return out;
        String raw = m.get("r", "");
        if (raw.isEmpty()) return out;
        for (String rec : raw.split(";")) {
            if (out.size() >= MAX_PERSON_REL_ENTRIES) break;
            if (rec == null || rec.isEmpty()) continue;
            String[] f = rec.split(",", -1);
            if (f.length < 2) continue;
            String pid = unesc(f[0]).trim();
            if (pid.isEmpty()) continue;
            Float v = parsePersonRel(f[1]);
            if (v != null) {
                out.put(pid, v);
            }
        }
        return out;
    }

    public static final class CommPerson {
        public String id = "";
        public String firstName = "";
        public String lastName = "";
        public String rankId = "";
        public String postId = "";
        public String factionId = "";
        public String portrait = "";
        public String importance = "";
        public boolean hidden = false;
        public boolean hasValidRel = true;
        public float relToPlayer = 0f;
        public String tags = "";
        public String skills = ""; // skill=lvl;...

        public String signature() {
            return id + "|" + firstName + "|" + lastName + "|" + rankId + "|" + postId + "|"
                    + factionId + "|" + portrait + "|" + importance + "|" + (hidden ? "1" : "0") + "|"
                    + Math.round(relToPlayer * 100f) + "|" + tags + "|" + skills;
        }
    }

    public static MultiplayerMessage buildCommDirMsg(String origin, long seq, String marketId, List<CommPerson> people) {
        MultiplayerMessage m = new MultiplayerMessage(COMM_DIR_SYNC);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        m.put("mid", marketId == null ? "" : marketId);
        StringBuilder sb = new StringBuilder();
        if (people != null) {
            for (int i = 0; i < people.size(); i++) {
                CommPerson p = people.get(i);
                if (p == null || p.id.isEmpty()) continue;
                if (sb.length() > 0) sb.append(';');
                sb.append(esc(p.id)).append(',')
                  .append(esc(p.firstName)).append(',')
                  .append(esc(p.lastName)).append(',')
                  .append(esc(p.rankId)).append(',')
                  .append(esc(p.postId)).append(',')
                  .append(esc(p.factionId)).append(',')
                  .append(esc(p.portrait)).append(',')
                  .append(esc(p.importance)).append(',')
                  .append(p.hidden ? '1' : '0').append(',')
                  .append(Math.round(p.relToPlayer * 1000f)).append(',')
                  .append(esc(p.tags)).append(',')
                  .append(esc(p.skills));
            }
        }
        m.put("p", sb.toString());
        return m;
    }

    public static MultiplayerMessage buildCommDirResyncRequest(String origin, String marketId) {
        MultiplayerMessage m = new MultiplayerMessage(COMM_DIR_RESYNC_REQUEST);
        m.put("origin", origin == null ? "" : origin);
        m.put("mid", marketId == null ? "" : marketId);
        return m;
    }

    public static List<CommPerson> decodeCommDirMsg(MultiplayerMessage m) {
        List<CommPerson> out = new ArrayList<CommPerson>();
        if (m == null) return out;
        String raw = m.get("p", "");
        if (raw.isEmpty()) return out;
        for (String rec : raw.split(";")) {
            String[] f = rec.split(",", -1);
            if (f.length < 12) continue;
            CommPerson p = new CommPerson();
            p.id = unesc(f[0]);
            if (p.id.isEmpty()) continue;
            p.firstName = unesc(f[1]);
            p.lastName = unesc(f[2]);
            p.rankId = unesc(f[3]);
            p.postId = unesc(f[4]);
            p.factionId = unesc(f[5]);
            p.portrait = unesc(f[6]);
            p.importance = unesc(f[7]);
            p.hidden = "1".equals(f[8]);
            try {
                float parsedRel = Integer.parseInt(f[9].trim()) / 1000f;
                p.hasValidRel = isValidPersonRel(parsedRel);
                p.relToPlayer = p.hasValidRel ? parsedRel : 0f;
            } catch (NumberFormatException e) {
                p.hasValidRel = false;
                p.relToPlayer = 0f;
            }
            p.tags = unesc(f[10]);
            p.skills = unesc(f[11]);
            out.add(p);
        }
        return out;
    }

    public static MultiplayerMessage buildBarEventMsg(String origin, long seq, String marketId, String eventId, boolean claimed) {
        return buildBarEventMsg(origin, seq, marketId, eventId, claimed, "", null);
    }

    public static MultiplayerMessage buildBarEventMsg(String origin, long seq, String marketId, String eventId,
                                                      boolean claimed, String claimedByName, List<String> activeEventIds) {
        MultiplayerMessage m = new MultiplayerMessage(BAR_EVENT_SYNC);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        m.put("mid", marketId == null ? "" : marketId);
        m.put("eid", eventId == null ? "" : eventId);
        m.put("cl", claimed);
        m.put("by", claimedByName == null ? "" : claimedByName.trim());
        if (activeEventIds != null) {
            StringBuilder sb = new StringBuilder();
            for (String id : activeEventIds) {
                if (id == null || id.isEmpty()) continue;
                if (sb.length() > 0) sb.append(';');
                sb.append(esc(id));
            }
            m.put("actIds", sb.toString());
        }
        return m;
    }

    public static List<String> decodeBarActiveIds(MultiplayerMessage m) {
        List<String> out = new ArrayList<String>();
        if (m == null) return out;
        String raw = m.get("actIds", "");
        if (raw.isEmpty()) return out;
        for (String s : raw.split(";")) {
            String id = unesc(s);
            if (!id.isEmpty()) out.add(id);
        }
        return out;
    }

    /** Plain-English tooltip for a bar encounter claimed by a teammate while the bar is open. */
    public static String claimedBarTooltip(String playerName) {
        String who = (playerName == null || playerName.trim().isEmpty()) ? "another player" : playerName.trim();
        return "Already taken by " + who;
    }

    public static MultiplayerMessage buildCrisisMsg(String origin, long seq, int progress, int maxProgress, String stage, boolean active) {
        return buildCrisisMsg(origin, seq, progress, maxProgress, stage, active, "");
    }

    public static MultiplayerMessage buildCrisisMsg(String origin, long seq, int progress, int maxProgress,
                                                    String stage, boolean active, String causesSummary) {
        MultiplayerMessage m = new MultiplayerMessage(CRISIS_SYNC);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        m.put("prog", progress);
        m.put("max", maxProgress);
        m.put("st", stage == null ? "" : stage);
        m.put("act", active);
        m.put("causes", causesSummary == null ? "" : causesSummary);
        return m;
    }

    /** Faction-wide personal contact record (ContactIntel). */
    public static final class ContactRecord {
        public String personId = "";
        public String firstName = "";
        public String lastName = "";
        public String rankId = "";
        public String postId = "";
        public String factionId = "";
        public String portrait = "";
        public String importance = "";
        public boolean hasValidRel = true;
        public float relToPlayer = 0f;
        public String tags = "";
        public String marketId = "";
        public String state = "POTENTIAL"; // POTENTIAL, NON_PRIORITY, PRIORITY, SUSPENDED, LOST_CONTACT, LOST_CONTACT_DECIV

        public String displayName() {
            String n = (firstName + " " + lastName).trim();
            return n.isEmpty() ? personId : n;
        }

        public String signature() {
            return personId + "|" + firstName + "|" + lastName + "|" + rankId + "|" + postId + "|"
                    + factionId + "|" + portrait + "|" + importance + "|" + Math.round(relToPlayer * 100f)
                    + "|" + tags + "|" + marketId + "|" + state;
        }
    }

    public static MultiplayerMessage buildContactMsg(String origin, long seq, String byName, List<ContactRecord> contacts) {
        MultiplayerMessage m = new MultiplayerMessage(CONTACT_SYNC);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        m.put("byName", byName == null ? "" : byName.trim());
        StringBuilder sb = new StringBuilder();
        if (contacts != null) {
            for (ContactRecord c : contacts) {
                if (c == null || c.personId.isEmpty()) continue;
                if (sb.length() > 0) sb.append(';');
                sb.append(esc(c.personId)).append(',')
                  .append(esc(c.firstName)).append(',')
                  .append(esc(c.lastName)).append(',')
                  .append(esc(c.rankId)).append(',')
                  .append(esc(c.postId)).append(',')
                  .append(esc(c.factionId)).append(',')
                  .append(esc(c.portrait)).append(',')
                  .append(esc(c.importance)).append(',')
                  .append(Math.round(c.relToPlayer * 1000f)).append(',')
                  .append(esc(c.tags)).append(',')
                  .append(esc(c.marketId)).append(',')
                  .append(esc(c.state));
            }
        }
        m.put("c", sb.toString());
        return m;
    }

    public static List<ContactRecord> decodeContactMsg(MultiplayerMessage m) {
        List<ContactRecord> out = new ArrayList<ContactRecord>();
        if (m == null) return out;
        String raw = m.get("c", "");
        if (raw.isEmpty()) return out;
        for (String rec : raw.split(";")) {
            String[] f = rec.split(",", -1);
            if (f.length < 12) continue;
            ContactRecord c = new ContactRecord();
            c.personId = unesc(f[0]);
            if (c.personId.isEmpty()) continue;
            c.firstName = unesc(f[1]);
            c.lastName = unesc(f[2]);
            c.rankId = unesc(f[3]);
            c.postId = unesc(f[4]);
            c.factionId = unesc(f[5]);
            c.portrait = unesc(f[6]);
            c.importance = unesc(f[7]);
            try {
                float parsedRel = Integer.parseInt(f[8].trim()) / 1000f;
                c.hasValidRel = isValidPersonRel(parsedRel);
                c.relToPlayer = c.hasValidRel ? parsedRel : 0f;
            } catch (NumberFormatException e) {
                c.hasValidRel = false;
                c.relToPlayer = 0f;
            }
            c.tags = unesc(f[9]);
            c.marketId = unesc(f[10]);
            c.state = unesc(f[11]);
            out.add(c);
        }
        return out;
    }

    public static MultiplayerMessage buildWorldMgrMsg(String origin, long seq, String kind, String key, String locId,
                                               String title, int tier, long payout, boolean active) {
        MultiplayerMessage m = new MultiplayerMessage(WORLD_MGR_SYNC);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        m.put("k", kind == null ? "" : kind); // "bounty", "pirate_base", "pather_base"
        m.put("id", key == null ? "" : key);
        m.put("loc", locId == null ? "" : locId);
        m.put("t", title == null ? "" : title);
        m.put("tier", tier);
        m.put("pay", payout);
        m.put("act", active);
        return m;
    }

    private static String esc(String s) {
        return WireCodec.escapePercent(s, ",;|");
    }

    private static String unesc(String s) {
        return WireCodec.unescapePercent(s, ",;|");
    }

    /** Encodes '~'-delimited tag lists for comm directory people and contacts. */
    public static String encodeTags(java.util.List<String> tags) {
        if (tags == null || tags.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < tags.size(); i++) {
            String t = tags.get(i);
            if (t == null || t.isEmpty()) continue;
            if (sb.length() > 0) sb.append('~');
            sb.append(t);
        }
        return sb.toString();
    }

    /** Decodes '~'-delimited non-empty tags. */
    public static java.util.List<String> decodeTags(String raw) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (raw == null || raw.isEmpty()) return out;
        for (String t : WireCodec.splitChar(raw, '~')) {
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** Encodes '~'-delimited skill=level pairs for comm directory people. */
    public static String encodeSkills(java.util.Map<String, Integer> skills) {
        if (skills == null || skills.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> e : skills.entrySet()) {
            if (e.getKey() == null || e.getKey().isEmpty() || e.getValue() == null || e.getValue().intValue() <= 0) continue;
            if (sb.length() > 0) sb.append('~');
            sb.append(e.getKey()).append('=').append(e.getValue().intValue());
        }
        return sb.toString();
    }

    /** Decodes '~'-delimited skill=level pairs (positive finite levels only). */
    public static java.util.Map<String, Float> decodeSkills(String raw) {
        java.util.Map<String, Float> out = new java.util.LinkedHashMap<String, Float>();
        if (raw == null || raw.isEmpty()) return out;
        for (String pair : WireCodec.splitChar(raw, '~')) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String sk = pair.substring(0, eq);
            float lvl = WireCodec.parseFloat(pair.substring(eq + 1), 0f);
            if (!sk.isEmpty() && lvl > 0f) out.put(sk, Float.valueOf(lvl));
        }
        return out;
    }

    /** Encodes a world-manager tracking signature preserving all 5 pipe-separated fields. */
    public static String encodeWorldMgrSig(String kind, String locId, int tier, long payout, boolean active) {
        return (kind == null ? "" : kind) + "|" + (locId == null ? "" : locId) + "|" + tier + "|" + payout + "|" + (active ? "1" : "0");
    }

    /** Splits a pipe-separated world-manager signature preserving trailing empty fields. */
    public static java.util.List<String> decodeWorldMgrSig(String sig) {
        return WireCodec.splitChar(sig, '|');
    }

}
