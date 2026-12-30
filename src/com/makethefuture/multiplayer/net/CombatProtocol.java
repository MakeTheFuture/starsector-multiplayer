package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.List;

/**
 * 0.6.0: messages for live battles fought together in real time.
 *
 * Two kinds of live battle:
 *  - Co-op battle: one player is fighting a computer fleet, and the partner joins as a human ally.
 *  - Player battle (PvP): the two players fight each other, each on their own side.
 *
 * Messages (all fields are plain text, escaped like the other Multiplayer messages):
 *   CB_INVITE      id, kind (coop|pvp), loc, enemy (name of the computer fleet, co-op only)
 *   CB_JOIN        id                      partner asks to join the co-op battle
 *   CB_JOIN_OK     id                      the fighter accepts the partner
 *   CB_JOIN_NO     id, why
 *   CB_DECLINE     id                      partner declines a PvP challenge
 *   CB_ROSTER      id, side, ships         fitted ships of the sender (design, hull, name, CR)
 *   CB_ENEMY       id, side, ships         computer fleets on each side (sent by the battle authority)
 *   CB_SHIPS       id, t, s                ship states this frame
 *   CB_DEPLOY      id, side, key           a reinforcement was deployed
 *   CB_END         id, winner, xp, detail  battle over
 *   CB_LEAVE       id, why                 left the battle or connection problem
 *
 * Nothing here uses game classes, so it can be tested outside the game.
 */
public final class CombatProtocol {
    public static final String CB_INVITE = "CB_INVITE";
    public static final String CB_JOIN = "CB_JOIN";
    public static final String CB_JOIN_OK = "CB_JOIN_OK";
    public static final String CB_JOIN_NO = "CB_JOIN_NO";
    public static final String CB_DECLINE = "CB_DECLINE";
    public static final String CB_ROSTER = "CB_ROSTER";
    public static final String CB_ENEMY = "CB_ENEMY";
    public static final String CB_SHIPS = "CB_SHIPS";
    public static final String CB_DEPLOY = "CB_DEPLOY";
    public static final String CB_END = "CB_END";
    public static final String CB_LEAVE = "CB_LEAVE";
    public static final String CB_CONCEDE = "CB_CONCEDE";
    public static final String CB_PARTICIPANTS = "CB_PARTICIPANTS";
    public static final String CB_AUTH_HANDOFF = "CB_AUTH_HANDOFF";
    public static final String CB_DP_BUDGET = "CB_DP_BUDGET";
    /** 0.10.0: authoritative map dimensions & Battle Objectives manifest + owner updates. */
    public static final String CB_MAP = "CB_MAP";
    /** Co-op only: authority's vanilla full-retreat state, and confirmed Claim Victory requests. */
    public static final String CB_CLAIM_STATE = "CB_CLAIM_STATE";
    public static final String CB_CLAIM_REQ = "CB_CLAIM_REQ";
    public static final String CB_CLAIM_NO = "CB_CLAIM_NO";
    /** Co-op participant asks the battle authority for a player-side fleet-wide full retreat. */
    public static final String CB_RETREAT_REQ = "CB_RETREAT_REQ";
    public static final String CB_RETREAT_NO = "CB_RETREAT_NO";

    public static final String KIND_COOP = "coop";
    public static final String KIND_PVP = "pvp";
    public static final String KIND_PVP_SIM = "pvp_sim";

    public static boolean isPvpKind(String kind) {
        return KIND_PVP.equals(kind) || KIND_PVP_SIM.equals(kind);
    }

    public static boolean isSimulatedPvpKind(String kind) {
        return KIND_PVP_SIM.equals(kind);
    }

    /** Ship state flags. */
    public static final int F_ALIVE = 1;
    public static final int F_DISABLED = 2;
    public static final int F_DESTROYED = 4;
    public static final int F_RETREATED = 8;
    public static final int F_SHIELD = 16;
    public static final int F_VENTING = 32;
    public static final int F_SYSTEM = 64;
    public static final int F_PLAYER = 128;
    public static final int F_FIGHTER = 256;
    /** 0.8.0: ship flux is currently overloaded. */
    public static final int F_OVERLOADED = 512;
    /** 0.9.1: ship phase cloak is currently active. */
    public static final int F_PHASE = 1024;
    /** 1.1.0 (M5.1): whole-ship engine flameout (ShipEngineControllerAPI.isFlamedOut()). */
    public static final int F_FLAMED_OUT = 2048;

    /** Legacy constant kept for compatibility; CB_SHIPS now chunks by byte budget instead of dropping ships at 120. */
    public static final int MAX_SHIPS_PER_MESSAGE = 120;
    /** Target max chars per CB_SHIPS payload chunk — well below MultiplayerProtocol.MAX_LINE_CHARS (64 KiB). */
    public static final int MAX_CB_SHIPS_CHUNK_CHARS = 32 * 1024;

    private CombatProtocol() {}

    public static boolean isCombatMessage(String type) {
        return type != null && type.startsWith("CB_");
    }

    public static boolean isClaimMessage(String type) {
        return CB_CLAIM_STATE.equals(type) || CB_CLAIM_REQ.equals(type) || CB_CLAIM_NO.equals(type)
                || CB_RETREAT_REQ.equals(type) || CB_RETREAT_NO.equals(type);
    }

    public static MultiplayerMessage msg(String type, String id) {
        return new MultiplayerMessage(type).put("id", id == null ? "" : id);
    }

    public static MultiplayerMessage invite(String id, String kind, String loc, String enemy) {
        return msg(CB_INVITE, id).put("kind", kind).put("loc", loc == null ? "" : loc).put("enemy", enemy == null ? "" : enemy);
    }

    /** One ship in a roster: key, hull, variant or design, ship name, CR, starting hull, officer & weapon groups. */
    public static final class RosterShip {
        public String key = "";
        public String hull = "";
        public String variant = "";
        public String name = "";
        public float cr = 0.7f;
        public boolean flagship = false;
        /** Starting hull fraction (0..1) on spawn. */
        public float hullFraction = 1f;
        /** Officer metadata (empty when no non-default officer is assigned). */
        public String officerName = "";
        public String officerPortrait = "";
        public int officerLevel = 0;
        public String officerPersonality = "";
        public String officerAiCore = "";
        /** Officer skills encoded as skillId=level~skillId=level. */
        public String officerSkills = "";
        /** Weapon groups encoded as TYPE:autofire(1|0):slot1+slot2~... */
        public String weaponGroups = "";
    }

