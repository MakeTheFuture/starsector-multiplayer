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
 * View 4: Main-Menu-Only Profile editor — 6-column scrolling portrait grid + Random button on the left,
 * Display Name + live "How other players see you" preview on the right.
 * Save Profile sits cleanly in the bottom-right footer (matching Join Game and Start Hosting).
 */
final class MultiplayerProfileView {
    static final String PORTRAIT_PREFIX = "portrait_pick:";
    static final String BTN_RANDOM_PORTRAIT = "profile_random";
    static final String BTN_SAVE_PROFILE = "profile_save";

    private MultiplayerProfileView() {}

    static TextFieldAPI build(CustomPanelAPI body, float w, float h,
                              String playerName, String selectedPortrait,
                              List<String> portraits, String note) {
        float gap = 14f;
        float leftW = Math.round((w - gap) * 0.62f);
        float rightW = w - leftW - gap;

        // Left pane: 6-column scrolling portrait grid + Random button
        CustomPanelAPI leftPane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, leftW, h, false);
        TooltipMakerAPI leftHead = leftPane.createUIElement(leftW - 126f, 32f, false);
        leftHead.setParaFont(Fonts.ORBITRON_16);
        leftHead.addPara("Choose Portrait", MpUiPrimitives.safeBrightPlayerColor(), 2f);
        leftPane.addUIElement(leftHead).inTL(12f, 10f);

        TooltipMakerAPI randWrap = leftPane.createUIElement(104f, 26f, false);
        MultiplayerMenuShared.vanillaBtn(randWrap, "Random", BTN_RANDOM_PORTRAIT, 96f, 24f, 0f, CutStyle.ALL, false, false);
        leftPane.addUIElement(randWrap).inTR(10f, 10f);

        float gridH = Math.max(80f, h - 52f);
        TooltipMakerAPI gridScroll = leftPane.createUIElement(leftW - 14f, gridH, true);
        MultiplayerMenuShared.PortraitGridMetrics m = MultiplayerMenuShared.computePortraitGridMetrics(leftW);
        int total = portraits == null ? 0 : portraits.size();
        int rows = (total + m.cols - 1) / m.cols;
        float rowW = m.cols * m.tileSize + (m.cols - 1) * m.gap;
        for (int r = 0; r < rows; r++) {
            CustomPanelAPI row = Global.getSettings().createCustom(rowW, m.tileSize + 4f, null);
            for (int c = 0; c < m.cols; c++) {
                int idx = r * m.cols + c;
                if (idx >= total) break;
                String pPath = portraits.get(idx);
                boolean sel = pPath.equals(selectedPortrait);
                float x = c * (m.tileSize + m.gap);
                MultiplayerMenuShared.addPortraitTile(row, pPath, PORTRAIT_PREFIX + idx, x, 0f, m.tileSize, sel);
            }
            gridScroll.addCustom(row, r == 0 ? 2f : m.gap);
        }
        leftPane.addUIElement(gridScroll).inTL(10f, 44f);

        // Right pane: Display Name + live "How other players see you" preview
        CustomPanelAPI rightPane = MultiplayerMenuShared.createInnerPane(body, leftW + gap, 0f, rightW, h, false);
        float rw = rightW - 24f;
        TooltipMakerAPI rt = rightPane.createUIElement(rw, h - 20f, false);
        rt.setParaFont(Fonts.ORBITRON_16);
        rt.addPara("Captain Profile", MpUiPrimitives.safeBrightPlayerColor(), 2f);
        rt.setParaFont(Fonts.DEFAULT_SMALL);

        // Ensure text field and live preview always reflect the exact same sanitized value
        String shownName = PlayerProfileConfig.sanitizeDisplayName(playerName, PlayerProfileConfig.localCaptainName(), null);
        TextFieldAPI nameField = MultiplayerMenuShared.addLabeledField(rt, "Display name", shownName, rw - 4f, 12f);
        rt.addPara("Shown in lobbies, the Players list, and chat across multiplayer sessions (up to 24 characters).",
                Misc.getGrayColor(), 6f);

        rt.addPara("How other players see you", MultiplayerMenuShared.COL_HEAD_TEXT, 18f);
        CustomPanelAPI previewCard = Global.getSettings().createCustom(rw - 4f, 96f, null);
        CustomPanelAPI cardBox = MultiplayerMenuShared.createInnerPane(previewCard, 0f, 0f, rw - 4f, 92f, false);
        MultiplayerMenuShared.addFramedPortrait(cardBox, selectedPortrait, 10f, 10f, 72f, MultiplayerMenuShared.CARD_SEL_BORDER);
        TooltipMakerAPI pt = cardBox.createUIElement(Math.max(80f, rw - 102f), 76f, false);
        pt.setParaFont(Fonts.DEFAULT_SMALL);
        pt.addPara(shownName, MpUiPrimitives.safeBrightPlayerColor(), 10f);
        pt.setParaFont(Fonts.DEFAULT_SMALL);
        pt.addPara("Captain - Ready to play", MultiplayerMenuShared.SUB_TEXT, 6f);
        cardBox.addUIElement(pt).inTL(94f, 8f);
        rt.addCustom(previewCard, 6f);

        // Session-lock note
        CustomPanelAPI lockNote = Global.getSettings().createCustom(rw - 4f, 52f, null);
        CustomPanelAPI lockBox = MultiplayerMenuShared.createInnerPane(lockNote, 0f, 0f, rw - 4f, 48f, false);
        TooltipMakerAPI lt = lockBox.createUIElement(rw - 24f, 40f, false);
        lt.addPara("Your captain name and portrait lock when you join or host a session.",
                new Color(155, 195, 210), 6f);
        lockBox.addUIElement(lt).inTL(10f, 4f);
        rt.addCustom(lockNote, 14f);

        if (note != null && !note.isEmpty()) {
            rt.addPara(note, Misc.getPositiveHighlightColor(), 10f);
        }
        rightPane.addUIElement(rt).inTL(12f, 10f);
        return nameField;
    }
}
