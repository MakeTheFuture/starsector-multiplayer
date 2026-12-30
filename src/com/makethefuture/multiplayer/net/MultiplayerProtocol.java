package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Protocol constants, message builders and the mod-list comparison.
 * Pure Java: no Starsector API, so it can be tested outside the game.
 */
public final class MultiplayerProtocol {
    public static final int PROTOCOL_VERSION = 1;

    public static final String HELLO = "HELLO";
    public static final String HELLO_ACK = "HELLO_ACK";
    public static final String REJECT = "REJECT";
    public static final String PING = "PING";
    public static final String PONG = "PONG";
    public static final String FLEET_STATE = "FLEET_STATE";
    public static final String BYE = "BYE";
    /**
     * Ship list of the sender's fleet: field "hulls" = comma-separated base hull ids,
     * flagship first. Sent right after linking and whenever the sender's ships change,
     * so the 10-per-second FLEET_STATE updates stay small.
     */
    public static final String FLEET_ROSTER = "FLEET_ROSTER";
    /**
     * Player chat (0.1.6): fields "sender" (who wrote it, e.g. "Host" or a callsign) and "text".
     * Sent over the existing link while linked.
     */
    public static final String CHAT = "CHAT";
    /** 0.7.1: Host-broadcast player roster with per-player stats & world authority id. */
    public static final String ROSTER = "ROSTER";
    /** 0.7.1: Temporary world/NPC authority handoff when Host enters or exits combat/blocking UI. */
    public static final String WORLD_AUTH = "WORLD_AUTH";
    /** 0.7.2: Campaign clock synchronization from the world authority (~1s cadence + on link). */
    public static final String CLOCK_SYNC = "CLOCK_SYNC";
    /** 0.7.2: Planet and jump-point orbital angle synchronization from the world authority. */
    public static final String ORBIT_SYNC = "ORBIT_SYNC";
    /** 0.7.3: Host-broadcast Per-Region Authority table (per star system + hyperspace clusters + global clock leader). */
    public static final String REGION_TABLE = "REGION_TABLE";
    /** REJECT reason sent by the Host when the Guest's room password does not match. */
    public static final String REJECT_WRONG_PASSWORD = "wrong room password";
    public static final String REJECT_MOD_MISMATCH = "mod_mismatch";
    /** 0.9.0: Host-only kick notice sent directly to the removed player. */
    public static final String KICK = "KICK";
    /** 0.9.0: REJECT reason when a kicked player is blocked from rejoining this session. */
    public static final String REJECT_BLOCKED = "blocked";
    /** Longest chat message accepted or sent. */
    public static final int MAX_CHAT_CHARS = 200;

    /** Most ships shown for a partner's fleet. */
    public static final int MAX_ROSTER_SHIPS = 30;
    /** Shown when none of the partner's ships are known to this game. */
    public static final String PLACEHOLDER_HULL = "hound";

    /** Longest line accepted, guards against a broken or hostile peer. */
    public static final int MAX_LINE_CHARS = 64 * 1024;

    private MultiplayerProtocol() {}

    /** Identity exchanged in HELLO / HELLO_ACK. */
    public static final class Hello {
        public int protocol = PROTOCOL_VERSION;
        public String modVersion = "";
        public String gameVersion = "";
        public String callsign = "";
        public String role = "";
        public List<String> mods = new ArrayList<String>();
        /** Sector seed of the sender's campaign (SectorAPI.getSeedString()); empty if unknown. Added in 0.1.4. */
        public String seed = "";
        /**
         * Salted SHA-256 check value of the room password this player entered (0.1.6).
         * Empty when no password was entered. The plain password is never sent.
         */
        public String passwordProof = "";
        public boolean pvpEnabled = true;
        public String lobbyName = "";
        /** Shared Radar allowed by the Host for this session (on by default for PvE and PvP). */
        public boolean sharedRadar = true;
        /** Shared Surveys & Exploration (always enabled). */
        public boolean sharedSurveys = true;
        /** Co-op Bounty & Salvage Splitting (always shared). */
        public boolean lootSplit = true;
        /** Non-empty when this peer joins in single-ship rider mode ("Ride in Host's Fleet"): Host peer id. */
        public String riderOf = "";
        /** Assigned rider ship id (or preferred ship size on initial HELLO). */
        public String riderShipId = "";
        /** 1.1.0: True when this peer joins in Live Read-Only Spectator Mode (zero ships, zero mutation rights). */
        public boolean spectator = false;
        /** 0.9.0: Stable iroh node ID (or client identity fallback) for session kick/block and reconnect. */
        public String nodeId = "";
        /** Host: random in-memory id of the current hosting session (never saved). Empty on guest HELLOs. */
        public String sessionId = "";
        /** Host-configured look-only mod IDs sent only in HELLO_ACK; never trusted from a Guest HELLO. */
        public Set<String> cosmeticMods = Collections.emptySet();

