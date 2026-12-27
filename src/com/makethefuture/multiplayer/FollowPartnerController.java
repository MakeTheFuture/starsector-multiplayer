package com.makethefuture.multiplayer;

import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.combat.StatBonus;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.6.0: Follow Partner with cross-system auto-routing and dashed tether target.
 *
 * - Same location: steers the player's fleet toward the partner every frame, slows the leader
 *   to the slower fleet's burn ("mp_convoy_burn"), and connects the tether line directly to the partner.
 * - Different location (cross-system / Hyperspace): uses Starsector's native {@code layInCourseFor(...)}
 *   so vanilla jump-point transitions AND left-mouse micro-corrections (dodging storms or patrols)
 *   work naturally without cancelling Follow. The tether line points to the next jump-point step.
 * - Stops cleanly on manual click-away (in-system), clearing autopilot (cross-system), combat,
 *   disconnect, or clicking Stop Following.
 */
public final class FollowPartnerController {
    private static final Logger log = Global.getLogger(FollowPartnerController.class);
    private static final FollowPartnerController INSTANCE = new FollowPartnerController();

    public static FollowPartnerController get() { return INSTANCE; }

    public static final String BURN_MOD = "mp_convoy_burn";
    /** How far the move target may be from the partner before it counts as the player clicking elsewhere. */
    static final float CLICK_AWAY_DISTANCE = 60f;
    /** Close enough: stop pushing toward the partner so the fleets do not overlap. */
    static final float ARRIVE_DISTANCE = 40f;

    /** Extra gap (world units) kept between the two fleets' edges when the follower stops. */
    static final float FOLLOW_STANDOFF_BUFFER = 18f;

    /** Pure: stand-off distance (center to center) at which the follower stops, so the fleets sit
     *  edge to edge with a small gap instead of overlapping. */
    public static float computeFollowStopDistance(float myRadius, float targetRadius) {
        float a = Math.max(0f, myRadius);
        float b = Math.max(0f, targetRadius);
        return a + b + FOLLOW_STANDOFF_BUFFER;
    }

    /**
     * Pure: destination {x, y} for same-system follow.
     * - Already within the stand-off distance: hold the current position (Follow stays active and
     *   resumes chasing as soon as the leader moves beyond the stand-off distance).
     * - Otherwise steer toward the lead point, but never to a point inside the stand-off circle:
     *   clamp it to the stand-off point on the line from the partner toward the follower.
     */
    public static float[] computeClampedDestination(float myX, float myY, float partnerX, float partnerY,
                                                    float leadX, float leadY, float stopDistance) {
        float dx = myX - partnerX, dy = myY - partnerY;
        float d = (float) Math.sqrt(dx * dx + dy * dy);
        if (d <= stopDistance) return new float[] { myX, myY };
        float lx = leadX - partnerX, ly = leadY - partnerY;
        float ld = (float) Math.sqrt(lx * lx + ly * ly);
        if (ld >= stopDistance) return new float[] { leadX, leadY };
        return new float[] { partnerX + dx / d * stopDistance, partnerY + dy / d * stopDistance };
    }

    /** Pure: should same-system follow drop a vanilla laid-in course that points at the followed partner,
     *  so only the mod's dashed follow line is drawn? Cross-system routing keeps its vanilla course. */
    public static boolean shouldClearSameSystemPartnerCourse(boolean following, boolean sameLocation,
                                                             boolean routingCrossSystem, boolean courseOnPartner) {
        return following && sameLocation && !routingCrossSystem && courseOnPartner;
    }

    /** Pure routing mode for unit tests and telemetry. */
    public enum RouteMode {
        SAME_LOCATION,
        EXIT_TO_HYPERSPACE,
        ENTER_PARTNER_SYSTEM,
        HYPERSPACE_TO_PARTNER
    }

    /** Pure tether target kind for unit tests. */
    public enum TetherKind {
        PARTNER_FLEET,
        JUMP_POINT
    }

    private boolean following = false;
    private String followingPeerId = null;
    private LocationAPI lastMyLoc = null;
    private long transitionGraceUntilMs = 0L;
    private boolean routingCrossSystem = false;
    private SectorEntityToken laidInTarget = null;
    private SectorEntityToken currentTetherTarget = null;
    /** Tether target shown on the leader's screen while the partner follows us. */
    private SectorEntityToken leaderTetherTarget = null;
    private boolean partnerFollowsUs = false;
    private Vector2f lastSetDestination = null;
    private boolean burnCapped = false;
    private String hudFollower = null;
    private String hudLeader = null;
    /** True while this follow came from a laid-in course (right-click), not a plain left-click intercept. */
    private boolean courseFollow = false;
    /** 0.10.1: True while following with our own steering (Follow Partner menu or open-space right-click),
     *  without a vanilla laid-in course on the partner. Such a follow only ends when the player clicks
     *  away, lays a course elsewhere, enters combat, or disconnects. */
    private boolean selfSteeredFollow = false;
    private boolean leftMouseWasDown = false;
    private long lastLeftClickMs = 0L;
    private boolean stopKeyWasDown = false;
    private long lastStopKeyMs = 0L;
    /** Prevents stale me.getInteractionTarget() from re-entering follow on the next frame after stopping. */
    private long suppressInteractionTargetUntilMs = 0L;
    /** After the player cancels Follow, a leftover vanilla course on the partner must not restart Follow. */
    private long suppressFollowReengageUntilMs = 0L;
    static final long FOLLOW_REENGAGE_SUPPRESS_MS = 1500L;

    private FollowPartnerController() {}

    public synchronized boolean isFollowing() { return following; }

