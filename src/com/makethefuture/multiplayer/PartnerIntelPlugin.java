package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;

/**
 * Map marker for the partner's fleet, shown on the Tab system map and on the
 * zoomed-out sector / hyperspace map while "always show partner" is on.
 *
 * It is only ever added while linked and is never meant to be saved: it is
 * removed before every save and any leftover found on load is removed.
 */
public final class PartnerIntelPlugin extends BaseIntelPlugin {
    private static final Logger log = Global.getLogger(PartnerIntelPlugin.class);

    private final PartnerFleetController controller;

    public PartnerIntelPlugin(PartnerFleetController controller) {
        this.controller = controller;
        setImportant(Boolean.TRUE);
    }

    public String getPeerId() {
        return controller == null ? "" : controller.getPeerId();
    }

    @Override
    public SectorEntityToken getMapLocation(SectorMapAPI map) {
        if (controller == null) return null;
        SectorAPI sector = Global.getSector();
        CampaignFleetAPI fleet = controller.getFleet();
        boolean fleetOk = fleet != null && fleet.isAlive() && fleet.getContainingLocation() != null;
        LocationAPI partnerLoc = fleetOk ? fleet.getContainingLocation() : null;
        if (partnerLoc == null && sector != null) {
            String locId = controller.getPartnerLocationId();
            if (locId != null && !locId.isEmpty()) partnerLoc = PartnerFleetController.resolveLocation(sector, locId);
        }
        if (partnerLoc instanceof StarSystemAPI) {
            StarSystemAPI sys = (StarSystemAPI) partnerLoc;
            CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            LocationAPI mine = me == null ? null : me.getContainingLocation();
            // 0.6.0: on the Hyperspace / Sector map a marker inside a star system is easy to miss or not
            // drawn for a hidden stand-in fleet, so mark the star system itself there.
            if (!fleetOk || useSystemAnchor(mine != null && mine.isHyperspace(), mine == partnerLoc, false)) {
                SectorEntityToken anchor = sys.getHyperspaceAnchor();
                if (anchor != null) return anchor;
                if (sys.getCenter() != null) return sys.getCenter();
            }
        }
        if (fleetOk) return fleet;
        if (partnerLoc instanceof StarSystemAPI) {
            StarSystemAPI sys = (StarSystemAPI) partnerLoc;
            SectorEntityToken anchor = sys.getHyperspaceAnchor();
            return anchor != null ? anchor : sys.getCenter();
        }
        return null;
    }

    /**
     * Pure: mark the star system (its hyperspace position) instead of the partner's exact spot when
     * you are in Hyperspace, when your partner is in a different area from you, or while the map is open.
     */
    public static boolean useSystemAnchor(boolean playerInHyperspace, boolean sameLocation, boolean mapOpen) {
        return playerInHyperspace || !sameLocation;
    }

    @Override
    protected String getName() {
        MultiplayerMessage st = controller == null ? null : controller.getLastState();
        String name = partnerName(st, controller == null ? null : controller.getPeerId());
        String status = st == null ? "" : st.get("status", "");
        String sysName = partnerSystemName();
        if (!sysName.isEmpty()) name = name + " in " + sysName;
        return status.isEmpty() ? name : name + " (" + status + ")";
    }

    @Override
    public String getSmallDescriptionTitle() {
        return getName();
    }

    @Override
    public void createSmallDescription(TooltipMakerAPI info, float width, float height) {
        MultiplayerMessage st = controller == null ? null : controller.getLastState();
        if (st == null) {
            info.addPara("Your partner is not connected right now.", 10f);
            return;
        }
        String role = st.get("role", "");
        String roleText = MultiplayerConfig.ROLE_COMMANDER.equals(role) ? "Host"
                : MultiplayerConfig.ROLE_OFFICER.equals(role) ? "Guest" : "Player";
        String callsign = st.get("callsign", "");
        info.addPara("Partner: " + (callsign.isEmpty() ? roleText : callsign + ", " + roleText), 10f);
        String status = st.get("status", "");
        info.addPara("Status: " + (status.isEmpty() ? "Flying" : status), 3f);
        info.addPara("Location: " + locationName(st.get("loc", "")), 3f);
        info.addPara("Press Ctrl+Shift+F12 to show your partner only within normal sensor range.", 10f);
    }

