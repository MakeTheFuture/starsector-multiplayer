package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.Phase2Protocol;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignEventListener.FleetDespawnReason;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.terrain.DebrisFieldTerrainPlugin;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.3.0: the Officer can fight the Commander NPC fleets shown on the Officer's map, like any normal
 * fleet encounter. The result is applied to the real fleet on the Commander's game.
 *
 * Officer: watches the shown fleets. When the Officer starts a battle with one, it tells the Commander
 * (NPC_BATTLE_START). When that battle is over, it sends the enemy ships that are left and whether the
 * enemy fleet was defeated (NPC_BATTLE_RESULT). If the Commander says another player is fighting a
 * fleet (NPC_BATTLE_LOCK on=1), clicking that fleet shows a short note instead of the encounter.
 *
 * Commander: when the Officer starts a battle, holds the real fleet in place (frozen, remembered only
 * in memory) so it cannot wander off or join another fight, and frees it when the result arrives, when
 * the Officer disconnects, or after a safety time limit. The result removes the ships the Officer
 * destroyed, or removes the fleet if it was defeated, and a short campaign message tells the Commander.
 * While the Commander is itself fighting or talking to a fleet, the Officer is told that fleet is busy.
 *
 * Nothing here is written into saves: holds are lifted before every save and on load.
 */
public final class NpcBattleController {
    private static final Logger log = Global.getLogger(NpcBattleController.class);

    /** Longest time a Commander's fleet stays held for one Officer battle. */
    public static final long HOLD_TIMEOUT_MS = 15 * 60 * 1000L;
    /** A battle that has not been seen for this long is treated as over. */
    public static final long BATTLE_GONE_GRACE_MS = 3000L;

    private static NpcBattleController instance;

    public static synchronized NpcBattleController get() {
        if (instance == null) instance = new NpcBattleController();
        return instance;
    }

    // ---------------- Officer
    private static final class Fight {
        final String id;
        String name = "";
        String factionId = "";
        float startRep = Float.NaN;
        long startXp = -1L;
        int initialShips = 0;
        boolean sawBattle = false;
        long lastSeenBattleMs = 0;
        List<String> lastLeft = new ArrayList<String>();
        Fight(String id) { this.id = id; }
    }
    private final Map<String, Fight> fights = new LinkedHashMap<String, Fight>();
    private final Set<String> lockedByCommander = new HashSet<String>();

    // ---------------- Commander
    private static final class Hold {
        final CampaignFleetAPI fleet;
        final Boolean prevNoAI;
        final long sinceMs;
        Hold(CampaignFleetAPI fleet, Boolean prevNoAI, long sinceMs) {
            this.fleet = fleet; this.prevNoAI = prevNoAI; this.sinceMs = sinceMs;
        }
    }
    private final Map<String, Hold> holds = new LinkedHashMap<String, Hold>();
    private final List<MultiplayerMessage> queuedResults = new ArrayList<MultiplayerMessage>();
    private final Set<String> sentLocks = new HashSet<String>();
    private boolean saving = false;

    /** Set by MultiplayerSession when a link ends, so holds are released even if no frame runs in between. */
    private boolean linkEnded = false;

    public void onLinkEnded() { linkEnded = true; }

    // ====================================================================== lock check (clicks)