        public MultiplayerMessage toMessage(String type) {
            MultiplayerMessage m = new MultiplayerMessage(type);
            m.put("protocol", protocol);
            m.put("modver", modVersion);
            m.put("gamever", gameVersion);
            m.put("callsign", callsign);
            m.put("role", role);
            m.put("mods", joinMods(mods));
            m.put("seed", seed == null ? "" : seed);
            m.put("pw", passwordProof == null ? "" : passwordProof);
            m.put("pvp", pvpEnabled);
            if (lobbyName != null && !lobbyName.isEmpty()) m.put("lobby", lobbyName);
            m.put(SharedRadarProtocol.SESSION_KEY, sharedRadar);
            m.put(MultiplayerQolProtocol.KEY_SHARED_SURVEYS, sharedSurveys);
            m.put(MultiplayerQolProtocol.KEY_LOOT_SPLIT, lootSplit);
            if (spectator) {
                m.put(RiderProtocol.KEY_SPECTATOR, true);
            } else {
                if (riderOf != null && !riderOf.isEmpty()) m.put(RiderProtocol.KEY_RIDER_OF, riderOf);
                if (riderShipId != null && !riderShipId.isEmpty()) m.put(RiderProtocol.KEY_RIDER_SHIP_ID, riderShipId);
            }
            if (nodeId != null && !nodeId.isEmpty()) m.put("nid", nodeId);
            if (sessionId != null && !sessionId.isEmpty()) m.put("sid", sessionId);
            if (cosmeticMods != null && !cosmeticMods.isEmpty()) {
                m.put("cosmeticMods", joinCosmeticMods(cosmeticMods));
            }
            return m;
        }

        public static Hello fromMessage(MultiplayerMessage m) {
            Hello h = new Hello();
            h.protocol = m.getInt("protocol", -1);
            h.modVersion = m.get("modver", "");
            h.gameVersion = m.get("gamever", "");
            h.callsign = m.get("callsign", "");
            h.role = m.get("role", "");
            h.mods = splitMods(m.get("mods", ""));
            h.seed = m.get("seed", "");
            h.passwordProof = m.get("pw", "");
            h.pvpEnabled = m.getBool("pvp", true);
            h.lobbyName = m.get("lobby", "");
            h.sharedRadar = m.getBool(SharedRadarProtocol.SESSION_KEY, true);
            h.sharedSurveys = m.getBool(MultiplayerQolProtocol.KEY_SHARED_SURVEYS, true);
            h.lootSplit = m.getBool(MultiplayerQolProtocol.KEY_LOOT_SPLIT, true);
            h.spectator = m.getBool(RiderProtocol.KEY_SPECTATOR, false);
            h.riderOf = h.spectator ? "" : m.get(RiderProtocol.KEY_RIDER_OF, "");
            h.riderShipId = h.spectator ? "" : m.get(RiderProtocol.KEY_RIDER_SHIP_ID, "");
            h.nodeId = m.get("nid", "");
            h.sessionId = m.get("sid", "");
            h.cosmeticMods = splitCosmeticMods(m.get("cosmeticMods", ""));
            return h;
        }
    }

    // ------------------------------------------------------------------ room password (0.1.6)

    private static final String PASSWORD_SALT = "starsector-multiplayer-room-v1:";

