package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.log4j.Logger;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.characters.AbilityPlugin;
import com.fs.starfarer.api.input.InputEventAPI;
import com.makethefuture.multiplayer.net.RiderProtocol;

/**
 * Rider input &amp; world guards (Ride in Host's Fleet, design Section 13):
 *  - ability hotbar 1-0 (CORE_ABILITY_1..10), ability set switching (CORE_ABILITY_BAR_1..5),
 *    and ability bar clicks are consumed in processCampaignInputPreCore, before the vanilla
 *    ability bar UI sees them;
 *  - Tab sector map course plotting: map mouse clicks are consumed while the map is open and any
 *    laid-in course on the rider's local fleet is cleared every tick;
 *  - right-click release on the campaign view (vanilla "lay in a course" click) is consumed for
 *    riders; right-click press, drag and mouse moves stay untouched so free-look camera pan works;
 *  - PvP challenges involving any fleet with active riders are refused with a player-facing message.
 * Hosts and Own Fleet guests are never affected.
 */
public final class RiderInputGuards {
    private static final Logger log = Global.getLogger(RiderInputGuards.class);

    public static final String PVP_BLOCKED_MESSAGE = "PvP battles aren't supported while a player is riding in this fleet.";

    /** Ability slot controls, in slot order (vanilla controls are remappable, so match controls, not keys). */
    public static final String[] ABILITY_CONTROLS = {
        "CORE_ABILITY_1", "CORE_ABILITY_2", "CORE_ABILITY_3", "CORE_ABILITY_4", "CORE_ABILITY_5",
        "CORE_ABILITY_6", "CORE_ABILITY_7", "CORE_ABILITY_8", "CORE_ABILITY_9", "CORE_ABILITY_10"
    };
    public static final String[] ABILITY_BAR_CONTROLS = {
        "CORE_ABILITY_BAR_1", "CORE_ABILITY_BAR_2", "CORE_ABILITY_BAR_3", "CORE_ABILITY_BAR_4", "CORE_ABILITY_BAR_5"
    };

    /** Vanilla ability bar geometry (ui/newui ability bar): bottom-left anchored, 56px tall slots. */
    static final float ABILITY_BAR_MAX_HEIGHT = 120f;
    static final float ABILITY_BAR_MAX_WIDTH = 900f;

    private static boolean guardsActiveLogged = false;
    private static boolean hadCourseLogged = false;
    private static final Set<String> loggedSuppressedAbilities = new HashSet<String>();
    private static long lastAbilityBlockLogMs = 0L;
    private static long lastAbilityBarClickLogMs = 0L;
    private static long lastMapClickLogMs = 0L;
    private static long lastRightClickLogMs = 0L;
    private static final long LOG_THROTTLE_MS = 5000L;

    private RiderInputGuards() {}

    // ------------------------------------------------------------------ pure decisions

    /** Pure: ability hotbar / ability set control pressed by a rider in open flight. */
    public static boolean shouldBlockAbilityControl(boolean localRider, boolean openFlight, boolean abilityControl) {
        return localRider && openFlight && abilityControl;
    }

    /** Pure: mouse click inside the bottom-left ability bar area by a rider in open flight. */
    public static boolean shouldBlockAbilityBarClick(boolean localRider, boolean openFlight, boolean mouseButtonEvent,
                                                     float x, float y, float screenW, float screenH) {
        if (!localRider || !openFlight || !mouseButtonEvent) return false;
        float scale = screenH > 0f ? Math.max(1f, screenH / 1080f) : 1f;
        float maxY = ABILITY_BAR_MAX_HEIGHT * scale;
        float maxX = Math.min(screenW > 0f ? screenW : ABILITY_BAR_MAX_WIDTH, ABILITY_BAR_MAX_WIDTH * scale);
        return x >= 0f && y >= 0f && y <= maxY && x <= maxX;
    }

    /** Pure: map click that could plot a course / set a destination while a rider has the sector map open. */
    public static boolean shouldBlockMapCourseClick(boolean localRider, boolean mapOpen, boolean leftClick, boolean rightRelease) {
        return localRider && mapOpen && (leftClick || rightRelease);
    }

    /** Pure: right-click release on the open campaign view by a rider (course / intercept click). */
    public static boolean shouldBlockRightClickRelease(boolean localRider, boolean openFlight, boolean rightRelease) {
        return localRider && openFlight && rightRelease;
    }

    /**
     * Pure: should a PvP challenge between the local player and {@code otherPeerId} be refused because
     * either fleet has active riders?
     */
    public static boolean pvpBlockedByRiders(boolean localRider, boolean localFleetHasRiders,
                                             boolean otherIsRider, boolean otherFleetHasRiders) {
        return localRider || localFleetHasRiders || otherIsRider || otherFleetHasRiders;
    }

