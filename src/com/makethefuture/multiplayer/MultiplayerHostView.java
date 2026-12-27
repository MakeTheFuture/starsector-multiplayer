package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.List;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.CutStyle;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.TextFieldAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * View 3: Host Game — Left save picker (vanilla Load Game style with portraits, cycle,
 * last-saved time + "Start a new campaign"), Right room setup (room name, Public / Code only,
 * vanilla-native password checkbox, framed game rules, optional helper notice).
 */
final class MultiplayerHostView {
    static final String SAVE_PREFIX = "save:";
    static final String BTN_VISIBILITY = "visibility";
    static final String BTN_REQUIRE_PW = "host_require_pw";
    static final String BTN_MORE_SETTINGS = "host_more_settings";
    static final String BTN_PVP_MODE = "pvp_mode";
    static final String BTN_MAX_PLAYERS = "max_players";
    static final String BTN_SHARED_RADAR = "host_shared_radar";
    static final String BTN_SHARED_SURVEYS = "host_shared_surveys";
    static final String BTN_LOOT_SPLIT = "host_loot_split";
    static final String BTN_COPY_CODE = "copy_code";

    static final class HostFields {
        TextFieldAPI roomNameField;
        TextFieldAPI passwordField;
    }

    private MultiplayerHostView() {}

    static HostFields build(CustomPanelAPI body, float w, float h,
                            boolean helperOnline,
                            boolean hostingNow,
                            String hostedRoomCode,
                            String copyNote,
                            boolean copyNoteError,
                            List<MultiplayerHelperClient.Save> saves,
                            String selectedSave,
                            String roomName,
                            boolean hostPublic,
                            boolean requirePassword,
                            String hostPassword,
                            boolean showMoreSettings,
                            boolean hostPvp,
                            int hostMaxPlayers,
                            String hostNote,
                            boolean hostNoteError) {
        HostFields out = new HostFields();

        if (hostingNow) {
            CustomPanelAPI pane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, w, h, false);
            TooltipMakerAPI t = pane.createUIElement(w - 40f, h - 40f, false);
            t.setParaFont(Fonts.ORBITRON_20AABOLD);
            t.addPara("Hosting Multiplayer Game", Misc.getPositiveHighlightColor(), 10f);
            t.setParaFont(Fonts.DEFAULT_SMALL);
            t.addPara("Share this room code with friends so they can join:", MultiplayerMenuShared.SUB_TEXT, 12f);

            String code = MultiplayerMenuUI.displayRoomCode(hostedRoomCode);
            t.setParaFont(Fonts.ORBITRON_20AABOLD);
            t.addPara(code.isEmpty() ? "Starting..." : code, MpUiPrimitives.safeBrightPlayerColor(), 8f);
            t.setParaFont(Fonts.DEFAULT_SMALL);

            MultiplayerMenuShared.vanillaBtn(t, "Copy Room Code", BTN_COPY_CODE, 160f, 28f, 10f, CutStyle.ALL, false, true);
            if (copyNote != null && !copyNote.isEmpty()) {
                t.addPara(copyNote, copyNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 6f);
            }
            t.addPara(MultiplayerMenuUI.ROOM_READY, MultiplayerMenuShared.SUB_TEXT, 14f);
            if (hostNote != null && !hostNote.isEmpty()) {
                t.addPara(hostNote, hostNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 8f);
            }
            pane.addUIElement(t).inTL(20f, 16f);
            return out;
        }

        float gap = 14f;
        float leftW = Math.round((w - gap) * 0.54f);
        float rightW = w - leftW - gap;