    /**
     * Salted SHA-256 check value (lower-case hex) of a room password, or "" for a blank password.
     * Only this value travels over the link, never the password itself.
     */
    public static String passwordProof(String password) {
        if (password == null) return "";
        String p = password.trim();
        if (p.isEmpty()) return "";
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest((PASSWORD_SALT + p).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                int v = b & 0xff;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * Pure decision, made by the Host: may a Guest with this check value join?
     * A Host with no room password lets everyone in. Otherwise the Guest's check value must match.
     */
    public static boolean passwordAccepted(String hostPassword, String guestProof) {
        String want = passwordProof(hostPassword);
        if (want.isEmpty()) return true;
        if (guestProof == null) return false;
        byte[] a = want.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] b = guestProof.trim().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        return java.security.MessageDigest.isEqual(a, b);
    }

    // ------------------------------------------------------------------ chat (0.1.6)

    /** Cleans a chat line: trims, removes line breaks and control characters, caps the length. */
    public static String cleanChatText(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length() && sb.length() < MAX_CHAT_CHARS; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r' || c == '\t') c = ' ';
            if (c < 0x20 || c == 0x7f) continue;
            sb.append(c);
        }
        return sb.toString().trim();
    }

    /** Builds a CHAT message. */
    public static MultiplayerMessage chatMessage(String sender, String text) {
        String s = cleanChatText(sender);
        if (s.isEmpty()) s = "Partner";
        return new MultiplayerMessage(CHAT).put("sender", s).put("text", cleanChatText(text));
    }

    /** 0.9.0: Builds a session notification CHAT message (distinguished from player speech). */
    public static MultiplayerMessage systemChatMessage(String text) {
        return new MultiplayerMessage(CHAT).put("sys", true).put("sender", "").put("text", cleanChatText(text));
    }

    /** 0.9.0: Builds a KICK message sent from Host to a removed guest. */
    public static MultiplayerMessage kickMessage(String hostName, boolean blockRejoin, String reason) {
        return new MultiplayerMessage(KICK)
                .put("by", cleanChatText(hostName))
                .put("block", blockRejoin)
                .put("reason", cleanChatText(reason));
    }

    /** Player-facing chat line, e.g. "[Multiplayer] Host: hello". */
    public static String formatChatLine(String sender, String text) {
        String s = cleanChatText(sender);
        if (s.isEmpty()) s = "Partner";
        return "[Multiplayer] " + s + ": " + cleanChatText(text);
    }

    /** Mod list entries are "id@version". */
    public static String joinMods(List<String> mods) {
        StringBuilder sb = new StringBuilder();
        for (String m : mods) {
            if (sb.length() > 0) sb.append(';');
            sb.append(m.replace(';', '_'));
        }
        return sb.toString();
    }

