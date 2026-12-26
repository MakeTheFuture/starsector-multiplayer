package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.makethefuture.multiplayer.net.TradeProtocol.Bundle;

/**
 * Pure-Java protocol, snapshot codec, and fleet-wide single-editor lock rules for the mirrored
 * rider playerFleet (RIDE_IN_HOST_FLEET_DESIGN.md Sections 2, 3 and 13).
 *
 * Zero Starsector API dependencies so every rule is tested directly in MirroredRiderFleetTest.
 *
 * Vanilla note: CoreUITabId has no OFFICERS value. Pressing O (CORE_OFFICERS) opens the Officers
 * sub-panel inside the Fleet core tab, so the managed screens F Fleet, I Cargo and O Officers are
 * exactly the core tabs FLEET and CARGO (also reached from the bottom-bar buttons and the help
 * pop-up "Open Fleet / Cargo" button).
 */
public final class SharedFleetProtocol {
    /** Rider -> Host: asks for the fleet-wide single-editor lock. */
    public static final String FLEET_EDIT_LOCK_REQ = "FLEET_EDIT_LOCK_REQ";
    /** Host -> requester: lock granted. */
    public static final String FLEET_EDIT_LOCK_GRANT = "FLEET_EDIT_LOCK_GRANT";
    /** Host -> requester: lock denied because another player holds it ("holder" = holder name). */
    public static final String FLEET_EDIT_LOCK_DENY = "FLEET_EDIT_LOCK_DENY";
    /** Rider -> Host: editor closed the managed screen, lock released. */
    public static final String FLEET_EDIT_LOCK_RELEASE = "FLEET_EDIT_LOCK_RELEASE";
    /** Host -> riders: authoritative shared fleet snapshot. */
    public static final String SHARED_FLEET_SYNC = "SHARED_FLEET_SYNC";
    /** Rider editor -> Host: edited shared fleet snapshot pushed back on close. */
    public static final String SHARED_FLEET_EDIT_PUSH = "SHARED_FLEET_EDIT_PUSH";
    /** Rider -> Host: the rider's trade with an Own Fleet player started ("active"=1) or ended ("active"=0). */
    public static final String RIDER_TRADE_HOLD = "RIDER_TRADE_HOLD";

    public static final String HOST_PEER_ID = "host";

    private SharedFleetProtocol() {}

    public static boolean isSharedFleetMessage(String type) {
        return FLEET_EDIT_LOCK_REQ.equals(type) || FLEET_EDIT_LOCK_GRANT.equals(type)
                || FLEET_EDIT_LOCK_DENY.equals(type) || FLEET_EDIT_LOCK_RELEASE.equals(type)
                || SHARED_FLEET_SYNC.equals(type) || SHARED_FLEET_EDIT_PUSH.equals(type)
                || RIDER_TRADE_HOLD.equals(type);
    }

    /** Player-facing notice shown to the Host while a rider holds the fleet edit lock. */
    public static String hostLockedByRiderNotice(String riderName) {
        String n = riderName == null || riderName.trim().isEmpty() ? "Another player" : riderName.trim();
        return n + " is currently managing the fleet.";
    }

    /** Pure: the Host must not change the shared fleet while a rider (not the Host) holds the lock. */
    public static boolean hostBlockedByRiderLock(EditLock lock) {
        return lock != null && lock.isHeld() && !lock.isHeldBy(HOST_PEER_ID);
    }

    /** True for the core tab names FLEET and CARGO (Officers is a sub-panel of FLEET). */
    public static boolean isManagedCoreTab(String coreTabName) {
        return "FLEET".equals(coreTabName) || "CARGO".equals(coreTabName) || "REFIT".equals(coreTabName);
    }

    /** Player-facing notice shown when another player holds the fleet edit lock. */
    public static String lockedByNotice(String holderName) {
        String n = holderName == null || holderName.trim().isEmpty() ? "Another player" : holderName.trim();
        return n + " is currently managing the fleet \u2014 try again in a moment.";
    }

    /** Plain-language shared-rights notice for the Host when a player starts riding in the Host's fleet. */
    public static String hostSharedRightsNotice(String riderName) {
        String n = riderName == null || riderName.trim().isEmpty() ? "This player" : riderName.trim();
        return n + " now shares your fleet's credits, cargo, and fleet management.";
    }

    /** On-screen notice on the Host while a rider trades with an Own Fleet player. */
    public static String riderTradeHoldNotice(String riderName, String partnerName) {
        String r = riderName == null || riderName.trim().isEmpty() ? "Another player" : riderName.trim();
        String p = partnerName == null || partnerName.trim().isEmpty() ? "another player" : partnerName.trim();
        return r + " is trading with " + p + " \u2014 holding fleet position.";
    }

