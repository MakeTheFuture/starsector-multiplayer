package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 0.9.0: Wire protocol for Player Faction state (blueprints, priority sets, doctrine,
 * custom production queue) and AI-to-AI Faction Diplomacy matrix.
 * Pure Java (no Starsector API imports).
 */
public final class PlayerFactionProtocol {
    public static final String PF_SYNC = "PF_SYNC";
    public static final String AI_REP_SYNC = "AI_REP_SYNC";
    public static final String COMMISSION_SYNC = "COMMISSION_SYNC";
    public static final String ADMIN_POOL_SYNC = "ADMIN_POOL_SYNC";

    private PlayerFactionProtocol() {}

    public static boolean isPlayerFactionMessage(String type) {
        return PF_SYNC.equals(type) || AI_REP_SYNC.equals(type)
                || COMMISSION_SYNC.equals(type) || ADMIN_POOL_SYNC.equals(type);
    }

    /**
     * Filters out personal skill-granted hullmods (e.g. HULLMOD_UNLOCK from skills)
     * so they never permanently leak onto other players' characters through faction sync.
     */
    public static Set<String> filterSyncableHullMods(Set<String> known, Set<String> skillUnlocked) {
        Set<String> out = new LinkedHashSet<String>();
        if (known == null) return out;
        for (String id : known) {
            if (id == null || id.isEmpty()) continue;
            if (skillUnlocked != null && skillUnlocked.contains(id)) continue;
            out.add(id);
        }
        return out;
    }

    public static String formatBlueprintUnlockMessage(String playerName, String displayName, boolean hullmod) {
        String who = (playerName == null || playerName.trim().isEmpty()) ? "A player" : playerName.trim();
        String item = (displayName == null || displayName.trim().isEmpty()) ? "a new item" : displayName.trim();
        return who + " unlocked the " + item + (hullmod ? " hullmod" : " blueprint") + " for everyone.";
    }

    public static final class ProdItem {
        public final String type; // SHIP, WEAPON, FIGHTER
        public final String specId;
        public final int qty;

        public ProdItem(String type, String specId, int qty) {
            this.type = type == null ? "" : type;
            this.specId = specId == null ? "" : specId;
            this.qty = Math.max(0, qty);
        }
    }

    public static final class PlayerFactionSnapshot {
        public final Set<String> knownShips = new LinkedHashSet<String>();
        public final Set<String> knownWeapons = new LinkedHashSet<String>();
        public final Set<String> knownFighters = new LinkedHashSet<String>();
        public final Set<String> knownHullMods = new LinkedHashSet<String>();
        public final Set<String> knownIndustries = new LinkedHashSet<String>();
        public final Set<String> priorityShips = new LinkedHashSet<String>();
        public final Set<String> priorityWeapons = new LinkedHashSet<String>();
        public final Set<String> priorityFighters = new LinkedHashSet<String>();
        public final Set<String> priorityHullMods = new LinkedHashSet<String>();

        // Doctrine
        public int warships = 2, carriers = 2, phaseShips = 1;
        public int officerQuality = 2, shipQuality = 2, numShips = 2, shipSize = 2, aggression = 2, fleets = 2;

        // Custom Production
        public String gatheringMarketId = "";
        public int accruedProduction = 0;
        public final List<ProdItem> productionQueue = new ArrayList<ProdItem>();

        // Faction Identity Overrides (0.10.0)
        public String displayNameOverride = "";
        public String displayNameWithArticleOverride = "";
        public String factionLogoOverride = "";
        public String factionCrestOverride = "";
        public String byName = "";

        public String signature() {
            StringBuilder sb = new StringBuilder();
            sb.append(joinSorted(knownShips)).append('|')
              .append(joinSorted(knownWeapons)).append('|')
              .append(joinSorted(knownFighters)).append('|')
              .append(joinSorted(knownHullMods)).append('|')
              .append(joinSorted(knownIndustries)).append('|')
              .append(joinSorted(priorityShips)).append('|')
              .append(joinSorted(priorityWeapons)).append('|')
              .append(joinSorted(priorityFighters)).append('|')
              .append(joinSorted(priorityHullMods)).append('|')
              .append(warships).append(',').append(carriers).append(',').append(phaseShips).append(',')
              .append(officerQuality).append(',').append(shipQuality).append(',').append(numShips).append(',')
              .append(shipSize).append(',').append(aggression).append(',').append(fleets).append('|')
              .append(gatheringMarketId).append('|').append(accruedProduction).append('|')
              .append(encodeProd(productionQueue)).append('|')
              .append(displayNameOverride).append('|').append(displayNameWithArticleOverride).append('|')
              .append(factionLogoOverride).append('|').append(factionCrestOverride);
            return sb.toString();
        }
    }