    /** Pure: does the fleet of {@code peerId} carry active riders? {@code riderOfByPeer} lists riderOf for every remote peer. */
    public static boolean fleetHasRiders(String peerId, String hostPeerId, Collection<String> riderOfByPeer) {
        if (peerId == null || peerId.isEmpty() || riderOfByPeer == null) return false;
        String fleetOwner = peerId;
        for (String r : riderOfByPeer) {
            // A rider's own "fleet" is the fleet it rides in.
            if (peerId.equals(r)) return true;
        }
        for (String r : riderOfByPeer) {
            if (r != null && !r.trim().isEmpty() && fleetOwner.equals(r.trim())) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ runtime helpers

    static boolean isLocalRider() {
        try {
            MultiplayerSession s = MultiplayerSession.get();
            return s.isLinked() && (RiderFleetController.get().isLocalRider() || s.isLocalSpectator());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isAbilityControl(InputEventAPI e) {
        for (String c : ABILITY_CONTROLS) {
            try { if (e.isControlDownEvent(c)) return true; } catch (RuntimeException ignored) {}
        }
        for (String c : ABILITY_BAR_CONTROLS) {
            try { if (e.isControlDownEvent(c)) return true; } catch (RuntimeException ignored) {}
        }
        // No raw 1-0 key fallback: ability controls are remappable, and a rebound number key
        // may belong to another control.
        return false;
    }

    private static boolean throttled(long last, long now) { return now - last >= LOG_THROTTLE_MS; }

    /**
     * processCampaignInputPreCore: runs before the vanilla screen UI (ability bar) and core tabs see input.
     */
    public static void processPreCore(List<InputEventAPI> events, boolean openFlight) {
        if (events == null || events.isEmpty()) return;
        boolean rider = isLocalRider();
        if (rider != guardsActiveLogged) {
            guardsActiveLogged = rider;
            log.info("Multiplayer: rider input guards " + (rider ? "active" : "inactive")
                    + " (abilities, map course plotting, right-click courses)");
        }
        if (!rider) return;
        SectorAPI sector = Global.getSector();
        boolean mapOpen = false;
        try {
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            mapOpen = ui != null && ui.getCurrentCoreTab() == CoreUITabId.MAP;
        } catch (RuntimeException ignored) {}
        if (!openFlight && !mapOpen) return;
        float sw = 1920f, sh = 1080f;
        try {
            sw = Global.getSettings().getScreenWidth();
            sh = Global.getSettings().getScreenHeight();
        } catch (RuntimeException ignored) {}
        long now = System.currentTimeMillis();
        for (InputEventAPI e : events) {
            if (e == null || e.isConsumed()) continue;
            if (openFlight && e.isKeyboardEvent()) {
                if (shouldBlockAbilityControl(rider, openFlight, isAbilityControl(e))) {
                    e.consume();
                    if (throttled(lastAbilityBlockLogMs, now)) {
                        lastAbilityBlockLogMs = now;
                        log.info("Multiplayer: rider ability hotbar input blocked (Host controls fleet abilities)");
                    }
                    continue;
                }
            }
            if (!e.isMouseEvent()) continue;
            boolean left = e.isLMBDownEvent() || e.isLMBUpEvent();
            boolean rightDown = e.isRMBDownEvent();
            boolean rightUp = e.isRMBUpEvent();
            if (openFlight && shouldBlockAbilityBarClick(rider, openFlight, left || rightDown || rightUp,
                    e.getX(), e.getY(), sw, sh)) {
                e.consume();
                if (throttled(lastAbilityBarClickLogMs, now)) {
                    lastAbilityBarClickLogMs = now;
                    log.info("Multiplayer: rider ability bar click blocked");
                }
                continue;
            }
            if (shouldBlockMapCourseClick(rider, mapOpen, left, rightUp)) {
                e.consume();
                if (throttled(lastMapClickLogMs, now)) {
                    lastMapClickLogMs = now;
                    log.info("Multiplayer: rider sector map course click blocked");
                }
                continue;
            }
            if (shouldBlockRightClickRelease(rider, openFlight, rightUp)) {
                // Let a right-click on the Host's active dialogue entity pass through the UI
                // to processCampaignInputPreFleetControl, which consumes it there.
                if (MultiplayerHotkeyListener.deferDialogueRightClick(e)) continue;
                // Partner stand-in follow is decided on right-click press, which is left untouched.
                e.consume();
                if (throttled(lastRightClickLogMs, now)) {
                    lastRightClickLogMs = now;
                    log.info("Multiplayer: rider right-click course on campaign view blocked");
                }
            }
        }
    }

    /** Rider tick: clear any laid-in course or interaction target that slipped onto the rider's local fleet. */
    public static void clearRiderCourses(SectorAPI sector) {
        if (sector == null || !isLocalRider()) return;
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            boolean hadCourse = false;
            if (ui != null && (ui.getUltimateCourseTarget() != null || ui.getCurrentCourseTarget() != null)) {
                ui.clearLaidInCourse();
                hadCourse = true;
            }
            CampaignFleetAPI pf = sector.getPlayerFleet();
            if (pf != null) {
                SectorEntityToken it = pf.getInteractionTarget();
                if (it != null && it != pf) {
                    pf.setInteractionTarget(null);
                    hadCourse = true;
                }
            }
            if (hadCourse && !hadCourseLogged) {
                log.info("Multiplayer: cleared a laid-in course on the rider's local fleet (Host controls fleet movement)");
            }
            hadCourseLogged = hadCourse;
        } catch (RuntimeException ignored) {}
    }

    /** Rider tick: switch off any local ability that became active on the rider's local fleet. */
    public static void suppressRiderAbilities(SectorAPI sector) {
        if (sector == null || !isLocalRider()) {
            loggedSuppressedAbilities.clear();
            return;
        }
        try {
            CampaignFleetAPI pf = sector.getPlayerFleet();
            if (pf == null || pf.getAbilities() == null) return;
            for (AbilityPlugin a : new ArrayList<AbilityPlugin>(pf.getAbilities().values())) {
                if (a == null) continue;
                // Vanilla dims the hotbar icon while an ability is force-disabled; lasts one frame, so re-apply.
                try { a.forceDisable(); } catch (RuntimeException ignored) {}
                String id = String.valueOf(a.getId());
                if (a.isActiveOrInProgress()) {
                    a.deactivate();
                    // Log once per activation, not every frame while the ability is still winding down.
                    if (loggedSuppressedAbilities.add(id)) {
                        log.info("Multiplayer: deactivated rider local ability " + id);
                    }
                } else {
                    loggedSuppressedAbilities.remove(id);
                }
            }
        } catch (RuntimeException ignored) {}
    }

    // ------------------------------------------------------------------ PvP

    private static List<String> remoteRiderOfs(MultiplayerSession s) {
        List<String> out = new ArrayList<String>();
        try {
            for (MultiplayerSession.RemotePeer rp : s.getRemotePeers()) {
                if (rp != null) out.add(rp.riderOf == null ? "" : rp.riderOf);
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    /** Does the local player's fleet have active riders (Host with riders, or the local player is a rider)? */
    public static boolean localFleetHasActiveRiders() {
        MultiplayerSession s = MultiplayerSession.get();
        if (!s.isLinked()) return false;
        if (RiderFleetController.get().isLocalRider()) return true;
        if (!s.isHostSide()) return false;
        if (!RiderFleetController.get().getHostRiderShipToPeer().isEmpty()) return true;
        for (String r : remoteRiderOfs(s)) {
            if (RiderProtocol.isRiderPeer(r)) return true;
        }
        return false;
    }

    /** Does the fleet of {@code otherPeerId} involve active riders? */
    public static boolean peerFleetHasActiveRiders(String otherPeerId) {
        MultiplayerSession s = MultiplayerSession.get();
        if (!s.isLinked() || otherPeerId == null || otherPeerId.isEmpty()) return false;
        String riderOf = s.getPeerRiderOf(otherPeerId);
        if (RiderProtocol.isRiderPeer(riderOf)) return true;
        if (s.isHostSide()) return false; // remote Own Fleet guests have no riders of their own
        // Joiner side: the Host's fleet has riders if any roster entry rides in the Host.
        if (MultiplayerSession.HOST_PEER_ID.equals(otherPeerId)) {
            for (String r : remoteRiderOfs(s)) {
                if (RiderProtocol.isRiderPeer(r)) return true;
            }
        }
        return false;
    }

    /** True when a PvP challenge with {@code otherPeerId} must be refused. */
    public static boolean isPvpBlocked(String otherPeerId) {
        try {
            MultiplayerSession s = MultiplayerSession.get();
            if (!s.isLinked()) return false;
            if (s.isLocalSpectator() || s.isPeerSpectator(otherPeerId)) return true;
            boolean localRider = RiderFleetController.get().isLocalRider();
            return pvpBlockedByRiders(localRider, localFleetHasActiveRiders(), false, peerFleetHasActiveRiders(otherPeerId));
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static void logPvpBlocked(String action, String otherPeerId) {
        log.info("Multiplayer: PvP " + action + " blocked | otherPeer=" + (otherPeerId == null || otherPeerId.isEmpty() ? "-" : otherPeerId)
                + " | reason=fleet with active riders");
    }
}