    public static String encodeRoster(List<RosterShip> ships) {
        StringBuilder sb = new StringBuilder();
        if (ships == null) return "";
        for (RosterShip s : ships) {
            if (s == null) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(esc(s.key)).append(',').append(esc(s.hull)).append(',').append(esc(s.variant)).append(',')
              .append(esc(s.name)).append(',').append(WireCodec.ratio(s.cr)).append(',').append(s.flagship ? '1' : '0')
              .append(',').append(WireCodec.ratio(s.hullFraction))
              .append(',').append(esc(s.officerName))
              .append(',').append(esc(s.officerPortrait))
              .append(',').append(Math.max(0, s.officerLevel))
              .append(',').append(esc(s.officerPersonality))
              .append(',').append(esc(s.officerAiCore))
              .append(',').append(esc(s.officerSkills))
              .append(',').append(esc(s.weaponGroups));
        }
        return sb.toString();
    }

    public static List<RosterShip> decodeRoster(String text) {
        List<RosterShip> out = new ArrayList<RosterShip>();
        if (text == null || text.isEmpty()) return out;
        for (String rec : split(text, ';')) {
            List<String> p = split(rec, ',');
            if (p.size() < 6) continue;
            RosterShip s = new RosterShip();
            s.key = un(p.get(0));
            s.hull = un(p.get(1));
            s.variant = un(p.get(2));
            s.name = un(p.get(3));
            s.cr = flt(p.get(4), 0.7f);
            s.flagship = "1".equals(p.get(5));
            if (p.size() >= 7) s.hullFraction = flt(p.get(6), 1f);
            if (p.size() >= 8) s.officerName = un(p.get(7));
            if (p.size() >= 9) s.officerPortrait = un(p.get(8));
            if (p.size() >= 10) {
                try { s.officerLevel = Math.max(0, Integer.parseInt(p.get(9).trim())); } catch (NumberFormatException ignored) {}
            }
            if (p.size() >= 11) s.officerPersonality = un(p.get(10));
            if (p.size() >= 12) s.officerAiCore = un(p.get(11));
            if (p.size() >= 13) s.officerSkills = un(p.get(12));
            if (p.size() >= 14) s.weaponGroups = un(p.get(13));
            out.add(s);
        }
        return out;
    }

    /** State of one ship in battle. */
    public static final class ShipState {
        public String key = "";
        /** Side this ship fights on in the authority's battle: 0 or 1. */
        public int side = 0;
        public float x, y, facing, vx, vy, angVel;
        public float hull = 1f;
        public float armor = 1f;
        public float hardFlux = 0f;
        public float softFlux = 0f;
        public int flags = F_ALIVE;
        /** Bit mask of weapon groups that are firing (up to 7 groups). */
        public int firing = 0;
        public float aimX, aimY;
        /** 0.8.0: shield facing angle in degrees. */
        public float shieldFacing = 0f;
        /** 0.8.0: bit mask of active weapon groups firing (groups 0..6). */
        public int firingGroups = 0;
        /** Current combat readiness (0..1); negative means unset / keep spawn CR. */
        public float cr = -1f;
        /** Limited-ammo / missile weapon counts encoded as weaponIndex:ammo~... */
        public String ammo = "";
        /** Variant or hull ID for dynamically spawned F_FIGHTER wings/drones (empty for normal ships). */
        public String hullOrWing = "";
        /** Multi-module child states encoded as slotOrIdx:hull:armor:flags~... */
        public String modules = "";
        /** 0.10.0: time deployed / peak operating time tracker (-1 when unset). */
        public float peakTime = -1f;
        /** 0.10.1: turret weapon angles encoded as weaponIndex:deg~... (world-space degrees). */
        public String weaponAngles = "";
        /** 1.1.0: exact directional armor grid (lossless run-length float bits), main ship. */
        public String armorGrid = "";
        /** 1.1.0: arbitrary-length hex bitset of firing weapons (no 30-weapon cap). */
        public String firingBits = "";
        /** 1.1.0: hex bitset of EMP/permanently disabled weapons. */
        public String disabledWeapons = "";
        /** 1.1.0: hex bitset of disabled (flamed-out) engines. */
        public String disabledEngines = "";
        /** 1.1.0: ship system charges (-1 = no system / unset). */
        public int systemAmmo = -1;
        public float systemCooldown = -1f;
        public float systemReload = -1f;
        /** 1.1.0: canonical combat key of s.getShipTarget() (empty when untargeted). */
        public String targetKey = "";
        /** 1.1.0 (M5.1): hex bitset of permanently disabled weapons (disable(true)). */
        public String permDisabledWeapons = "";
        /** 1.1.0 (M5.1): hex bitset of permanently disabled engines (disable(true)). */
        public String permDisabledEngines = "";
        /** 1.1.0 (M5.1): remaining overload duration in seconds (-1 when not overloaded / unset). */
        public float overloadRemaining = -1f;

        public boolean has(int f) { return (flags & f) != 0; }
        public void set(int f, boolean on) { if (on) flags |= f; else flags &= ~f; }

        public ShipState copy() {
            ShipState s = new ShipState();
            s.key = key; s.side = side; s.x = x; s.y = y; s.facing = facing; s.vx = vx; s.vy = vy; s.angVel = angVel;
            s.hull = hull; s.armor = armor; s.hardFlux = hardFlux; s.softFlux = softFlux; s.flags = flags;
            s.firing = firing; s.aimX = aimX; s.aimY = aimY;
            s.shieldFacing = shieldFacing; s.firingGroups = firingGroups;
            s.cr = cr; s.ammo = ammo; s.hullOrWing = hullOrWing; s.modules = modules;
            s.peakTime = peakTime;
            s.weaponAngles = weaponAngles;
            s.armorGrid = armorGrid; s.firingBits = firingBits;
            s.disabledWeapons = disabledWeapons; s.disabledEngines = disabledEngines;
            s.systemAmmo = systemAmmo; s.systemCooldown = systemCooldown; s.systemReload = systemReload;
            s.targetKey = targetKey;
            s.permDisabledWeapons = permDisabledWeapons;
            s.permDisabledEngines = permDisabledEngines;
            s.overloadRemaining = overloadRemaining;
            return s;
        }
    }