        // Left pane: Start a new campaign + saved campaigns list
        CustomPanelAPI leftPane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, leftW, h, false);
        TooltipMakerAPI lh = leftPane.createUIElement(leftW - 28f, 28f, false);
        lh.setParaFont(Fonts.ORBITRON_16);
        lh.addPara("Choose Campaign", MpUiPrimitives.safeBrightPlayerColor(), 2f);
        leftPane.addUIElement(lh).inTL(14f, 12f);

        float listH = Math.max(80f, h - 56f);
        float rowW = leftW - 32f;
        TooltipMakerAPI list = leftPane.createUIElement(leftW - 20f, listH, true);

        // Row 0: Start a new campaign
        boolean newSel = MultiplayerMenuUI.NEW_GAME.equals(selectedSave);
        CustomPanelAPI newRow = Global.getSettings().createCustom(rowW, 64f, null);
        CustomPanelAPI newBox = MultiplayerMenuShared.createInnerPane(newRow, 0f, 0f, rowW, 64f, newSel);
        MultiplayerMenuShared.addRowHitArea(newBox, SAVE_PREFIX + MultiplayerMenuUI.NEW_GAME, rowW, 64f, newSel);
        MultiplayerMenuShared.addPortraitOrEmblem(newBox, MultiplayerMenuUI.EMBLEM_SPRITE, 12f, 13f, 38f);
        TooltipMakerAPI nt = newBox.createUIElement(Math.max(80f, rowW - 74f), 54f, false);
        nt.addPara("Start a new campaign", newSel ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 4f);
        nt.addPara("Opens Starsector's New Game setup and publishes your room once you enter the sector.", Misc.getGrayColor(), 3f);
        newBox.addUIElement(nt).inTL(60f, 6f);
        list.addCustom(newRow, 4f);

        if (saves != null && !saves.isEmpty()) {
            for (MultiplayerHelperClient.Save s : saves) {
                boolean sel = s.name.equals(selectedSave);
                CustomPanelAPI sRow = Global.getSettings().createCustom(rowW, 60f, null);
                CustomPanelAPI sBox = MultiplayerMenuShared.createInnerPane(sRow, 0f, 0f, rowW, 60f, sel);
                MultiplayerMenuShared.addRowHitArea(sBox, SAVE_PREFIX + s.name, rowW, 60f, sel);
                MultiplayerMenuShared.addPortraitOrEmblem(sBox, s.portrait, 12f, 10f, 40f);
                TooltipMakerAPI st = sBox.createUIElement(Math.max(80f, rowW - 76f), 50f, false);
                st.addPara(MultiplayerMenuUI.captainOf(s), sel ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 4f);
                String cycle = MultiplayerMenuUI.shortCycleText(s.gameDateTimestamp);
                String when = MultiplayerMenuUI.savedAtText(s);
                String sub = cycle + (when.isEmpty() ? "" : (" - Saved " + when)) + " - " + MultiplayerMenuUI.sizeText(s.sizeBytes);
                st.addPara(sub, MultiplayerMenuShared.SUB_TEXT, 4f);
                sBox.addUIElement(st).inTL(62f, 6f);
                list.addCustom(sRow, 6f);
            }
        } else {
            CustomPanelAPI emptyWrap = Global.getSettings().createCustom(rowW, 74f, null);
            CustomPanelAPI emptyBox = MultiplayerMenuShared.createInnerPane(emptyWrap, 0f, 0f, rowW, 70f, false);
            TooltipMakerAPI et = emptyBox.createUIElement(rowW - 24f, 60f, false);
            et.addPara("Saved Campaigns", MultiplayerMenuShared.COL_HEAD_TEXT, 4f);
            et.addPara("No saved campaigns were found yet. Select Start a new campaign above, or save a campaign in Starsector to host it here.",
                    Misc.getGrayColor(), 4f);
            emptyBox.addUIElement(et).inTL(12f, 6f);
            list.addCustom(emptyWrap, 10f);
        }
        leftPane.addUIElement(list).inTL(12f, 46f);

        // Right pane: Room settings with balanced framing and crisp vanilla controls
        CustomPanelAPI rightPane = MultiplayerMenuShared.createInnerPane(body, leftW + gap, 0f, rightW, h, false);
        float rw = rightW - 24f;
        TooltipMakerAPI rt = rightPane.createUIElement(rw, h - 20f, true);
        rt.setParaFont(Fonts.ORBITRON_16);
        rt.addPara("Room Setup", MpUiPrimitives.safeBrightPlayerColor(), 2f);
        rt.setParaFont(Fonts.DEFAULT_SMALL);

        out.roomNameField = MultiplayerMenuShared.addLabeledField(rt, "Room name", roomName, rw - 4f, 10f);

        // Public / Code only
        MultiplayerMenuShared.vanillaBtn(rt,
                hostPublic ? "Visibility: Public (listed in Join Game)" : "Visibility: Code only (private)",
                BTN_VISIBILITY, rw - 4f, 26f, 10f, CutStyle.ALL, false, false);

        // Crisp vanilla-native password checkbox row (zero jet-black bar)
        MultiplayerMenuShared.checkboxBtn(rt, "Require a password", BTN_REQUIRE_PW, rw - 4f, 26f, 8f, requirePassword);
        if (requirePassword) {
            out.passwordField = MultiplayerMenuShared.addLabeledField(rt, "Room password", hostPassword, rw - 4f, 6f);
        }

        // Framed Game Rules summary card + expandable More Game Settings
        MultiplayerConfig cfg = MultiplayerConfig.get();
        String summary = "Up to " + hostMaxPlayers + " players - " + (hostPvp ? "Co-op & duels" : "Co-op only")
                + " - " + (cfg.hostLootSplit ? "Shared loot" : "Host keeps loot");
        float rulesCardH = showMoreSettings ? 268f : 122f;
        CustomPanelAPI rulesWrap = Global.getSettings().createCustom(rw - 4f, rulesCardH, null);
        CustomPanelAPI rulesBox = MultiplayerMenuShared.createInnerPane(rulesWrap, 0f, 0f, rw - 4f, rulesCardH - 4f, false);
        float innerRw = rw - 28f;
        TooltipMakerAPI rgt = rulesBox.createUIElement(innerRw, rulesCardH - 16f, false);
        rgt.addPara("Game Rules", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        rgt.addPara(summary, MultiplayerMenuShared.SUB_TEXT, 4f);
        MultiplayerMenuShared.vanillaBtn(rgt, showMoreSettings ? "Hide More Game Settings" : "More Game Settings",
                BTN_MORE_SETTINGS, Math.min(220f, innerRw), 24f, 8f, CutStyle.ALL, showMoreSettings, false);

        if (showMoreSettings) {
            MultiplayerMenuShared.vanillaBtn(rgt, "Max players: " + hostMaxPlayers, BTN_MAX_PLAYERS, innerRw, 24f, 6f, CutStyle.ALL, false, false);
            MultiplayerMenuShared.vanillaBtn(rgt, hostPvp ? "Duels: Allowed (Co-op & duels)" : "Duels: Off (Co-op only)",
                    BTN_PVP_MODE, innerRw, 24f, 5f, CutStyle.ALL, false, false);
            MultiplayerMenuShared.vanillaBtn(rgt, MultiplayerMenuUI.hostSharedRadarLabel(cfg.hostSharedRadar),
                    BTN_SHARED_RADAR, innerRw, 24f, 5f, CutStyle.ALL, false, false);
            MultiplayerMenuShared.vanillaBtn(rgt, MultiplayerMenuUI.hostSharedSurveysLabel(cfg.hostSharedSurveys),
                    BTN_SHARED_SURVEYS, innerRw, 24f, 5f, CutStyle.ALL, false, false);
            MultiplayerMenuShared.vanillaBtn(rgt, MultiplayerMenuUI.hostLootSplitLabel(cfg.hostLootSplit),
                    BTN_LOOT_SPLIT, innerRw, 24f, 5f, CutStyle.ALL, false, false);
        } else {
            rgt.addPara("Joining players can choose Ride-Along or Own Fleet.", Misc.getGrayColor(), 6f);
        }
        rulesBox.addUIElement(rgt).inTL(12f, 8f);
        rt.addCustom(rulesWrap, 12f);

        if (showMoreSettings) {
            rt.addPara("Joining players can choose Ride-Along or Own Fleet.", Misc.getGrayColor(), 6f);
        }

        if (!helperOnline) {
            CustomPanelAPI offWrap = Global.getSettings().createCustom(rw - 4f, 78f, null);
            CustomPanelAPI offBox = MultiplayerMenuShared.createInnerPane(offWrap, 0f, 0f, rw - 4f, 74f, false);
            TooltipMakerAPI ot = offBox.createUIElement(rw - 26f, 64f, false);
            ot.addPara("Multiplayer Helper Required", Misc.getNegativeHighlightColor(), 2f);
            ot.addPara(MultiplayerMenuUI.OFFLINE_NOTE, new Color(235, 175, 145), 4f);
            offBox.addUIElement(ot).inTL(11f, 6f);
            rt.addCustom(offWrap, 10f);
        }
        if (hostNote != null && !hostNote.isEmpty()) {
            rt.addPara(hostNote, hostNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 8f);
        }
        rightPane.addUIElement(rt).inTL(12f, 10f);
        return out;
    }
}
