package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.combat.BattleCreationContext;
import com.fs.starfarer.api.fleet.FleetGoal;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.6.0: game side of live battles fought together.
 *
 * Campaign map:
 *  - notices when you start fighting a computer fleet, so your partner can join;
 *  - handles invites, join requests and player battle challenges;
 *  - starts the live battle on the joining player's screen and for both players in a player battle.
 * Battle screen: messages keep flowing through {@link #tickMessages}.
 */
public final class LiveCombatGame {
    private static final Logger log = Global.getLogger(LiveCombatGame.class);
    private static String activeEnemyFleetId = "";
    /** 0.10.0: Maps Joiner's local enemy FleetMemberAPI.getId() -> Authority's canonical enemy key ("e_<hostId>"). */
    private static final java.util.Map<String, String> canonicalEnemyKeys = new java.util.LinkedHashMap<String, String>();
    /** 0.10.0: Native Starsector BattleAPI used for authentic vanilla campaign skirmish visuals while partners fight an NPC. */
    private static BattleAPI visualSkirmishBattle = null;
    private static final java.util.Set<CampaignFleetAPI> visualSkirmishPartners = new java.util.LinkedHashSet<CampaignFleetAPI>();
    private static CampaignFleetAPI visualSkirmishEnemy = null; // nplayer-ok: single enemy fleet in the active campaign skirmish visual
    private static float[] visualSkirmishEnemyPin = null;

    static void registerEnemyKeyMapping(String localMemberId, String canonicalKey) {
        if (localMemberId != null && !localMemberId.isEmpty() && canonicalKey != null && !canonicalKey.isEmpty()) {
            canonicalEnemyKeys.put(localMemberId, canonicalKey);
        }
    }

    static String canonicalEnemyKeyFor(String localMemberId) {
        if (localMemberId == null || localMemberId.isEmpty()) return null;
        return canonicalEnemyKeys.get(localMemberId);
    }

    static void clearEnemyKeyMappings() {
        canonicalEnemyKeys.clear();
    }

    /** True when the given BattleAPI is our visual-only campaign skirmish battle (auto-resolve must be skipped). */
    public static boolean isVisualSkirmishBattle(BattleAPI b) {
        return b != null && b == visualSkirmishBattle;
    }

    /** Pure: native BattleAPI skirmish visuals are only safe for mobile NPC fleets, never orbital stations. */
    public static boolean shouldCreateNativeSkirmishBattle(boolean enemyIsStation) {
        return !enemyIsStation;
    }

    /** True when the given partner stand-in fleet is currently anchored beside an active co-op battle target (fleet or station). */
    public static boolean isVisualSkirmishPartner(CampaignFleetAPI f) {
        return f != null && visualSkirmishPartners.contains(f)
                && visualSkirmishEnemy != null && visualSkirmishEnemy.isAlive()
                && (visualSkirmishBattle == null || !visualSkirmishBattle.isDone());
    }

    /** Maximum distance we will snap a partner stand-in beside a station (never teleport across a star system). */
    public static final float MAX_STATION_SKIRMISH_SNAP_DIST = 600f;

    /** Pure: safe skirmish anchor distance so partner stand-ins never overlap an orbital station's click hitbox. */
    public static float computeSkirmishAnchorDistance(boolean enemyIsStation, float enemyRadius, float allyRadius) {
        if (enemyIsStation) {
            return Math.max(125f, Math.max(0f, enemyRadius) + Math.max(0f, allyRadius) + 50f);
        }
        return 65f;
    }

    /**
     * Pure: computes authoritative campaign skirmish anchor coordinates {@code {allyX, allyY, enemyX, enemyY}}.
     *
     * For mobile NPC fleets, the fighting partner's synced coordinates are authoritative — never teleport
     * the partner stand-in across the star system to a drifted local NPC copy (which would yank following
     * Own-Fleet guests back toward spawn!). Instead, keep the partner stand-in in place and pin the mobile
     * NPC enemy beside the partner at {@code targetDist}.
     *
     * For orbital stations, the station keeps its orbital position and the partner stand-in is only nudged
     * to {@code targetDist} when already within {@link #MAX_STATION_SKIRMISH_SNAP_DIST}.
     */
    public static float[] computeSkirmishAnchorPositions(
            boolean enemyIsStation,
            float allyX, float allyY,
            float enemyX, float enemyY,
            float targetDist) {
        float dx = enemyX - allyX;
        float dy = enemyY - allyY;
        float distSq = dx * dx + dy * dy;
        float minD = targetDist * 0.75f;
        float maxD = targetDist * 1.35f;
        if (!enemyIsStation) {
            float outEnemyX = enemyX;
            float outEnemyY = enemyY;
            if (distSq > maxD * maxD || distSq < minD * minD) {
                float len = (float) Math.sqrt(distSq);
                float ox = len > 1f ? (dx / len) * targetDist : targetDist;
                float oy = len > 1f ? (dy / len) * targetDist : 0f;
                outEnemyX = allyX + ox;
                outEnemyY = allyY + oy;
            }
            return new float[] { allyX, allyY, outEnemyX, outEnemyY };
        }
        float outAllyX = allyX;
        float outAllyY = allyY;
        float maxSnapSq = MAX_STATION_SKIRMISH_SNAP_DIST * MAX_STATION_SKIRMISH_SNAP_DIST;
        if (distSq <= maxSnapSq && (distSq > maxD * maxD || distSq < minD * minD)) {
            float len = (float) Math.sqrt(distSq);
            float ox = len > 1f ? (-dx / len) * targetDist : -targetDist;
            float oy = len > 1f ? (-dy / len) * targetDist : 0f;
            outAllyX = enemyX + ox;
            outAllyY = enemyY + oy;
        }
        return new float[] { outAllyX, outAllyY, enemyX, enemyY };
    }

    /** Keeps the fighting partner stand-in fleet anchored next to their enemy/station without cross-system teleports. */
    private static void anchorPartnerToEnemy(CampaignFleetAPI ally, CampaignFleetAPI enemy) {
        try {
            if (ally == null || enemy == null || ally.getLocation() == null || enemy.getLocation() == null) return;
            boolean station = enemy.isStationMode();
            float targetDist = computeSkirmishAnchorDistance(station, enemy.getRadius(), ally.getRadius());
            float[] anchored = computeSkirmishAnchorPositions(
                    station,
                    ally.getLocation().x, ally.getLocation().y,
                    enemy.getLocation().x, enemy.getLocation().y,
                    targetDist);
            if (station) {
                ally.setLocation(anchored[0], anchored[1]);
            }
            ally.setVelocity(0f, 0f);
            ally.setMoveDestination(ally.getLocation().x, ally.getLocation().y);
            float angle = Misc.getAngleInDegrees(ally.getLocation(), enemy.getLocation());
            ally.setFacing(angle);
        } catch (RuntimeException ignored) {}
    }

    /**
     * 0.10.1: Drives Starsector's genuine native BattleAPI campaign skirmish animation ONLY while the partner
     * is actually in live combat (never while merely in encounter dialogue), with auto-resolve disabled via
     * MultiplayerCampaignPlugin.pickBattleAutoresolverPlugin and the partner stand-in anchored beside the enemy.
     */
    private static void syncCampaignSkirmishVisual(SectorAPI sector) {
        CampaignFleetAPI[] pair = activeCampaignBattleVisualFleets(sector);
        if (pair == null || pair.length < 2) {
            clearCampaignSkirmishVisual();
            return;
        }
        CampaignFleetAPI primaryAlly = pair[0];
        CampaignFleetAPI enemy = pair[1];
        // Pin mobile engaged enemy fleets beside the fighting partner's authoritative coordinates so
        // drifted local NPC copies never yank the Host stand-in (and following Own-Fleet guests) away;
        // never pin orbital station-mode fleets (they must keep orbiting their planet naturally).
        try {
            if (shouldPinSkirmishEnemy(enemy.isStationMode())) {
                if (visualSkirmishEnemy != enemy || visualSkirmishEnemyPin == null) {
                    if (primaryAlly.getLocation() != null && enemy.getLocation() != null) {
                        float targetDist = computeSkirmishAnchorDistance(false, enemy.getRadius(), primaryAlly.getRadius());
                        float[] anchored = computeSkirmishAnchorPositions(
                                false,
                                primaryAlly.getLocation().x, primaryAlly.getLocation().y,
                                enemy.getLocation().x, enemy.getLocation().y,
                                targetDist);
                        visualSkirmishEnemyPin = new float[] { anchored[2], anchored[3] };
                    }
                }
                if (visualSkirmishEnemyPin != null) {
                    enemy.setLocation(visualSkirmishEnemyPin[0], visualSkirmishEnemyPin[1]);
                    enemy.setMoveDestination(visualSkirmishEnemyPin[0], visualSkirmishEnemyPin[1]);
                }
                enemy.setVelocity(0f, 0f);
                enemy.setDoNotAdvanceAI(Boolean.TRUE);
            } else {
                visualSkirmishEnemyPin = null;
            }
        } catch (RuntimeException ignored) {}

        // Anchor ALL participating partner stand-ins in this location beside the pinned enemy fleet.
        List<CampaignFleetAPI> allies = new ArrayList<CampaignFleetAPI>();
        allies.add(primaryAlly);
        try {
            LiveCombatController lc = LiveCombatController.get();
            for (CombatProtocol.Participant part : lc.getParticipants()) {
                String pid = part == null ? "" : part.peerId;
                CampaignFleetAPI standIn = partnerStandIn(sector, pid);
                if (standIn != null && standIn.isAlive() && standIn != primaryAlly
                        && standIn.getContainingLocation() == enemy.getContainingLocation()
                        && !allies.contains(standIn)) {
                    allies.add(standIn);
                }
            }
        } catch (RuntimeException ignored) {}
        // Also anchor any other remote peer whose live status is "In Combat" in this location (e.g. before CB_PARTICIPANTS arrives).
        try {
            for (MultiplayerSession.RemotePeer rp : MultiplayerSession.get().getRemotePeers()) {
                if (rp == null || rp.lastState == null) continue;
                String st = rp.lastState.get("status", "");
                if (!LocalFleetState.IN_COMBAT.equalsIgnoreCase(st)) continue;
                CampaignFleetAPI standIn = partnerStandIn(sector, rp.id);
                if (standIn == null || !standIn.isAlive() || allies.contains(standIn)) continue;
                if (standIn.getContainingLocation() != enemy.getContainingLocation()) continue;
                allies.add(standIn);
            }
        } catch (RuntimeException ignored) {}
        for (int i = 0; i < allies.size(); i++) {
            anchorPartnerToEnemy(allies.get(i), enemy);
        }

        if (!shouldCreateNativeSkirmishBattle(enemy.isStationMode())) {
            // Orbital stations must never get a native BattleAPI (it lets the station destroy the stand-in
            // and pulls players who click the station into a fake instant-defeat vanilla battle).
            if (visualSkirmishBattle != null) clearCampaignSkirmishVisual();
            visualSkirmishPartners.clear();
            visualSkirmishPartners.addAll(allies);
            visualSkirmishEnemy = enemy;
            return;
        }

        if (visualSkirmishBattle != null && !visualSkirmishBattle.isDone() && visualSkirmishEnemy == enemy) {
            visualSkirmishPartners.clear();
            visualSkirmishPartners.addAll(allies);
            return;
        }
        clearCampaignSkirmishVisual();
        try {
            if (primaryAlly.getBattle() == null && enemy.getBattle() == null) {
                visualSkirmishBattle = Global.getFactory().createBattle(primaryAlly, enemy);
                visualSkirmishPartners.clear();
                visualSkirmishPartners.addAll(allies);
                visualSkirmishEnemy = enemy;
                if (enemy.getLocation() != null) {
                    visualSkirmishEnemyPin = new float[] { enemy.getLocation().x, enemy.getLocation().y };
                }
                log.info("Multiplayer: created campaign skirmish visual between " + primaryAlly.getName() + " and " + enemy.getName());
            }
        } catch (RuntimeException ignored) {
            clearCampaignSkirmishVisual();
        }
    }

    private static void clearCampaignSkirmishVisual() {
        boolean had = visualSkirmishBattle != null;
        CampaignFleetAPI prevEnemy = visualSkirmishEnemy;
        try {
            if (visualSkirmishBattle != null && !visualSkirmishBattle.isDone()) {
                for (CampaignFleetAPI p : new ArrayList<CampaignFleetAPI>(visualSkirmishPartners)) {
                    if (p != null && visualSkirmishBattle.isInvolved(p)) {
                        visualSkirmishBattle.leave(p, false);
                    }
                }
                if (prevEnemy != null && visualSkirmishBattle.isInvolved(prevEnemy)) {
                    visualSkirmishBattle.leave(prevEnemy, false);
                }
                visualSkirmishBattle.finish(BattleAPI.BattleSide.NO_JOIN, false);
            }
            if (prevEnemy != null && prevEnemy.isAlive()) {
                String fid = prevEnemy.getId() == null ? "" : prevEnemy.getId();
                if (!NpcMirrorController.get().isFleetDialogueHeld(fid)) {
                    prevEnemy.setDoNotAdvanceAI(Boolean.FALSE);
                }
            }
        } catch (RuntimeException ignored) {
        } finally {
            if (had) log.info("Multiplayer: cleared campaign skirmish visual");
            visualSkirmishBattle = null;
            visualSkirmishPartners.clear();
            visualSkirmishEnemy = null;
            visualSkirmishEnemyPin = null;
        }
    }
    public static String getActiveEnemyFleetId() { return activeEnemyFleetId == null ? "" : activeEnemyFleetId; }

    /** Pure: mobile enemy fleets are pinned during skirmish visuals; orbital station fleets keep orbiting. */
    public static boolean shouldPinSkirmishEnemy(boolean isStationMode) {
        return !isStationMode;
    }

    private static boolean wasInBattle = false;
    private static boolean wasInCombat = false;
    private static boolean announcedLiveCombat = false;
    private static boolean pendingPvpLaunch = false;
    private static boolean pendingJoinLaunch = false;
    private static long launchWaitSinceMs = 0;
    /** Grace window after startBattleAgainst() while Starsector transitions from CAMPAIGN to COMBAT. */
    private static long joinLaunchGraceUntilMs = 0L;
    private static String enemyRosterSentFor = null;
    private static String enemyRosterLastEncodedSent = "";
    private static String cachedEnemyBattleId = null;
    private static String cachedEnemyEncoded = "";
    private static SimPvpSnapshot pendingSimPvpSnapshot = null;
    private static boolean simPvpEnteredCombat = false;

    /** 0.7.6: Pre-battle fleet snapshot used to fully restore ships, hull, CR, crew, and cargo after Simulated PvP. */
    private static final class SimPvpSnapshot {
        final String fleetRecord;
        final java.util.Map<String, Float> hullByNameHull = new java.util.HashMap<String, Float>();
        final java.util.Map<String, Float> crByNameHull = new java.util.HashMap<String, Float>();
        final java.util.Map<String, com.fs.starfarer.api.characters.PersonAPI> captainByNameHull =
                new java.util.HashMap<String, com.fs.starfarer.api.characters.PersonAPI>();
        final String flagshipKey;
        SimPvpSnapshot(String fleetRecord, String flagshipKey) {
            this.fleetRecord = fleetRecord;
            this.flagshipKey = flagshipKey;
        }
    }

    /** Pure helper: never restore Simulated PvP snapshot before combat actually starts (or launch grace expires). */
    static boolean shouldRestoreSimPvpNow(boolean enteredCombat, long nowMs, long launchGraceUntilMs) {
        return enteredCombat || nowMs >= launchGraceUntilMs;
    }

    private static String simKey(FleetMemberAPI m) {
        return (m.getHullId() == null ? "" : m.getHullId()) + "|" + (m.getShipName() == null ? "" : m.getShipName());
    }

    private static void captureSimPvpSnapshot(SectorAPI sector) {
        try {
            CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            if (me == null) return;
            String rec = GuestFleetController.capture();
            if (rec == null || rec.isEmpty()) return;
            String flag = "";
            SimPvpSnapshot snap = new SimPvpSnapshot(rec, "");
            for (FleetMemberAPI m : me.getFleetData().getMembersListCopy()) {
                if (m == null || m.isFighterWing()) continue;
                String k = simKey(m);
                if (m.isFlagship()) flag = k;
                if (m.getStatus() != null) snap.hullByNameHull.put(k, Float.valueOf(m.getStatus().getHullFraction()));
                if (m.getRepairTracker() != null) snap.crByNameHull.put(k, Float.valueOf(m.getRepairTracker().getBaseCR()));
                if (m.getCaptain() != null && !m.getCaptain().isDefault()) snap.captainByNameHull.put(k, m.getCaptain());
            }
            SimPvpSnapshot finalSnap = new SimPvpSnapshot(rec, flag);
            finalSnap.hullByNameHull.putAll(snap.hullByNameHull);
            finalSnap.crByNameHull.putAll(snap.crByNameHull);
            finalSnap.captainByNameHull.putAll(snap.captainByNameHull);
            pendingSimPvpSnapshot = finalSnap;
            simPvpEnteredCombat = false;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not snapshot fleet before Simulated PvP", e);
        }
    }

    private static void restoreSimPvpSnapshotIfPending(SectorAPI sector) {
        SimPvpSnapshot snap = pendingSimPvpSnapshot;
        if (snap == null || sector == null) return;
        pendingSimPvpSnapshot = null;
        simPvpEnteredCombat = false;
        try {
            if (GuestFleetController.apply(snap.fleetRecord)) {
                CampaignFleetAPI me = sector.getPlayerFleet();
                if (me != null && me.getFleetData() != null) {
                    FleetMemberAPI flag = null;
                    for (FleetMemberAPI m : me.getFleetData().getMembersListCopy()) {
                        if (m == null || m.isFighterWing()) continue;
                        String k = simKey(m);
                        Float hull = snap.hullByNameHull.get(k);
                        if (hull != null && m.getStatus() != null) m.getStatus().setHullFraction(hull.floatValue());
                        Float cr = snap.crByNameHull.get(k);
                        if (cr != null && m.getRepairTracker() != null) m.getRepairTracker().setCR(cr.floatValue());
                        com.fs.starfarer.api.characters.PersonAPI cap = snap.captainByNameHull.get(k);
                        if (cap != null) m.setCaptain(cap);
                        if (k.equals(snap.flagshipKey)) flag = m;
                    }
                    if (flag != null) me.getFleetData().setFlagship(flag);
                }
                CampaignUIAPI ui = sector.getCampaignUI();
                if (ui != null) {
                    MultiplayerChatUI.recordSystemNotice("Simulated PvP Battle complete — your fleet, crew, and combat readiness have been restored.");
                    ui.addMessage("Multiplayer: Simulated PvP Battle complete — your fleet, crew, and combat readiness have been restored.",
                            Misc.getPositiveHighlightColor());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not restore fleet after Simulated PvP", e);
        }
    }
    /** Challenge (battle id) for which the automatic Accept / Decline window was already opened. */
    private static String pvpPopupShownFor = null;
    /** 0.7.1: Briefly holds the player's fleet still after PvP dialog button clicks so click-through never sends it flying. */
    private static long freezeFleetUntilMs = 0L;

    public static void freezeLocalFleetBriefly() {
        freezeFleetUntilMs = System.currentTimeMillis() + 300L;
        zeroPlayerFleetMotion();
    }

    private static void zeroPlayerFleetMotion() {
        try {
            SectorAPI s = Global.getSector();
            CampaignFleetAPI me = s == null ? null : s.getPlayerFleet();
            if (me != null && me.getLocation() != null) {
                me.setMoveDestination(me.getLocation().x, me.getLocation().y);
                if (me.getVelocity() != null) me.getVelocity().set(0f, 0f);
            }
        } catch (RuntimeException ignored) {}
    }


    /**
     * 0.7.6: Called from LiveCombatPlugin inside GameState.COMBAT so co-op battles announce CB_OPEN
     * and transmit CB_ENEMY even when Starsector transitions straight from FleetInteractionDialog into
     * COMBAT without another campaign tick.
     */
    /** Pure gate: hold co-op battle announcement until Host confirms initial ship deployment. */
    public static boolean isInitialDeploymentConfirmed(boolean showingDeploymentDialog, int deployedFriendlyShips) {
        return !showingDeploymentDialog && deployedFriendlyShips > 0;
    }

    /** Returns true once the Host has closed the initial deployment picker and deployed >= 1 friendly ship. */
    public static boolean isInitialDeploymentConfirmed(com.fs.starfarer.api.combat.CombatEngineAPI engine) {
        if (engine == null) return false;
        boolean showingDialog = false;
        try {
            if (engine.getCombatUI() != null) {
                showingDialog = engine.getCombatUI().isShowingDeploymentDialog();
            }
        } catch (RuntimeException e) { log.debug("Multiplayer: deployment dialog probe skipped: " + e.getMessage()); }
        int deployedFriendly = 0;
        try {
            com.fs.starfarer.api.combat.CombatFleetManagerAPI fm =
                    engine.getFleetManager(com.fs.starfarer.api.mission.FleetSide.PLAYER);
            if (fm != null && fm.getDeployedCopy() != null) {
                deployedFriendly = fm.getDeployedCopy().size();
            }
        } catch (RuntimeException e) { log.debug("Multiplayer: deployed fleet count skipped: " + e.getMessage()); }
        if (deployedFriendly == 0) {
            try {
                for (com.fs.starfarer.api.combat.ShipAPI s : engine.getShips()) {
                    if (s != null && s.getOwner() == 0 && !s.isFighter() && !s.isShuttlePod() && !s.isHulk()) {
                        deployedFriendly++;
                    }
                }
            } catch (RuntimeException e) { log.debug("Multiplayer: deployed ship scan skipped: " + e.getMessage()); }
        }
        return isInitialDeploymentConfirmed(showingDialog, deployedFriendly);
    }

    /**
     * Pure: true only when an ENDED battle on the controller belongs to an earlier combat screen
     * (so it is safe to clear before announcing a new battle), never when it is the battle this
     * combat screen is still inside (whose remote CB_END or PvP concede has not finished exiting yet).
     */
    public static boolean shouldClearStaleEndedBattleInCombat(LiveCombatController.Phase phase,
                                                              boolean combatOver,
                                                              String controllerBattleId,
                                                              String currentScreenBattleId) {
        if (phase != LiveCombatController.Phase.ENDED || combatOver) return false;
        if (controllerBattleId == null || controllerBattleId.isEmpty()) return true;
        return currentScreenBattleId == null || !currentScreenBattleId.equals(controllerBattleId);
    }

    static void ensureCoopBattleAnnouncedInCombat(MultiplayerSession session, LiveCombatController c,
                                                  com.fs.starfarer.api.combat.CombatEngineAPI engine) {
        if (session == null || !session.isLinked() || c == null || engine == null) return;
        if (!engine.isInCampaign() || engine.isSimulation() || engine.isMission()) return;
        try {
            CampaignFleetAPI me = Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
            if (me == null) return;
            if (shouldClearStaleEndedBattleInCombat(c.getPhase(), engine.isCombatOver(),
                    c.getBattleId(), LiveCombatPlugin.currentScreenBattleId())) {
                c.finishBattle();
            }
            BattleAPI battle = me.getBattle();
            if (c.getPhase() == LiveCombatController.Phase.IDLE && battle != null && !battleInvolvesPartner(battle)) {
                if (!isInitialDeploymentConfirmed(engine)) {
                    return;
                }
                // Flush any faction hostility change (e.g. Engage Star Fortress) immediately so peers don't get stale warnings.
                FactionRepSyncController.get().pollNow();
                String enemy = enemyName(battle, me);
                activeEnemyFleetId = enemyId(battle, me);
                String mid = enemyMarketId(battle, me);
                if (c.announceCoopBattle(LocalFleetState.locationId(me.getContainingLocation()), enemy, activeEnemyFleetId, mid,
                        true, sender(), System.currentTimeMillis())) {
                    LiveCombatPlugin.bindCurrentScreenBattleId(c.getBattleId());
                    log.info("Multiplayer: announced live co-op battle " + c.getBattleId() + " vs " + enemy
                            + " (eid=" + activeEnemyFleetId + ", mid=" + mid + ")");
                }
            }
            if (!c.isPvp() && c.isAuthority()
                    && (c.getPhase() == LiveCombatController.Phase.HOSTING_COOP || c.isInLiveBattle())) {
                sendEnemyRosterIfNeeded(session, c);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: ensureCoopBattleAnnouncedInCombat error", e);
        }
    }

    /** Battle authority: captures and sends which computer ships are in the co-op battle (works in both campaign & COMBAT). */
    static void sendEnemyRosterIfNeeded(MultiplayerSession session, LiveCombatController c) {
        if (session == null || !session.isLinked() || c == null || c.isPvp() || c.getBattleId() == null) return;
        boolean resend = c.consumeEnemyRosterResendNeeded();
        // Already sent for this battle: still re-encode below and re-send only if the enemy side changed.
        boolean alreadySent = !resend && c.getBattleId().equals(enemyRosterSentFor);
        try {
            String encoded = "";
            CampaignFleetAPI me = Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
            BattleAPI b = me == null ? null : me.getBattle();
            if (b != null) {
                List<FleetMemberAPI> enemy = new ArrayList<FleetMemberAPI>();
                BattleAPI.BattleSide side = b.pickSide(me);
                List<CampaignFleetAPI> other = side == BattleAPI.BattleSide.ONE ? b.getSideTwo() : b.getSideOne();
                for (CampaignFleetAPI f : other) {
                    if (f == null || f.isPlayerFleet() || PartnerInteractionDialogPlugin.isPartnerFleet(f)) continue;
                    if (f.getId() != null && !f.getId().isEmpty()) activeEnemyFleetId = f.getId();
                    enemy.addAll(f.getFleetData().getMembersListCopy());
                }
                // Station defense drones (e.g. Ravelins) are launched inside combat and are not campaign battle
                // members, so add every live enemy ship the initiator sees in combat to the shared enemy roster.
                List<CombatProtocol.RosterShip> liveEnemy = LiveCombatPlugin.captureLiveEnemyRosterExtras(enemy);
                if (!enemy.isEmpty() || !liveEnemy.isEmpty()) {
                    List<CombatProtocol.RosterShip> all = new ArrayList<CombatProtocol.RosterShip>(LiveCombatPlugin.rosterOf(enemy, "e_"));
                    all.addAll(liveEnemy);
                    encoded = CombatProtocol.encodeRoster(all);
                    cachedEnemyBattleId = c.getBattleId();
                    cachedEnemyEncoded = encoded;
                }
            }
            if (encoded.isEmpty() && c.getBattleId().equals(cachedEnemyBattleId)) {
                encoded = cachedEnemyEncoded;
            }
            if (encoded.isEmpty()) return;
            // Station battles pull defending fleets into the enemy side after the first roster went out;
            // re-send whenever the enemy side's ship list changes so joiners can mirror every defender.
            if (!resend && c.getBattleId().equals(enemyRosterSentFor)
                    && encoded.equals(enemyRosterLastEncodedSent)) return;
            session.send(CombatProtocol.msg(CombatProtocol.CB_ENEMY, c.getBattleId()).put("side", 1)
                    .put("ships", encoded));
            enemyRosterLastEncodedSent = encoded;
            enemyRosterSentFor = c.getBattleId();
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not send the enemy ship list", e);
        }
    }

    private LiveCombatGame() {}

    static LiveCombatController.Sender sender() {
        return new LiveCombatController.Sender() {
            public void send(MultiplayerMessage m) { MultiplayerSession.get().send(m); }
        };
    }

    /** Handles live battle messages. Runs on the campaign map and during battles. */
    public static void tickMessages(MultiplayerSession session) {
        LiveCombatController c = LiveCombatController.get();
        if (session != null && session.isLinked()) {
            c.setLocalIdentity(session.localPeerId(), MultiplayerSession.localPlayerDisplayName());
        }
        c.setLocalRiderMode(RiderFleetController.get().isLocalRider());
        LiveCombatController.Phase before = c.getPhase();
        long now = System.currentTimeMillis();
        for (MultiplayerMessage m : session.drainLiveCombatUpdates()) {
            c.handle(m, sender(), now);
        }
        c.advance(session.getLinkEndSerial(), session.isLinked(), sender(), now);
        LiveCombatController.Phase after = c.getPhase();
        // The player who accepts a challenge agrees to the battle from inside the dialog click, which
        // happens between two checks, so the phase is already IN_BATTLE in both "before" and "after".
        // The controller's one-time launch request catches that case on both sides.
        boolean requested = c.consumeLaunchRequested();
        boolean entered = before != LiveCombatController.Phase.IN_BATTLE && after == LiveCombatController.Phase.IN_BATTLE;
        if ((requested || entered) && after == LiveCombatController.Phase.IN_BATTLE) {
            launchWaitSinceMs = System.currentTimeMillis();
            if (c.isPvp()) pendingPvpLaunch = true;
            else if (!c.isAuthority()) pendingJoinLaunch = true;
        }
        if (after == LiveCombatController.Phase.IDLE) {
            // Battle was cancelled, declined or cleared: forget any launch that is still waiting.
            pendingPvpLaunch = false;
            pendingJoinLaunch = false;
        }
    }

    /** True when a launch decided here would start a player battle on this screen. For tests. */
    public static boolean shouldLaunchPvp(LiveCombatController.Phase before, LiveCombatController.Phase after,
                                   boolean launchRequested, boolean pvp) {
        if (!pvp || after != LiveCombatController.Phase.IN_BATTLE) return false;
        return launchRequested || before != LiveCombatController.Phase.IN_BATTLE;
    }

    /** Campaign loop. */
    public static void advanceCampaign() {
        if (System.currentTimeMillis() < freezeFleetUntilMs) zeroPlayerFleetMotion();
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        LiveCombatController c = LiveCombatController.get();
        tickMessages(session);

        GameState state = Global.getSettings().getCurrentState();
        boolean inCombat = state == GameState.COMBAT;
        boolean onCampaignMap = state == GameState.CAMPAIGN;
        CampaignFleetAPI me = sector.getPlayerFleet();
        BattleAPI battle = null;
        try { battle = me == null ? null : me.getBattle(); } catch (RuntimeException e) { battle = null; }
        boolean localDialogBusy = false;
        try {
            localDialogBusy = sector.getCampaignUI() != null && sector.getCampaignUI().isShowingDialog() && battle != null;
        } catch (RuntimeException ignored) {}
        c.setLocalBusyForPvp(inCombat || localDialogBusy);

        // Flush faction reputation changes immediately while in an encounter dialog so hostility syncs before combat.
        if (battle != null && session.isLinked()) {
            FactionRepSyncController.get().pollNow();
        }

        if (battle != null && battle.isPlayerInvolved()) {
            try {
                for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(battle.getPlayerSide())) {
                    if (f != null && !f.isPlayerFleet() && PartnerInteractionDialogPlugin.isPartnerFleet(f)) {
                        battle.leave(f, false);
                    }
                }
            } catch (RuntimeException ignored) {}
        }
        boolean fighting = battle != null && battle.isPlayerInvolved();
        boolean showingCampaignDialog = false;
        try {
            showingCampaignDialog = sector.getCampaignUI() != null && sector.getCampaignUI().isShowingDialog();
        } catch (RuntimeException ignored) {} // PARITY-SIGNED-OFF: 2026-12-30 dialog probe is best-effort; a failure leaves showingCampaignDialog false
        boolean battleDone = !fighting;
        if (fighting) {
            try { battleDone = battle.isDone(); } catch (RuntimeException ignored) {} // PARITY-SIGNED-OFF: 2026-12-30 battle-done probe is best-effort; a failure keeps the previous battleDone value
        }
        boolean inPostBattleDialog = showingCampaignDialog && fighting && !battleDone;

        // The moment the Co-op battle authority leaves the combat screen (e.g. entering post-battle
        // summary, recovery, pursuit choice, or fleet-scattered respawn), ensure CB_END is sent for
        // Ride-Along/Spectator peers and reset combat state so any subsequent pursuit round announces
        // cleanly with a fresh battleId. Never alters Own-Fleet-only battles or preempts real aftermath.
        if (wasInCombat && !inCombat && c.isAuthority() && !c.isPvp() && session.isLinked()
                && c.getBattleId() != null
                && (c.getPhase() == LiveCombatController.Phase.IN_BATTLE
                    || c.getPhase() == LiveCombatController.Phase.HOSTING_COOP)
                && c.hasActiveRiderOrSpectatorParticipants()
                && (!c.hasActiveOwnFleetCoopGuests() || c.wasAuthorityCombatOver(c.getBattleId()))) {
            String exitingBid = c.getBattleId();
            if (c.markAuthorityEndSent(exitingBid)) {
                CombatProtocol.Aftermath af = c.getLastBattleAftermath();
                if (af == null) {
                    af = new CombatProtocol.Aftermath();
                    af.enemyId = activeEnemyFleetId;
                }
                session.send(CombatProtocol.endMessage(exitingBid, af));
                log.info("Multiplayer: combat authority_end_sent | battleId=" + exitingBid + " reason=exited_combat");
            }
            if (c.wasAuthorityEndSent(exitingBid)) {
                c.finishBattle();
                announcedLiveCombat = false;
            }
        }

        // Clear a battle that got stuck, so later invites and challenges are not refused.
        boolean spectatorDialogBlockingEntry = session.isLocalSpectator() && pendingJoinLaunch && showingCampaignDialog;
        if (c.checkBattleWatchdog(inCombat, onCampaignMap, spectatorDialogBlockingEntry, inPostBattleDialog,
                System.currentTimeMillis(), sender(), session.isLinked())) {
            pendingPvpLaunch = false;
            pendingJoinLaunch = false;
            cleanupTempFleets();
        }
        if (!inCombat && onCampaignMap && !pendingPvpLaunch && !pendingJoinLaunch && System.currentTimeMillis() >= joinLaunchGraceUntilMs) {
            PartnerFleetController.restorePartnerFleetsAfterBattle();
        }
        if (!inCombat && onCampaignMap) {
            syncCampaignSkirmishVisual(sector);
        } else {
            clearCampaignSkirmishVisual();
        }

        // Only announce co-op battles once actually in live combat (never while merely in encounter dialogue).
        // Gate on !announcedLiveCombat (not !wasInBattle) so spending time in a pre-battle encounter dialog
        // (e.g. Hegemony Battle Station) never suppresses CB_INVITE when live combat starts.
        if (inCombat && fighting && !announcedLiveCombat && session.isLinked() && c.getPhase() == LiveCombatController.Phase.IDLE
                && !battleInvolvesPartner(battle)
                && isInitialDeploymentConfirmed(Global.getCombatEngine())) {
            FactionRepSyncController.get().pollNow();
            String enemy = enemyName(battle, me);
            activeEnemyFleetId = enemyId(battle, me);
            String mid = enemyMarketId(battle, me);
            if (c.announceCoopBattle(LocalFleetState.locationId(me.getContainingLocation()), enemy, activeEnemyFleetId, mid,
                    true, sender(), System.currentTimeMillis())) {
                announcedLiveCombat = true;
                log.info("Multiplayer: announced co-op battle " + c.getBattleId() + " vs " + enemy + " (eid=" + activeEnemyFleetId + ", mid=" + mid + ")");
                sendEnemyRosterIfNeeded(session, c);
            }
        }
        if (!inCombat && !fighting) {
            announcedLiveCombat = false;
        }
        if (inCombat && pendingSimPvpSnapshot != null) {
            simPvpEnteredCombat = true;
        }
        if (!inCombat && onCampaignMap && pendingSimPvpSnapshot != null && !pendingPvpLaunch
                && shouldRestoreSimPvpNow(simPvpEnteredCombat, System.currentTimeMillis(), joinLaunchGraceUntilMs)) {
            restoreSimPvpSnapshotIfPending(sector);
            cleanupTempFleets();
        }
        if (!inCombat && onCampaignMap && c.getPhase() == LiveCombatController.Phase.ENDED) {
            c.finishBattle();
            pvpPopupShownFor = null;
            cleanupTempFleets();
        }
        if (!fighting && wasInBattle && !inCombat) {
            String finishedBattleId = c.getBattleId();
            if (c.isAuthority() && session.isLinked() && c.getPhase() == LiveCombatController.Phase.IN_BATTLE
                    && c.markAuthorityEndSent(finishedBattleId)) {
                CombatProtocol.Aftermath af = new CombatProtocol.Aftermath();
                af.enemyId = activeEnemyFleetId;
                session.send(CombatProtocol.endMessage(c.getBattleId(), af));
            }
            SharedFleetMirrorController.get().restoreMirroredShipsAfterRiderBattle(sector);
            if (RiderFleetController.get().isLocalRider()) {
                RiderFleetController.get().sendPostBattleResult(sector, finishedBattleId);
            }
            if (!c.isPvp() && session.isLinked() && me != null && me.getContainingLocation() != null) {
                SharedMissionController.get().reportCrossRegionObjectiveComplete(
                        session, LocalFleetState.locationId(me.getContainingLocation()),
                        c.getEnemyName() != null ? c.getEnemyName() : "");
            }
            log.info("Multiplayer: combat end | battleId=" + finishedBattleId
                    + " mode=" + (c.isPvp() ? "pvp" : "coop") + " reason=returned");
            LiveCombatPlugin.flushFinalShipStatesIfActive();
            WorldDriftChecksumController.get().noteGraceWindow("combat-return");
            c.coopBattleOver(sender(), session.isLinked());
            c.finishBattle();
            pvpPopupShownFor = null;
            cleanupTempFleets();
        }
        // Cleanly reset any lingering ENDED / stale IN_BATTLE state once back on campaign map so
        // a second PvP or co-op battle immediately afterward always works cleanly.
        // Never reset during the launch grace window right after startBattleAgainst() is called!
        if (!inCombat && onCampaignMap && !fighting && !pendingPvpLaunch && !pendingJoinLaunch
                && System.currentTimeMillis() >= joinLaunchGraceUntilMs) {
            if (c.getPhase() == LiveCombatController.Phase.ENDED
                    || c.getPhase() == LiveCombatController.Phase.IN_BATTLE
                    || c.getPhase() == LiveCombatController.Phase.HOSTING_COOP) {
                c.coopBattleOver(sender(), session.isLinked());
                c.finishBattle();
                pvpPopupShownFor = null;
            }
            if (c.getPhase() == LiveCombatController.Phase.IDLE) {
                cleanupTempFleets();
            }
        }
        // Stop local fleet from drifting while a pre-battle engagement dialog is open.
        if (!inCombat && me != null && sector.getCampaignUI() != null && sector.getCampaignUI().isShowingDialog()
                && me.getBattle() != null) {
            try {
                me.setVelocity(0f, 0f);
                me.setMoveDestination(me.getLocation().x, me.getLocation().y);
            } catch (RuntimeException ignored) {}
        }
        wasInBattle = fighting;
        wasInCombat = inCombat;

        // Single-ship rider mode: automatically bring the rider guest into the Host's co-op battle
        // piloting only their assigned rider ship.
        if (!inCombat && session.isLinked() && RiderFleetController.get().isLocalRider()
                && c.getPhase() == LiveCombatController.Phase.CAN_JOIN
                && !c.isPvp()
                && (c.getInviterPeerId().isEmpty()
                    || c.getInviterPeerId().equals(RiderFleetController.get().getLocalRiderOf()))) {
            c.requestJoin(sender(), System.currentTimeMillis());
        } else if (!inCombat && session.isLinked() && session.isLocalSpectator()
                && c.getPhase() == LiveCombatController.Phase.CAN_JOIN
                && !c.isPvp()
                && (c.getInviterPeerId().isEmpty()
                    || MultiplayerSession.HOST_PEER_ID.equals(c.getInviterPeerId()))) {
            // 1.1.0: Read-only Spectator enters Host co-op battle in observer mode (zero DP, zero ship claims).
            if (c.enterSpectatorObservation(System.currentTimeMillis())) {
                pendingJoinLaunch = true;
                launchWaitSinceMs = System.currentTimeMillis();
            }
        }

        // Show the Accept / Decline window to the challenged player as soon as a challenge arrives.
        CampaignUIAPI ui = sector.getCampaignUI();
        maybeShowPvpChallengePopup(sector, ui, c, inCombat);

        // Launch battles that were agreed while on the campaign map (and immediately dismiss Rider
        // mirrored encounter dialogues / warning popups as soon as a Host co-op battle invite arrives).
        if (!inCombat && ui != null && me != null
                && shouldDismissRiderDialogForCombat(
                        RiderFleetController.get().isLocalRider(), session.isLocalSpectator(),
                        c.getPhase(), c.isPvp(), pendingJoinLaunch, pendingPvpLaunch,
                        c.getInviterPeerId(), RiderFleetController.get().getLocalRiderOf())) {
            dismissOurDialog(ui);
        }
        if (!inCombat && ui != null && !ui.isShowingDialog() && me != null) {
            if (pendingPvpLaunch) {
                sendLocalRosterNow(session, c);
                // Wait briefly until partner's ship list arrives (usually <50ms now that both send immediately).
                // The PvP acceptor (not the battle authority) also waits for the authority's CB_MAP, with the same
                // bounded timeout fallback used by co-op joiners, so both players fight on the same map/objectives.
                boolean rosterReady = !c.getPartnerRoster().isEmpty() || System.currentTimeMillis() - launchWaitSinceMs > 1500L;
                boolean mapReady = pvpMapReady(c.isAuthority(), c.hasSyncedMap(), System.currentTimeMillis() - launchWaitSinceMs);
                if (rosterReady && mapReady) {
                    pendingPvpLaunch = false;
                    startBattleAgainst(sector, null, true);
                }
            } else if (pendingJoinLaunch) {
                CampaignFleetAPI enemy = findEnemyNearPartner(sector);
                boolean ready = (!c.getEnemyRoster().isEmpty() && c.hasSyncedMap())
                        || System.currentTimeMillis() - launchWaitSinceMs > COOP_JOIN_WAIT_TIMEOUT_MS;
                if (ready) {
                    pendingJoinLaunch = false;
                    startBattleAgainst(sector, enemy, false);
                }
            }
        } else if (inCombat && (c.isInLiveBattle() || c.isHostingForSpectators()) && c.isAuthority() && session.isLinked()) {
            sendEnemyRosterIfNeeded(session, c);
        }

        for (String n : c.drainNotes()) {
            MultiplayerChatUI.recordSystemNotice(n);
            if (ui != null) ui.addMessage("Multiplayer: " + n, Misc.getHighlightColor());
        }
    }

    /**
     * True only when the partner's mirror fleet (or a temporary player-battle fleet) is on the side
     * OPPOSITE the player, i.e. this is really a battle against the partner. A friendly partner mirror
     * that Starsector pulls in as an ally on the player's own side must not stop the co-op announcement.
     */
    private static boolean battleInvolvesPartner(BattleAPI b) {
        try {
            if (b == null) return false;
            CampaignFleetAPI me = Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
            List<CampaignFleetAPI> opposing = me != null ? b.getOtherSideFor(me) : b.getNonPlayerSide();
            return partnerFightsAgainstPlayer(partnerOrTempFleetOnSide(opposing));
        } catch (RuntimeException e) { /* ignore */ }
        return false;
    }

    private static boolean partnerOrTempFleetOnSide(List<CampaignFleetAPI> side) {
        if (side == null) return false;
        for (CampaignFleetAPI f : side) {
            if (f == null || f.isPlayerFleet()) continue;
            if (PartnerInteractionDialogPlugin.isPartnerFleet(f) || isTempBattleFleet(f)) return true;
        }
        return false;
    }

    /** Pure decision: a co-op battle against a computer fleet is blocked only if the partner fights against us. */
    public static boolean partnerFightsAgainstPlayer(boolean partnerOrTempFleetOnOpposingSide) {
        return partnerOrTempFleetOnOpposingSide;
    }

    /**
     * Pure decision used by the campaign and in-combat co-op announcement paths.
     * partnerOnAllySide is intentionally ignored: an allied partner mirror does not make this a
     * battle against the partner.
     */
    public static boolean shouldAnnounceCoopBattle(boolean linked, boolean phaseIdle, boolean battlePresent,
                                            boolean partnerOnAllySide, boolean partnerOnOpposingSide) {
        if (!linked || !phaseIdle || !battlePresent) return false;
        return !partnerFightsAgainstPlayer(partnerOnOpposingSide);
    }

    private static String enemyName(BattleAPI b, CampaignFleetAPI me) {
        try {
            BattleAPI.BattleSide side = b.pickSide(me);
            List<CampaignFleetAPI> other = side == BattleAPI.BattleSide.ONE ? b.getSideTwo() : b.getSideOne();
            for (CampaignFleetAPI f : other) if (f != null && f.getName() != null) return f.getName();
        } catch (RuntimeException e) { /* ignore */ }
        return "";
    }

    /** The stand-in fleet of the player involved in the current live battle (the inviter), else the only stand-in here. */
    static CampaignFleetAPI partnerStandIn(SectorAPI sector) {
        String want = "";
        try {
            LiveCombatController c = LiveCombatController.get();
            want = c.getPvpTargetPeerId();
            if (want == null || want.isEmpty()) want = c.getInviterPeerId();
        } catch (RuntimeException ignored) {}
        return partnerStandIn(sector, want);
    }

    /**
     * Finds the stand-in fleet of one specific peer in the local location. With a peer id, only that peer's
     * stand-in is returned (null if it is not present). Without one, the single stand-in present is
     * returned, or null if several are present.
     */
    static CampaignFleetAPI partnerStandIn(SectorAPI sector, String peerId) {
        try {
            CampaignFleetAPI me = sector.getPlayerFleet();
            LocationAPISafe loc = new LocationAPISafe(me == null ? null : me.getContainingLocation());
            String want = peerId == null ? "" : peerId.trim();
            CampaignFleetAPI first = null;
            int count = 0;
            for (CampaignFleetAPI f : loc.fleets()) {
                if (f == null || f.isPlayerFleet() || !PartnerInteractionDialogPlugin.isPartnerFleet(f)) continue;
                String owner = PartnerFleetController.peerIdOf(f);
                if (!want.isEmpty()) {
                    if (want.equals(owner)) return f;
                    continue;
                }
                count++;
                if (first == null) first = f;
            }
            // No peer id known: only the single stand-in present is unambiguous; never guess among several.
            return !want.isEmpty() ? null : (count == 1 ? first : null);
        } catch (RuntimeException e) { /* ignore */ }
        return null;
    }

    private static final class LocationAPISafe {
        final com.fs.starfarer.api.campaign.LocationAPI loc;
        LocationAPISafe(com.fs.starfarer.api.campaign.LocationAPI loc) { this.loc = loc; }
        List<CampaignFleetAPI> fleets() {
            return loc == null ? new ArrayList<CampaignFleetAPI>() : loc.getFleets();
        }
    }

    private static String enemyMarketId(BattleAPI b, CampaignFleetAPI me) {
        try {
            if (b == null || me == null) return "";
            BattleAPI.BattleSide side = b.pickSide(me);
            List<CampaignFleetAPI> other = side == BattleAPI.BattleSide.ONE ? b.getSideTwo() : b.getSideOne();
            for (CampaignFleetAPI f : other) {
                if (f == null) continue;
                if (f.getMarket() != null && f.getMarket().getId() != null && !f.getMarket().getId().isEmpty()) {
                    return f.getMarket().getId();
                }
            }
            SectorAPI sec = Global.getSector();
            if (sec != null && sec.getEconomy() != null) {
                for (com.fs.starfarer.api.campaign.econ.MarketAPI mk : sec.getEconomy().getMarketsCopy()) {
                    if (mk == null || mk.getId() == null) continue;
                    CampaignFleetAPI sf = Misc.getStationFleet(mk);
                    if (sf != null && other.contains(sf)) return mk.getId();
                }
            }
        } catch (RuntimeException ignored) {}
        return "";
    }

    /** True when the given fleet, station, or colony planet matches the announced co-op battle's enemy or station market. */
    public static boolean matchesActiveCoopEnemy(SectorEntityToken target) {
        if (target == null) return false;
        LiveCombatController lc = LiveCombatController.get();
        String eid = lc.getEnemyFleetId();
        String mid = lc.getEnemyMarketId();
        try {
            if (mid != null && !mid.isEmpty() && target.getMarket() != null && mid.equals(target.getMarket().getId())) {
                return true;
            }
            if (eid != null && !eid.isEmpty()) {
                if (eid.equals(target.getId())) return true;
                if (target.getMarket() != null) {
                    CampaignFleetAPI sf = Misc.getStationFleet(target.getMarket());
                    if (sf != null && eid.equals(sf.getId())) return true;
                }
                if (target.getMemoryWithoutUpdate() != null) {
                    String orig = target.getMemoryWithoutUpdate().getString(NpcMirrorController.MIRROR_FLAG);
                    if (eid.equals(orig)) return true;
                    String qorig = target.getMemoryWithoutUpdate().getString(NpcMirrorController.QUEST_MIRROR_FLAG);
                    if (eid.equals(qorig)) return true;
                }
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    /** Returns {partnerFleet, enemyFleet} while a partner is actually in live combat with an NPC fleet here. */
    public static CampaignFleetAPI[] activeCampaignBattleVisualFleets(SectorAPI sector) {
        if (sector == null) return null;
        LiveCombatController c = LiveCombatController.get();
        if (c.getPhase() != LiveCombatController.Phase.CAN_JOIN || c.isPvp() || !c.isEnemyInLiveCombat()) return null;
        CampaignFleetAPI partner = partnerStandIn(sector);
        if (partner == null || !partner.isAlive() || partner.getLocation() == null) return null;
        CampaignFleetAPI enemy = findEnemyNearPartner(sector);
        if (enemy == null || !enemy.isAlive() || enemy.getLocation() == null) return null;
        if (enemy.getContainingLocation() != partner.getContainingLocation()) return null;
        return new CampaignFleetAPI[] { partner, enemy };
    }

    /** The computer fleet or colony station fleet the partner is fighting: matches market/enemyFleetId first, then nearest near partner. */
    static CampaignFleetAPI findEnemyNearPartner(SectorAPI sector) {
        CampaignFleetAPI partner = partnerStandIn(sector);
        CampaignFleetAPI best = null;
        float bestD = Float.MAX_VALUE;
        try {
            if (partner == null || partner.getContainingLocation() == null) return null;
            String mid = LiveCombatController.get().getEnemyMarketId();
            if (mid != null && !mid.isEmpty() && sector != null && sector.getEconomy() != null) {
                com.fs.starfarer.api.campaign.econ.MarketAPI mk = sector.getEconomy().getMarket(mid);
                if (mk != null) {
                    CampaignFleetAPI sf = Misc.getStationFleet(mk);
                    if (sf != null && sf.isAlive() && sf.getContainingLocation() == partner.getContainingLocation()) {
                        return sf;
                    }
                }
            }
            for (CampaignFleetAPI f : partner.getContainingLocation().getFleets()) {
                if (f == null || f.isPlayerFleet() || f == partner || !f.isAlive()) continue;
                if (PartnerInteractionDialogPlugin.isPartnerFleet(f) || isTempBattleFleet(f)) continue;
                if (matchesActiveCoopEnemy(f)) return f;
                float d = Misc.getDistance(f.getLocation(), partner.getLocation());
                if (d < bestD) { bestD = d; best = f; }
            }
            if (best != null && bestD < 2000f) return best;
        } catch (RuntimeException e) { /* ignore */ }
        return null;
    }


    public static final long PVP_MAP_WAIT_TIMEOUT_MS = 1500L;
    public static final long COOP_JOIN_WAIT_TIMEOUT_MS = 2500L;

    /** Pure decision: the PvP battle authority launches right away; the acceptor waits for CB_MAP or the bounded timeout. */
    public static boolean pvpMapReady(boolean authority, boolean hasSyncedMap, long waitedMs) {
        return authority || hasSyncedMap || waitedMs > PVP_MAP_WAIT_TIMEOUT_MS;
    }

    /** Faction used for temporary live-battle opponent fleets: never the player faction. */
    public static final String TEMP_OPPONENT_FACTION = Factions.NEUTRAL;

    /** Starts a live battle against the given fleet, or a stand-in fleet built from the partner's ships. */
    private static void startBattleAgainst(SectorAPI sector, CampaignFleetAPI enemy, boolean pvp) {
        try {
            CampaignFleetAPI me = sector.getPlayerFleet();
            if (me == null) return;
            clearCampaignSkirmishVisual();
            clearEnemyKeyMappings();
            PartnerFleetController.hidePartnerFleetsForBattle(sector);
            CampaignFleetAPI foe = null;
            if (pvp || !LiveCombatController.get().getEnemyRoster().isEmpty()) {
                foe = buildOpponentFleet(sector, enemy, pvp);
            }
            if (foe == null || foe.getFleetData().getMembersListCopy().isEmpty()) {
                foe = enemy;
            }
            if (foe != null && foe.getFleetData().getMembersListCopy().isEmpty()) foe = null;
            if (foe == null) {
                foe = buildOpponentFleet(sector, enemy, pvp);
            }
            if (foe == null || foe.getFleetData().getMembersListCopy().isEmpty()) {
                MultiplayerChatUI.recordSystemNotice("Could not start the live battle here.");
                sector.getCampaignUI().addMessage("Multiplayer: Could not start the live battle here.",
                        Misc.getNegativeHighlightColor());
                LiveCombatController.get().finishBattle();
                return;
            }
            // Stop any lingering drift on player fleet and opponent fleet before entering combat.
            try {
                me.setVelocity(0f, 0f);
                me.setMoveDestination(me.getLocation().x, me.getLocation().y);
            } catch (RuntimeException ignored) {}
            try {
                foe.setVelocity(0f, 0f);
                foe.getMemoryWithoutUpdate().set(com.fs.starfarer.api.impl.campaign.ids.MemFlags.MEMORY_KEY_MAKE_HOSTILE, true);
                foe.getMemoryWithoutUpdate().set(com.fs.starfarer.api.impl.campaign.ids.MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, false);
            } catch (RuntimeException ignored) {}
            if (pvp && LiveCombatController.get().isSimulatedPvp()) {
                captureSimPvpSnapshot(sector);
            }
            joinLaunchGraceUntilMs = System.currentTimeMillis() + 8000L;
            MultiplayerChatUI.recordSystemMessage(pvp ? "Entered PvP battle." : "Joined allied battle.");
            LiveCombatController lc = LiveCombatController.get();
            log.info("Multiplayer: combat launch | battleId=" + lc.getBattleId()
                    + " mode=" + (pvp ? "pvp" : "coop")
                    + " localSide=" + lc.getLocalSide()
                    + " opponentPeer=" + (lc.getPvpOpponentPeerId().isEmpty() ? "-" : lc.getPvpOpponentPeerId())
                    + " cbMapSynced=" + lc.hasSyncedMap()
                    + " opponent=" + foe.getNameWithFaction());
            SharedFleetMirrorController.get().stashMirroredShipsForRiderBattle(sector);
            BattleCreationContext ctx = new BattleCreationContext(me, FleetGoal.ATTACK, foe, FleetGoal.ATTACK);
            ctx.setPlayerCommandPoints(resolveStartingCommandPoints(me));
            // Launch from inside a lightweight interaction dialog. Vanilla CampaignState.prepare only finishes a
            // campaign battle (CombatEngine.destroyInstance(), clearing the saved "campaign battle result",
            // backFromEngagement()) when an encounter dialog is open and dialogType is set. Starting the battle with
            // no dialog leaves the combat engine and result stale.
            boolean opened = false;
            try {
                CampaignUIAPI ui = sector.getCampaignUI();
                if (ui != null && !ui.isShowingDialog()) {
                    opened = ui.showInteractionDialog(new LiveBattleDialogPlugin(ctx, pvp, foe), foe);
                }
            } catch (RuntimeException e) {
                opened = false;
            }
            if (!opened) {
                log.warn("Multiplayer: could not open the live battle dialog; starting the battle directly");
                sector.getCampaignUI().startBattle(ctx);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not start the live battle", e);
        }
    }

    public static final int DEFAULT_STARTING_COMMAND_POINTS = 5;

    /**
     * Pure: resolves starting command points from a commander stat value and settings base, matching
     * vanilla FleetInteractionDialogPluginImpl (never returning 0 so BattleCreationPluginImpl does not
     * subtract baseCommandPoints down to 0).
     */
    public static int resolveStartingCommandPoints(float commanderModifiedValue, float settingsBase) {
        int cp = (int) commanderModifiedValue;
        if (cp > 0) return cp;
        int base = (int) settingsBase;
        if (base > 0) return base;
        return DEFAULT_STARTING_COMMAND_POINTS;
    }

    /** Resolves starting command points for BattleCreationContext from the local player fleet's commander stats. */
    public static int resolveStartingCommandPoints(CampaignFleetAPI fleet) {
        float statVal = 0f;
        try {
            if (fleet != null && fleet.getCommanderStats() != null
                    && fleet.getCommanderStats().getCommandPoints() != null) {
                statVal = fleet.getCommanderStats().getCommandPoints().getModifiedValue();
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not read commander starting command points; using base default", e);
        }
        float baseVal = 0f;
        try {
            if (Global.getSettings() != null) {
                baseVal = Global.getSettings().getFloat("startingCommandPoints");
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not read startingCommandPoints setting; using default 5", e);
        }
        return resolveStartingCommandPoints(statVal, baseVal);
    }

    /** Pure: resolves the co-op opponent fleet faction from the real local enemy fleet when available (never player faction). */
    public static String resolveCoopOpponentFaction(String localEnemyFactionId) {
        if (localEnemyFactionId != null && !localEnemyFactionId.isEmpty() && !Factions.PLAYER.equals(localEnemyFactionId)) {
            return localEnemyFactionId;
        }
        return TEMP_OPPONENT_FACTION;
    }

    /** Pure: resolves the co-op opponent fleet display name from the real local enemy fleet or announced enemy name. */
    public static String resolveCoopOpponentName(String localEnemyName, String announcedEnemyName) {
        if (localEnemyName != null && !localEnemyName.trim().isEmpty()) return localEnemyName.trim();
        if (announcedEnemyName != null && !announcedEnemyName.trim().isEmpty()) return announcedEnemyName.trim();
        return "Enemy Fleet";
    }

    /** Clones a real local station FleetMemberAPI (preserving all child module variants) for a co-op join battle. */
    private static FleetMemberAPI cloneStationMemberFromLocalEnemy(CampaignFleetAPI localEnemy, String wantHullId) {
        if (localEnemy == null || localEnemy.getFleetData() == null) return null;
        try {
            for (FleetMemberAPI lm : localEnemy.getFleetData().getMembersListCopy()) {
                if (lm == null || !lm.isStation()) continue;
                if (wantHullId != null && !wantHullId.isEmpty() && !wantHullId.equals(lm.getHullId())) continue;
                com.fs.starfarer.api.combat.ShipVariantAPI orig = lm.getVariant();
                if (orig == null) continue;
                com.fs.starfarer.api.combat.ShipVariantAPI cloned = orig.clone();
                if (orig.getModuleSlots() != null) {
                    for (String slot : orig.getModuleSlots()) {
                        com.fs.starfarer.api.combat.ShipVariantAPI mv = orig.getModuleVariant(slot);
                        if (mv != null) cloned.setModuleVariant(slot, mv.clone());
                    }
                }
                FleetMemberAPI copy = Global.getFactory().createFleetMember(
                        com.fs.starfarer.api.fleet.FleetMemberType.SHIP, cloned);
                if (copy != null) {
                    if (lm.getShipName() != null && !lm.getShipName().isEmpty()) copy.setShipName(lm.getShipName());
                    copy.setFlagship(lm.isFlagship());
                    return copy;
                }
            }
        } catch (RuntimeException ignored) {}
        return null;
    }

    /** A temporary enemy fleet with the partner's ships (player battle) or the exact co-op enemy side (stations + fleets). */
    private static CampaignFleetAPI buildOpponentFleet(SectorAPI sector, CampaignFleetAPI localEnemy, boolean pvp) {
        try {
            LiveCombatController c = LiveCombatController.get();
            CampaignFleetAPI me = sector.getPlayerFleet();
            // Partner stand-in fleets carry the player faction, so never copy it: a player-faction opponent fleet
            // makes Starsector treat the opponent's ships as player ships. For co-op, preserve the real enemy
            // station/fleet's faction and name so the battle context and UI match the initiator's battle.
            String localEnemyFaction = (!pvp && localEnemy != null && localEnemy.getFaction() != null)
                    ? localEnemy.getFaction().getId() : null;
            String faction = pvp ? TEMP_OPPONENT_FACTION : resolveCoopOpponentFaction(localEnemyFaction);
            String localEnemyName = (!pvp && localEnemy != null) ? localEnemy.getName() : null;
            String oppName = pvp
                    ? c.opposingParticipantsSummary("Opponent Fleet")
                    : resolveCoopOpponentName(localEnemyName, c.getEnemyName());
            CampaignFleetAPI partner = partnerStandIn(sector);
            CampaignFleetAPI f = Global.getFactory().createEmptyFleet(faction, oppName, true);
            List<com.makethefuture.multiplayer.net.CombatProtocol.RosterShip> roster = pvp
                    ? opposingPvpRoster(c.getRemoteRostersByPeer(), participantSides(c), c.getLocalSide(), c.getLocalPeerId(),
                            c.getPvpOpponentPeerId())
                    : c.getEnemyRoster();
            boolean hasStationInRoster = false;
            for (com.makethefuture.multiplayer.net.CombatProtocol.RosterShip r : roster) {
                FleetMemberAPI m = null;
                if (!pvp && localEnemy != null && r != null) {
                    m = cloneStationMemberFromLocalEnemy(localEnemy, r.hull);
                }
                if (m == null) {
                    m = buildShip(r);
                }
                if (m != null) {
                    if (m.isStation()) hasStationInRoster = true;
                    MirrorShipSpawner.prepareCombatReadyMember(m, 1, false, r.cr);
                    f.getFleetData().addFleetMember(m);
                    if (!pvp && r.key != null && !r.key.isEmpty() && m.getId() != null) {
                        registerEnemyKeyMapping(m.getId(), r.key);
                    }
                }
            }
            // If joining a colony orbital station battle and CB_ENEMY did not yet include the station member,
            // include the real local station so the joiner always fights the same orbital station.
            if (!pvp && !hasStationInRoster && localEnemy != null && localEnemy.isStationMode()) {
                FleetMemberAPI stCopy = cloneStationMemberFromLocalEnemy(localEnemy, null);
                if (stCopy != null) {
                    MirrorShipSpawner.prepareCombatReadyMember(stCopy, 1, false, 0.7f);
                    f.getFleetData().addFleetMember(stCopy);
                }
            }
            // PvP fallback: only copy the stand-in when it belongs to an opposing-side peer (never a bystander).
            if (f.getFleetData().getMembersListCopy().isEmpty() && pvp && partner != null && !standInIsOpponent(partner, c)) partner = null;
            if (f.getFleetData().getMembersListCopy().isEmpty() && partner != null) {
                for (FleetMemberAPI m : partner.getFleetData().getMembersListCopy()) {
                    if (m.isFighterWing()) continue;
                    FleetMemberAPI copy = PlayerGoods.createShip(m.getHullId() + "_Hull", m.getHullId(), m.getShipName());
                    if (copy != null) {
                        try {
                            copy.getRepairTracker().setMothballed(false);
                            copy.getRepairTracker().setCR(0.7f);
                        } catch (RuntimeException ignored) {}
                        f.getFleetData().addFleetMember(copy);
                    }
                }
            }
            if (f.getFleetData().getMembersListCopy().isEmpty()) return null;
            SectorEntityToken anchor = me;
            // Mark it before it is placed, so the fleet sharing never copies it to the partner.
            f.getMemoryWithoutUpdate().set(TEMP_FLEET_FLAG, true);
            me.getContainingLocation().spawnFleet(anchor, 0f, 0f, f);
            // Same spot as the player, standing still, no fleet behavior: the player's fleet is not
            // pulled sideways toward it while the battle screen opens.
            f.setLocation(me.getLocation().x, me.getLocation().y);
            f.setVelocity(0f, 0f);
            try {
                f.setDoNotAdvanceAI(Boolean.TRUE);
                f.clearAssignments();
            } catch (RuntimeException e) { /* ignore */ }
            f.setNoAutoDespawn(Boolean.FALSE);
            return f;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not prepare the opposing fleet", e);
            return null;
        }
    }


    static java.util.Map<String, Integer> participantSides(LiveCombatController c) {
        java.util.Map<String, Integer> out = new java.util.LinkedHashMap<String, Integer>();
        for (CombatProtocol.Participant p : c.getParticipants()) {
            if (p != null && p.peerId != null) out.put(p.peerId, Integer.valueOf(p.side));
        }
        return out;
    }

    /**
     * Pure: 1v1 PvP opponent roster. PvP is strictly one-on-one, so when the PvP opponent peer is known only that
     * peer's ships are used. Otherwise only remote peers recorded on the opposing team (p.side != localSide) are
     * used. Bystanders in a multi-player room (same side, or not part of this battle) never leak into the
     * opponent fleet.
     */
    public static List<CombatProtocol.RosterShip> opposingPvpRoster(
            java.util.Map<String, List<CombatProtocol.RosterShip>> byPeer,
            java.util.Map<String, Integer> sideByPeer, int localSide, String localPeerId, String opponentPeerId) {
        List<CombatProtocol.RosterShip> out = new ArrayList<CombatProtocol.RosterShip>();
        if (byPeer == null) return out;
        java.util.List<String> known = new ArrayList<String>();
        if (sideByPeer != null) known.addAll(sideByPeer.keySet());
        known.addAll(byPeer.keySet());
        for (java.util.Map.Entry<String, List<CombatProtocol.RosterShip>> e : byPeer.entrySet()) {
            String peer = e.getKey();
            if (peer != null && localPeerId != null && peer.equals(localPeerId)) continue;
            if (opponentPeerId != null && !opponentPeerId.isEmpty()) {
                if (peer == null || !opponentPeerId.equals(peer)) continue; // only the 1v1 opponent
            }
            Integer side = sideByPeer == null || peer == null ? null : sideByPeer.get(peer);
            if (opponentPeerId == null || opponentPeerId.isEmpty()) {
                // Opponent unknown: only a peer recorded on the opposing team qualifies (never an unrecorded bystander).
                if (side == null || side.intValue() == localSide) continue;
            } else if (side != null && side.intValue() == localSide) {
                continue; // not on the opposing team
            }
            if (e.getValue() == null) continue;
            for (CombatProtocol.RosterShip r : e.getValue()) {
                if (r == null) continue;
                // Double-check by the key owner when the roster key names a known peer.
                String owner = LiveCombatPlugin.ownerPeerFromKey(r.key, known);
                Integer os = sideByPeer == null ? null : sideByPeer.get(owner);
                if (os != null && os.intValue() == localSide) continue;
                out.add(r);
            }
        }
        return out;
    }

    private static boolean standInIsOpponent(CampaignFleetAPI partner, LiveCombatController c) {
        try {
            String owner = PartnerFleetController.peerIdOf(partner);
            if (owner == null || owner.isEmpty()) return true;
            Integer side = participantSides(c).get(owner);
            return side == null || side.intValue() != c.getLocalSide();
        } catch (RuntimeException e) {
            return true;
        }
    }

    public static final String TEMP_FLEET_FLAG = "$mpLiveBattleTempFleet";

    /** True for a temporary fleet created only to open a live battle. */
    public static boolean isTempBattleFleet(SectorEntityToken f) {
        try {
            return f != null && f.getMemoryWithoutUpdate() != null
                    && f.getMemoryWithoutUpdate().contains(TEMP_FLEET_FLAG);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Opens the Accept / Decline window once per challenge, when nothing else is open. */
    private static void maybeShowPvpChallengePopup(SectorAPI sector, CampaignUIAPI ui, LiveCombatController c,
                                                   boolean inCombat) {
        try {
            if (c.getPhase() != LiveCombatController.Phase.PVP_RECEIVED) {
                if (c.getPhase() == LiveCombatController.Phase.IDLE) pvpPopupShownFor = null;
                return;
            }
            String id = c.getBattleId();
            if (id == null || id.equals(pvpPopupShownFor)) return;
            if (inCombat || ui == null || ui.isShowingDialog() || ui.isShowingMenu()) return;
            CampaignFleetAPI me = sector.getPlayerFleet();
            if (me == null) return;
            PvpChallengeDialogPlugin d = new PvpChallengeDialogPlugin(id);
            if (ui.showInteractionDialog(d, me)) pvpPopupShownFor = id;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not show the challenge window", e);
        }
    }

    /**
     * Pure: true when a co-op {@link LiveCombatController.Phase#CAN_JOIN} invite belongs to the
     * Host fleet that a Ride-Along or Spectator player is following (and NOT an unrelated
     * Own-Fleet player's battle elsewhere in the sector).
     */
    public static boolean isOwnHostCoopInvite(
            boolean isLocalRider, boolean isLocalSpectator,
            LiveCombatController.Phase phase, boolean isPvp,
            String inviterPeerId, String localRiderOf) {
        if (isPvp || phase != LiveCombatController.Phase.CAN_JOIN) return false;
        String inviter = inviterPeerId == null ? "" : inviterPeerId.trim();
        if (isLocalRider) {
            String hostTarget = (localRiderOf == null || localRiderOf.trim().isEmpty())
                    ? MultiplayerSession.HOST_PEER_ID : localRiderOf.trim();
            return inviter.isEmpty() || inviter.equals(hostTarget);
        }
        if (isLocalSpectator) {
            return inviter.isEmpty() || MultiplayerSession.HOST_PEER_ID.equals(inviter);
        }
        return false;
    }

    /** Pure: true when a Rider's mirrored dialogue or warning popup must yield immediately for combat entry. */
    public static boolean shouldDismissRiderDialogForCombat(
            boolean isLocalRider, LiveCombatController.Phase phase, boolean isPvp,
            boolean pendingJoin, boolean pendingPvp) {
        return shouldDismissRiderDialogForCombat(
                isLocalRider, false, phase, isPvp, pendingJoin, pendingPvp, "", MultiplayerSession.HOST_PEER_ID);
    }

    /** Pure: inviter-aware overload so unrelated Own-Fleet CAN_JOIN invites never dismiss Host dialog mirrors. */
    public static boolean shouldDismissRiderDialogForCombat(
            boolean isLocalRider, boolean isLocalSpectator,
            LiveCombatController.Phase phase, boolean isPvp,
            boolean pendingJoin, boolean pendingPvp,
            String inviterPeerId, String localRiderOf) {
        if (pendingJoin || pendingPvp) return true;
        if ((!isLocalRider && !isLocalSpectator) || isPvp) return false;
        if (phase == LiveCombatController.Phase.JOIN_REQUESTED
                || phase == LiveCombatController.Phase.IN_BATTLE) {
            return true;
        }
        return isOwnHostCoopInvite(isLocalRider, isLocalSpectator, phase, isPvp, inviterPeerId, localRiderOf);
    }

    /** Pure: inviter-aware form of {@link #isLaunchOrCombatJoinActive()}. */
    public static boolean isLaunchOrCombatJoinActive(
            boolean isLocalRider, boolean isLocalSpectator,
            LiveCombatController.Phase phase, boolean isPvp,
            boolean pendingJoin, boolean pendingPvp,
            String inviterPeerId, String localRiderOf) {
        if (pendingPvp || pendingJoin) return true;
        if (phase == LiveCombatController.Phase.JOIN_REQUESTED
                || phase == LiveCombatController.Phase.IN_BATTLE) {
            return true;
        }
        return isOwnHostCoopInvite(isLocalRider, isLocalSpectator, phase, isPvp, inviterPeerId, localRiderOf);
    }

    /** True while a live combat join or battle launch is active (used to suppress Rider dialogue mirroring). */
    public static boolean isLaunchOrCombatJoinActive() {
        LiveCombatController c = LiveCombatController.get();
        return isLaunchOrCombatJoinActive(
                RiderFleetController.get().isLocalRider(),
                MultiplayerSession.get().isLocalSpectator(),
                c.getPhase(), c.isPvp(),
                pendingJoinLaunch, pendingPvpLaunch,
                c.getInviterPeerId(),
                RiderFleetController.get().getLocalRiderOf());
    }

    /** Pure: true for Multiplayer-owned interaction dialogs that must yield to a live combat launch. */
    public static boolean isDismissibleOurDialog(Object plugin) {
        return plugin instanceof PartnerInteractionDialogPlugin
                || plugin instanceof PvpChallengeDialogPlugin
                || plugin instanceof RiderMirroredDialogPlugin
                || FleetWarningPopupController.isWarningDialogPlugin(plugin);
    }

    /** Closes a Multiplayer window (partner menu, challenge window, or rider mirrored dialog) so the battle can start right away. */
    private static void dismissOurDialog(CampaignUIAPI ui) {
        try {
            if (!ui.isShowingDialog()) return;
            com.fs.starfarer.api.campaign.InteractionDialogAPI d = ui.getCurrentInteractionDialog();
            if (d == null) return;
            Object plugin = d.getPlugin();
            if (isDismissibleOurDialog(plugin)) {
                if (plugin instanceof RiderMirroredDialogPlugin) {
                    SharedScreenSyncController.get().clearRiderMirroredDialogForCombat();
                }
                d.dismiss();
            }
        } catch (RuntimeException e) { /* ignore */ }
    }

    private static String lastSentLocalRosterBattleId = "";

    /** Sends the local player's fleet roster immediately for PvP launch (eliminates 5s wait). */
    public static void sendLocalRosterNow(MultiplayerSession session, LiveCombatController c) {
        try {
            if (session == null || !session.isLinked() || c == null) return;
            String bid = c.getBattleId();
            if (bid == null || bid.isEmpty() || bid.equals(lastSentLocalRosterBattleId)) return;
            SectorAPI sector = Global.getSector();
            if (sector == null || sector.getPlayerFleet() == null || sector.getPlayerFleet().getFleetData() == null) return;
            List<FleetMemberAPI> mine = new ArrayList<FleetMemberAPI>();
            for (FleetMemberAPI m : sector.getPlayerFleet().getFleetData().getMembersListCopy()) {
                if (m != null && !m.isFighterWing() && RiderFleetController.get().isLocalRiderCombatShip(m)) mine.add(m);
            }
            if (mine.isEmpty()) return;
            lastSentLocalRosterBattleId = bid;
            session.send(CombatProtocol.msg(CombatProtocol.CB_ROSTER, bid)
                    .put("from", session.getLocalPeerId())
                    .put("side", c.getLocalSide())
                    .put("ships", CombatProtocol.encodeRoster(
                            LiveCombatPlugin.rosterOf(mine, session.getLocalPeerId() + "_"))));
        } catch (RuntimeException ignored) {}
    }

    private static FleetMemberAPI buildShip(CombatProtocol.RosterShip r) {
        FleetMemberAPI m = MirrorShipSpawner.buildFleetMember(r);
        if (m != null) {
            try {
                m.getRepairTracker().setMothballed(false);
                if (m.getRepairTracker().getCR() < 0.01f) m.getRepairTracker().setCR(0.7f);
            } catch (RuntimeException ignored) {}
        }
        return m;
    }

    /** Removes temporary fleets created for live battles. */
    public static void cleanupTempFleets() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) return;
            List<com.fs.starfarer.api.campaign.LocationAPI> locs = new ArrayList<com.fs.starfarer.api.campaign.LocationAPI>();
            locs.add(sector.getHyperspace());
            locs.addAll(sector.getStarSystems());
            for (com.fs.starfarer.api.campaign.LocationAPI loc : locs) {
                if (loc == null) continue;
                for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                    if (f != null && f.getMemoryWithoutUpdate().contains(TEMP_FLEET_FLAG)) loc.removeEntity(f);
                }
            }
        } catch (RuntimeException e) { /* ignore */ }
    }

    private static String enemyId(BattleAPI b, CampaignFleetAPI me) {
        try {
            BattleAPI.BattleSide side = b.pickSide(me);
            List<CampaignFleetAPI> other = side == BattleAPI.BattleSide.ONE ? b.getSideTwo() : b.getSideOne();
            for (CampaignFleetAPI f : other) if (f != null && f.getId() != null) return f.getId();
        } catch (RuntimeException e) { /* ignore */ }
        return "";
    }
}