    public static MultiplayerMessage buildPlayerFactionMsg(String origin, long seq, PlayerFactionSnapshot s) {
        MultiplayerMessage m = new MultiplayerMessage(PF_SYNC);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        m.put("ks", joinSorted(s.knownShips));
        m.put("kw", joinSorted(s.knownWeapons));
        m.put("kf", joinSorted(s.knownFighters));
        m.put("kh", joinSorted(s.knownHullMods));
        m.put("ki", joinSorted(s.knownIndustries));
        m.put("ps", joinSorted(s.priorityShips));
        m.put("pw", joinSorted(s.priorityWeapons));
        m.put("pf", joinSorted(s.priorityFighters));
        m.put("ph", joinSorted(s.priorityHullMods));
        m.put("doc", s.warships + "," + s.carriers + "," + s.phaseShips + ","
                + s.officerQuality + "," + s.shipQuality + "," + s.numShips + ","
                + s.shipSize + "," + s.aggression + "," + s.fleets);
        m.put("gp", s.gatheringMarketId == null ? "" : s.gatheringMarketId);
        m.put("ap", s.accruedProduction);
        m.put("pq", encodeProd(s.productionQueue));
        m.put("dn", s.displayNameOverride == null ? "" : s.displayNameOverride);
        m.put("dna", s.displayNameWithArticleOverride == null ? "" : s.displayNameWithArticleOverride);
        m.put("fl", s.factionLogoOverride == null ? "" : s.factionLogoOverride);
        m.put("fc", s.factionCrestOverride == null ? "" : s.factionCrestOverride);
        m.put("by", s.byName == null ? "" : s.byName);
        return m;
    }

    public static PlayerFactionSnapshot decodePlayerFactionMsg(MultiplayerMessage m) {
        PlayerFactionSnapshot s = new PlayerFactionSnapshot();
        if (m == null) return s;
        splitInto(m.get("ks", ""), s.knownShips);
        splitInto(m.get("kw", ""), s.knownWeapons);
        splitInto(m.get("kf", ""), s.knownFighters);
        splitInto(m.get("kh", ""), s.knownHullMods);
        splitInto(m.get("ki", ""), s.knownIndustries);
        splitInto(m.get("ps", ""), s.priorityShips);
        splitInto(m.get("pw", ""), s.priorityWeapons);
        splitInto(m.get("pf", ""), s.priorityFighters);
        splitInto(m.get("ph", ""), s.priorityHullMods);
        String doc = m.get("doc", "");
        if (!doc.isEmpty()) {
            String[] d = doc.split(",");
            if (d.length >= 9) {
                s.warships = WireCodec.parseInt(d[0].trim(), 2);
                s.carriers = WireCodec.parseInt(d[1].trim(), 2);
                s.phaseShips = WireCodec.parseInt(d[2].trim(), 1);
                s.officerQuality = WireCodec.parseInt(d[3].trim(), 2);
                s.shipQuality = WireCodec.parseInt(d[4].trim(), 2);
                s.numShips = WireCodec.parseInt(d[5].trim(), 2);
                s.shipSize = WireCodec.parseInt(d[6].trim(), 2);
                s.aggression = WireCodec.parseInt(d[7].trim(), 2);
                s.fleets = WireCodec.parseInt(d[8].trim(), 2);
            }
        }
        s.gatheringMarketId = m.get("gp", "");
        s.accruedProduction = m.getInt("ap", 0);
        s.productionQueue.addAll(decodeProd(m.get("pq", "")));
        s.displayNameOverride = m.get("dn", "");
        s.displayNameWithArticleOverride = m.get("dna", "");
        s.factionLogoOverride = m.get("fl", "");
        s.factionCrestOverride = m.get("fc", "");
        s.byName = m.get("by", "");
        return s;
    }

    public static MultiplayerMessage buildAiRepMsg(String origin, long seq, Map<String, Float> pairs) {
        MultiplayerMessage m = new MultiplayerMessage(AI_REP_SYNC);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        if (pairs != null) {
            for (Map.Entry<String, Float> e : pairs.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                if (n > 0) sb.append(';');
                n++;
                sb.append(e.getKey()).append('=').append(Math.round(e.getValue().floatValue() * 1000f));
            }
        }
        m.put("r", sb.toString());
        return m;
    }

    public static Map<String, Float> decodeAiRepMsg(MultiplayerMessage m) {
        Map<String, Float> out = new LinkedHashMap<String, Float>();
        if (m == null) return out;
        String raw = m.get("r", "");
        if (raw.isEmpty()) return out;
        for (String rec : raw.split(";")) {
            int eq = rec.indexOf('=');
            if (eq <= 0) continue;
            String k = rec.substring(0, eq);
            int val = WireCodec.parseInt(rec.substring(eq + 1).trim(), 0);
            out.put(k, Float.valueOf(val / 1000f));
        }
        return out;
    }

    public static MultiplayerMessage buildCommissionMsg(String origin, long seq, String factionId,
                                                        String factionName, String byName) {
        MultiplayerMessage m = new MultiplayerMessage(COMMISSION_SYNC);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        m.put("fid", factionId == null ? "" : factionId);
        m.put("fname", factionName == null ? "" : factionName);
        m.put("by", byName == null ? "" : byName.trim());
        return m;
    }