    public static List<String> splitMods(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null || s.isEmpty()) return out;
        for (String p : s.split(";")) {
            if (!p.trim().isEmpty()) out.add(p.trim());
        }
        return out;
    }

    /** Maximum number of host-configured cosmetic mod exemptions accepted or advertised. */
    public static final int MAX_COSMETIC_MODS = 64;
    /** Maximum length of one cosmetic mod ID. */
    public static final int MAX_COSMETIC_MOD_ID_LEN = 128;

    /** Returns true when id is a valid non-core mod ID allowed in cosmeticMods. "multiplayer" can never be exempted. */
    public static boolean isValidCosmeticModId(String id) {
        if (id == null) return false;
        String t = id.trim();
        if (t.isEmpty() || t.length() > MAX_COSMETIC_MOD_ID_LEN) return false;
        if ("multiplayer".equalsIgnoreCase(t)) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '@' || c == ';' || c == ',') return false;
            if ((c >= 0x202a && c <= 0x202e) || (c >= 0x2066 && c <= 0x2069)) return false;
        }
        return true;
    }

    /** Normalizes, deduplicates, sorts and bounds cosmetic mod IDs; always strips "multiplayer" and invalid entries. */
    public static Set<String> normalizeCosmeticMods(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptySet();
        TreeSet<String> sorted = new TreeSet<String>();
        for (String s : raw) {
            if (isValidCosmeticModId(s)) {
                sorted.add(s.trim().toLowerCase(java.util.Locale.ROOT));
                if (sorted.size() >= MAX_COSMETIC_MODS) break;
            }
        }
        if (sorted.isEmpty()) return Collections.emptySet();
        return Collections.unmodifiableSet(new java.util.LinkedHashSet<String>(sorted));
    }

    public static String joinCosmeticMods(Collection<String> ids) {
        Set<String> clean = normalizeCosmeticMods(ids);
        if (clean.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String id : clean) {
            if (sb.length() > 0) sb.append(';');
            sb.append(id);
        }
        return sb.toString();
    }

    public static Set<String> splitCosmeticMods(String s) {
        if (s == null || s.trim().isEmpty()) return Collections.emptySet();
        return normalizeCosmeticMods(splitMods(s));
    }

    public static String modId(String entry) {
        int at = entry.lastIndexOf('@');
        return at < 0 ? entry : entry.substring(0, at);
    }

    public static String modVersion(String entry) {
        int at = entry.lastIndexOf('@');
        return at < 0 ? "" : entry.substring(at + 1);
    }

    /** Result of comparing the two players' enabled mod lists. */
    public static final class ModDiff {
        /** Mods the partner has enabled that we do not. */
        public final List<String> missingHere = new ArrayList<String>();
        /** Mods we have enabled that the partner does not. */
        public final List<String> missingThere = new ArrayList<String>();
        /** Same mod, different version: "Name (ours X, theirs Y)". */
        public final List<String> versionMismatch = new ArrayList<String>();
        /** Differences ignored because the mod is listed as cosmetic. */
        public final List<String> cosmeticOnly = new ArrayList<String>();

        public boolean hasMismatch() {
            return !missingHere.isEmpty() || !missingThere.isEmpty() || !versionMismatch.isEmpty();
        }
    }

    public static ModDiff compareMods(List<String> local, List<String> remote, Set<String> cosmeticIds) {
        ModDiff d = new ModDiff();
        Set<String> exempt = normalizeCosmeticMods(cosmeticIds);
        Map<String, String> l = toMap(local);
        Map<String, String> r = toMap(remote);
        Set<String> ids = new TreeSet<String>();
        ids.addAll(l.keySet());
        ids.addAll(r.keySet());
        for (String id : ids) {
            boolean cosmetic = exempt.contains(id.toLowerCase(java.util.Locale.ROOT));
            String lv = l.get(id);
            String rv = r.get(id);
            String note = null;
            if (lv == null) {
                note = id + "@" + rv;
                if (!cosmetic) d.missingHere.add(note);
            } else if (rv == null) {
                note = id + "@" + lv;
                if (!cosmetic) d.missingThere.add(note);
            } else if (!lv.equals(rv)) {
                note = id + " (" + lv + " / " + rv + ")";
                if (!cosmetic) d.versionMismatch.add(note);
            }
            if (note != null && cosmetic) d.cosmeticOnly.add(note);
        }
        return d;
    }

    /** Status of one mod row in the alphabetical Host vs. Client comparison window. */
    public enum ModRowStatus { MATCH, MISSING, EXTRA, VERSION_MISMATCH }

    /** One row in the alphabetical side-by-side mod comparison table. */
    public static final class ModCompareRow {
        public final String modId;
        public final String hostVersion;
        public final String clientVersion;
        public final ModRowStatus status;
        public final boolean cosmeticExempt;

        public ModCompareRow(String modId, String hostVersion, String clientVersion, ModRowStatus status) {
            this(modId, hostVersion, clientVersion, status, false);
        }

        public ModCompareRow(String modId, String hostVersion, String clientVersion, ModRowStatus status, boolean cosmeticExempt) {
            this.modId = modId == null ? "" : modId;
            this.hostVersion = hostVersion == null ? "" : hostVersion;
            this.clientVersion = clientVersion == null ? "" : clientVersion;
            this.status = status;
            this.cosmeticExempt = cosmeticExempt;
        }
    }

    /**
     * 0.7.6: Builds a complete, alphabetically sorted side-by-side comparison of Host mods vs. Client mods.
     * Every mod on either side appears once, marked as MATCH, MISSING, EXTRA, or VERSION_MISMATCH.
     */
    public static List<ModCompareRow> buildAlphabeticalModComparison(List<String> hostMods, List<String> clientMods) {
        return buildAlphabeticalModComparison(hostMods, clientMods, null);
    }

    /**
     * Builds a complete, alphabetically sorted side-by-side comparison of Host mods vs. Client mods,
     * tagging rows whose mod ID is exempted by the Host's cosmeticMods list.
     */
    public static List<ModCompareRow> buildAlphabeticalModComparison(List<String> hostMods, List<String> clientMods,
                                                                     Collection<String> hostCosmeticMods) {
        Set<String> exempt = normalizeCosmeticMods(hostCosmeticMods);
        Map<String, String> h = toMap(hostMods);
        Map<String, String> c = toMap(clientMods);
        List<String> ids = new ArrayList<String>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (String id : h.keySet()) if (seen.add(id)) ids.add(id);
        for (String id : c.keySet()) if (seen.add(id)) ids.add(id);
        Collections.sort(ids, new java.util.Comparator<String>() {
            @Override public int compare(String a, String b) {
                int cmp = a.compareToIgnoreCase(b);
                return cmp != 0 ? cmp : a.compareTo(b);
            }
        });
        List<ModCompareRow> out = new ArrayList<ModCompareRow>(ids.size());
        for (String id : ids) {
            String hv = h.get(id);
            String cv = c.get(id);
            ModRowStatus st;
            if (hv == null) st = ModRowStatus.EXTRA;
            else if (cv == null) st = ModRowStatus.MISSING;
            else if (!hv.equals(cv)) st = ModRowStatus.VERSION_MISMATCH;
            else st = ModRowStatus.MATCH;
            boolean isExempt = exempt.contains(id.toLowerCase(java.util.Locale.ROOT));
            out.add(new ModCompareRow(id, hv == null ? "" : hv, cv == null ? "" : cv, st, isExempt));
        }
        return out;
    }

    /**
     * 0.7.6: Strict exact parity check (no cosmetic-mod bypass).
     * Returns true ONLY when Starsector version, Multiplayer version, and every enabled mod id@version match 100%.
     */
    public static boolean isStrictModListMatch(String hostGameVer, String hostModVer, List<String> hostMods,
                                               String clientGameVer, String clientModVer, List<String> clientMods) {
        return isStrictModListMatch(hostGameVer, hostModVer, hostMods, clientGameVer, clientModVer, clientMods, null);
    }

    /**
     * Strict parity check with optional Host-configured cosmeticMods exemptions.
     * Starsector version, Multiplayer version, and "multiplayer" itself are always strictly checked.
     */
    public static boolean isStrictModListMatch(String hostGameVer, String hostModVer, List<String> hostMods,
                                               String clientGameVer, String clientModVer, List<String> clientMods,
                                               Collection<String> hostCosmeticMods) {
        String hg = hostGameVer == null ? "" : hostGameVer.trim();
        String cg = clientGameVer == null ? "" : clientGameVer.trim();
        if (!hg.equals(cg)) return false;
        String hm = hostModVer == null ? "" : hostModVer.trim();
        String cm = clientModVer == null ? "" : clientModVer.trim();
        if (!hm.equals(cm)) return false;
        for (ModCompareRow r : buildAlphabeticalModComparison(hostMods, clientMods, hostCosmeticMods)) {
            if (r.status != ModRowStatus.MATCH && !r.cosmeticExempt) return false;
        }
        return true;
    }

    /** Returns compact descriptions of mod differences allowed by the Host's cosmeticMods list. */
    public static List<String> exemptedModDifferences(List<String> hostMods, List<String> clientMods,
                                                      Collection<String> hostCosmeticMods) {
        List<String> out = new ArrayList<String>();
        for (ModCompareRow r : buildAlphabeticalModComparison(hostMods, clientMods, hostCosmeticMods)) {
            if (!r.cosmeticExempt || r.status == ModRowStatus.MATCH) continue;
            if (r.status == ModRowStatus.EXTRA) out.add(r.modId + " (guest extra)");
            else if (r.status == ModRowStatus.MISSING) out.add(r.modId + " (guest missing)");
            else if (r.status == ModRowStatus.VERSION_MISMATCH) {
                out.add(r.modId + " (host=" + r.hostVersion + " guest=" + r.clientVersion + ")");
            }
        }
        return out;
    }

    private static Map<String, String> toMap(List<String> mods) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        if (mods == null) return m;
        for (String e : mods) {
            if (e == null || e.trim().isEmpty()) continue;
            String id = modId(e).trim();
            String ver = modVersion(e).trim();
            if (!id.isEmpty()) m.put(id, ver);
        }
        return m;
    }

    public static List<String> unmodifiable(List<String> l) {
        return Collections.unmodifiableList(l);
    }

    // ------------------------------------------------------------------ ship lists (pure, testable)

    /** Joins hull ids into the "hulls" field. Null/blank ids and ids containing a comma are dropped. */
    public static String encodeHulls(List<String> hulls) {
        StringBuilder sb = new StringBuilder();
        if (hulls == null) return "";
        int n = 0;
        for (String h : hulls) {
            if (h == null) continue;
            h = h.trim();
            if (h.isEmpty() || h.indexOf(',') >= 0) continue;
            if (n >= MAX_ROSTER_SHIPS) break;
            if (n > 0) sb.append(',');
            sb.append(h);
            n++;
        }
        return sb.toString();
    }

    /** Splits a "hulls" field. Null, empty or blank entries give an empty list; capped at MAX_ROSTER_SHIPS. */
    public static List<String> decodeHulls(String csv) {
        List<String> out = new ArrayList<String>();
        if (csv == null) return out;
        for (String part : csv.split(",")) {
            String h = part.trim();
            if (h.isEmpty()) continue;
            out.add(h);
            if (out.size() >= MAX_ROSTER_SHIPS) break;
        }
        return out;
    }

    /**
     * Picks the hull ids to show for a partner: keeps the partner's order, drops hulls this game
     * does not know (for example from a mod only the partner has). If nothing is left, shows one
     * placeholder Hound so the partner's fleet is still visible.
     */
    public static List<String> chooseDisplayHulls(List<String> requested, Set<String> knownHulls) {
        List<String> out = new ArrayList<String>();
        if (requested != null) {
            for (String h : requested) {
                if (h != null && (knownHulls == null || knownHulls.contains(h))) out.add(h);
                if (out.size() >= MAX_ROSTER_SHIPS) break;
            }
        }
        if (out.isEmpty()) out.add(PLACEHOLDER_HULL);
        return out;
    }

    // ------------------------------------------------------------------ N-player roster & authority (0.7.1)

    /** Summary of one connected player in a Host-broadcast ROSTER message. */
    public static final class PeerSummary {
        public String id = "";
        public String name = "Player";
        public String status = "";
        public int pingMs = -1;
        public long credits = -1L;
        public int ships = -1;
        public int colonies = -1;
        public String loc = "";
        public float x = 0f;
        public float y = 0f;
        public float fuelRatio = -1f;
        public float supplyRatio = -1f;
        public boolean distress = false;
        public String riderOf = "";
        public String riderShipId = "";
        /** Milestone H: supplies carried (-1 = unknown) and days of supplies left (-1 = unknown). */
        public float supplies = -1f;
        public float supplyDays = -1f;
        /** 1.1.0: True when this peer is in Live Read-Only Spectator Mode. */
        public boolean spectator = false;
    }

    private static String escRoster(String s) {
        return WireCodec.escapeBackslash(s, ",;");
    }

    private static List<String> splitEsc(String s, char sep) {
        return WireCodec.splitBackslashUnescape(s, sep);
    }

    public static String encodePeerRoster(List<PeerSummary> peers) {
        if (peers == null || peers.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (PeerSummary p : peers) {
            if (p == null || p.id == null || p.id.isEmpty()) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(escRoster(p.id)).append(',')
              .append(escRoster(p.name)).append(',')
              .append(escRoster(p.status)).append(',')
              .append(p.pingMs).append(',')
              .append(p.credits).append(',')
              .append(p.ships).append(',')
              .append(p.colonies).append(',')
              .append(escRoster(p.loc)).append(',')
              .append(Math.round(p.x)).append(',')
              .append(Math.round(p.y)).append(',')
              .append(p.fuelRatio < 0f || !Float.isFinite(p.fuelRatio) ? "-1" : ratio(p.fuelRatio)).append(',')
              .append(p.supplyRatio < 0f || !Float.isFinite(p.supplyRatio) ? "-1" : ratio(p.supplyRatio)).append(',')
              .append(p.distress ? 1 : 0).append(',')
              .append(escRoster(p.riderOf)).append(',')
              .append(escRoster(p.riderShipId)).append(',')
              .append(p.supplies < 0f || !Float.isFinite(p.supplies) ? -1 : Math.round(p.supplies)).append(',')
              .append(p.supplyDays < 0f || !Float.isFinite(p.supplyDays) ? -1 : Math.round(p.supplyDays * 10f)).append(',')
              .append(p.spectator ? 1 : 0);
        }
        return sb.toString();
    }

    /**
     * 0.0-1.0 unit ratio at full finite float precision ("0" for NaN/Infinity, otherwise Float.toString,
     * which always carries a decimal point for whole values such as "1.0"). Used for roster fuel/supply ratios.
     */
    static String ratio(float f) {
        return WireCodec.decimalRatio(f);
    }

    /**
     * Roster fuel/supply ratio. Current rows carry the 0..1 ratio as a decimal ("0.123456", "1.0");
     * rows from earlier builds carried whole-number percent ("12"). "-1" (or any negative) = unknown.
     */
    static float parseRosterRatio(String raw, float def) {
        if (raw == null) return def;
        String t = raw.trim();
        try {
            if (t.indexOf('.') < 0 && t.indexOf('e') < 0 && t.indexOf('E') < 0) {
                int pct = Integer.parseInt(t);
                return pct < 0 ? -1f : Math.min(1f, pct / 100f);
            }
            float v = WireCodec.parseFiniteFloat(t);
            return v < 0f ? -1f : Math.min(1f, v);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public static List<PeerSummary> decodePeerRoster(String raw) {
        List<PeerSummary> out = new ArrayList<PeerSummary>();
        if (raw == null || raw.isEmpty()) return out;
        for (String item : WireCodec.splitBackslashRaw(raw, ';')) {
            if (item.isEmpty()) continue;
            List<String> f = splitEsc(item, ',');
            if (f.size() < 4) continue;
            PeerSummary p = new PeerSummary();
            p.id = f.get(0);
            p.name = f.get(1).isEmpty() ? "Player" : f.get(1);
            p.status = f.get(2);
            try { p.pingMs = Integer.parseInt(f.get(3)); } catch (NumberFormatException ignored) { p.pingMs = -1; }
            if (f.size() > 4) try { p.credits = Long.parseLong(f.get(4)); } catch (NumberFormatException ignored) {}
            if (f.size() > 5) try { p.ships = Integer.parseInt(f.get(5)); } catch (NumberFormatException ignored) {}
            if (f.size() > 6) try { p.colonies = Integer.parseInt(f.get(6)); } catch (NumberFormatException ignored) {}
            if (f.size() > 7) p.loc = f.get(7);
            if (f.size() > 8) p.x = WireCodec.parseFloat(f.get(8), p.x);
            if (f.size() > 9) p.y = WireCodec.parseFloat(f.get(9), p.y);
            if (f.size() > 10) p.fuelRatio = parseRosterRatio(f.get(10), p.fuelRatio);
            if (f.size() > 11) p.supplyRatio = parseRosterRatio(f.get(11), p.supplyRatio);
            if (f.size() > 12) p.distress = "1".equals(f.get(12)) || "true".equalsIgnoreCase(f.get(12));
            if (f.size() > 13) p.riderOf = f.get(13);
            if (f.size() > 14) p.riderShipId = f.get(14);
            if (f.size() > 15) try { int sn = Integer.parseInt(f.get(15)); p.supplies = sn < 0 ? -1f : sn; } catch (NumberFormatException ignored) {}
            if (f.size() > 16) try { int sd = Integer.parseInt(f.get(16)); p.supplyDays = sd < 0 ? -1f : sd / 10f; } catch (NumberFormatException ignored) {}
            if (f.size() > 17) p.spectator = "1".equals(f.get(17)) || "true".equalsIgnoreCase(f.get(17));
            if (p.spectator) { p.riderOf = ""; p.riderShipId = ""; }
            out.add(p);
        }
        return out;
    }

    public static MultiplayerMessage rosterMessage(String recipientPeerId, String worldAuthPeerId, String worldAuthName, List<PeerSummary> peers) {
        MultiplayerMessage m = new MultiplayerMessage(ROSTER);
        if (recipientPeerId != null && !recipientPeerId.isEmpty()) m.put("you", recipientPeerId);
        m.put("auth", worldAuthPeerId == null || worldAuthPeerId.isEmpty() ? "host" : worldAuthPeerId);
        if (worldAuthName != null && !worldAuthName.isEmpty()) m.put("authName", worldAuthName);
        m.put("peers", encodePeerRoster(peers));
        return m;
    }

    public static MultiplayerMessage worldAuthMessage(String authPeerId, String authName, String reason) {
        return new MultiplayerMessage(WORLD_AUTH)
                .put("auth", authPeerId == null || authPeerId.isEmpty() ? "host" : authPeerId)
                .put("name", authName == null ? "" : authName)
                .put("reason", reason == null ? "" : reason);
    }

    // ------------------------------------------------------------------ 0.7.2: clock & orbit sync

    /** Builds a CLOCK_SYNC message carrying the authority's exact campaign date/time. */
    public static MultiplayerMessage clockSyncMessage(long timestampMs, int cycle, int month, int day) {
        return new MultiplayerMessage(CLOCK_SYNC)
                .put("ts", timestampMs)
                .put("cy", cycle)
                .put("mo", month)
                .put("da", day);
    }

    /** Builds an ORBIT_SYNC message for a star system: entries = "entityId|angle;...". */
    public static MultiplayerMessage orbitSyncMessage(String locId, String entries) {
        return new MultiplayerMessage(ORBIT_SYNC)
                .put("loc", locId == null ? "" : locId)
                .put("o", entries == null ? "" : entries);
    }

    /** Encodes entityId -> orbital angle (degrees) map into a compact string. */
    public static String encodeOrbitAngles(Map<String, Float> angles) {
        if (angles == null || angles.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Float> e : angles.entrySet()) {
            String k = e.getKey();
            Float v = e.getValue();
            if (k == null || k.isEmpty() || v == null || Float.isNaN(v) || Float.isInfinite(v)) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(k.replace(';', '_').replace('|', '_')).append('|')
              .append(WireCodec.fixed(v.floatValue(), 2));
        }
        return sb.toString();
    }

    /** Decodes an encoded orbit-angles string into an ordered entityId -> angle map. */
    public static Map<String, Float> decodeOrbitAngles(String raw) {
        Map<String, Float> out = new LinkedHashMap<String, Float>();
        if (raw == null || raw.isEmpty()) return out;
        String[] parts = raw.split(";");
        for (String p : parts) {
            int bar = p.indexOf('|');
            if (bar <= 0 || bar + 1 >= p.length()) continue;
            String id = p.substring(0, bar);
            try {
                float ang = WireCodec.parseFiniteFloat(p.substring(bar + 1));
                if (!Float.isNaN(ang) && !Float.isInfinite(ang)) out.put(id, ang);
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    /** Shortest signed angular difference (degrees) in [-180, 180]. */
    public static float angleDiffDegrees(float a, float b) {
        float d = (b - a) % 360f;
        if (d > 180f) d -= 360f;
        if (d < -180f) d += 360f;
        return d;
    }

    /** 0.7.3: Builds a REGION_TABLE message carrying the global clock leader and all active region authorities. */
    public static MultiplayerMessage regionTableMessage(RegionAuthorityModel.Snapshot snap) {
        return new MultiplayerMessage(REGION_TABLE)
                .put("clk", RegionAuthorityModel.HOST_PEER_ID)
                .put("wa", snap == null ? RegionAuthorityModel.HOST_PEER_ID : snap.worldAuthorityPeerId)
                .put("r", RegionAuthorityModel.encodeRegions(snap));
    }
}