    /**
     * Officer: true if clicking this shown Commander fleet should show the "already fighting" note
     * instead of the normal encounter.
     */
    public boolean isLockedForOfficer(SectorEntityToken target) {
        try {
            MultiplayerSession s = MultiplayerSession.get();
            if (!s.isLinked() || !MultiplayerConfig.ROLE_OFFICER.equals(s.getActiveRole())) return false;
            String id = NpcMirrorController.mirrorIdOf(target);
            return id != null && lockedByCommander.contains(id);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ====================================================================== loop

    public void advance() {
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        List<MultiplayerMessage> msgs = session.drainBattleUpdates();
        if (linkEnded || !session.isLinked()) {
            linkEnded = false;
            session.drainBattleUpdates();
            releaseAllHolds("link ended");
            fights.clear();
            lockedByCommander.clear();
            queuedResults.clear();
            sentLocks.clear();
            return;
        }
        if (saving) return;
        String role = session.getActiveRole();
        if (MultiplayerConfig.ROLE_COMMANDER.equals(role)) {
            fights.clear();
            lockedByCommander.clear();
            commanderAdvance(sector, session, msgs);
        } else if (MultiplayerConfig.ROLE_OFFICER.equals(role)) {
            if (!holds.isEmpty()) releaseAllHolds("role changed");
            sentLocks.clear();
            queuedResults.clear();
            officerAdvance(sector, session, msgs);
        }
    }

    // ====================================================================== Officer

    private void officerAdvance(SectorAPI sector, MultiplayerSession session, List<MultiplayerMessage> msgs) {
        for (MultiplayerMessage m : msgs) {
            if (!m.is(Phase2Protocol.NPC_BATTLE_LOCK)) continue;
            String id = m.get("id", "");
            if (id.isEmpty()) continue;
            if (m.getBool("on", false)) lockedByCommander.add(id);
            else lockedByCommander.remove(id);
        }
        if (session.isLocalSpectator()) return;

        CampaignFleetAPI pf = sector.getPlayerFleet();
        LocationAPI here = pf == null ? null : pf.getContainingLocation();
        long now = System.currentTimeMillis();
        Set<String> seen = new HashSet<String>();
        if (here != null) {
            for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(here.getFleets())) {
                String id = NpcMirrorController.mirrorIdOf(f);
                if (id == null) continue;
                seen.add(id);
                BattleAPI b = safeBattle(f);
                Fight fi = fights.get(id);
                if (b != null && safePlayerInvolved(b)) {
                    if (fi == null) {
                        fi = new Fight(id);
                        fi.factionId = safeFactionId(f);
                        fi.startRep = safePlayerRel(sector, fi.factionId);
                        fi.startXp = safePlayerXp(sector);
                        fi.initialShips = shipKeys(f).size();
                        fights.put(id, fi);
                        session.send(Phase2Protocol.battleStartMessage(id));
                        log.info("Multiplayer: battle started with a Commander NPC fleet " + id);
                    }
                    fi.sawBattle = true;
                    fi.lastSeenBattleMs = now;
                    if (f.getName() != null) fi.name = f.getName();
                    fi.lastLeft = shipKeys(f);
                } else if (fi != null && b == null) {
                    // Still on the map and out of battle: remember what is left of it.
                    fi.lastLeft = shipKeys(f);
                }
            }
        }

        for (String id : new ArrayList<String>(fights.keySet())) {
            Fight fi = fights.get(id);
            CampaignFleetAPI f = NpcMirrorController.get().findMirror(id);
            boolean gone = f == null || !seen.contains(id) || !safeAlive(f);
            boolean stillFighting = f != null && safeBattle(f) != null;
            if (stillFighting) continue;
            if (gone) {
                // Defeated fleets leave the map.
                if (fi.sawBattle) finishFight(sector, session, fi, true, new ArrayList<String>());
                fights.remove(id);
                continue;
            }
            if (now - fi.lastSeenBattleMs >= BATTLE_GONE_GRACE_MS) {
                List<String> left = shipKeys(f);
                boolean defeated = left.isEmpty();
                finishFight(sector, session, fi, defeated, left);
                fights.remove(id);
            }
        }
    }

    private void finishFight(SectorAPI sector, MultiplayerSession session, Fight fi, boolean defeated, List<String> left) {
        float endRep = safePlayerRel(sector, fi.factionId);
        float repDelta = (!Float.isNaN(fi.startRep) && !Float.isNaN(endRep))
                ? Phase2Protocol.clampRepDelta(endRep - fi.startRep) : 0f;
        long endXp = safePlayerXp(sector);
        long xpDelta = (fi.startXp >= 0L && endXp > fi.startXp)
                ? Phase2Protocol.clampSharedXp(endXp - fi.startXp) : 0L;
        boolean spawnDebris = defeated || (fi.initialShips > 0 && left.size() < fi.initialShips);
        session.send(Phase2Protocol.battleResultMessage(
                fi.id, fi.name, defeated, left, fi.factionId, repDelta, xpDelta, spawnDebris));
        log.info("Multiplayer: battle with Commander NPC fleet " + fi.id + " ended: "
                + (defeated ? "defeated" : left.size() + " enemy ships left")
                + (xpDelta > 0 ? ", shared XP=" + xpDelta : "")
                + (repDelta != 0f ? ", standing delta=" + Phase2Protocol.formatRepDelta(repDelta) : ""));
    }

    // ====================================================================== Commander

    private void commanderAdvance(SectorAPI sector, MultiplayerSession session, List<MultiplayerMessage> msgs) {
        long now = System.currentTimeMillis();
        for (MultiplayerMessage m : msgs) {
            if (m.is(Phase2Protocol.NPC_BATTLE_START)) {
                String id = m.get("id", "");
                if (!id.isEmpty()) hold(sector, id, now);
            } else if (m.is(Phase2Protocol.NPC_BATTLE_RESULT)) {
                queuedResults.add(m);
            }
        }

        // Apply results, unless the Commander is busy with that fleet right now.
        for (MultiplayerMessage m : new ArrayList<MultiplayerMessage>(queuedResults)) {
            String id = m.get("id", "");
            CampaignFleetAPI f = findNpc(sector, id);
            if (f != null && commanderBusyWith(sector, f)) continue;
            queuedResults.remove(m);
            applyResult(sector, m, f);
        }

        // Safety time limit.
        for (String id : new ArrayList<String>(holds.keySet())) {
            Hold h = holds.get(id);
            if (now - h.sinceMs >= HOLD_TIMEOUT_MS) {
                release(id);
                log.info("Multiplayer: released held NPC fleet " + id + " (no result received in time)");
            }
        }

        updateLocksForOfficer(sector, session);
    }

    private void hold(SectorAPI sector, String id, long now) {
        if (holds.containsKey(id)) return;
        CampaignFleetAPI f = findNpc(sector, id);
        if (f == null) return;
        try {
            Boolean prev = f.isDoNotAdvanceAI();
            f.setDoNotAdvanceAI(Boolean.TRUE);
            f.clearAssignments();
            holds.put(id, new Hold(f, prev, now));
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not hold NPC fleet " + id, e);
        }
    }

    private void release(String id) {
        Hold h = holds.remove(id);
        if (h == null) return;
        restore(h);
    }

    private static void restore(Hold h) {
        try {
            if (h.fleet != null) h.fleet.setDoNotAdvanceAI(h.prevNoAI == null ? Boolean.FALSE : h.prevNoAI);
        } catch (RuntimeException e) {
            // fleet may be gone
        }
    }

    private void releaseAllHolds(String why) {
        if (holds.isEmpty()) return;
        int n = holds.size();
        for (Hold h : holds.values()) restore(h);
        holds.clear();
        log.info("Multiplayer: released " + n + " held NPC fleet(s) (" + why + ")");
    }

    private void applyResult(SectorAPI sector, MultiplayerMessage m, CampaignFleetAPI f) {
        String id = m.get("id", "");
        release(id);
        if (f == null) return; // already gone on the Commander
        boolean defeated = m.getBool("defeated", false);
        List<String> left = Phase2Protocol.decodeAbilities(m.get("left", ""));
        String name = m.get("name", "");
        if (name.isEmpty() && f.getName() != null) name = f.getName();
        String fac = m.get("fac", "");
        if (fac.isEmpty()) fac = safeFactionId(f);
        float repDelta = Phase2Protocol.parseRepDelta(m.get("rep", ""));
        long xpDelta = Phase2Protocol.clampSharedXp(m.getLong("xp", 0L));
        boolean wantDebris = m.getBool("debris", defeated);
        LocationAPI battleLoc = null;
        Vector2f battlePos = null;
        try {
            battleLoc = f.getContainingLocation();
            Vector2f fp = f.getLocation();
            if (fp != null) battlePos = new Vector2f(fp.x, fp.y);
        } catch (RuntimeException ex) {
            // ignore
        }
        try {
            if (!f.isInflated()) f.inflateIfNeeded();
            List<FleetMemberAPI> members = new ArrayList<FleetMemberAPI>();
            List<String> keys = new ArrayList<String>();
            for (FleetMemberAPI mem : f.getFleetData().getMembersListCopy()) {
                if (mem == null || mem.isFighterWing()) continue;
                members.add(mem);
                keys.add(NpcMirrorController.variantKeyOf(mem));
            }
            int destroyed;
            if (defeated || left.isEmpty()) {
                destroyed = members.size();
                f.despawn(FleetDespawnReason.DESTROYED_BY_BATTLE, null);
                defeated = true;
            } else {
                List<Integer> remove = Phase2Protocol.casualties(keys, left);
                for (Integer idx : remove) f.getFleetData().removeFleetMember(members.get(idx.intValue()));
                destroyed = remove.size();
                f.forceSync();
                if (f.getFleetData().getMembersListCopy().isEmpty()) {
                    f.despawn(FleetDespawnReason.DESTROYED_BY_BATTLE, null);
                    defeated = true;
                }
            }
            // 0.4.0: Shared Faction Reputation
            float appliedRep = applySharedReputation(sector, fac, repDelta);
            // 0.4.0: Shared Battle XP
            long appliedXp = applySharedXp(sector, xpDelta);
            // 0.4.0: Post-battle salvageable debris field on Commander (synced cleanly back to Officer)
            if ((wantDebris || destroyed > 0) && battleLoc != null && battlePos != null) {
                spawnPostBattleDebris(battleLoc, battlePos, Math.max(1, destroyed));
            }
            String text = Phase2Protocol.battleResultNotice(name, defeated, destroyed, appliedXp, appliedRep);
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                MultiplayerChatUI.recordSystemNotice(text);
                ui.addMessage(text, defeated ? Misc.getPositiveHighlightColor() : Misc.getTextColor());
            }
            log.info("Multiplayer: applied partner battle result for " + id + ": " + text);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not apply the partner's battle result for " + id, e);
        }
    }

