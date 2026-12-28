package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.LinkedHashSet;
import java.util.Set;

import com.makethefuture.multiplayer.net.SharedMissionProtocol.MissionRecord;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.impl.campaign.intel.BaseIntelPlugin;
import com.fs.starfarer.api.ui.SectorMapAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.7.3: Peer-side Intel card for a shared mission or bounty owned by another player.
 * Displays clean player-friendly mission details and a map marker for the target location.
 * Always removed before saving so it never bakes into a save file.
 */
public final class SharedMissionIntelPlugin extends BaseIntelPlugin {
    private MissionRecord record;
    private boolean removed = false;

    public SharedMissionIntelPlugin(MissionRecord record) {
        this.record = record;
    }

    public String getMissionId() { return record == null ? "" : record.missionId; }
    public MissionRecord getRecord() { return record; }
    public void update(MissionRecord r) { if (r != null) this.record = r; }
    public void markRemoved() { this.removed = true; }

    public boolean isReadOnlyStoryline() {
        return record != null && record.scope == com.makethefuture.multiplayer.net.SharedMissionProtocol.MissionScope.STORYLINE_GLOBAL;
    }

    public boolean isReadOnlyTeammateContract() {
        return record != null && record.scope == com.makethefuture.multiplayer.net.SharedMissionProtocol.MissionScope.INDEPENDENT_PERSONAL;
    }

    @Override public boolean isDone() { return removed; }
    @Override public boolean shouldRemoveIntel() { return removed; }
    @Override public boolean runWhilePaused() { return true; }

    @Override
    public String getSmallDescriptionTitle() {
        return record == null ? "Shared Mission" : record.title;
    }

    @Override
    public String getName() {
        return getSmallDescriptionTitle();
    }

    @Override
    public void createIntelInfo(TooltipMakerAPI info, ListInfoMode mode) {
        Color titleColor = getTitleColor(mode);
        info.addPara(getSmallDescriptionTitle(), titleColor, 0f);
        bullet(info);
        if (record != null) {
            String ownerLabel = isReadOnlyTeammateContract()
                    ? ("Teammate contract (" + record.ownerName + ")")
                    : ("Shared by " + record.ownerName);
            info.addPara(ownerLabel, Misc.getHighlightColor(), 3f);
            String by = record.updatedByDisplayName();
            if (!by.isEmpty() && !by.equals(record.ownerName)) {
                info.addPara("Last updated by " + by, Misc.getGrayColor(), 2f);
            }
            if (!record.targetName.isEmpty()) {
                info.addPara("Location: " + record.targetName, Misc.getGrayColor(), 2f);
            }
            if (isReadOnlyStoryline()) {
                info.addPara("Current stage: " + record.stage, Misc.getGrayColor(), 2f);
            } else if (record.rewardCredits > 0L) {
                info.addPara("Reward: " + Misc.getDGSCredits(record.rewardCredits), Misc.getHighlightColor(), 2f);
            }
        }
        unindent(info);
    }