    /** Freelance administrator pool entry (getCharacterData().getAdmins(), deduped by person ID). */
    public static final class FreelanceAdmin {
        public String id = "";
        public String firstName = "";
        public String lastName = "";
        public String portrait = "";
        public String skills = ""; // skill=lvl~...
        public String marketId = "";

        public String signature() {
            return id + "|" + firstName + "|" + lastName + "|" + portrait + "|" + skills + "|" + marketId;
        }
    }

    public static MultiplayerMessage buildAdminPoolMsg(String origin, long seq, List<FreelanceAdmin> admins) {
        MultiplayerMessage m = new MultiplayerMessage(ADMIN_POOL_SYNC);
        m.put("origin", origin == null ? "" : origin);
        m.put("seq", seq);
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new LinkedHashSet<String>();
        if (admins != null) {
            for (FreelanceAdmin a : admins) {
                if (a == null || a.id == null || a.id.isEmpty() || !seen.add(a.id)) continue;
                if (sb.length() > 0) sb.append(';');
                sb.append(esc(a.id)).append(',')
                  .append(esc(a.firstName)).append(',')
                  .append(esc(a.lastName)).append(',')
                  .append(esc(a.portrait)).append(',')
                  .append(esc(a.skills)).append(',')
                  .append(esc(a.marketId));
            }
        }
        m.put("a", sb.toString());
        return m;
    }

    public static List<FreelanceAdmin> decodeAdminPoolMsg(MultiplayerMessage m) {
        List<FreelanceAdmin> out = new ArrayList<FreelanceAdmin>();
        if (m == null) return out;
        String raw = m.get("a", "");
        if (raw.isEmpty()) return out;
        Set<String> seen = new LinkedHashSet<String>();
        for (String rec : raw.split(";")) {
            String[] f = rec.split(",", -1);
            if (f.length < 6) continue;
            String id = unesc(f[0]);
            if (id.isEmpty() || !seen.add(id)) continue;
            FreelanceAdmin a = new FreelanceAdmin();
            a.id = id;
            a.firstName = unesc(f[1]);
            a.lastName = unesc(f[2]);
            a.portrait = unesc(f[3]);
            a.skills = unesc(f[4]);
            a.marketId = unesc(f[5]);
            out.add(a);
        }
        return out;
    }

    private static String esc(String s) {
        return WireCodec.escapePercent(s, ",;");
    }

    private static String unesc(String s) {
        return WireCodec.unescapePercent(s, ",;");
    }

    /** Encodes freelance admin '~'-delimited skill=level pairs. */
    public static String encodeAdminSkills(java.util.Map<String, Integer> skills) {
        if (skills == null || skills.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, Integer> e : skills.entrySet()) {
            if (e.getKey() == null || e.getKey().isEmpty() || e.getValue() == null || e.getValue().intValue() <= 0) continue;
            if (sb.length() > 0) sb.append('~');
            sb.append(e.getKey()).append('=').append(e.getValue().intValue());
        }
        return sb.toString();
    }

    /** Decodes freelance admin '~'-delimited skill=level pairs. */
    public static java.util.Map<String, Float> decodeAdminSkills(String raw) {
        java.util.Map<String, Float> out = new java.util.LinkedHashMap<String, Float>();
        if (raw == null || raw.isEmpty()) return out;
        for (String pair : WireCodec.splitChar(raw, '~')) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String sk = pair.substring(0, eq).trim();
            float lvl = WireCodec.parseFloat(pair.substring(eq + 1), 0f);
            if (!sk.isEmpty() && lvl > 0f) out.put(sk, Float.valueOf(lvl));
        }
        return out;
    }

    private static String encodeProd(List<ProdItem> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            ProdItem p = list.get(i);
            if (p == null || p.specId.isEmpty() || p.qty <= 0) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(p.type).append(',').append(p.specId).append(',').append(p.qty);
        }
        return sb.toString();
    }

    private static List<ProdItem> decodeProd(String raw) {
        List<ProdItem> out = new ArrayList<ProdItem>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : raw.split(";")) {
            String[] p = rec.split(",");
            if (p.length < 3) continue;
            int q = WireCodec.parseInt(p[2].trim(), 0);
            if (q > 0 && !p[1].isEmpty()) out.add(new ProdItem(p[0], p[1], q));
        }
        return out;
    }

    private static String joinSorted(Set<String> set) {
        if (set == null || set.isEmpty()) return "";
        List<String> list = new ArrayList<String>(set);
        Collections.sort(list);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            String s = list.get(i);
            if (s == null || s.isEmpty()) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        return sb.toString();
    }

    private static void splitInto(String raw, Set<String> target) {
        if (raw == null || raw.isEmpty()) return;
        for (String s : raw.split(",")) {
            String t = s.trim();
            if (!t.isEmpty()) target.add(t);
        }
    }

}
