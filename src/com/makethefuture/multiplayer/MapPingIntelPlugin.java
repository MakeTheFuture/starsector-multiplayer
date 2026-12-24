package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerQolProtocol;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.impl.campaign.ids.Tags;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.ui.IntelUIAPI;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Transient Intel & Map marker for a teammate's tactical map ping or distress signal.
 * Offers a one-click "Set Course" button (via SectorAPI.layInCourseFor) and auto-expires cleanly.
 * Never persisted in saves: removed on beforeSave() and on game load.
 */
public final class MapPingIntelPlugin extends BaseIntelPlugin {
    private static final Logger log = Global.getLogger(MapPingIntelPlugin.class);

    public static final String BUTTON_SET_COURSE = "mp_ping_set_course";
    public static final String BUTTON_DISMISS = "mp_ping_dismiss";

    private final MultiplayerQolProtocol.PingEntry ping;
    private transient SectorEntityToken cachedToken;

    public MapPingIntelPlugin(MultiplayerQolProtocol.PingEntry ping) {
        this.ping = ping;
        setImportant(Boolean.TRUE);
    }

    public String getPingId() {
        return ping == null ? "" : ping.id;
    }

    public MultiplayerQolProtocol.PingEntry getPing() {
        return ping;
    }

    /** Resolves a lightweight transient token (never added to location entities) for map display and course plotting. */
    public SectorEntityToken resolveCourseTarget() {
        if (ping == null) return null;
        SectorAPI sector = Global.getSector();
        if (sector == null) return null;
        LocationAPI targetLoc = PartnerFleetController.resolveLocation(sector, ping.locId);
        if (targetLoc == null) return null;
        CampaignFleetAPI me = sector.getPlayerFleet();
        LocationAPI myLoc = me == null ? null : me.getContainingLocation();
        if (targetLoc instanceof StarSystemAPI && myLoc != targetLoc) {
            StarSystemAPI sys = (StarSystemAPI) targetLoc;
            SectorEntityToken anchor = sys.getHyperspaceAnchor();
            if (anchor != null) return anchor;
            if (sys.getCenter() != null) return sys.getCenter();
        }
        if (cachedToken == null) {
            cachedToken = targetLoc.createToken(ping.x, ping.y);
        }
        return cachedToken;
    }

    @Override
    public SectorEntityToken getMapLocation(SectorMapAPI map) {
        return resolveCourseTarget();
    }

    @Override
    protected String getName() {
        if (ping == null) return "Map Ping";
        String prefix = ping.isDistress() ? "Distress Signal" : "Waypoint Ping";
        String sysName = locationDisplayName();
        String base = prefix + ": " + ping.senderName;
        if (!sysName.isEmpty()) base = base + " (" + sysName + ")";
        return base;
    }

    @Override
    public String getSmallDescriptionTitle() {
        return getName();
    }

    @Override
    public void createSmallDescription(TooltipMakerAPI info, float width, float height) {
        if (ping == null) return;
        Color accent = ping.isDistress() ? Misc.getNegativeHighlightColor() : Misc.getHighlightColor();
        String kindDesc = ping.isDistress() ? "Distress Signal" : "Tactical Waypoint";
        info.addPara(kindDesc + " from " + ping.senderName, accent, 10f);
        String sysName = locationDisplayName();
        info.addPara("Location: " + (sysName.isEmpty() ? "Unknown" : sysName), 4f);
        if (!ping.label.isEmpty()) {
            info.addPara("Note: " + ping.label, Misc.getTextColor(), 4f);
        }
        long rem = ping.remainingMs(System.currentTimeMillis());
        info.addPara("Expires in: " + MultiplayerQolProtocol.formatDurationShort(rem), Misc.getGrayColor(), 4f);
        addGenericButton(info, width, "Set Course", BUTTON_SET_COURSE);
        addGenericButton(info, width, "Dismiss", BUTTON_DISMISS);
    }

    @Override
    public void buttonPressConfirmed(Object buttonId, IntelUIAPI ui) {
        if (BUTTON_SET_COURSE.equals(buttonId)) {
            setCourseToPing();
        } else if (BUTTON_DISMISS.equals(buttonId)) {
            MapPingController.get().dismissPing(getPingId(), Global.getSector());
            if (ui != null) ui.updateUIForItem(this);
        }
    }

    /** Lays in a native Starsector course straight to this ping's coordinates or star system. */
    public boolean setCourseToPing() {
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) return false;
            SectorEntityToken target = resolveCourseTarget();
            if (target == null) return false;
            sector.layInCourseFor(target);
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null && ping != null) {
                String loc = locationDisplayName();
                ui.addMessage("Course set to " + ping.senderName + "'s "
                        + (ping.isDistress() ? "distress signal" : "waypoint")
                        + (loc.isEmpty() ? "." : " in " + loc + "."), Misc.getHighlightColor());
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not set course to ping", e);
            return false;
        }
    }

    @Override
    public String getIcon() {
        return Global.getSettings().getSpriteName("intel", "fleet_log");
    }

    @Override
    public boolean isImportant() { return true; }

    @Override
    public boolean hasImportantButton() { return false; }

    @Override
    public boolean canTurnImportantOff() { return false; }

    @Override
    public Set<String> getIntelTags(SectorMapAPI map) {
        Set<String> tags = new LinkedHashSet<String>();
        tags.add(Tags.INTEL_IMPORTANT);
        tags.add(Tags.INTEL_MARKER);
        return tags;
    }

    @Override
    public boolean isHidden() { return false; }

    @Override
    public boolean shouldRemoveIntel() { return isEnded(); }

    public void markEnded() { endImmediately(); }

    private String locationDisplayName() {
        if (ping == null || ping.locId.isEmpty()) return "";
        try {
            SectorAPI sector = Global.getSector();
            if (sector == null) return ping.locId;
            LocationAPI loc = PartnerFleetController.resolveLocation(sector, ping.locId);
            if (loc == null) return ping.locId;
            if (loc.isHyperspace()) return "Hyperspace";
            String n = loc.getName();
            return n == null || n.isEmpty() ? ping.locId : n;
        } catch (RuntimeException e) {
            return ping.locId;
        }
    }

    public static void removeInstance(MapPingIntelPlugin plugin, SectorAPI sector) {
        if (plugin == null) return;
        try {
            plugin.markEnded();
            if (sector != null && sector.getIntelManager() != null) {
                sector.getIntelManager().removeIntel(plugin);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not remove map ping marker", e);
        }
    }

    public static void removeAll(SectorAPI sector) {
        try {
            SectorAPI s = sector != null ? sector : Global.getSector();
            if (s == null || s.getIntelManager() == null) return;
            IntelManagerAPI im = s.getIntelManager();
            for (IntelInfoPlugin p : new ArrayList<IntelInfoPlugin>(im.getIntel(MapPingIntelPlugin.class))) {
                if (p instanceof MapPingIntelPlugin) ((MapPingIntelPlugin) p).markEnded();
                im.removeIntel(p);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not clear map ping markers", e);
        }
    }
}