    /**
     * Fleet chat summary of a trade a rider completed with an Own Fleet player.
     * localResult is the rider's own "Trade complete. You gave X and received Y." result.
     */
    public static String riderTradeChatSummary(String riderName, String partnerName, String localResult) {
        String r = riderName == null || riderName.trim().isEmpty() ? "A player riding in the fleet" : riderName.trim();
        String p = partnerName == null || partnerName.trim().isEmpty() ? "another player" : partnerName.trim();
        String ex = localResult == null ? "" : localResult.trim();
        if (ex.startsWith("Trade complete.")) ex = ex.substring("Trade complete.".length()).trim();
        ex = ex.replace("You gave ", r + " gave ").replace("You received ", r + " received ");
        if (ex.startsWith("You ")) ex = r + ex.substring("You".length());
        String out = r + " traded with " + p + " using the shared fleet.";
        if (!ex.isEmpty()) out += " " + ex;
        return out;
    }

    /** Pure: a trade may start only when the single-editor lock is free or held by the local player. */
    public static boolean tradeAllowedByLock(String holderPeerId, String me) {
        if (holderPeerId == null || holderPeerId.trim().isEmpty()) return true;
        return me != null && holderPeerId.trim().equals(me.trim());
    }

    /**
     * Pure: may a rider left-click this stand-in fleet to open the partner menu?
     * Only Own Fleet players' stand-ins qualify: never a rider (riders have no stand-in) and never the
     * Host the rider rides with (they share one fleet, so there is nothing to trade).
     */
    public static boolean riderMayOpenPartnerMenu(String targetPeerId, String targetRiderOf, String hostPeerId) {
        if (targetPeerId == null || targetPeerId.trim().isEmpty()) return false;
        if (targetRiderOf != null && !targetRiderOf.trim().isEmpty()) return false;
        String host = hostPeerId == null || hostPeerId.trim().isEmpty() ? HOST_PEER_ID : hostPeerId.trim();
        return !targetPeerId.trim().equals(host);
    }

    /**
     * Pure: should the rider's local resources be pinned to the Host mirror this frame?
     * Never pin while the rider holds the single-editor lock for a managed screen OR an active trade/partner menu,
     * otherwise traded credits/supplies/fuel/crew would be overwritten before being pushed back to the Host.
     */
    public static boolean shouldPinRiderResources(boolean managedTabOpen, boolean tradeLockWanted, boolean localHoldsLock) {
        return !((managedTabOpen || tradeLockWanted) && localHoldsLock);
    }

    // ------------------------------------------------------------------ lock

    /** Host-authoritative fleet-wide single-editor lock. */
    public static final class EditLock {
        private String holderPeerId = "";
        private String holderName = "";

        public synchronized boolean isHeld() { return !holderPeerId.isEmpty(); }
        public synchronized String holderPeerId() { return holderPeerId; }
        public synchronized String holderName() { return holderName; }
        public synchronized boolean isHeldBy(String peerId) {
            return peerId != null && !holderPeerId.isEmpty() && holderPeerId.equals(peerId);
        }

        /** Grants the lock to peerId if free or already held by peerId. Returns true when granted. */
        public synchronized boolean request(String peerId, String name) {
            if (peerId == null || peerId.trim().isEmpty()) return false;
            String p = peerId.trim();
            if (holderPeerId.isEmpty() || holderPeerId.equals(p)) {
                holderPeerId = p;
                holderName = name == null ? "" : name.trim();
                return true;
            }
            return false;
        }

        /** Releases the lock only if peerId holds it. */
        public synchronized boolean release(String peerId) {
            if (!isHeldBy(peerId)) return false;
            holderPeerId = "";
            holderName = "";
            return true;
        }

        /** Auto-release when the holder disconnects. */
        public synchronized boolean onPeerDisconnected(String peerId) {
            return release(peerId);
        }

        public synchronized void clear() {
            holderPeerId = "";
            holderName = "";
        }
    }

    /**
     * Pure: an edit push is accepted only from the current lock holder, so a stale or conflicting
     * push from a player who never held (or already lost) the lock cannot overwrite the shared fleet.
     */
    public static boolean acceptEditPush(EditLock lock, String fromPeerId) {
        return lock != null && lock.isHeldBy(fromPeerId);
    }

    // ------------------------------------------------------------------ snapshot

    public static final class ShipRec {
        public String shipId = "";
        public String hullId = "";
        public String name = "";
        public String fit = "";
        /** Captain officer id, "@player" for the Host commander, or "" for none. */
        public String captainId = "";
        public boolean flagship = false;
        public String ownerTag = "";
    }

    public static final class OfficerRec {
        public String id = "";
        public String first = "";
        public String last = "";
        public String gender = "MALE";
        public String portrait = "";
        public String personality = "";
        public String rankId = "";
        public String postId = "";
        public String aiCoreId = "";
        public int level = 1;
        /** "skillId=level" entries. */
        public final List<String> skills = new ArrayList<String>();
    }

