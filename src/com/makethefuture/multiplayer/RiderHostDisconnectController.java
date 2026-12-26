package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.combat.ViewportAPI;

/**
 * Ride in Host's Fleet: recovery when the Host disconnects (design Section 5).
 *
 * Recovery order on a rider guest:
 *  1. Grace window: keep the rider state and keep retrying the Host, so a short drop or a
 *     Host restart resumes riding without disturbing anything.
 *  2. Promote a new Host: remaining players are elected deterministically when exactly two remain
 *     (riders preferred in mixed lobbies, then lowest player id). With three or more remaining the
 *     design calls for a quorum vote, which needs a player-to-player channel that does not exist once
 *     the Host is gone, so promotion cannot complete in that case. Promotion also cannot complete
 *     while the elected player has no reachable address for the others.
 *  3. Clean single-player: stop retrying, release the rider's local fleet (visible, normal upkeep,
 *     normal engagement, steering and camera), and leave the save playable.
 *  4. Main menu: only if the single-player release itself fails, save and exit to the main menu.
 */
public final class RiderHostDisconnectController {
    private static final Logger log = Global.getLogger(RiderHostDisconnectController.class);
    private static final RiderHostDisconnectController INSTANCE = new RiderHostDisconnectController();

    public static RiderHostDisconnectController get() { return INSTANCE; }

    /** How long a rider keeps waiting for the Host to come back before recovery starts. */
    public static final long GRACE_WINDOW_MS = 30_000L;

    public enum Phase { IDLE, GRACE, DONE }

    public enum Action { WAIT, RESUME, PROMOTE_LOCAL, SINGLE_PLAYER }

    /** One remaining player from the last roster before the Host link was lost. */
    public static final class Candidate {
        public final String id;
        public final boolean rider;
        public Candidate(String id, boolean rider) {
            this.id = id == null ? "" : id;
            this.rider = rider;
        }
    }

    public static final class Decision {
        public final Action action;
        public final String electedId;
        public final String method;
        public final int remaining;
        Decision(Action action, String electedId, String method, int remaining) {
            this.action = action;
            this.electedId = electedId == null ? "" : electedId;
            this.method = method == null ? "" : method;
            this.remaining = remaining;
        }
    }

    private Phase phase = Phase.IDLE;
    private long lostAtMs = 0L;
    private String lostReason = "";
    private String selfId = "";
    private final List<Candidate> remaining = new ArrayList<Candidate>();
    private boolean promotionSupported = false;

    private RiderHostDisconnectController() {}

    // ------------------------------------------------------------------ pure decisions

    /**
     * Pure: remaining players after the Host left = the local player plus every roster entry that is
     * neither the Host nor the local player.
     */
    public static List<Candidate> remainingPlayers(String selfId, boolean selfRider, Collection<Candidate> roster) {
        List<Candidate> out = new ArrayList<Candidate>();
        String self = selfId == null || selfId.isEmpty() ? "self" : selfId;
        out.add(new Candidate(self, selfRider));
        if (roster != null) {
            for (Candidate c : roster) {
                if (c == null || c.id.isEmpty()) continue;
                if (MultiplayerSession.HOST_PEER_ID.equals(c.id) || self.equals(c.id)) continue;
                boolean dup = false;
                for (Candidate o : out) if (o.id.equals(c.id)) dup = true;
                if (!dup) out.add(c);
            }
        }
        return out;
    }

    /**
     * Pure: deterministic next Host among the remaining players. Riders are preferred over Own Fleet
     * players (mixed lobbies, design Section 11); ties go to the lowest player id.
     * Returns "" when fewer than two players remain (nobody to promote).
     */
    public static String electNextHost(List<Candidate> remaining) {
        if (remaining == null || remaining.size() < 2) return "";
        boolean anyRider = false;
        for (Candidate c : remaining) if (c.rider) anyRider = true;
        List<String> pool = new ArrayList<String>();
        for (Candidate c : remaining) {
            if (c.id.isEmpty()) continue;
            if (anyRider && !c.rider) continue;
            pool.add(c.id);
        }
        if (pool.isEmpty()) return "";
        Collections.sort(pool);
        return pool.get(0);
    }

    /** Pure: election method name for diagnostics. */
    public static String electionMethod(int remainingCount) {
        if (remainingCount <= 1) return "none";
        if (remainingCount == 2) return "tiebreaker";
        return "quorum-vote";
    }

    /**
     * Pure: recovery decision.
     * @param reconnected Host link is back
     * @param elapsedMs time since the Host link was lost
     * @param selfId local player id
     * @param remaining remaining players including the local player
     * @param promotionSupported true only when the elected player can actually be reached by the others
     */
    public static Decision decide(boolean reconnected, long elapsedMs, long graceMs, String selfId,
                                  List<Candidate> remaining, boolean promotionSupported) {
        int n = remaining == null ? 0 : remaining.size();
        if (reconnected) return new Decision(Action.RESUME, "", "", n);
        if (elapsedMs < graceMs) return new Decision(Action.WAIT, "", "", n);
        String method = electionMethod(n);
        String elected = electNextHost(remaining);
        String self = selfId == null || selfId.isEmpty() ? "self" : selfId;
        // Exactly two remaining: deterministic tiebreaker. Three or more: quorum vote, which cannot be
        // held without a channel between the remaining players.
        boolean electionPossible = n == 2 && !elected.isEmpty();
        if (electionPossible && promotionSupported && elected.equals(self)) {
            return new Decision(Action.PROMOTE_LOCAL, elected, method, n);
        }
        return new Decision(Action.SINGLE_PLAYER, elected, method, n);
    }