    @Override
    public String getIcon() {
        return Global.getSettings().getSpriteName("intel", "fleet_log");
    }

    @Override
    public boolean isImportant() {
        return true;
    }

    @Override
    public boolean hasImportantButton() {
        return false;
    }

    @Override
    public boolean canTurnImportantOff() {
        return false;
    }

    @Override
    public Set<String> getIntelTags(SectorMapAPI map) {
        Set<String> tags = new LinkedHashSet<String>();
        tags.add(Tags.INTEL_IMPORTANT);
        tags.add(Tags.INTEL_FLEET_LOG);
        tags.add(Tags.INTEL_MARKER);
        return tags;
    }

    @Override
    public boolean isHidden() {
        return false;
    }

    @Override
    public boolean shouldRemoveIntel() {
        return isEnded();
    }

    /** Stops this marker; the intel manager drops it on its next clean-up. */
    public void markEnded() {
        endImmediately();
    }

    /** Name of the star system the partner is in, or empty in Hyperspace / unknown. */
    private String partnerSystemName() {
        try {
            MultiplayerMessage st = controller == null ? null : controller.getLastState();
            if (st == null) return "";
            SectorAPI sector = Global.getSector();
            if (sector == null) return "";
            LocationAPI loc = PartnerFleetController.resolveLocation(sector, st.get("loc", ""));
            if (loc == null || loc.isHyperspace()) return "";
            String n = loc.getName();
            return n == null ? "" : n;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static String partnerName(MultiplayerMessage st, String peerId) {
        if (st != null) {
            String callsign = st.get("callsign", "");
            if (!callsign.isEmpty()) return callsign + "'s Fleet";
        }
        String partner = (peerId != null && !peerId.isEmpty())
                ? MultiplayerSession.get().displayNameForPeer(peerId)
                : MultiplayerSession.get().partnerDisplayName();
        if (partner != null && !partner.isEmpty() && !"Your partner".equalsIgnoreCase(partner) && !"Partner".equalsIgnoreCase(partner)) {
            return partner + "'s Fleet";
        }
        return "Player Fleet";
    }

    private static String locationName(String locId) {
        SectorAPI sector = Global.getSector();
        if (sector == null || locId == null || locId.isEmpty()) return "Unknown";
        LocationAPI loc = PartnerFleetController.resolveLocation(sector, locId);
        if (loc == null) return "Unknown";
        if (loc.isHyperspace()) return "Hyperspace";
        String n = loc.getName();
        return n == null || n.isEmpty() ? "Unknown" : n;
    }

    /** Removes only this specific peer's map marker without affecting any other connected player's marker. */
    public static void removeInstance(PartnerIntelPlugin plugin) {
        if (plugin == null) return;
        try {
            plugin.markEnded();
            SectorAPI sector = Global.getSector();
            if (sector == null) return;
            IntelManagerAPI im = sector.getIntelManager();
            if (im != null) im.removeIntel(plugin);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not remove partner map marker", e);
        }
    }

    /** Removes every partner map marker from the intel screen and maps (for global teardown / beforeSave). */
    public static void removeAll() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) return;
            IntelManagerAPI im = sector.getIntelManager();
            if (im == null) return;
            for (IntelInfoPlugin i : new ArrayList<IntelInfoPlugin>(im.getIntel(PartnerIntelPlugin.class))) {
                if (i instanceof PartnerIntelPlugin) ((PartnerIntelPlugin) i).markEnded();
                im.removeIntel(i);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not remove partner map marker", e);
        }
    }
}