    /** 0.9.0: Returns the peer ID of the player we are currently following (for transitive speed-up). */
    public synchronized String getFollowingPeerId(MultiplayerSession session) {
        if (!following) return null;
        if (followingPeerId != null && !followingPeerId.isEmpty()) return followingPeerId;
        // Unknown target: never guess another player.
        return null;
    }

    public synchronized void setFollowingPeerId(String peerId) {
        this.followingPeerId = peerId;
    }

    public synchronized boolean isRoutingCrossSystem() { return following && routingCrossSystem; }

    /** Current world entity the dashed tether line should connect to (partner fleet or jump-point). */
    public synchronized SectorEntityToken getCurrentTetherTarget() {
        if (following) return currentTetherTarget;
        return partnerFollowsUs ? leaderTetherTarget : null;
    }

    /**
     * 0.10.1: Following no longer lays a vanilla course on the partner, so our own light-gray dashed
     * follow line is drawn while we follow (or while the partner follows us).
     */
    public synchronized boolean shouldShowTether() {
        return (following && currentTetherTarget != null) || (partnerFollowsUs && leaderTetherTarget != null);
    }

    /** Pure: hit radius (world units) around a partner stand-in fleet for open-space right-click follow. */
    public static float rightClickFollowRadius(float fleetRadius) {
        return Math.max(fleetRadius + 25f, 60f);
    }

    /** Pure: is the cursor (world coords) over the partner stand-in fleet? */
    public static boolean isCursorOverPartner(float cursorX, float cursorY, float partnerX, float partnerY,
                                              float fleetRadius) {
        float r = rightClickFollowRadius(fleetRadius);
        float dx = cursorX - partnerX, dy = cursorY - partnerY;
        return dx * dx + dy * dy <= r * r;
    }

    /**
     * Transitions out of cross-system autopilot back into same-system self-steered Follow once
     * the follower arrives in the partner's location (e.g. after a Transverse Jump / jump point).
     * Restores selfSteeredFollow so clearing the vanilla jump-point course does not cancel Follow.
     */
    public void finishCrossSystemRouting(SectorAPI sector) {
        routingCrossSystem = false;
        laidInTarget = null;
        lastSetDestination = null;
        selfSteeredFollow = true;
        courseFollow = false;
        try {
            if (sector != null && sector.getCampaignUI() != null) {
                sector.getCampaignUI().clearLaidInCourse();
            }
        } catch (RuntimeException ignored) {}
    }

    /** Pure: may this follow end because no vanilla course points at the partner any more? */
    public static boolean shouldStopForMissingCourse(boolean selfSteered, SectorEntityToken courseTarget) {
        if (!selfSteered) return true;
        // Self-steered follow has no course by design; only a course laid on something else ends it.
        return courseTarget != null;
    }

    /** Pure: should the local player mirror the leader's Sustained Burn? 1 = turn on, -1 = turn off, 0 = no change. */
    public static int sustainedBurnMirrorAction(boolean following, boolean leaderBurnOn, boolean ownBurnOn,
                                                boolean ownBurnUsable) {
        if (!following) return 0;
        if (leaderBurnOn && !ownBurnOn) return ownBurnUsable ? 1 : 0;
        if (!leaderBurnOn && ownBurnOn) return -1;
        return 0;
    }