    @Override
    public void createSmallDescription(TooltipMakerAPI info, float width, float height) {
        if (record == null) return;
        float opad = 10f;
        if (isReadOnlyStoryline()) {
            info.addPara(record.ownerName + " is leading this storyline mission.", Misc.getHighlightColor(), opad);
            bullet(info);
            info.addPara("Current stage: " + record.stage, Misc.getTextColor(), 3f);
            if (!record.targetName.isEmpty()) {
                info.addPara("Target area: " + record.targetName, Misc.getTextColor(), 3f);
            }
            if (record.daysLeft >= 0) {
                info.addPara("Time remaining: " + record.daysLeft + (record.daysLeft == 1 ? " day" : " days"),
                        Misc.getGrayColor(), 3f);
            }
            unindent(info);
            info.addPara("This entry is read-only. The Host carries out the mission and receives its rewards.",
                    Misc.getGrayColor(), opad);
            return;
        }
        if (isReadOnlyTeammateContract()) {
            info.addPara(record.ownerName + "'s personal " + (record.bounty ? "bounty" : "contract") + ".",
                    Misc.getHighlightColor(), opad);
        } else {
            info.addPara("Active shared " + (record.bounty ? "bounty" : "mission") + " led by " + record.ownerName + ".",
                    Misc.getHighlightColor(), opad);
        }
        if (!record.summary.isEmpty()) {
            info.addPara(record.summary, opad);
        }
        bullet(info);
        info.addPara("Accepted by " + record.updatedByDisplayName(), Misc.getTextColor(), opad);
        info.addPara("Status: " + record.stage, Misc.getTextColor(), 3f);
        if (!record.targetName.isEmpty()) {
            info.addPara("Target area: " + record.targetName, Misc.getTextColor(), 3f);
        }
        if (record.rewardCredits > 0L) {
            info.addPara("Reward: " + Misc.getDGSCredits(record.rewardCredits), Misc.getHighlightColor(), 3f);
        }
        if (record.daysLeft >= 0) {
            info.addPara("Time remaining: " + record.daysLeft + (record.daysLeft == 1 ? " day" : " days"),
                    Misc.getGrayColor(), 3f);
        }
        unindent(info);
        if (isReadOnlyTeammateContract()) {
            info.addPara("This entry is read-only. You can help complete objectives in the target area; the single reward is split evenly among participating fleets.",
                    Misc.getGrayColor(), opad);
        } else {
            info.addPara("Any player can help complete objectives in the target area; the single reward is split evenly among participating fleets.",
                    Misc.getGrayColor(), opad);
        }
    }

    @Override
    public String getIcon() {
        try {
            FactionAPI fac = getFactionForUIColors();
            if (fac != null && fac.getCrest() != null && !fac.getCrest().isEmpty()) return fac.getCrest();
        } catch (RuntimeException ignored) {}
        return Global.getSettings().getSpriteName("intel", "fleet_log");
    }

    @Override
    public FactionAPI getFactionForUIColors() {
        SectorAPI sector = Global.getSector();
        if (sector != null && record != null && !record.factionId.isEmpty()) {
            FactionAPI f = sector.getFaction(record.factionId);
            if (f != null) return f;
        }
        return super.getFactionForUIColors();
    }

    @Override
    public Set<String> getIntelTags(SectorMapAPI map) {
        Set<String> tags = new LinkedHashSet<String>();
        tags.add("Accepted");
        tags.add(record != null && record.bounty ? "Bounties" : "Missions");
        if (isReadOnlyStoryline()) tags.add(com.fs.starfarer.api.impl.campaign.ids.Tags.INTEL_STORY);
        return tags;
    }

    @Override
    public SectorEntityToken getMapLocation(SectorMapAPI map) {
        SectorAPI sector = Global.getSector();
        if (sector == null || record == null || record.targetLocId.isEmpty()) return null;
        LocationAPI loc = PartnerFleetController.resolveLocation(sector, record.targetLocId);
        if (loc instanceof StarSystemAPI) {
            StarSystemAPI sys = (StarSystemAPI) loc;
            if (sys.getCenter() != null) return sys.getCenter();
            if (sys.getStar() != null) return sys.getStar();
        }
        return null;
    }

    /** Removes every mirrored shared mission Intel entry from the sector (called on save, load, and disconnect). */
    public static void removeAll(SectorAPI sector) {
        if (sector == null || sector.getIntelManager() == null) return;
        IntelManagerAPI im = sector.getIntelManager();
        for (IntelInfoPlugin info : new java.util.ArrayList<IntelInfoPlugin>(im.getIntel())) {
            if (info instanceof SharedMissionIntelPlugin) {
                ((SharedMissionIntelPlugin) info).markRemoved();
                im.removeIntel(info);
            }
        }
    }
}