    /** Tells the Officer which fleets the Commander is fighting or talking to right now. */
    private void updateLocksForOfficer(SectorAPI sector, MultiplayerSession session) {
        Set<String> busy = new HashSet<String>();
        CampaignFleetAPI pf = sector.getPlayerFleet();
        try {
            BattleAPI b = pf == null ? null : pf.getBattle();
            if (b != null) {
                List<CampaignFleetAPI> all = new ArrayList<CampaignFleetAPI>();
                if (b.hasSnapshots()) all.addAll(b.getSnapshotBothSides());
                all.addAll(b.getBothSides());
                for (CampaignFleetAPI f : all) {
                    if (f != null && NpcMirrorController.isMirrorCandidate(f) && f.getId() != null) busy.add(f.getId());
                }
            }
        } catch (RuntimeException e) {
            // ignore
        }
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (pf != null && ui != null && ui.isShowingDialog()) {
                SectorEntityToken t = pf.getInteractionTarget();
                if (t instanceof CampaignFleetAPI && NpcMirrorController.isMirrorCandidate((CampaignFleetAPI) t)
                        && t.getId() != null) {
                    busy.add(t.getId());
                }
            }
        } catch (RuntimeException e) {
            // ignore
        }
        for (String id : busy) {
            if (sentLocks.add(id)) session.send(Phase2Protocol.battleLockMessage(id, true));
        }
        for (String id : new ArrayList<String>(sentLocks)) {
            if (!busy.contains(id)) {
                sentLocks.remove(id);
                session.send(Phase2Protocol.battleLockMessage(id, false));
            }
        }
    }

    private static boolean commanderBusyWith(SectorAPI sector, CampaignFleetAPI f) {
        try {
            if (f.getBattle() != null) return true;
            CampaignUIAPI ui = sector.getCampaignUI();
            CampaignFleetAPI pf = sector.getPlayerFleet();
            if (pf != null && ui != null && ui.isShowingDialog() && pf.getInteractionTarget() == f) return true;
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    static CampaignFleetAPI findNpc(SectorAPI sector, String id) {
        if (id == null || id.isEmpty()) return null;
        for (LocationAPI loc : NpcMirrorController.allLocations(sector)) {
            for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                if (id.equals(f.getId()) && NpcMirrorController.isMirrorCandidate(f)) return f;
            }
        }
        return null;
    }

    // ====================================================================== helpers

    static List<String> shipKeys(CampaignFleetAPI f) {
        List<String> out = new ArrayList<String>();
        try {
            for (FleetMemberAPI m : f.getFleetData().getMembersListCopy()) {
                if (m == null || m.isFighterWing()) continue;
                out.add(NpcMirrorController.variantKeyOf(m));
            }
        } catch (RuntimeException e) {
            // none
        }
        return out;
    }

    private static BattleAPI safeBattle(CampaignFleetAPI f) {
        try { return f.getBattle(); } catch (RuntimeException e) { return null; }
    }

    private static boolean safePlayerInvolved(BattleAPI b) {
        try { return b.isPlayerInvolved(); } catch (RuntimeException e) { return false; }
    }

    private static String safeFactionId(CampaignFleetAPI f) {
        try {
            if (f == null || f.getFaction() == null || f.getFaction().getId() == null) return "";
            return f.getFaction().getId();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static float safePlayerRel(SectorAPI sector, String factionId) {
        if (sector == null || factionId == null || factionId.isEmpty() || Factions.PLAYER.equals(factionId)) {
            return Float.NaN;
        }
        try {
            FactionAPI fac = sector.getFaction(factionId);
            return fac == null ? Float.NaN : fac.getRelationship(Factions.PLAYER);
        } catch (RuntimeException e) {
            return Float.NaN;
        }
    }

    private static long safePlayerXp(SectorAPI sector) {
        if (sector == null) return -1L;
        try {
            MutableCharacterStatsAPI stats = sector.getPlayerStats();
            return stats == null ? -1L : stats.getXP();
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    private static float applySharedReputation(SectorAPI sector, String factionId, float repDelta) {
        float d = Phase2Protocol.clampRepDelta(repDelta);
        if (d == 0f || sector == null || factionId == null || factionId.isEmpty() || Factions.PLAYER.equals(factionId)) {
            return 0f;
        }
        try {
            FactionAPI fac = sector.getFaction(factionId);
            if (fac == null) return 0f;
            fac.adjustRelationship(Factions.PLAYER, d);
            return d;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not apply shared faction standing for " + factionId, e);
            return 0f;
        }
    }

    private static long applySharedXp(SectorAPI sector, long xpDelta) {
        long xp = Phase2Protocol.clampSharedXp(xpDelta);
        if (xp <= 0L || sector == null) return 0L;
        try {
            MutableCharacterStatsAPI stats = sector.getPlayerStats();
            if (stats == null) return 0L;
            stats.addXP(xp);
            return xp;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not award shared battle XP", e);
            return 0L;
        }
    }

    private static void spawnPostBattleDebris(LocationAPI loc, Vector2f pos, int shipsDestroyed) {
        try {
            float band = Math.min(450f, Math.max(180f, 150f + shipsDestroyed * 25f));
            float density = Math.min(1.5f, Math.max(0.5f, 0.4f + shipsDestroyed * 0.08f));
            DebrisFieldTerrainPlugin.DebrisFieldParams params =
                    new DebrisFieldTerrainPlugin.DebrisFieldParams(band, density, 30f, 0f);
            params.source = DebrisFieldTerrainPlugin.DebrisFieldSource.BATTLE;
            SectorEntityToken debris = Misc.addDebrisField(loc, params, null);
            if (debris != null) {
                debris.setLocation(pos.x, pos.y);
                CustomEntitySyncController.get().markCommanderDirty();
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not spawn post-battle debris field", e);
        }
    }
    private static boolean safeAlive(CampaignFleetAPI f) {
        try { return f.isAlive() && !f.isDespawning(); } catch (RuntimeException e) { return false; }
    }

    // ====================================================================== save hygiene

    /** Before a save: held fleets get their normal behaviour back, so no hold is written into the save. */
    public void beforeSave() {
        saving = true;
        for (Hold h : holds.values()) restore(h);
    }

    /** After a save: fleets still held for the Officer are held again. */
    public void afterSave() {
        saving = false;
        for (Hold h : holds.values()) {
            try { h.fleet.setDoNotAdvanceAI(Boolean.TRUE); } catch (RuntimeException e) { /* gone */ }
        }
    }

    public void onLoad() {
        resetAll();
    }

    public void resetAll() {
        releaseAllHolds("campaign loaded");
        fights.clear();
        lockedByCommander.clear();
        queuedResults.clear();
        sentLocks.clear();
        saving = false;
        linkEnded = false;
    }
}