    private static void appendOneShip(StringBuilder sb, ShipState s) {
        sb.append(esc(s.key)).append(',').append(s.side)
          .append(',').append(WireCodec.coord(s.x)).append(',').append(WireCodec.coord(s.y)).append(',').append(WireCodec.coord(s.facing))
          .append(',').append(WireCodec.coord(s.vx)).append(',').append(WireCodec.coord(s.vy)).append(',').append(WireCodec.coord(s.angVel))
          .append(',').append(WireCodec.ratio(s.hull)).append(',').append(WireCodec.ratio(s.armor))
          .append(',').append(WireCodec.ratio(s.hardFlux)).append(',').append(WireCodec.ratio(s.softFlux))
          .append(',').append(s.flags).append(',').append(s.firing)
          .append(',').append(WireCodec.coord(s.aimX)).append(',').append(WireCodec.coord(s.aimY))
          .append(',').append(WireCodec.coord(s.shieldFacing)).append(',').append(s.firingGroups)
          .append(',').append(WireCodec.ratio(s.cr))
          .append(',').append(esc(s.ammo))
          .append(',').append(esc(s.hullOrWing))
          .append(',').append(esc(s.modules))
          .append(',').append(WireCodec.coord(s.peakTime))
          .append(',').append(esc(s.weaponAngles))
          .append(',').append(esc(s.armorGrid))
          .append(',').append(esc(s.firingBits))
          .append(',').append(esc(s.disabledWeapons))
          .append(',').append(esc(s.disabledEngines))
          .append(',').append(s.systemAmmo)
          .append(',').append(WireCodec.coord(s.systemCooldown))
          .append(',').append(WireCodec.ratio(s.systemReload))
          .append(',').append(esc(s.targetKey))
          .append(',').append(esc(s.permDisabledWeapons))
          .append(',').append(esc(s.permDisabledEngines))
          .append(',').append(WireCodec.coord(s.overloadRemaining));
    }

    public static String encodeShips(List<ShipState> list) {
        StringBuilder sb = new StringBuilder();
        if (list == null) return "";
        int n = 0;
        for (ShipState s : list) {
            if (s == null || s.key == null || s.key.isEmpty()) continue;
            if (n > 0) sb.append(';');
            n++;
            appendOneShip(sb, s);
        }
        return sb.toString();
    }

    /**
     * Splits a battle's ship list into one or more payload chunks whose length stays within
     * {@code maxChunkChars} (never silently truncating at 120 ships and never blowing past the
     * 64 KiB transport line limit). Always returns at least one chunk (empty string for empty input).
     */
    public static List<String> encodeShipsChunked(List<ShipState> list, int maxChunkChars) {
        int cap = Math.max(1024, maxChunkChars);
        List<String> chunks = new ArrayList<String>();
        if (list == null || list.isEmpty()) {
            chunks.add("");
            return chunks;
        }
        StringBuilder cur = new StringBuilder();
        StringBuilder rec = new StringBuilder();
        for (ShipState s : list) {
            if (s == null || s.key == null || s.key.isEmpty()) continue;
            rec.setLength(0);
            appendOneShip(rec, s);
            if (cur.length() > 0 && cur.length() + 1 + rec.length() > cap) {
                chunks.add(cur.toString());
                cur.setLength(0);
            }
            if (cur.length() > 0) cur.append(';');
            cur.append(rec);
        }
        if (cur.length() > 0 || chunks.isEmpty()) {
            chunks.add(cur.toString());
        }
        return chunks;
    }

    /** Builds one or more CB_SHIPS messages chunked safely below MultiplayerProtocol.MAX_LINE_CHARS. */
    public static List<MultiplayerMessage> shipsMessages(String battleId, String fromPeerId, long epoch,
                                                         int dpUsed, boolean fastForward, long timestampMs,
                                                         List<ShipState> ships) {
        List<String> chunks = encodeShipsChunked(ships, MAX_CB_SHIPS_CHUNK_CHARS);
        List<MultiplayerMessage> out = new ArrayList<MultiplayerMessage>(chunks.size());
        int total = chunks.size();
        for (int i = 0; i < total; i++) {
            MultiplayerMessage m = msg(CB_SHIPS, battleId)
                    .put("from", fromPeerId == null ? "" : fromPeerId)
                    .put("ep", epoch)
                    .put("dpUsed", dpUsed)
                    .put("ff", fastForward)
                    .put("t", timestampMs)
                    .put("s", chunks.get(i));
            if (total > 1) {
                m.put("ci", i).put("cn", total);
            }
            out.add(m);
        }
        return out;
    }

    public static List<ShipState> decodeShips(String text) {
        List<ShipState> out = new ArrayList<ShipState>();
        if (text == null || text.isEmpty()) return out;
        for (String rec : split(text, ';')) {
            List<String> p = split(rec, ',');
            if (p.size() < 16) continue;
            ShipState s = new ShipState();
            s.key = un(p.get(0));
            if (s.key.isEmpty()) continue;
            try {
                s.side = Integer.parseInt(p.get(1).trim());
                s.flags = Integer.parseInt(p.get(12).trim());
                s.firing = Integer.parseInt(p.get(13).trim());
            } catch (NumberFormatException e) {
                continue;
            }
            s.x = flt(p.get(2), 0f); s.y = flt(p.get(3), 0f); s.facing = flt(p.get(4), 0f);
            s.vx = flt(p.get(5), 0f); s.vy = flt(p.get(6), 0f); s.angVel = flt(p.get(7), 0f);
            s.hull = flt(p.get(8), 1f); s.armor = flt(p.get(9), 1f);
            s.hardFlux = flt(p.get(10), 0f); s.softFlux = flt(p.get(11), 0f);
            s.aimX = flt(p.get(14), 0f); s.aimY = flt(p.get(15), 0f);
            s.shieldFacing = p.size() >= 17 ? flt(p.get(16), s.facing) : s.facing;
            if (p.size() >= 18) {
                try { s.firingGroups = Integer.parseInt(p.get(17).trim()); } catch (NumberFormatException ignored) {}
            }
            s.cr = p.size() >= 19 ? flt(p.get(18), -1f) : -1f;
            if (p.size() >= 20) s.ammo = un(p.get(19));
            if (p.size() >= 21) s.hullOrWing = un(p.get(20));
            if (p.size() >= 22) s.modules = un(p.get(21));
            if (p.size() >= 23) s.peakTime = flt(p.get(22), -1f);
            if (p.size() >= 24) s.weaponAngles = un(p.get(23));
            if (p.size() >= 25) s.armorGrid = un(p.get(24));
            if (p.size() >= 26) s.firingBits = un(p.get(25));
            if (p.size() >= 27) s.disabledWeapons = un(p.get(26));
            if (p.size() >= 28) s.disabledEngines = un(p.get(27));
            if (p.size() >= 29) {
                try { s.systemAmmo = Integer.parseInt(p.get(28).trim()); } catch (NumberFormatException ignored) {}
            }
            if (p.size() >= 30) s.systemCooldown = flt(p.get(29), -1f);
            if (p.size() >= 31) s.systemReload = flt(p.get(30), -1f);
            if (p.size() >= 32) s.targetKey = un(p.get(31));
            if (p.size() >= 33) s.permDisabledWeapons = un(p.get(32));
            if (p.size() >= 34) s.permDisabledEngines = un(p.get(33));
            if (p.size() >= 35) s.overloadRemaining = flt(p.get(34), -1f);
            out.add(s);
        }
        return out;
    }

