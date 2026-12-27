package com.makethefuture.multiplayer;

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
 * optional password checkbox, More game settings, mixed-lobby note).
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
        float leftW = Math.round((w - gap) * 0.56f);
        float rightW = w - leftW - gap;

        // Left pane: Start a new campaign + saved campaigns list (generous inner padding)
        CustomPanelAPI leftPane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, leftW, h, false);
        TooltipMakerAPI lh = leftPane.createUIElement(leftW - 28f, 28f, false);
        lh.setParaFont(Fonts.ORBITRON_16);
        lh.addPara("Choose Campaign", MpUiPrimitives.safeBrightPlayerColor(), 2f);
        leftPane.addUIElement(lh).inTL(14f, 12f);

        float listH = Math.max(80f, h - 56f);
        float rowW = leftW - 32f;
        TooltipMakerAPI list = leftPane.createUIElement(leftW - 20f, listH, true);

        // Row 0: Start a new campaign (roomy 62px height so 2-line description never touches border)
        boolean newSel = MultiplayerMenuUI.NEW_GAME.equals(selectedSave);
        CustomPanelAPI newRow = Global.getSettings().createCustom(rowW, 62f, null);
        CustomPanelAPI newBox = MultiplayerMenuShared.createInnerPane(newRow, 0f, 0f, rowW, 62f, newSel);
        MultiplayerMenuShared.addRowHitArea(newBox, SAVE_PREFIX + MultiplayerMenuUI.NEW_GAME, rowW, 62f, newSel);
        MultiplayerMenuShared.addPortraitOrEmblem(newBox, MultiplayerMenuUI.EMBLEM_SPRITE, 12f, 13f, 36f);
        TooltipMakerAPI nt = newBox.createUIElement(Math.max(80f, rowW - 72f), 52f, false);
        nt.addPara("Start a new campaign", newSel ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 4f);
        nt.addPara("Opens Starsector's New Game setup and publishes your room once you enter the sector.", Misc.getGrayColor(), 3f);
        newBox.addUIElement(nt).inTL(58f, 6f);
        list.addCustom(newRow, 4f);

        if (saves != null) {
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
        }
        leftPane.addUIElement(list).inTL(12f, 46f);

        // Right pane: Room settings
        CustomPanelAPI rightPane = MultiplayerMenuShared.createInnerPane(body, leftW + gap, 0f, rightW, h, false);
        float rw = rightW - 24f;
        TooltipMakerAPI rt = rightPane.createUIElement(rw, h - 20f, true);
        rt.setParaFont(Fonts.ORBITRON_16);
        rt.addPara("Room Setup", MpUiPrimitives.safeBrightPlayerColor(), 0f);
        rt.setParaFont(Fonts.DEFAULT_SMALL);

        out.roomNameField = MultiplayerMenuShared.addLabeledField(rt, "Room name", roomName, rw - 4f, 10f);

        // Public / Code only
        MultiplayerMenuShared.vanillaBtn(rt,
                hostPublic ? "Visibility: Public (listed in Join Game)" : "Visibility: Code only (private)",
                BTN_VISIBILITY, rw - 4f, 26f, 10f, CutStyle.ALL, false, false);

        // Optional password checkbox
        MultiplayerMenuShared.checkboxBtn(rt, "Require a password", BTN_REQUIRE_PW, rw - 4f, 24f, 10f, requirePassword);
        if (requirePassword) {
            out.passwordField = MultiplayerMenuShared.addLabeledField(rt, "Room password", hostPassword, rw - 4f, 6f);
        }

        // More game settings toggle + summary
        MultiplayerConfig cfg = MultiplayerConfig.get();
        String summary = "Up to " + hostMaxPlayers + " players - " + (hostPvp ? "Co-op & duels" : "Co-op only")
                + " - " + (cfg.hostLootSplit ? "Shared loot" : "Host keeps loot");
        rt.addPara(summary, MultiplayerMenuShared.SUB_TEXT, 10f);
        MultiplayerMenuShared.vanillaBtn(rt, showMoreSettings ? "Hide More Game Settings" : "More Game Settings",
                BTN_MORE_SETTINGS, 210f, 24f, 6f, CutStyle.ALL, showMoreSettings, false);

        if (showMoreSettings) {
            MultiplayerMenuShared.vanillaBtn(rt, "Max players: " + hostMaxPlayers, BTN_MAX_PLAYERS, rw - 4f, 24f, 6f, CutStyle.ALL, false, false);
            MultiplayerMenuShared.vanillaBtn(rt, hostPvp ? "Duels: Allowed (Co-op & duels)" : "Duels: Off (Co-op only)",
                    BTN_PVP_MODE, rw - 4f, 24f, 5f, CutStyle.ALL, false, false);
            MultiplayerMenuShared.vanillaBtn(rt, MultiplayerMenuUI.hostSharedRadarLabel(cfg.hostSharedRadar),
                    BTN_SHARED_RADAR, rw - 4f, 24f, 5f, CutStyle.ALL, false, false);
            MultiplayerMenuShared.vanillaBtn(rt, MultiplayerMenuUI.hostSharedSurveysLabel(cfg.hostSharedSurveys),
                    BTN_SHARED_SURVEYS, rw - 4f, 24f, 5f, CutStyle.ALL, false, false);
            MultiplayerMenuShared.vanillaBtn(rt, MultiplayerMenuUI.hostLootSplitLabel(cfg.hostLootSplit),
                    BTN_LOOT_SPLIT, rw - 4f, 24f, 5f, CutStyle.ALL, false, false);
        }

        rt.addPara("Joining players can choose Ride-Along or Own Fleet.", Misc.getGrayColor(), 12f);
        if (!helperOnline) {
            rt.addPara(MultiplayerMenuUI.OFFLINE_NOTE, Misc.getNegativeHighlightColor(), 8f);
        }
        if (hostNote != null && !hostNote.isEmpty()) {
            rt.addPara(hostNote, hostNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 8f);
        }
        rightPane.addUIElement(rt).inTL(12f, 10f);
        return out;
    }
}