    public static final class Snapshot {
        public long seq = 0L;
        public long credits = 0L;
        public float supplies = 0f;
        public float fuel = 0f;
        public int crew = 0;
        public int marines = 0;
        public String flagshipId = "";
        /** Cargo items other than supplies, fuel, crew and marines (TradeProtocol bundle encoding). */
        public String items = "";
        public final List<ShipRec> ships = new ArrayList<ShipRec>();
        public final List<OfficerRec> officers = new ArrayList<OfficerRec>();
        /** Mothballed ships stored in cargo. */
        public final List<ShipRec> mothballed = new ArrayList<ShipRec>();

        public int shipCount() { return ships.size(); }
    }

    private static final char RS = '\u001e';
    private static final char US = '\u001f';
    private static final char GS = '\u001d';

    private static String e(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') sb.append("\\\\");
            else if (c == RS) sb.append("\\r");
            else if (c == US) sb.append("\\u");
            else if (c == GS) sb.append("\\g");
            else sb.append(c);
        }
        return sb.toString();
    }

    private static String d(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 'r') sb.append(RS);
                else if (n == 'u') sb.append(US);
                else if (n == 'g') sb.append(GS);
                else sb.append(n);
            } else sb.append(c);
        }
        return sb.toString();
    }

    private static List<String> splitRaw(String s, char sep) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) { cur.append(c); esc = false; continue; }
            if (c == '\\') { cur.append(c); esc = true; continue; }
            if (c == sep) { out.add(cur.toString()); cur.setLength(0); continue; }
            cur.append(c);
        }
        out.add(cur.toString());
        return out;
    }

    private static void ship(StringBuilder sb, ShipRec s) {
        sb.append(RS).append("S").append(US).append(e(s.shipId)).append(US).append(e(s.hullId))
          .append(US).append(e(s.name)).append(US).append(e(s.fit)).append(US).append(e(s.captainId))
          .append(US).append(s.flagship ? "1" : "0").append(US).append(e(s.ownerTag));
    }

    public static String encodeSnapshot(Snapshot s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("H").append(US).append(s.seq).append(US).append(s.credits).append(US).append(s.supplies)
          .append(US).append(s.fuel).append(US).append(s.crew).append(US).append(s.marines)
          .append(US).append(e(s.flagshipId)).append(US).append(e(s.items));
        for (ShipRec r : s.ships) ship(sb, r);
        for (ShipRec r : s.mothballed) {
            sb.append(RS).append("M").append(US).append(e(r.shipId)).append(US).append(e(r.hullId))
              .append(US).append(e(r.name)).append(US).append(e(r.fit));
        }
        for (OfficerRec o : s.officers) {
            sb.append(RS).append("O").append(US).append(e(o.id)).append(US).append(e(o.first)).append(US).append(e(o.last))
              .append(US).append(e(o.gender)).append(US).append(e(o.portrait)).append(US).append(e(o.personality))
              .append(US).append(e(o.rankId)).append(US).append(e(o.postId)).append(US).append(e(o.aiCoreId))
              .append(US).append(o.level);
            StringBuilder sk = new StringBuilder();
            for (String k : o.skills) {
                if (sk.length() > 0) sk.append(GS);
                sk.append(e(k));
            }
            sb.append(US).append(sk);
        }
        return sb.toString();
    }

    private static String at(List<String> f, int i) { return i < f.size() ? d(f.get(i)) : ""; }
    private static float pf(String s) { try { return com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(s.trim()); } catch (RuntimeException e) { return 0f; } }
    private static long pl(String s) { try { return Long.parseLong(s.trim()); } catch (RuntimeException e) { return 0L; } }
    private static int pi(String s) { try { return Integer.parseInt(s.trim()); } catch (RuntimeException e) { return 0; } }

    public static Snapshot decodeSnapshot(String text) {
        Snapshot s = new Snapshot();
        if (text == null || text.isEmpty()) return s;
        for (String rec : splitRaw(text, RS)) {
            List<String> f = splitRaw(rec, US);
            if (f.isEmpty()) continue;
            String k = f.get(0);
            if ("H".equals(k)) {
                s.seq = pl(at(f, 1));
                s.credits = pl(at(f, 2));
                s.supplies = pf(at(f, 3));
                s.fuel = pf(at(f, 4));
                s.crew = pi(at(f, 5));
                s.marines = pi(at(f, 6));
                s.flagshipId = at(f, 7);
                s.items = at(f, 8);
            } else if ("S".equals(k) && f.size() >= 5) {
                ShipRec r = new ShipRec();
                r.shipId = at(f, 1); r.hullId = at(f, 2); r.name = at(f, 3); r.fit = at(f, 4);
                r.captainId = at(f, 5); r.flagship = "1".equals(at(f, 6)); r.ownerTag = at(f, 7);
                s.ships.add(r);
            } else if ("M".equals(k) && f.size() >= 5) {
                ShipRec r = new ShipRec();
                r.shipId = at(f, 1); r.hullId = at(f, 2); r.name = at(f, 3); r.fit = at(f, 4);
                s.mothballed.add(r);
            } else if ("O".equals(k) && f.size() >= 3) {
                OfficerRec o = new OfficerRec();
                o.id = at(f, 1); o.first = at(f, 2); o.last = at(f, 3); o.gender = at(f, 4);
                o.portrait = at(f, 5); o.personality = at(f, 6); o.rankId = at(f, 7); o.postId = at(f, 8);
                o.aiCoreId = at(f, 9); o.level = pi(at(f, 10));
                if (f.size() > 11 && !f.get(11).isEmpty()) {
                    for (String sk : splitRaw(f.get(11), GS)) o.skills.add(d(sk));
                }
                s.officers.add(o);
            }
        }
        return s;
    }

    public static Bundle decodeItems(String items) {
        return TradeProtocol.decodeBundle(items == null ? "" : items);
    }

    public static MultiplayerMessage syncMessage(Snapshot s, String toPeerId) {
        MultiplayerMessage m = new MultiplayerMessage(SHARED_FLEET_SYNC).put("snap", encodeSnapshot(s));
        if (toPeerId != null && !toPeerId.isEmpty()) m.put("to", toPeerId);
        return m;
    }

    // ------------------------------------------------------------------ upkeep pinning

    /** Mutable resource view used by the pure pinning rule (and mirrored by tests). */
    public static final class Resources {
        public float supplies;
        public float fuel;
        public long credits;
        public int crew;
        public int marines;
        public Resources(float supplies, float fuel, long credits, int crew, int marines) {
            this.supplies = supplies; this.fuel = fuel; this.credits = credits; this.crew = crew; this.marines = marines;
        }
    }

    /**
     * Pure: while the local rider does NOT hold the single-editor lock, pin local supplies, fuel,
     * credits, crew and marines to the latest authoritative Host snapshot. Vanilla drains crew/marine
     * supplies in LogisticsModule.advance from cargo crew counts (no stat multiplier) and charges
     * monthly crew/officer salaries in CoreScript.reportEconomyTick, so stat zeroing alone cannot
     * stop drift. While the rider holds the lock, local edits are left untouched.
     * Returns true when any value changed.
     */
    public static boolean pinResources(Resources local, Snapshot authoritative, boolean localHoldsLock) {
        if (local == null || authoritative == null || localHoldsLock) return false;
        boolean changed = false;
        if (Math.abs(local.supplies - authoritative.supplies) > 0.0001f) { local.supplies = authoritative.supplies; changed = true; }
        if (Math.abs(local.fuel - authoritative.fuel) > 0.0001f) { local.fuel = authoritative.fuel; changed = true; }
        if (local.credits != authoritative.credits) { local.credits = authoritative.credits; changed = true; }
        if (local.crew != authoritative.crew) { local.crew = authoritative.crew; changed = true; }
        if (local.marines != authoritative.marines) { local.marines = authoritative.marines; changed = true; }
        return changed;
    }

    // ------------------------------------------------------------------ HUD

    /** Shared pool values shown on rider rows of the Players HUD. */
    public static final class SharedPool {
        public final long credits;
        public final int ships;
        public final float fuelRatio;
        public final float supplies;
        public final float supplyDays;
        public SharedPool(long credits, int ships, float fuelRatio, float supplies, float supplyDays) {
            this.credits = credits; this.ships = ships; this.fuelRatio = fuelRatio;
            this.supplies = supplies; this.supplyDays = supplyDays;
        }
    }

    /**
     * Pure: picks the shared pool for rider rows. Prefers the Host row (index of the Host peer);
     * returns null when no Host row is known.
     */
    public static int hostRowIndex(List<String> peerIds, String hostPeerId) {
        if (peerIds == null) return -1;
        for (int i = 0; i < peerIds.size(); i++) {
            if (hostPeerId.equals(peerIds.get(i))) return i;
        }
        return -1;
    }

    /** Pure: combat scope for a local rider: only the assigned rider ship counts as the rider's own. */
    public static boolean riderCombatShipAllowed(boolean localRider, String assignedShipId, String memberId) {
        if (!localRider) return true;
        if (assignedShipId == null || assignedShipId.isEmpty()) return true;
        return assignedShipId.equals(memberId);
    }

    static Map<String, String> debugMap() { return new LinkedHashMap<String, String>(); }
}