    /** Pure: side a ship is shown on for the other player. In PvP the sides are swapped. */
    public static int localSide(int remoteSide, boolean pvp) {
        if (!pvp) return remoteSide;
        return remoteSide == 0 ? 1 : 0;
    }

    /** Pure: hull damage to apply so the local hull matches the synced fraction (never heals below 0). */
    public static float hullToSet(float maxHitpoints, float syncedHullFraction) {
        float f = syncedHullFraction;
        if (Float.isNaN(f)) f = 1f;
        if (f < 0f) f = 0f;
        if (f > 1f) f = 1f;
        return Math.max(1f, maxHitpoints * f);
    }


    // ------------------------------------------------------------------ 0.7.4: N-player (3-8) tactical battle helpers

    /** A participating player in an N-player tactical battle (2-8 players). */
    public static final class Participant {
        public String peerId = "";
        public String name = "";
        public int side = 0;          // 0 = Team A / Co-op Allies, 1 = Team B / Opponents
        public int slot = 0;          // 0-based formation lane index within side
        public boolean active = true;
        public boolean conceded = false;
        public boolean disconnected = false;
        public int dpBudget = 0;
        public int dpUsed = 0;
        public int dpDemand = 0;

        public Participant() {}

        public Participant(String peerId, String name, int side, int slot, int dpDemand) {
            this.peerId = peerId == null ? "" : peerId;
            this.name = name == null ? "" : name;
            this.side = side == 1 ? 1 : 0;
            this.slot = Math.max(0, slot);
            this.dpDemand = Math.max(0, dpDemand);
        }

        public boolean isFighting() {
            return active && !conceded && !disconnected;
        }
    }

    /** Collision-free spawn coordinates and facing for one ship in a player's formation lane. */
    public static final class SpawnPos {
        public final float x;
        public final float y;
        public final float facing;

        public SpawnPos(float x, float y, float facing) {
            this.x = x;
            this.y = y;
            this.facing = facing;
        }
    }

    public static MultiplayerMessage participantsMessage(String battleId, String authorityPeerId, long epoch, List<Participant> list) {
        MultiplayerMessage m = msg(CB_PARTICIPANTS, battleId);
        m.put("auth", authorityPeerId == null ? "" : authorityPeerId);
        m.put("ep", epoch);
        m.put("p", encodeParticipants(list));
        return m;
    }

    public static MultiplayerMessage authHandoffMessage(String battleId, String newAuthorityPeerId, long epoch, String why) {
        MultiplayerMessage m = msg(CB_AUTH_HANDOFF, battleId);
        m.put("auth", newAuthorityPeerId == null ? "" : newAuthorityPeerId);
        m.put("ep", epoch);
        m.put("why", why == null ? "" : why);
        return m;
    }

    public static MultiplayerMessage dpBudgetMessage(String battleId, int side, int totalDp, java.util.Map<String, Integer> alloc) {
        MultiplayerMessage m = msg(CB_DP_BUDGET, battleId);
        m.put("side", side);
        m.put("total", totalDp);
        StringBuilder sb = new StringBuilder();
        if (alloc != null) {
            for (java.util.Map.Entry<String, Integer> e : alloc.entrySet()) {
                if (e.getKey() == null || e.getKey().isEmpty()) continue;
                if (sb.length() > 0) sb.append(';');
                sb.append(esc(e.getKey())).append(',').append(e.getValue() == null ? 0 : e.getValue().intValue());
            }
        }
        m.put("alloc", sb.toString());
        return m;
    }

