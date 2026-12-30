package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;

import org.lwjgl.util.vector.Vector2f;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.fs.starfarer.api.combat.MutableStat;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.campaign.SectorAPI;

/** Captures the local player's fleet and activity, and turns it into a FLEET_STATE message. */
public final class LocalFleetState {
    public static final String HYPERSPACE = "hyperspace";

    public static final String FLYING = "Flying";
    public static final String PAUSED = "Paused";
    public static final String IN_MENU = "In Menu";
    public static final String REFITTING = "Refitting";
    public static final String IN_MARKET = "In Market";
    public static final String IN_DIALOG = "In Dialog";
    public static final String IN_COMBAT = "In Combat";

    private static volatile boolean wasInCombat = false;

    /** Pure: true if the reported player status blocks campaign simulation (combat, dialogs, core tabs, menus, pause). */
    /** 0.9.0: True when local player is in combat, docked/in market dialog, or inside any menu/core tab. */
    public static boolean isLocallyBusyForTradeOrSpeed(SectorAPI sector, String status) {
        if (IN_COMBAT.equalsIgnoreCase(status) || IN_MARKET.equalsIgnoreCase(status)
                || IN_DIALOG.equalsIgnoreCase(status) || IN_MENU.equalsIgnoreCase(status)
                || REFITTING.equalsIgnoreCase(status)) {
            return true;
        }
        try {
            if (Global.getSettings().getCurrentState() == GameState.COMBAT) return true;
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null && (ui.isShowingDialog() || ui.getCurrentInteractionDialog() != null
                    || ui.getCurrentCoreTab() != null || ui.isShowingMenu())) {
                return true;
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    public static boolean isBlockingStatus(String status) {
        if (status == null || status.isEmpty()) return false;
        return IN_COMBAT.equalsIgnoreCase(status)
                || IN_MARKET.equalsIgnoreCase(status)
                || IN_DIALOG.equalsIgnoreCase(status)
                || IN_MENU.equalsIgnoreCase(status)
                || REFITTING.equalsIgnoreCase(status)
                || PAUSED.equalsIgnoreCase(status);
    }

    /** Pure: evaluates whether any Starsector campaign UI or game state is blocking campaign simulation. */
    public static boolean isBlockingState(boolean inCombat, boolean showingDialog, boolean hasInteractionDialog,
                                          boolean hasCoreTab, boolean showingMenu, boolean sectorPaused) {
        return inCombat || showingDialog || hasInteractionDialog || hasCoreTab || showingMenu || sectorPaused;
    }

    /** 0.7.2: Full blocking-state audit across combat, interaction dialogs, core tabs, pause menu, and manual pause. */
    public static boolean detectBlockingState(SectorAPI sector) {
        boolean combat = Global.getSettings().getCurrentState() == GameState.COMBAT;
        if (combat) {
            wasInCombat = true;
            return true;
        }
        if (sector == null) return false;
        CampaignUIAPI ui = sector.getCampaignUI();
        boolean showingDialog = ui != null && ui.isShowingDialog();
        boolean hasInteractionDialog = ui != null && ui.getCurrentInteractionDialog() != null;
        boolean hasCoreTab = ui != null && ui.getCurrentCoreTab() != null;
        boolean showingMenu = ui != null && ui.isShowingMenu();
        boolean paused = sector.isPaused();
        if (!showingDialog && !hasInteractionDialog) {
            wasInCombat = false;
        }
        return isBlockingState(false, showingDialog, hasInteractionDialog, hasCoreTab, showingMenu, paused);
    }

    private LocalFleetState() {}

    public static String locationId(LocationAPI loc) {
        if (loc == null) return "";
        if (loc.isHyperspace()) return HYPERSPACE;
        String id = loc.getId();
        return id == null ? "" : id;
    }

    /** Current activity label of the local player. */
    public static String detectStatus() {
        if (Global.getSettings().getCurrentState() == GameState.COMBAT) {
            wasInCombat = true;
            return IN_COMBAT;
        }
        SectorAPI sector = Global.getSector();
        if (sector == null) return FLYING;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui != null) {
            boolean dialogOpen = ui.isShowingDialog() || ui.getCurrentInteractionDialog() != null;
            if (dialogOpen) {
                // Keep In Combat status through post-battle disengage/salvage/pursuit dialogs until back on map.
                if (wasInCombat) return IN_COMBAT;
                try {
                    if (ui.getCurrentInteractionDialog() != null
                            && ui.getCurrentInteractionDialog().getInteractionTarget() != null
                            && ui.getCurrentInteractionDialog().getInteractionTarget().getMarket() != null) {
                        return IN_MARKET;
                    }
                } catch (RuntimeException ignored) {}
                return IN_DIALOG;
            }
            wasInCombat = false;
            CoreUITabId tab = ui.getCurrentCoreTab();
            if (tab != null) {
                if (tab == CoreUITabId.REFIT) return REFITTING;
                return IN_MENU;
            }
            if (ui.isShowingMenu()) return IN_MENU;
        } else {
            wasInCombat = false;
        }
        if (sector.isPaused()) return PAUSED;
        return FLYING;
    }

    /**
     * Builds a FLEET_STATE message. While in combat the campaign fleet keeps
     * its last position, which is what the partner should see.
     */
    /** Pure: true when the local campaign is paused or in a pausing UI state (menu, dialog, market, refit). */
    public static boolean isEffectivePaused(boolean sectorPaused, String status) {
        if (sectorPaused) return true;
        return PAUSED.equals(status) || IN_MENU.equals(status) || IN_DIALOG.equals(status)
                || IN_MARKET.equals(status) || REFITTING.equals(status);
    }

    public static MultiplayerMessage capture(String status) {
        SectorAPI sector = Global.getSector();
        if (sector == null) return null;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null) return null;
        Vector2f loc = pf.getLocation();
        Vector2f vel = pf.getVelocity();
        MultiplayerConfig cfg = MultiplayerConfig.get();
        MultiplayerSession session = MultiplayerSession.get();
        String role = session.getActiveRole();
        boolean effectivePaused = isEffectivePaused(sector.isPaused(), status);
        float[] ev = com.makethefuture.multiplayer.net.NpcMirrorProtocol.effectiveVelocity(
                vel == null ? 0f : vel.x, vel == null ? 0f : vel.y, effectivePaused);
        MultiplayerMessage m = new MultiplayerMessage(MultiplayerProtocol.FLEET_STATE);
        m.put("loc", locationId(pf.getContainingLocation()));
        m.put("x", loc == null ? 0f : loc.x);
        m.put("y", loc == null ? 0f : loc.y);
        m.put("vx", ev[0]);
        m.put("vy", ev[1]);
        if (effectivePaused) m.put("paused", true);
        m.put("facing", pf.getFacing());
        m.put("tp", pf.isTransponderOn());
        m.put("burn", pf.getCurrBurnLevel());
        // 0.6.0: own top burn (without the partner-following slow-down) and whether we follow our partner.
        m.put("mburn", ownMaxBurn(pf));
        boolean following = FollowPartnerController.get().isFollowing();
        m.put("fol", following);
        if (following) {
            String folTo = FollowPartnerController.get().getFollowingPeerId(session);
            if (folTo != null && !folTo.isEmpty()) m.put("folTo", folTo);
        }
        CampaignSpeedAndPauseController sp = CampaignSpeedAndPauseController.get();
        m.put("ff", sp.isLocalSpeedUpRequested());
        m.put("pv", CampaignSpeedAndPauseController.localIsRider()
                ? (sp.isLocalRiderPauseSignal() || FleetWarningPopupController.get().isPopupPauseVote())
                : sp.isLocalPauseVoted());
        boolean busy = isLocallyBusyForTradeOrSpeed(sector, status);
        if (busy && FleetWarningPopupController.get().isWarningPopupOpenOnly(sector)) busy = false;
        m.put("busy", busy);
        m.put("name", pf.getName() == null ? "" : pf.getName());
        m.put("callsign", cfg.callsign);
        m.put("role", role == null ? "" : role);
        m.put("status", status);
        m.put("ab", com.makethefuture.multiplayer.net.Phase2Protocol.encodeAbilities(captureActiveAbilities(pf)));
        MultiplayerHudPanel.ScoreSummary sum = MultiplayerHudPanel.captureLocalSummary(sector);
        m.put("cr", sum.credits);
        m.put("sh", sum.ships);
        m.put("col", sum.colonies);
        m.put("t", System.currentTimeMillis());
        // Shared Radar: our fleet's sensor strength, so teammates' stand-in of us detects like we do.
        try {
            m.put("sens", pf.getSensorStrength());
        } catch (RuntimeException ignored) {}
        // Co-op QoL: compact fuel ratio, supply ratio, and distress flag for teammate HUD badges.
        try {
            com.fs.starfarer.api.campaign.CargoAPI cargo = pf.getCargo();
            float fuelRatio = cargo == null ? -1f
                    : com.makethefuture.multiplayer.net.MultiplayerQolProtocol.computeFuelRatio(cargo.getFuel(), cargo.getMaxFuel());
            float dailySup = pf.getTotalSupplyCostPerDay();
            float supRatio = cargo == null ? -1f
                    : com.makethefuture.multiplayer.net.MultiplayerQolProtocol.computeSupplyRatio(cargo.getSupplies(), dailySup, cargo.getMaxCapacity());
            m.put("fuel", fuelRatio);
            m.put("sup", supRatio);
            // Milestone H: exact supply count and days of supplies left for the Players HUD Supplies column.
            if (cargo != null) {
                m.put("supn", Math.max(0f, cargo.getSupplies()));
                m.put("supd", com.makethefuture.multiplayer.net.MultiplayerQolProtocol.computeSupplyDays(cargo.getSupplies(), dailySup));
            }
            boolean distress = MapPingController.get().isLocalDistressActive(System.currentTimeMillis());
            m.put("sos", distress);
        } catch (RuntimeException ignored) {}
        // Single-ship host-fleet rider mode: stamp riderOf + riderShipId so all peers skip spawning a stand-in fleet.
        try {
            RiderFleetController rc = RiderFleetController.get();
            if (rc.isLocalRider()) {
                m.put(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_OF, rc.getLocalRiderOf());
                String sid = rc.getLocalRiderShipId();
                if (sid != null && !sid.isEmpty()) {
                    m.put(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_SHIP_ID, sid);
                }
            }
        } catch (RuntimeException ignored) {}
        // Region handoff guard: report the location whose current NPC set + rosters are applied locally.
        try {
            String npcReadyLoc = NpcMirrorController.get().getNpcReadyLocationId();
            if (npcReadyLoc != null && !npcReadyLoc.isEmpty()) {
                m.put("npcReady", npcReadyLoc);
            }
        } catch (RuntimeException ignored) {}
        return m;
    }