    // ------------------------------------------------------------------ runtime

    /** Called from MultiplayerSession when a linked guest loses the Host link. */
    public synchronized void onHostLinkLost(long now, String reason, String localId, boolean localRider,
                                            Collection<Candidate> rosterSnapshot) {
        if (!localRider) return;
        if (phase == Phase.GRACE) return;
        phase = Phase.GRACE;
        lostAtMs = now;
        lostReason = reason == null ? "" : reason;
        selfId = localId == null ? "" : localId;
        remaining.clear();
        remaining.addAll(remainingPlayers(selfId, true, rosterSnapshot));
        log.info("Multiplayer: host disconnect detected | role=rider reason=" + safe(lostReason)
                + " remaining=" + remaining.size());
        log.info("Multiplayer: host disconnect grace started | windowMs=" + GRACE_WINDOW_MS
                + " retrying=yes");
    }

    /** True while the rider state must be kept intact because the Host may still come back. */
    public synchronized boolean shouldHoldRiderState() {
        return phase == Phase.GRACE;
    }

    public synchronized Phase getPhase() { return phase; }

    public synchronized void reset() {
        phase = Phase.IDLE;
        remaining.clear();
        lostReason = "";
        selfId = "";
    }

    /** Test hook: allow promotion to be treated as reachable. */
    synchronized void setPromotionSupportedForTests(boolean v) { promotionSupported = v; }

    /** Campaign tick. Safe to call every frame. */
    public void advance(SectorAPI sector) {
        MultiplayerSession session = MultiplayerSession.get();
        Action action;
        Decision d;
        synchronized (this) {
            if (phase != Phase.GRACE) return;
            long now = System.currentTimeMillis();
            boolean linked = session.isLinked() && !session.isHostSide();
            d = decide(linked, now - lostAtMs, GRACE_WINDOW_MS, selfId, remaining, promotionSupported);
            action = d.action;
            if (action == Action.WAIT) return;
            phase = Phase.DONE;
        }
        if (action == Action.RESUME) {
            log.info("Multiplayer: host disconnect grace ended | reconnected=yes riding=resumed");
            synchronized (this) { phase = Phase.IDLE; }
            return;
        }
        log.info("Multiplayer: host disconnect grace ended | reconnected=no elapsedMs>=" + GRACE_WINDOW_MS);
        log.info("Multiplayer: host migration election | remaining=" + d.remaining + " method=" + d.method
                + " elected=" + safe(d.electedId));

        if (action == Action.PROMOTE_LOCAL && session.promoteLocalToHostOnMigration()) {
            log.info("Multiplayer: host migration promotion | result=ok newHost=local");
            boolean released = RiderFleetController.get().releaseRiderToSinglePlayer(sector);
            if (released) {
                notify(sector, "The Host disconnected. You are now the Host, and your fleet is yours to command again.");
                return;
            }
        } else {
            String why;
            if (d.remaining <= 1) why = "no other players remain";
            else if (d.remaining >= 3) why = "vote among remaining players not possible";
            else if (!promotionSupported) why = "new Host cannot be reached by the other players";
            else why = "another player was elected";
            log.info("Multiplayer: host migration promotion | result=not-completed reason=" + why);
        }

        boolean ok = false;
        try {
            session.stopReconnectingAfterHostLoss();
            ok = RiderFleetController.get().releaseRiderToSinglePlayer(sector);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: single-player recovery error: " + e);
            ok = false;
        }
        if (ok) {
            log.info("Multiplayer: single-player recovery | result=ok fleet=released upkeep=normal controls=normal");
            notify(sector, "The Host disconnected. You can keep playing on your own and save your game.");
            return;
        }
        log.warn("Multiplayer: single-player recovery | result=failed action=return-to-main-menu");
        try {
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null) {
                ui.addMessage("The Host disconnected and your fleet could not be restored. Saving and returning to the main menu.");
                if (!ui.cmdSaveAndExit()) ui.cmdExitWithoutSaving();
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: return to main menu failed: " + e);
        }
    }

    private static void notify(SectorAPI sector, String text) {
        try {
            MultiplayerChatUI.recordSystemNotice(text);
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null) ui.addMessage("Multiplayer: " + text, com.fs.starfarer.api.util.Misc.getHighlightColor());
        } catch (RuntimeException ignored) {}
    }

    private static String safe(String v) {
        return v == null || v.trim().isEmpty() ? "-" : v.trim();
    }

    /** Restores the camera to normal player control, centered on the local fleet. */
    static void restoreCamera(SectorAPI sector, CampaignFleetAPI pf) {
        try {
            ViewportAPI vp = sector == null ? null : sector.getViewport();
            if (vp == null) return;
            vp.setExternalControl(false);
            if (pf != null && pf.getLocation() != null) vp.setCenter(pf.getLocation());
        } catch (RuntimeException ignored) {}
    }
}