    /** Starts following the partner's fleet (same location or cross-system). */
    public synchronized void startFollowing(CampaignFleetAPI partnerFleet) {
        try {
            SectorAPI sector = Global.getSector();
            CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            if (me == null) return;
            me.clearAssignments();
            try { me.setOrbit(null); } catch (RuntimeException ignored) {}
            try { me.setInteractionTarget(null); } catch (RuntimeException ignored) {}
            following = true;
            suppressFollowReengageUntilMs = 0L;
            String startedPeer = PartnerFleetController.peerIdOf(partnerFleet);
            followingPeerId = (startedPeer != null && !startedPeer.isEmpty()) ? startedPeer : null;
            lastMyLoc = me.getContainingLocation();
            transitionGraceUntilMs = System.currentTimeMillis() + 3000L;
            routingCrossSystem = false;
            laidInTarget = null;
            lastSetDestination = null;
            currentTetherTarget = null;
            // 0.10.1: never lay a vanilla course on the partner in the same location. Vanilla prints
            // "Laying in an intercept course for ..." and cancels the course on arrival. Steer ourselves.
            selfSteeredFollow = true;
            courseFollow = false;
            if (partnerFleet != null && partnerFleet.getContainingLocation() == me.getContainingLocation()) {
                try {
                    if (sector.getCampaignUI() != null) {
                        sector.getCampaignUI().clearLaidInCourse();
                    }
                } catch (RuntimeException ignored) {}
                try {
                    if (partnerFleet.getLocation() != null && me.getLocation() != null) {
                        float[] dest = computeClampedDestination(
                                me.getLocation().x, me.getLocation().y,
                                partnerFleet.getLocation().x, partnerFleet.getLocation().y,
                                partnerFleet.getLocation().x, partnerFleet.getLocation().y,
                                computeFollowStopDistance(me.getRadius(), partnerFleet.getRadius()));
                        me.setMoveDestination(dest[0], dest[1]);
                        lastSetDestination = new Vector2f(dest[0], dest[1]);
                    }
                } catch (RuntimeException ignored) {}
                currentTetherTarget = partnerFleet;
            }
            if (sector.getCampaignUI() != null) {
                MultiplayerChatUI.recordSystemNotice("Following " + partnerName() + ".");
                sector.getCampaignUI().addMessage("Multiplayer: Following " + partnerName() + ".",
                        Misc.getHighlightColor());
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not start following partner", e);
        }
    }

    /** Pure: is this course target a partner stand-in fleet? */
    static boolean coursePointsAtPartner(SectorEntityToken target) {
        return target instanceof CampaignFleetAPI && PartnerInteractionDialogPlugin.isPartnerFleet((CampaignFleetAPI) target);
    }

    /**
     * Pure: may a vanilla course on the partner auto-start Follow? Not right after the player cancelled Follow,
     * and not on the same left-click that cancelled it.
     */
    public static boolean mayReengageFollowFromCourse(long nowMs, long suppressUntilMs) {
        return nowMs >= suppressUntilMs;
    }

    public synchronized void stopFollowing(String why) {
        if (!following) return;
        following = false;
        courseFollow = false;
        selfSteeredFollow = false;
        followingPeerId = null;
        lastMyLoc = null;
        transitionGraceUntilMs = 0L;
        routingCrossSystem = false;
        laidInTarget = null;
        currentTetherTarget = null;
        lastSetDestination = null;
        try {
            SectorAPI sector = Global.getSector();
            suppressInteractionTargetUntilMs = System.currentTimeMillis() + 1200L;
            if (sector != null && sector.getPlayerFleet() != null) {
                CampaignFleetAPI me = sector.getPlayerFleet();
                me.getStats().getFleetwideMaxBurnMod().unmodify("mp_convoy_catchup");
                try {
                    SectorEntityToken it = me.getInteractionTarget();
                    if (it instanceof CampaignFleetAPI && PartnerInteractionDialogPlugin.isPartnerFleet((CampaignFleetAPI) it)) {
                        me.setInteractionTarget(null);
                    }
                } catch (RuntimeException ignored) {}
            }
            // Clear a vanilla course laid on the partner for same-location follows too, not only cross-system
            // ones: otherwise vanilla's dotted course line stays drawn after Follow ends, and the next tick
            // sees the course still pointing at the partner and starts Follow again.
            if (sector != null && sector.getCampaignUI() != null) {
                try {
                    CampaignUIAPI ui = sector.getCampaignUI();
                    if (coursePointsAtPartner(ui.getCurrentCourseTarget()) || coursePointsAtPartner(ui.getUltimateCourseTarget())) {
                        ui.clearLaidInCourse();
                    }
                } catch (RuntimeException ignored) {}
            }
            suppressFollowReengageUntilMs = System.currentTimeMillis() + FOLLOW_REENGAGE_SUPPRESS_MS;
            if (sector != null && sector.getCampaignUI() != null && why != null && !why.isEmpty()) {
                MultiplayerChatUI.recordSystemNotice(why);
                sector.getCampaignUI().addMessage("Multiplayer: " + why, Misc.getHighlightColor());
            }
        } catch (RuntimeException e) {
            // ignore
        }
    }

    /** Pure: did the player move the move target somewhere other than where we steered? */
    public static boolean playerClickedAway(float destX, float destY, boolean hasDest,
                                            float lastX, float lastY, boolean hasLast,
                                            float partnerX, float partnerY) {
        if (!hasLast) return false; // not steered yet: an old move target is not a click
        if (!hasDest) return true; // the player stopped the fleet
        if (hasLast && dist(destX, destY, lastX, lastY) <= CLICK_AWAY_DISTANCE) return false;
        return dist(destX, destY, partnerX, partnerY) > CLICK_AWAY_DISTANCE;
    }

    /** Pure: whether a move-destination change during self-steered follow is a genuine player cancel
     *  (not Starsector clearing moveDestination when the fleet reaches our steered point or sits near the partner). */
    public static boolean shouldCancelSelfSteeredFollow(float destX, float destY, boolean hasDest,
                                                        float lastX, float lastY, boolean hasLast,
                                                        float partnerX, float partnerY,
                                                        float myX, float myY,
                                                        boolean hasRecentPlayerInput) {
        if (!hasLast) return false;
        if (!hasDest) {
            if (!hasRecentPlayerInput) return false;
            if (dist(myX, myY, partnerX, partnerY) <= ARRIVE_DISTANCE * 2.5f) return false;
            if (dist(myX, myY, lastX, lastY) <= CLICK_AWAY_DISTANCE) return false;
            return true;
        }
        return playerClickedAway(destX, destY, true, lastX, lastY, true, partnerX, partnerY);
    }

    /** Pure: whether a stale interactionTarget (without a laid-in course) may auto-engage follow. */
    public static boolean shouldAutoEngageFromInteractionTarget(boolean laidCourseOnPartner,
                                                                  boolean hasMoveDest, float destX, float destY,
                                                                  float partnerX, float partnerY,
                                                                  long nowMs, long suppressUntilMs) {
        if (laidCourseOnPartner) return true;
        if (nowMs < suppressUntilMs) return false;
        if (hasMoveDest && dist(destX, destY, partnerX, partnerY) > CLICK_AWAY_DISTANCE) return false;
        return true;
    }

    /** Pure: burn level the leader may use while a slower partner follows. */
    public static float convoyBurnCap(float leaderMaxBurn, float followerMaxBurn) {
        if (followerMaxBurn <= 0f) return leaderMaxBurn;
        return Math.min(leaderMaxBurn, followerMaxBurn);
    }

    /** Pure: chooses the routing mode based on where you and your partner are. */
    public static RouteMode chooseRouteMode(boolean sameLocation, boolean playerInHyperspace, boolean partnerInHyperspace) {
        if (sameLocation) return RouteMode.SAME_LOCATION;
        if (!playerInHyperspace) return RouteMode.EXIT_TO_HYPERSPACE;
        return partnerInHyperspace ? RouteMode.HYPERSPACE_TO_PARTNER : RouteMode.ENTER_PARTNER_SYSTEM;
    }

    /** Pure: chooses what the dashed tether line points to. */
    public static TetherKind tetherTargetKind(boolean sameLocation) {
        return sameLocation ? TetherKind.PARTNER_FLEET : TetherKind.JUMP_POINT;
    }

    private static float dist(float ax, float ay, float bx, float by) {
        float dx = ax - bx, dy = ay - by;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    static String partnerName() {
        try {
            String pid = INSTANCE.followingPeerId;
            if (pid != null && !pid.isEmpty()) return MultiplayerSession.get().displayNameForPeer(pid);
            return LiveCombatController.peerName(null);
        } catch (RuntimeException e) {
            return "your partner";
        }
    }

    /** Called every frame from the campaign loop. */
    /** Looks up the followed player's own controller by peer id (null when unknown). */
    public static PartnerFleetController followTarget(PartnerFleetRegistry registry, String peerId) {
        if (registry == null || peerId == null || peerId.isEmpty()) return null;
        return registry.getForPeer(peerId);
    }

    /** Pure: does this remote fleet state say that peer is following the leader with id leaderPeerId? */
    public static boolean followsLeader(MultiplayerMessage st, String leaderPeerId) {
        if (st == null || leaderPeerId == null || leaderPeerId.isEmpty()) return false;
        if (!st.getBool("fol", false)) return false;
        String to = st.get("folTo", "");
        if (to == null || to.isEmpty()) to = MultiplayerSession.HOST_PEER_ID;
        return leaderPeerId.equals(to);
    }

    /** Called every frame from the campaign loop with the registry of all remote players' stand-ins. */
    public synchronized void advance(PartnerFleetRegistry registry, boolean linked) {
        PartnerFleetController partner = followTarget(registry, followingPeerId);
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        CampaignFleetAPI me = sector.getPlayerFleet();
        CampaignFleetAPI pf = partner == null ? null : partner.getFleet();
        MultiplayerMessage st = partner == null ? null : partner.getLastState();
        boolean inCombat = false;
        try { inCombat = Global.getSettings().getCurrentState() == GameState.COMBAT; } catch (RuntimeException e) { inCombat = false; }

        // ---- follower side (0.9.0: driven directly by vanilla right-click Lay in Course on a partner fleet)
        SectorEntityToken courseTarget = null;
        try {
            if (sector.getCampaignUI() != null) {
                courseTarget = sector.getCampaignUI().getCurrentCourseTarget();
            }
        } catch (RuntimeException ignored) { courseTarget = null; }
        // Same-system Lay in Course stores the partner as the ultimate course target right away; the
        // "current" step is only filled in once the course display updates. Accept either one, and the
        // fleet the player fleet is set to follow, so a vanilla right-click on a partner is always seen.
        SectorEntityToken ultimateCourse = null;
        try {
            if (sector.getCampaignUI() != null) ultimateCourse = sector.getCampaignUI().getUltimateCourseTarget();
        } catch (RuntimeException ignored) { ultimateCourse = null; }
        // Only right-click Lay in Course (courseTarget / ultimateCourse) may auto-engage follow;
        // never use me.getInteractionTarget(), which Starsector sets on a normal left-click to hail/dock.
        SectorEntityToken partnerCourse = null;
        for (SectorEntityToken cand : new SectorEntityToken[] {courseTarget, ultimateCourse}) {
            if (cand instanceof CampaignFleetAPI && PartnerInteractionDialogPlugin.isPartnerFleet((CampaignFleetAPI) cand)) {
                partnerCourse = cand;
                break;
            }
        }
        boolean courseIsPartner = linked && !inCombat && partnerCourse != null;
        boolean laidCourseOnPartner = false;
        for (SectorEntityToken cand : new SectorEntityToken[] {courseTarget, ultimateCourse}) {
            if (cand instanceof CampaignFleetAPI && PartnerInteractionDialogPlugin.isPartnerFleet((CampaignFleetAPI) cand)) {
                laidCourseOnPartner = true;
                break;
            }
        }
        if (courseIsPartner && !laidCourseOnPartner && !following) {
            Vector2f md = null;
            try { md = me == null ? null : me.getMoveDestination(); } catch (RuntimeException ignored) {}
            Vector2f pcLoc = partnerCourse.getLocation();
            if (pcLoc != null && !shouldAutoEngageFromInteractionTarget(
                    false, md != null, md == null ? 0f : md.x, md == null ? 0f : md.y,
                    pcLoc.x, pcLoc.y, System.currentTimeMillis(), suppressInteractionTargetUntilMs)) {
                courseIsPartner = false;
                partnerCourse = null;
            }
        }
        trackLeftClick();
        // 0.9.0: arriving at the partner on a laid-in course opens the partner menu (vanilla encounter),
        // which cancels the course. Keep the course follow going unless the player clicked the partner.
        boolean arrivalDialogClosed = false;
        if (courseFollow && following && linked && !inCombat && pf != null
                && closeArrivalDialogAndRelayCourse(sector, pf)) {
            arrivalDialogClosed = true;
            courseIsPartner = true;
            partnerCourse = pf;
        }
        if (courseIsPartner) courseTarget = partnerCourse;
        // 0.10.1: a partner only stored as the followed entity (not as a laid-in course) is followed with
        // our own steering; laying a vanilla course here re-printed "Laying in an intercept course".
        if (courseIsPartner && !laidCourseOnPartner && !following && linked && !inCombat
                && System.currentTimeMillis() - lastLeftClickMs > 450L) {
            selfSteeredFollow = true;
        }
        if (laidCourseOnPartner && linked && !inCombat) courseFollow = true;
        if (courseIsPartner && !following
                && !mayReengageFollowFromCourse(System.currentTimeMillis(), suppressFollowReengageUntilMs)) {
            // Just cancelled: ignore a course that still points at the partner instead of restarting Follow.
            courseIsPartner = false;
            laidCourseOnPartner = false;
        }
        if (courseIsPartner) {
            String coursePeerId = PartnerFleetController.peerIdOf((CampaignFleetAPI) courseTarget);
            if (!following) {
                following = true;
                followingPeerId = (coursePeerId != null && !coursePeerId.isEmpty()) ? coursePeerId : MultiplayerSession.HOST_PEER_ID;
                lastMyLoc = me == null ? null : me.getContainingLocation();
                transitionGraceUntilMs = System.currentTimeMillis() + 3000L;
                routingCrossSystem = false;
                laidInTarget = courseTarget;
                lastSetDestination = null;
            } else if (coursePeerId != null && !coursePeerId.isEmpty()) {
                followingPeerId = coursePeerId;
            }
            // The followed player may have been chosen just above: use that player's own stand-in from here on.
            partner = followTarget(registry, followingPeerId);
            pf = partner == null ? null : partner.getFleet();
            st = partner == null ? null : partner.getLastState();
            if (laidCourseOnPartner && !arrivalDialogClosed) selfSteeredFollow = false;
        } else if (following && !routingCrossSystem && System.currentTimeMillis() > transitionGraceUntilMs
                && shouldStopForMissingCourse(selfSteeredFollow, courseTarget)) {
            // Player cleared course or clicked elsewhere — disengage cleanly without chatter.
            stopFollowing(null);
        }
        boolean vanillaPartnerCourse = laidCourseOnPartner && !arrivalDialogClosed;
        // 0.10.1: vanilla only steers while it actually has a course laid on the partner.

        if (following) {
            if (!linked || me == null || st == null) {
                stopFollowing("Stopped following your partner.");
            } else if (inCombat) {
                stopFollowing(null);
            } else {
                LocationAPI myLoc = me.getContainingLocation();
                long nowMs = System.currentTimeMillis();
                if (myLoc != null && lastMyLoc != null && myLoc != lastMyLoc) {
                    // 0.9.0: Player just crossed a Jump-Point into/out of Hyperspace!
                    // Keep Follow alive through the transition and let the partner fleet mirror settle.
                    transitionGraceUntilMs = nowMs + 3500L;
                    lastSetDestination = null;
                    laidInTarget = null;
                }
                lastMyLoc = myLoc;

                LocationAPI partnerLoc = (pf != null && pf.isAlive() && pf.getContainingLocation() != null)
                        ? pf.getContainingLocation()
                        : PartnerFleetController.resolveLocation(sector, st.get("loc", ""));

                if (myLoc == null || partnerLoc == null) {
                    currentTetherTarget = null;
                } else if (myLoc == partnerLoc && (pf == null || !pf.isAlive())) {
                    // Same location, waiting a frame for partner fleet mirror to materialize after jump
                    if (routingCrossSystem) {
                        finishCrossSystemRouting(sector);
                    } else {
                        laidInTarget = null;
                    }
                    currentTetherTarget = null;
                } else if (myLoc == partnerLoc && pf != null && pf.isAlive()) {
                    // Same location: clear any cross-system autopilot and steer directly to partner.
                    if (routingCrossSystem) {
                        finishCrossSystemRouting(sector);
                    }
                    currentTetherTarget = pf;
                    // Same-system follow draws only our dashed follow line: drop a vanilla course still
                    // laid on the followed partner (its animated arrows would draw a second line).
                    // Vanilla layInCourseFor stays in use only for cross-system / Hyperspace routing.
                    if (shouldClearSameSystemPartnerCourse(following, true, routingCrossSystem, laidCourseOnPartner)) {
                        try { if (sector.getCampaignUI() != null) sector.getCampaignUI().clearLaidInCourse(); } catch (RuntimeException ignored) {}
                        selfSteeredFollow = true;
                        courseFollow = false;
                        laidCourseOnPartner = false;
                        vanillaPartnerCourse = false;
                    }
                    Vector2f d = null;
                    try { d = me.getMoveDestination(); } catch (RuntimeException e) { d = null; }
                    Vector2f p = pf.getLocation();
                    Vector2f mineNow = me.getLocation();
                    boolean targetInDialog = !"Flying".equals(st.get("status", "Flying"));
                    boolean recentCancelInput = (nowMs - lastLeftClickMs < 1000L) || (nowMs - lastStopKeyMs < 1000L);
                    if (p != null && !vanillaPartnerCourse && !targetInDialog
                            && shouldCancelSelfSteeredFollow(
                                    d == null ? 0f : d.x, d == null ? 0f : d.y, d != null,
                                    lastSetDestination == null ? 0f : lastSetDestination.x,
                                    lastSetDestination == null ? 0f : lastSetDestination.y, lastSetDestination != null,
                                    p.x, p.y,
                                    mineNow == null ? 0f : mineNow.x, mineNow == null ? 0f : mineNow.y,
                                    recentCancelInput)) {
                        stopFollowing("Stopped following " + partnerName() + ".");
                    } else if (p != null) {
                        if (sector.getCampaignUI() != null && sector.getCampaignUI().isShowingDialog()) {
                            me.getStats().getFleetwideMaxBurnMod().unmodify("mp_convoy_catchup");
                        } else {
                            Vector2f mine = me.getLocation();
                            float distToPartner = mine == null ? ARRIVE_DISTANCE + 1f : dist(mine.x, mine.y, p.x, p.y);
                            // Stop at the combined fleet radii plus a small gap instead of the partner's center.
                            float stopDistance = Math.max(ARRIVE_DISTANCE,
                                    computeFollowStopDistance(me.getRadius(), pf.getRadius()));
                            if (distToPartner > stopDistance) {
                                if (!vanillaPartnerCourse) {
                                    Vector2f pv = pf.getVelocity();
                                    float lx = p.x + (pv == null ? 0f : pv.x * 0.45f);
                                    float ly = p.y + (pv == null ? 0f : pv.y * 0.45f);
                                    float[] dest = mine == null ? new float[] { lx, ly }
                                            : computeClampedDestination(mine.x, mine.y, p.x, p.y, lx, ly, stopDistance);
                                    me.setMoveDestination(dest[0], dest[1]);
                                    lastSetDestination = new Vector2f(dest[0], dest[1]);
                                }
                                if (distToPartner > stopDistance * 1.6f) {
                                    float catchup = Math.min(8f, Math.max(1f, (distToPartner - stopDistance) / 180f));
                                    me.getStats().getFleetwideMaxBurnMod().modifyFlat("mp_convoy_catchup", catchup, "Following partner");
                                } else {
                                    me.getStats().getFleetwideMaxBurnMod().unmodify("mp_convoy_catchup");
                                }
                            } else {
                                // Holding at the stand-off distance; Follow stays active and resumes
                                // chasing once the leader moves beyond the stand-off distance.
                                me.getStats().getFleetwideMaxBurnMod().unmodify("mp_convoy_catchup");
                                if (!vanillaPartnerCourse && mine != null) {
                                    me.setMoveDestination(mine.x, mine.y);
                                }
                                lastSetDestination = null;
                            }
                        }
                    }
                } else {
                    // Cross-system / Hyperspace auto-routing using native layInCourseFor(...)
                    // Left-mouse micro-corrections work naturally without cancelling the laid-in course!
                    SectorEntityToken ultimate = resolveCrossSystemTarget(sector, partnerLoc, pf, st);
                    if (ultimate == null) {
                        currentTetherTarget = null;
                    } else {
                        if (routingCrossSystem) {
                            // If the player explicitly turned off autopilot, stop following cleanly.
                            SectorEntityToken activeUltimate = null;
                            try { activeUltimate = sector.getCampaignUI() == null ? null : sector.getCampaignUI().getUltimateCourseTarget(); } catch (RuntimeException ignored) {}
                            if (activeUltimate == null) {
                                if (nowMs < transitionGraceUntilMs) {
                                    // 0.9.0: Jump-point arrival clears autopilot momentarily; re-lay course instead of cancelling Follow!
                                    try {
                                        sector.layInCourseFor(ultimate);
                                        laidInTarget = ultimate;
                                    } catch (RuntimeException ignored) {}
                                } else {
                                    stopFollowing("Stopped following " + partnerName() + ".");
                                }
                            } else if (laidInTarget != ultimate) {
                                try {
                                    sector.layInCourseFor(ultimate);
                                    laidInTarget = ultimate;
                                } catch (RuntimeException ignored) {}
                            }
                        } else {
                            routingCrossSystem = true;
                            lastSetDestination = null;
                            transitionGraceUntilMs = nowMs + 2500L;
                            try {
                                sector.layInCourseFor(ultimate);
                                laidInTarget = ultimate;
                            } catch (RuntimeException ignored) {}
                        }
                        if (following) {
                            currentTetherTarget = resolveTetherJumpPoint(sector, myLoc, partnerLoc, ultimate, me);
                        }
                    }
                }
            }
        } else {
            currentTetherTarget = null;
        }

        Map<String, String> convoy = resolvedConvoyGraph(registry);
        String meId = "";
        try { meId = MultiplayerSession.get().localPeerId(); } catch (RuntimeException ignored) {}
        // Cycle-safe: if our own follow edge was dropped to break a follow circle, do not mirror burn.
        boolean ownEdgeKept = following && convoy.containsKey(meId);
        mirrorSustainedBurn(me, st, linked && !inCombat && (!following || ownEdgeKept));

        // ---- leader side: slow down while the partner follows us in the same area
        // Leader side: slow down to the slowest player (of ALL remote players) who follows us in the same area.
        boolean partnerFollows = false;
        float followerMax = 0f;
        String myPeerId = "";
        try { myPeerId = MultiplayerSession.get().localPeerId(); } catch (RuntimeException ignored) {}
        PartnerFleetController tetherFollower = null;
        java.util.Set<String> convoyFollowers = FollowTopology.transitiveFollowers(convoy, myPeerId);
        if (linked && registry != null && me != null && !inCombat) {
            for (PartnerFleetController c : registry.all()) {
                if (c == null) continue;
                MultiplayerMessage cs = c.getLastState();
                // Fan-in and transitive chains: every player that follows us directly or through a chain.
                if (c.getPeerId() == null || !convoyFollowers.contains(c.getPeerId())) continue;
                CampaignFleetAPI cf = c.getFleet();
                if (cf != null && cf.isAlive() && cf.getContainingLocation() != me.getContainingLocation()) continue;
                partnerFollows = true;
                if (tetherFollower == null) tetherFollower = c;
                float fb = cs.getFloat("mburn", 0f);
                if (fb > 0f && (followerMax <= 0f || fb < followerMax)) followerMax = fb;
            }
        }
        applyBurnCap(me, partnerFollows, followerMax);
        if (tetherFollower != null) {
            updateLeaderTether(sector, me, tetherFollower.getFleet(), tetherFollower.getLastState(), linked && !inCombat);
        } else {
            updateLeaderTether(sector, me, pf, st, linked && !inCombat);
        }
        updateHud(sector, partnerFollows, linked && !inCombat);
    }

    private static SectorEntityToken resolveCrossSystemTarget(SectorAPI sector, LocationAPI partnerLoc,
                                                              CampaignFleetAPI pf, MultiplayerMessage st) {
        if (partnerLoc instanceof StarSystemAPI) {
            StarSystemAPI sys = (StarSystemAPI) partnerLoc;
            if (sys.getHyperspaceAnchor() != null) return sys.getHyperspaceAnchor();
            if (sys.getCenter() != null) return sys.getCenter();
        }
        if (pf != null && pf.isAlive() && pf.getContainingLocation() != null) return pf;
        if (partnerLoc != null && partnerLoc.isHyperspace() && st != null) {
            return sector.getHyperspace().createToken(st.getFloat("x", 0f), st.getFloat("y", 0f));
        }
        return null;
    }

    private static SectorEntityToken resolveTetherJumpPoint(SectorAPI sector, LocationAPI myLoc,
                                                            LocationAPI partnerLoc, SectorEntityToken ultimate,
                                                            CampaignFleetAPI me) {
        try {
            SectorEntityToken step = sector.getCampaignUI() == null ? null : sector.getCampaignUI().getNextStepForCourse(ultimate);
            if (step != null && step.getContainingLocation() == myLoc) return step;
        } catch (RuntimeException ignored) {}
        try {
            if (myLoc != null && !myLoc.isHyperspace() && me != null && me.getLocation() != null) {
                List<SectorEntityToken> jps = myLoc.getJumpPoints();
                SectorEntityToken best = null;
                float bestD = Float.MAX_VALUE;
                for (SectorEntityToken jp : jps) {
                    if (jp == null || jp.getLocation() == null) continue;
                    float d = Misc.getDistance(me.getLocation(), jp.getLocation());
                    if (d < bestD) { bestD = d; best = jp; }
                }
                if (best != null) return best;
            }
            if (myLoc != null && myLoc.isHyperspace() && partnerLoc instanceof StarSystemAPI) {
                StarSystemAPI sys = (StarSystemAPI) partnerLoc;
                if (sys.getHyperspaceAnchor() != null) return sys.getHyperspaceAnchor();
            }
        } catch (RuntimeException ignored) {}
        return ultimate != null && ultimate.getContainingLocation() == myLoc ? ultimate : null;
    }

    private void updateLeaderTether(SectorAPI sector, CampaignFleetAPI me, CampaignFleetAPI pf, MultiplayerMessage st, boolean ok) {
        leaderTetherTarget = null;
        partnerFollowsUs = false;
        if (!ok || following || me == null || st == null || !st.getBool("fol", false)) return;
        partnerFollowsUs = true;
        try {
            LocationAPI myLoc = me.getContainingLocation();
            LocationAPI partnerLoc = (pf != null && pf.isAlive() && pf.getContainingLocation() != null)
                    ? pf.getContainingLocation()
                    : PartnerFleetController.resolveLocation(sector, st.get("loc", ""));
            if (myLoc == null) { partnerFollowsUs = false; return; }
            if (partnerLoc == myLoc && pf != null && pf.isAlive()) {
                leaderTetherTarget = pf;
            } else if (partnerLoc != null) {
                // Partner is in another system or Hyperspace: point to where they will come through.
                SectorEntityToken ultimate = resolveCrossSystemTarget(sector, partnerLoc, pf, st);
                leaderTetherTarget = resolveTetherJumpPoint(sector, myLoc, partnerLoc, ultimate, me);
            }
        } catch (RuntimeException e) {
            leaderTetherTarget = null;
        }
    }

    /** Raw follow graph of all players with follow circles broken deterministically. */
    static Map<String, String> resolvedConvoyGraph(PartnerFleetRegistry registry) {
        Map<String, MultiplayerMessage> states = new java.util.LinkedHashMap<String, MultiplayerMessage>();
        if (registry != null) {
            for (PartnerFleetController c : registry.all()) {
                if (c != null && c.getPeerId() != null) states.put(c.getPeerId(), c.getLastState());
            }
        }
        MultiplayerSession session = MultiplayerSession.get();
        String meId = "";
        try { meId = session.localPeerId(); } catch (RuntimeException ignored) {}
        String myTo = FollowPartnerController.get().getFollowingPeerId(session);
        return FollowTopology.resolveCycles(FollowTopology.buildGraph(meId, myTo, states));
    }

    private boolean mirroredBurnOn = false;

    /**
     * The one travel toggle Follow switches on the local player's own fleet so the follower keeps pace
     * with the leader. This is a gameplay convenience on OUR fleet (it changes how our fleet moves),
     * not part of drawing the partner's fleet: the partner stand-in gets its abilities and burn level
     * generically through CampaignStateApplier, with no ability ids named there.
     */
    static final String FOLLOW_TRAVEL_TOGGLE = "sustained_burn";

    /** Follower: switch our own Sustained Burn on or off to match the leader we are following. */
    private void mirrorSustainedBurn(CampaignFleetAPI me, MultiplayerMessage st, boolean ok) {
        if (me == null) return;
        try {
            com.fs.starfarer.api.characters.AbilityPlugin mine = me.getAbility(FOLLOW_TRAVEL_TOGGLE);
            boolean ownOn = mine != null && (mine.isActive() || mine.isActiveOrInProgress());
            boolean leaderOn = false;
            if (st != null) {
                for (String id : com.makethefuture.multiplayer.net.Phase2Protocol.decodeAbilities(st.get("ab", ""))) {
                    if (FOLLOW_TRAVEL_TOGGLE.equals(id)) { leaderOn = true; break; }
                }
            }
            boolean usable = mine != null && mine.isUsable() && !mine.isOnCooldown();
            int action = sustainedBurnMirrorAction(following && ok, leaderOn, ownOn, usable);
            if (action > 0) {
                mine.activate();
                mirroredBurnOn = true;
            } else if (action < 0 && mirroredBurnOn) {
                mine.deactivate();
                mirroredBurnOn = false;
            } else if (!following) {
                mirroredBurnOn = false;
            }
        } catch (RuntimeException e) {
            // ability not available
        }
    }

    private void applyBurnCap(CampaignFleetAPI me, boolean partnerFollows, float followerMax) {
        if (me == null) return;
        try {
            StatBonus burn = me.getStats().getFleetwideMaxBurnMod();
            if (!partnerFollows || followerMax <= 0f) {
                if (burnCapped) {
                    burn.unmodify(BURN_MOD);
                    burnCapped = false;
                }
                return;
            }
            burn.unmodify(BURN_MOD);
            float myMax = me.getFleetData().getBurnLevel();
            float cap = convoyBurnCap(myMax, followerMax);
            if (cap < myMax - 0.05f) {
                burn.modifyFlat(BURN_MOD, -(myMax - cap), "Matching partner's speed");
                burnCapped = true;
            } else {
                burnCapped = false;
            }
        } catch (RuntimeException e) {
            // ignore
        }
    }

    private void updateHud(SectorAPI sector, boolean partnerFollows, boolean show) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null || ui.getMessageDisplay() == null) return;
            String wantFollow = show && following
                    ? ("Following " + partnerName() + (routingCrossSystem ? " (en route)" : "")) : null;
            String wantLead = show && partnerFollows ? partnerName() + " following"
                    + (burnCapped ? " (burn matched)" : "") : null;
            if (hudFollower != null && !hudFollower.equals(wantFollow)) {
                ui.getMessageDisplay().removeMessage(hudFollower);
                hudFollower = null;
            }
            if (wantFollow != null && hudFollower == null) {
                ui.getMessageDisplay().addMessage(wantFollow, Misc.getHighlightColor());
                hudFollower = wantFollow;
            }
            if (hudLeader != null && !hudLeader.equals(wantLead)) {
                ui.getMessageDisplay().removeMessage(hudLeader);
                hudLeader = null;
            }
            if (wantLead != null && hudLeader == null) {
                ui.getMessageDisplay().addMessage(wantLead, Misc.getHighlightColor());
                hudLeader = wantLead;
            }
        } catch (RuntimeException e) {
            // ignore
        }
    }

    /** Removes the slow-down and the on-screen lines before saving, so saves never keep them. */
    public synchronized void beforeSave() {
        try {
            SectorAPI sector = Global.getSector();
            CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            if (me != null) me.getStats().getFleetwideMaxBurnMod().unmodify(BURN_MOD);
            burnCapped = false;
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null && ui.getMessageDisplay() != null) {
                if (hudFollower != null) ui.getMessageDisplay().removeMessage(hudFollower);
                if (hudLeader != null) ui.getMessageDisplay().removeMessage(hudLeader);
            }
            hudFollower = null;
            hudLeader = null;
        } catch (RuntimeException e) {
            // ignore
        }
    }

    /** The connection ended. */
    public synchronized void reset() {
        stopFollowing(null);
        beforeSave();
    }

    private void trackLeftClick() {
        try {
            boolean down = org.lwjgl.input.Mouse.isCreated() && org.lwjgl.input.Mouse.isButtonDown(0);
            if (down && !leftMouseWasDown) lastLeftClickMs = System.currentTimeMillis();
            leftMouseWasDown = down;
        } catch (Throwable ignored) {}
        try {
            boolean sDown = org.lwjgl.input.Keyboard.isCreated() && org.lwjgl.input.Keyboard.isKeyDown(org.lwjgl.input.Keyboard.KEY_S);
            if (sDown && !stopKeyWasDown) lastStopKeyMs = System.currentTimeMillis();
            stopKeyWasDown = sDown;
        } catch (Throwable ignored) {}
    }

    /** Closes a partner menu that vanilla opened because the follower caught up with the partner on a
     *  laid-in course, then lays the course in again. A menu opened by the player's own left-click stays. */
    private boolean closeArrivalDialogAndRelayCourse(SectorAPI sector, CampaignFleetAPI pf) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null) return false;
            com.fs.starfarer.api.campaign.InteractionDialogAPI d = ui.getCurrentInteractionDialog();
            if (d == null || !(d.getPlugin() instanceof PartnerInteractionDialogPlugin)) return false;
            SectorEntityToken t = d.getInteractionTarget();
            if (!(t instanceof CampaignFleetAPI) || !PartnerInteractionDialogPlugin.isPartnerFleet(t)) return false;
            if (((PartnerInteractionDialogPlugin) d.getPlugin()).isAutoOpenedTrade()) return false;
            if (System.currentTimeMillis() - lastLeftClickMs < 1500L) return false;
            d.dismiss();
            // 0.10.1: do not re-lay the vanilla course (it printed "Laying in an intercept course" again).
            selfSteeredFollow = true;
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }
}