    /**
     * Ids of every fleet ability that is active or in progress on the local player's fleet
     * (generic: whatever abilities the fleet has, vanilla or modded).
     */
    public static List<String> captureActiveAbilities(CampaignFleetAPI pf) {
        List<String> out = new ArrayList<String>();
        if (pf == null) return out;
        try {
            java.util.Map<String, com.fs.starfarer.api.characters.AbilityPlugin> all = pf.getAbilities();
            if (all == null) return out;
            for (java.util.Map.Entry<String, com.fs.starfarer.api.characters.AbilityPlugin> e : all.entrySet()) {
                com.fs.starfarer.api.characters.AbilityPlugin a = e.getValue();
                if (a == null) continue;
                boolean on;
                try {
                    on = a.isActive() || a.isActiveOrInProgress();
                } catch (RuntimeException ex) {
                    on = false;
                }
                String id = a.getId() != null ? a.getId() : e.getKey();
                if (on && id != null && !id.isEmpty()) out.add(id);
            }
        } catch (RuntimeException ex) {
            // no abilities available
        }
        return out;
    }

    /**
     * Base hull ids of the local player's ships, flagship first, at most 30.
     * Base hull ids are used because refitted or auto-generated variants often
     * have variant ids that do not exist on the partner's game.
     */
    public static List<String> captureHulls() {
        List<String> out = new ArrayList<String>();
        SectorAPI sector = Global.getSector();
        if (sector == null) return out;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null || pf.getFleetData() == null) return out;
        FleetDataAPI fd = pf.getFleetData();
        List<FleetMemberAPI> members = fd.getMembersListCopy();
        if (members == null) return out;
        FleetMemberAPI flag = pf.getFlagship();
        if (flag != null && members.contains(flag)) addHull(out, flag);
        for (FleetMemberAPI m : members) {
            if (m == flag) continue;
            if (out.size() >= MultiplayerProtocol.MAX_ROSTER_SHIPS) break;
            addHull(out, m);
        }
        return out;
    }

    private static void addHull(List<String> out, FleetMemberAPI m) {
        if (m == null || m.isFighterWing()) return;
        if (out.size() >= MultiplayerProtocol.MAX_ROSTER_SHIPS) return;
        String hull = null;
        try {
            ShipHullSpecAPI spec = m.getHullSpec();
            if (spec != null) {
                hull = spec.getBaseHullId();
                if (hull == null || hull.trim().isEmpty()) hull = spec.getHullId();
            }
        } catch (RuntimeException e) {
            hull = null;
        }
        if (hull == null || hull.trim().isEmpty()) hull = m.getHullId();
        if (hull == null) return;
        hull = hull.trim();
        if (hull.isEmpty() || hull.indexOf(',') >= 0) return;
        out.add(hull);
    }

    /** Top burn level of the fleet, ignoring the slow-down applied while a partner follows. */
    static float ownMaxBurn(CampaignFleetAPI pf) {
        try {
            float max = pf.getFleetData().getMaxBurnLevel();
            MutableStat.StatMod mod = pf.getStats().getFleetwideMaxBurnMod().getFlatBonus(FollowPartnerController.BURN_MOD);
            if (mod != null) max -= mod.getValue();
            return max;
        } catch (RuntimeException e) {
            return 0f;
        }
    }
}