    public static java.util.Map<String, Integer> decodeDpBudgets(String raw) {
        java.util.Map<String, Integer> out = new java.util.LinkedHashMap<String, Integer>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 2) continue;
            String pid = un(f.get(0));
            if (pid.isEmpty()) continue;
            try { out.put(pid, Integer.valueOf(Integer.parseInt(f.get(1).trim()))); } catch (RuntimeException ignored) {}
        }
        return out;
    }

    public static String encodeParticipants(List<Participant> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Participant p : list) {
            if (p == null || p.peerId.isEmpty()) continue;
            if (sb.length() > 0) sb.append(';');
            int flags = (p.active ? 1 : 0) | (p.conceded ? 2 : 0) | (p.disconnected ? 4 : 0);
            sb.append(esc(p.peerId)).append(',')
                    .append(esc(p.name)).append(',')
                    .append(p.side).append(',')
                    .append(p.slot).append(',')
                    .append(flags).append(',')
                    .append(p.dpBudget).append(',')
                    .append(p.dpUsed).append(',')
                    .append(p.dpDemand);
        }
        return sb.toString();
    }

    public static List<Participant> decodeParticipants(String raw) {
        List<Participant> out = new ArrayList<Participant>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 8) continue;
            Participant p = new Participant();
            p.peerId = un(f.get(0));
            if (p.peerId.isEmpty()) continue;
            p.name = un(f.get(1));
            try { p.side = Integer.parseInt(f.get(2).trim()); } catch (RuntimeException e) { p.side = 0; }
            try { p.slot = Integer.parseInt(f.get(3).trim()); } catch (RuntimeException e) { p.slot = 0; }
            int flags = 1;
            try { flags = Integer.parseInt(f.get(4).trim()); } catch (RuntimeException ignored) {}
            p.active = (flags & 1) != 0;
            p.conceded = (flags & 2) != 0;
            p.disconnected = (flags & 4) != 0;
            try { p.dpBudget = Integer.parseInt(f.get(5).trim()); } catch (RuntimeException ignored) {}
            try { p.dpUsed = Integer.parseInt(f.get(6).trim()); } catch (RuntimeException ignored) {}
            try { p.dpDemand = Integer.parseInt(f.get(7).trim()); } catch (RuntimeException ignored) {}
            out.add(p);
        }
        return out;
    }

    /**
     * Pure: fair, deterministic shared Deployment Points (DP) budgeting for N active allies on one side.
     * Equal base share first, then unused surplus from smaller fleets is redistributed to allies with higher demand.
     */
    public static java.util.Map<String, Integer> computeSharedDpBudgets(int totalSideDp, List<Participant> sideParticipants) {
        java.util.Map<String, Integer> out = new java.util.LinkedHashMap<String, Integer>();
        if (sideParticipants == null || sideParticipants.isEmpty() || totalSideDp <= 0) return out;
        List<Participant> active = new ArrayList<Participant>();
        for (Participant p : sideParticipants) {
            if (p != null && p.isFighting() && !p.peerId.isEmpty()) active.add(p);
        }
        if (active.isEmpty()) return out;
        // Sort deterministically by slot then peerId.
        java.util.Collections.sort(active, new java.util.Comparator<Participant>() {
            @Override
            public int compare(Participant a, Participant b) {
                int c = Integer.compare(a.slot, b.slot);
                return c != 0 ? c : a.peerId.compareTo(b.peerId);
            }
        });
        int[] alloc = new int[active.size()];
        int[] cap = new int[active.size()];
        for (int i = 0; i < active.size(); i++) {
            int d = active.get(i).dpDemand;
            cap[i] = d > 0 ? d : totalSideDp;
        }
        int remaining = totalSideDp;
        boolean progress = true;
        while (remaining > 0 && progress) {
            progress = false;
            int needy = 0;
            for (int i = 0; i < active.size(); i++) {
                if (alloc[i] < cap[i]) needy++;
            }
            if (needy == 0) break;
            int share = Math.max(1, remaining / needy);
            for (int i = 0; i < active.size() && remaining > 0; i++) {
                if (alloc[i] >= cap[i]) continue;
                int give = Math.min(share, Math.min(cap[i] - alloc[i], remaining));
                if (give > 0) {
                    alloc[i] += give;
                    remaining -= give;
                    progress = true;
                }
            }
        }
        for (int i = 0; i < active.size(); i++) {
            out.put(active.get(i).peerId, Integer.valueOf(alloc[i]));
        }
        return out;
    }

    /**
     * Pure: collision-free spawn coordinates for player slot (0..playersOnSide-1) and ship index.
     * Divides the deployment zone into clean lateral lanes per player so allied/opposing fleets never stack.
     */
    public static SpawnPos computeSpawnPosition(int localSide, int slot, int playersOnSide,
            int shipIndexInFleet, float mapWidth, float mapHeight) {
        int count = Math.max(1, playersOnSide);
        int clampedSlot = Math.max(0, Math.min(slot, count - 1));
        float usableW = Math.max(2400f, (mapWidth > 0f ? mapWidth : 12000f) * 0.78f);
        float laneW = usableW / count;
        float laneCenterX = -usableW * 0.5f + laneW * (clampedSlot + 0.5f);

        int col = shipIndexInFleet % 4;
        int row = shipIndexInFleet / 4;
        float shipSpacingX = Math.min(260f, Math.max(140f, (laneW - 220f) / 4f));
        float localX = (col - 1.5f) * shipSpacingX;
        float x = laneCenterX + localX;

        float halfH = (mapHeight > 0f ? mapHeight : 12000f) * 0.5f;
        float baseY = Math.max(1800f, halfH - 1800f);
        float y = localSide == 0 ? (-baseY - row * 280f) : (baseY + row * 280f);
        float facing = localSide == 0 ? 90f : 270f;
        return new SpawnPos(x, y, facing);
    }

    /** Pure: local side (0 = allied, 1 = enemy) for a ship owned by a player on remoteTeamSide when we are on myTeamSide. */
    public static int localSideFor(int remoteTeamSide, int myTeamSide) {
        return remoteTeamSide == myTeamSide ? 0 : 1;
    }



    static float flt(String s, float def) {
        return WireCodec.parseFloat(s, def);
    }

    static String esc(String s) {
        return WireCodec.escapeBackslash(s, "|;,", true);
    }

    static String un(String s) {
        return WireCodec.unescapeBackslash(s);
    }

    static List<String> split(String s, char sep) {
        return WireCodec.splitBackslashRaw(s, sep);
    }

    /** Encodes combat order/pilot key=value maps separated by ';'. */
    public static String encodeOrders(java.util.Map<String, String> orders) {
        if (orders == null || orders.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, String> e : orders.entrySet()) {
            if (sb.length() > 0) sb.append(';');
            sb.append(e.getKey().replace(';', '_').replace('=', '_')).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /** Decodes combat order/pilot key=value maps separated by ';'. */
    public static java.util.Map<String, String> decodeOrders(String s) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<String, String>();
        if (s == null || s.isEmpty()) return out;
        for (String part : WireCodec.splitChar(s, ';')) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            out.put(part.substring(0, eq), part.substring(eq + 1));
        }
        return out;
    }

    /** Reinforcement deployment message carrying both the ship key and its full fitted details. */
    public static MultiplayerMessage deploy(String id, int side, RosterShip ship) {
        MultiplayerMessage m = msg(CB_DEPLOY, id).put("side", side);
        if (ship != null) {
            m.put("key", ship.key == null ? "" : ship.key);
            List<RosterShip> one = new ArrayList<RosterShip>(1);
            one.add(ship);
            m.put("ships", encodeRoster(one));
        }
        return m;
    }

    /** Authoritative terminal ship statuses carried in CB_END Aftermath. */
    public static final String SHIP_STATUS_SURVIVING = "S";
    public static final String SHIP_STATUS_RESERVE = "V";
    public static final String SHIP_STATUS_RETREATED = "R";
    public static final String SHIP_STATUS_DISABLED = "D";
    public static final String SHIP_STATUS_DESTROYED = "X";

    /** Normalizes a wire status code, falling back cleanly for legacy 4-field outcomes. */
    public static String normalizeShipStatus(String raw, boolean lostFallback) {
        if (SHIP_STATUS_SURVIVING.equals(raw) || SHIP_STATUS_RESERVE.equals(raw)
                || SHIP_STATUS_RETREATED.equals(raw) || SHIP_STATUS_DISABLED.equals(raw)
                || SHIP_STATUS_DESTROYED.equals(raw)) {
            return raw;
        }
        return lostFallback ? SHIP_STATUS_DESTROYED : SHIP_STATUS_SURVIVING;
    }

    /** Final hull, CR, side, terminal status, and combat stats of one ship at the end of a live battle. */
    public static final class ShipOutcome {
        public String key = "";
        public float hull = 1f;
        public float cr = 0.7f;
        public boolean lost = false;
        /** Authority side: 0 = Host/friendly side, 1 = Enemy/opponent side, -1 = legacy unknown. */
        public int side = -1;
        /** Terminal status: S=surviving/deployed, V=reserve, R=retreated, D=disabled, X=destroyed. */
        public String status = "";
        /** Hull or variant ID so destroyed ships removed from local fleets can still render in the summary panel. */
        public String hullId = "";
        /** Ship display name. */
        public String name = "";
        /** Total hull damage dealt by this ship in the engagement (from CombatDamageData). */
        public float damageDealt = 0f;
        /** Ships disabled/destroyed by this ship (optional). */
        public int kills = 0;
    }

    /** Post-battle outcome sent by the authority in CB_END and applied back in campaign. */
    public static final class Aftermath {
        public String winner = "";
        public long xp = 0L;
        public String enemyId = "";
        public boolean enemyDefeated = false;
        public float totalDamageSide0 = 0f;
        public float totalDamageSide1 = 0f;
        public String outcomeCode = "";
        public final List<ShipOutcome> ships = new ArrayList<ShipOutcome>();
    }

    public static String encodeOutcomes(List<ShipOutcome> list) {
        StringBuilder sb = new StringBuilder();
        if (list == null) return "";
        for (ShipOutcome o : list) {
            if (o == null) continue;
            if (sb.length() > 0) sb.append(';');
            String st = normalizeShipStatus(o.status, o.lost);
            sb.append(esc(o.key)).append(',').append(WireCodec.ratio(o.hull)).append(',')
              .append(WireCodec.ratio(o.cr)).append(',').append(o.lost ? '1' : '0');
            if (o.side >= 0 || (o.status != null && !o.status.isEmpty())
                    || (o.hullId != null && !o.hullId.isEmpty())
                    || (o.name != null && !o.name.isEmpty())
                    || o.damageDealt > 0f || o.kills > 0) {
                sb.append(',').append(o.side)
                  .append(',').append(st)
                  .append(',').append(esc(o.hullId))
                  .append(',').append(esc(o.name))
                  .append(',').append(Math.round(Math.max(0f, o.damageDealt)))
                  .append(',').append(Math.max(0, o.kills));
            }
        }
        return sb.toString();
    }

    public static List<ShipOutcome> decodeOutcomes(String raw) {
        List<ShipOutcome> out = new ArrayList<ShipOutcome>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 4) continue;
            ShipOutcome o = new ShipOutcome();
            o.key = un(f.get(0));
            o.hull = flt(f.get(1), 1f);
            o.cr = flt(f.get(2), 0.7f);
            o.lost = "1".equals(f.get(3));
            if (f.size() >= 6) {
                o.side = parseIntSafe(f.get(4), -1);
                o.status = normalizeShipStatus(f.get(5), o.lost);
                if (SHIP_STATUS_DISABLED.equals(o.status) || SHIP_STATUS_DESTROYED.equals(o.status)) {
                    o.lost = true;
                }
            } else {
                o.status = normalizeShipStatus("", o.lost);
            }
            if (f.size() >= 7) o.hullId = un(f.get(6));
            if (f.size() >= 8) o.name = un(f.get(7));
            if (f.size() >= 9) o.damageDealt = Math.max(0f, flt(f.get(8), 0f));
            if (f.size() >= 10) o.kills = Math.max(0, parseIntSafe(f.get(9), 0));
            out.add(o);
        }
        return out;
    }

    private static int parseIntSafe(String raw, int fallback) {
        if (raw == null || raw.isEmpty()) return fallback;
        try { return Integer.parseInt(raw.trim()); }
        catch (NumberFormatException e) { return fallback; }
    }

    public static MultiplayerMessage endMessage(String id, Aftermath a) {
        MultiplayerMessage m = msg(CB_END, id);
        if (a != null) {
            m.put("winner", a.winner == null ? "" : a.winner);
            m.put("xp", a.xp);
            m.put("enemyId", a.enemyId == null ? "" : a.enemyId);
            m.put("defeated", a.enemyDefeated);
            m.put("detail", encodeOutcomes(a.ships));
            if (a.totalDamageSide0 > 0f) m.put("dmg0", Math.round(a.totalDamageSide0));
            if (a.totalDamageSide1 > 0f) m.put("dmg1", Math.round(a.totalDamageSide1));
            if (a.outcomeCode != null && !a.outcomeCode.isEmpty()) m.put("outcome", a.outcomeCode);
        }
        return m;
    }

    public static Aftermath decodeAftermath(MultiplayerMessage m) {
        Aftermath a = new Aftermath();
        if (m == null) return a;
        a.winner = m.get("winner", "");
        a.xp = m.getLong("xp", 0L);
        a.enemyId = m.get("enemyId", "");
        a.enemyDefeated = m.getBool("defeated", false);
        a.totalDamageSide0 = Math.max(0f, (float) m.getLong("dmg0", 0L));
        a.totalDamageSide1 = Math.max(0f, (float) m.getLong("dmg1", 0L));
        a.outcomeCode = m.get("outcome", "");
        a.ships.addAll(decodeOutcomes(m.get("detail", "")));
        return a;
    }

    public static MultiplayerMessage claimStateMessage(String id, String from, long epoch, long seq,
                                                       boolean enemyInFullRetreat, boolean enemyTaskRetreat,
                                                       boolean enemyReserves) {
        return msg(CB_CLAIM_STATE, id).put("from", from).put("ep", epoch).put("seq", seq)
                .put("enemyInFullRetreat", enemyInFullRetreat)
                .put("enemyTaskRetreat", enemyTaskRetreat)
                .put("enemyReserves", enemyReserves);
    }

    public static MultiplayerMessage retreatRequestMessage(String id, String from, String authority, long epoch, long seq) {
        return msg(CB_RETREAT_REQ, id).put("from", from).put("to", authority).put("ep", epoch).put("seq", seq);
    }

    /** Removes control characters and limits the length of a player name shown in the combat feed. */
    public static String cleanPlayerName(String raw, String fallback) {
        if (raw == null) return fallback;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 64; i++) {
            char c = raw.charAt(i);
            if (!Character.isISOControl(c)) sb.append(c);
        }
        String out = sb.toString().trim();
        return out.isEmpty() ? fallback : out;
    }

    /** Optional co-op command state. Missing fields preserve the receiving client's local state. */
    public static final class CommandState {
        public final Boolean playerInFullRetreat;
        public final int enemyCommandPoints;
        public final float enemyCommandPointValue;
        public final String retreatIssuer;
        public final String retreatIssuerName;
        public final long retreatOrder;

        public CommandState(Boolean playerInFullRetreat, int enemyCommandPoints, float enemyCommandPointValue) {
            this(playerInFullRetreat, enemyCommandPoints, enemyCommandPointValue, "", "", 0L);
        }

        CommandState(Boolean playerInFullRetreat, int enemyCommandPoints, float enemyCommandPointValue,
                     String retreatIssuer, String retreatIssuerName, long retreatOrder) {
            this.playerInFullRetreat = playerInFullRetreat;
            this.enemyCommandPoints = enemyCommandPoints;
            this.enemyCommandPointValue = enemyCommandPointValue;
            this.retreatIssuer = retreatIssuer;
            this.retreatIssuerName = retreatIssuerName;
            this.retreatOrder = retreatOrder;
        }
    }

    public static MultiplayerMessage addRetreatAttribution(MultiplayerMessage m, String issuer, String name, long order) {
        if (issuer != null && !issuer.isEmpty() && name != null && !name.isEmpty() && order > 0L) {
            m.put("retreatIssuer", issuer).put("retreatIssuerName", cleanPlayerName(name, issuer))
                    .put("retreatOrder", order);
        }
        return m;
    }

    public static MultiplayerMessage addCommandState(MultiplayerMessage m, Boolean playerInFullRetreat,
                                                     int enemyCommandPoints, float enemyCommandPointValue) {
        if (playerInFullRetreat != null) m.put("playerInFullRetreat", playerInFullRetreat.booleanValue());
        if (enemyCommandPoints >= 0 && Float.isFinite(enemyCommandPointValue)) {
            m.put("enemyCommandPoints", enemyCommandPoints);
            m.put("enemyCommandPointValue", Float.toString(enemyCommandPointValue));
        }
        return m;
    }

    public static CommandState decodeCommandState(MultiplayerMessage m) {
        Boolean retreat = null;
        int points = -1;
        float value = 0f;
        if (m == null) return new CommandState(null, -1, 0f);
        String r = m.get("playerInFullRetreat");
        if ("1".equals(r)) retreat = Boolean.TRUE;
        else if ("0".equals(r)) retreat = Boolean.FALSE;
        String cp = m.get("enemyCommandPoints");
        if (cp != null) {
            try {
                int parsed = Integer.parseInt(cp);
                if (parsed >= 0) {
                    String raw = m.get("enemyCommandPointValue");
                    float v = raw == null ? (float) parsed : WireCodec.parseFloat(raw, Float.NaN);
                    if (Float.isFinite(v)) {
                        points = parsed;
                        value = v;
                    }
                }
            } catch (NumberFormatException ex) {
                org.apache.log4j.Logger.getLogger(CombatProtocol.class).debug("Multiplayer: ignored malformed enemy command points");
            }
        }
        String issuer = "";
        String name = "";
        long order = 0L;
        if (Boolean.TRUE.equals(retreat)) {
            String rawIssuer = m.get("retreatIssuer", "");
            String rawName = m.get("retreatIssuerName", "");
            long rawOrder = m.getLong("retreatOrder", 0L);
            if (!rawIssuer.isEmpty() && rawIssuer.length() <= 128 && !rawName.isEmpty()
                    && rawName.length() <= 256 && rawOrder > 0L) {
                issuer = rawIssuer;
                name = cleanPlayerName(rawName, rawIssuer);
                order = rawOrder;
            }
        }
        return new CommandState(retreat, points, value, issuer, name, order);
    }

    public static CommandState mergeCommandState(CommandState previous, CommandState next) {
        if (previous == null) return next;
        Boolean retreat = next.playerInFullRetreat != null ? next.playerInFullRetreat : previous.playerInFullRetreat;
        CommandState attribution = previous;
        if (next.playerInFullRetreat != null) attribution = next;
        int points = next.enemyCommandPoints >= 0 ? next.enemyCommandPoints : previous.enemyCommandPoints;
        float value = next.enemyCommandPoints >= 0 ? next.enemyCommandPointValue : previous.enemyCommandPointValue;
        return new CommandState(retreat, points, value,
                attribution.retreatIssuer, attribution.retreatIssuerName, attribution.retreatOrder);
    }

    public static MultiplayerMessage claimedEndMessage(String id, String from, long epoch, Aftermath a) {
        if (a == null) a = new Aftermath();
        a.winner = "0";
        a.enemyDefeated = true;
        return endMessage(id, a).put("from", from).put("ep", epoch).put("claimedVictory", true);
    }

    /** Claim Victory end message identifying the participant whose claim the authority accepted. */
    public static MultiplayerMessage claimedEndMessage(String id, String from, long epoch, Aftermath a,
                                                       String claimantPeerId, String claimantName) {
        MultiplayerMessage m = claimedEndMessage(id, from, epoch, a);
        if (claimantPeerId != null && !claimantPeerId.isEmpty()) {
            m.put("claimantPeerId", claimantPeerId);
            m.put("claimantName", com.makethefuture.multiplayer.combat.CombatAttribution.sanitize(
                    claimantName, com.makethefuture.multiplayer.combat.CombatAttribution.MAX_NAME_LENGTH));
        }
        return m;
    }

    /** Sender identity stamped by the Host from the authenticated connection. */
    public static String authenticatedActor(MultiplayerMessage m) {
        return m == null ? "" : m.get("from", "");
    }

    /** Claimant named by the battle authority; legacy messages fall back to the authority itself. */
    public static String claimantActor(MultiplayerMessage m) {
        if (m == null) return "";
        String claimant = m.get("claimantPeerId");
        return claimant == null ? authenticatedActor(m) : claimant;
    }

    /** Optional authority-provided history of who issued recent tactical orders. */
    public static MultiplayerMessage addOrderAttribution(MultiplayerMessage m, long serial, String history) {
        return m.put("orderAttributionSeq", serial).put("orderAttribution", history == null ? "" : history);
    }

    public static String retreatActor(MultiplayerMessage m) {
        return m == null ? "" : m.get("retreatIssuer", "");
    }

    /** 0.7.1: Either player concedes a PvP battle cleanly. */
    public static MultiplayerMessage concedeMessage(String id, String who) {
        return msg(CB_CONCEDE, id).put("who", who == null ? "" : who);
    }

    /**
     * Pure: returns true when this client's local combat coordinate frame is rotated 180 degrees
     * relative to the battle Authority's canonical frame (PvP Team 1 / non-authority side).
     * Co-op and PvP Team 0 (including Authority) are never rotated.
     */
    public static boolean shouldRotatePvpFrame(boolean pvp, int localSide) {
        return pvp && localSide == 1;
    }

    /** Pure: normalizes an angle in degrees to [0, 360). */
    public static float normalizeAngle(float deg) {
        if (Float.isNaN(deg) || Float.isInfinite(deg)) return 0f;
        return ((deg % 360f) + 360f) % 360f;
    }

    /** Pure: rotates every encoded turret weapon angle (weaponIndex:deg~...) by 180 degrees. */
    public static String rotateWeaponAngles180(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String entry : raw.split("~")) {
            int sep = entry.indexOf(':');
            if (sep <= 0) continue;
            String idx = entry.substring(0, sep).trim();
            if (idx.isEmpty()) continue;
            try {
                float deg = WireCodec.parseFiniteFloat(entry.substring(sep + 1).trim());
                int rotated = Math.round(normalizeAngle(deg + 180f)) % 360;
                if (sb.length() > 0) sb.append('~');
                sb.append(idx).append(':').append(rotated);
            } catch (NumberFormatException ignored) {}
        }
        return sb.toString();
    }

    /**
     * Pure: transforms a ShipState between local frame and Authority frame (self-inverse 180-degree
     * rotation around combat center (0, 0) when rotate180 is true; untouched copy when false).
     */
    public static ShipState transformPvpState(ShipState in, boolean rotate180) {
        if (in == null) return null;
        return rotate180 ? mirrorPvpState(in) : in.copy();
    }

    /**
     * 0.7.1: Mirrors a ship state across the combat map center (0, 0) by 180 degrees for PvP:
     * flips X/Y, flips velocity X/Y, rotates facing, shield facing, and turret weapon angles by
     * 180 degrees, and flips aim coordinates, while preserving angular velocity (invariant under
     * proper 180-degree rotation).
     */
    /**
     * Pure: rotates child-module turret angles (field 6, encoded as idx@deg/idx@deg) by 180 degrees
     * inside an encoded ShipState.modules string while preserving all other module fields untouched.
     */
    public static String rotateModuleWeaponAngles180(String rawModules) {
        if (rawModules == null || rawModules.isEmpty()) return "";
        String[] recs = rawModules.split("~", -1);
        StringBuilder out = new StringBuilder(rawModules.length());
        for (int r = 0; r < recs.length; r++) {
            if (r > 0) out.append('~');
            String rec = recs[r];
            if (rec.isEmpty()) continue;
            String[] f = rec.split(":", -1);
            if (f.length > 6 && !f[6].isEmpty()) {
                StringBuilder rot = new StringBuilder(f[6].length());
                for (String entry : f[6].split("/")) {
                    int sep = entry.indexOf('@');
                    if (sep <= 0) continue;
                    String idx = entry.substring(0, sep).trim();
                    if (idx.isEmpty()) continue;
                    try {
                        float deg = WireCodec.parseFiniteFloat(entry.substring(sep + 1).trim());
                        int rotated = Math.round(normalizeAngle(deg + 180f)) % 360;
                        if (rot.length() > 0) rot.append('/');
                        rot.append(idx).append('@').append(rotated);
                    } catch (NumberFormatException ignored) {}
                }
                f[6] = rot.toString();
                for (int i = 0; i < f.length; i++) {
                    if (i > 0) out.append(':');
                    out.append(f[i]);
                }
            } else {
                out.append(rec);
            }
        }
        return out.toString();
    }

    public static ShipState mirrorPvpState(ShipState in) {
        ShipState out = in.copy();
        out.x = -in.x;
        out.y = -in.y;
        out.vx = -in.vx;
        out.vy = -in.vy;
        out.facing = normalizeAngle(in.facing + 180f);
        out.shieldFacing = normalizeAngle(in.shieldFacing + 180f);
        out.aimX = -in.aimX;
        out.aimY = -in.aimY;
        out.weaponAngles = rotateWeaponAngles180(in.weaponAngles);
        out.modules = rotateModuleWeaponAngles180(in.modules);
        return out;
    }

    // ------------------------------------------------------------------ 0.10.0: Map & Battle Objectives sync

    /** One Battle Objective (Comm Relay, Nav Buoy, Sensor Array) synced from Authority to Joiner. */
    public static final class ObjectiveState {
        public String type = "";
        public String importance = "NORMAL";
        public float x = 0f;
        public float y = 0f;
        public int owner = 100; // 0 = side 0, 1 = side 1, 100 = neutral

        public ObjectiveState() {}
        public ObjectiveState(String type, String importance, float x, float y, int owner) {
            this.type = type == null ? "" : type;
            this.importance = importance == null || importance.isEmpty() ? "NORMAL" : importance;
            this.x = x;
            this.y = y;
            this.owner = owner;
        }
    }

    public static int flipObjectiveOwner(int owner, boolean pvpFlip) {
        if (!pvpFlip) return owner;
        if (owner == 0) return 1;
        if (owner == 1) return 0;
        return owner; // 100 (neutral) stays neutral
    }

    public static ObjectiveState transformObjective(ObjectiveState in, boolean pvpFlip) {
        if (in == null) return null;
        if (!pvpFlip) return new ObjectiveState(in.type, in.importance, in.x, in.y, in.owner);
        return new ObjectiveState(in.type, in.importance, -in.x, -in.y, flipObjectiveOwner(in.owner, true));
    }

    public static String encodeObjectives(List<ObjectiveState> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (ObjectiveState o : list) {
            if (o == null || o.type == null || o.type.isEmpty()) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(esc(o.type)).append(',').append(esc(o.importance))
              .append(',').append(WireCodec.coord(o.x)).append(',').append(WireCodec.coord(o.y))
              .append(',').append(o.owner);
        }
        return sb.toString();
    }

    public static List<ObjectiveState> decodeObjectives(String raw) {
        List<ObjectiveState> out = new ArrayList<ObjectiveState>();
        if (raw == null || raw.isEmpty()) return out;
        for (String rec : split(raw, ';')) {
            if (rec.isEmpty()) continue;
            List<String> f = split(rec, ',');
            if (f.size() < 5) continue;
            int owner = 100;
            try { owner = Integer.parseInt(f.get(4).trim()); } catch (NumberFormatException ignored) {}
            out.add(new ObjectiveState(un(f.get(0)), un(f.get(1)), flt(f.get(2), 0f), flt(f.get(3), 0f), owner));
        }
        return out;
    }

    public static MultiplayerMessage mapMessage(String battleId, float width, float height, List<ObjectiveState> objectives) {
        return msg(CB_MAP, battleId)
                .put("mw", Math.round(width))
                .put("mh", Math.round(height))
                .put("obj", encodeObjectives(objectives));
    }
}
