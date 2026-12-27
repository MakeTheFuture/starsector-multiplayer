package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.List;

import org.lwjgl.input.Keyboard;

import com.makethefuture.multiplayer.net.MultiplayerProtocol.ModCompareRow;
import com.makethefuture.multiplayer.net.MultiplayerProtocol.ModRowStatus;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.7.6: Alphabetical side-by-side Mod List Mismatch comparison popup shown to a client
 * when the Host rejects a join due to differing Starsector version, Multiplayer version,
 * or enabled mod lists.
 */
public final class ModMismatchDialog {
    private static final String BTN_CLOSE = "mismatch_close";
    private static final String BTN_RETURN_MENU = "mismatch_return_menu";
    private static final Color MISMATCH_TINT = new Color(235, 92, 82);

    private static CustomPanelAPI panel = null;
    private static UIPanelAPI parent = null;

    private ModMismatchDialog() {}

    public static boolean isOpen() { return panel != null; }

    /** Pure popup bounds that fit cleanly across 100%, 125%, and 150% UI scaling. */
    public static float[] computeBounds(float screenW, float screenH) {
        float w = Math.min(760f, Math.max(540f, screenW - 80f));
        float h = Math.min(540f, Math.max(360f, screenH - 100f));
        float x = Math.max(20f, (screenW - w) * 0.5f);
        float y = Math.max(20f, (screenH - h) * 0.5f);
        return new float[] {x, y, w, h};
    }

    /** Pure column layout inside the comparison table: [xMod, wMod, xHost, wHost, xYours, wYours, xStatus, wStatus]. */
    public static float[] computeTableColumns(float innerW) {
        float wStatus = Math.max(122f, Math.round(innerW * 0.22f));
        float wHost = Math.max(104f, Math.round(innerW * 0.20f));
        float wYours = Math.max(104f, Math.round(innerW * 0.20f));
        float wMod = Math.max(140f, innerW - wStatus - wHost - wYours);
        float xMod = 0f;
        float xHost = xMod + wMod;
        float xYours = xHost + wHost;
        float xStatus = xYours + wYours;
        return new float[] {xMod, wMod, xHost, wHost, xYours, wYours, xStatus, wStatus};
    }

    /** Pure Close button bounds local to the popup panel. */
    public static float[] computeCloseButtonBounds(float panelW) {
        float bw = 124f;
        float bh = 30f;
        return new float[] {(panelW - bw) * 0.5f, 14f, bw, bh};
    }

    /** 0.9.0: Pure Return to Main Menu button bounds (shown alongside Close when in campaign). */
    public static float[] computeReturnMenuButtonBounds(float panelW) {
        float bw = 186f;
        float bh = 30f;
        return new float[] {(panelW * 0.5f) - bw - 10f, 14f, bw, bh};
    }

    public static float[] computeCloseButtonBoundsWithMenu(float panelW) {
        float bw = 124f;
        float bh = 30f;
        return new float[] {(panelW * 0.5f) + 10f, 14f, bw, bh};
    }

    private static boolean inCampaignNow() {
        try {
            return Global.getCurrentState() == com.fs.starfarer.api.GameState.CAMPAIGN
                    && Global.getSector() != null && Global.getSector().getCampaignUI() != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void returnToMainMenu() {
        close();
        try {
            if (Global.getSector() != null && Global.getSector().getCampaignUI() != null) {
                Global.getSector().getCampaignUI().cmdExitWithoutSaving();
            }
        } catch (RuntimeException ignored) {}
    }

    public static String statusLabel(ModRowStatus st) {
        if (st == ModRowStatus.MISSING) return "Missing";
        if (st == ModRowStatus.EXTRA) return "Extra";
        if (st == ModRowStatus.VERSION_MISMATCH) return "Version Mismatch";
        return "Match";
    }

    public static void tick() {
        try {
            MultiplayerSession.ModMismatchReport report = MultiplayerSession.get().consumePendingModMismatchReport();
            if (report != null) {
                show(report);
            }
        } catch (RuntimeException ignored) {}
    }

    /** Raises the open mismatch dialog above any other panel on the same screen. */
    public static void bringToTop() {
        try {
            if (panel != null && parent != null) parent.bringComponentToTop(panel);
        } catch (RuntimeException ignored) {}
    }

    public static void close() {
        try {
            if (panel != null && parent != null) parent.removeComponent(panel);
        } catch (RuntimeException ignored) {}
        panel = null;
        parent = null;
    }

    public static void show(MultiplayerSession.ModMismatchReport report) {
        close();
        if (report == null) return;
        try {
            UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) return;
            float sw = Global.getSettings().getScreenWidth();
            float sh = Global.getSettings().getScreenHeight();
            float[] b = computeBounds(sw, sh);
            float w = b[2], h = b[3];

            CustomPanelAPI p = Global.getSettings().createCustom(w, h, new DialogPlugin());
            TooltipMakerAPI header = p.createUIElement(w - 32f, 92f, false);
            header.addPara("Mod List Mismatch", Misc.getNegativeHighlightColor(), 0f);
            header.addPara("Could not join " + report.hostName
                    + ". All players must have the exact same Starsector version, Multiplayer version, and enabled mods.",
                    Color.WHITE, 4f);
            boolean gameOk = report.hostGameVersion.equals(report.clientGameVersion);
            boolean mpOk = report.hostModVersion.equals(report.clientModVersion);
            header.addPara("Starsector: Host " + safeVer(report.hostGameVersion) + "  |  Yours " + safeVer(report.clientGameVersion)
                    + (gameOk ? "  (Match)" : "  (Version Mismatch)"),
                    gameOk ? Misc.getPositiveHighlightColor() : Misc.getNegativeHighlightColor(), 6f);
            header.addPara("Multiplayer: Host " + safeVer(report.hostModVersion) + "  |  Yours " + safeVer(report.clientModVersion)
                    + (mpOk ? "  (Match)" : "  (Version Mismatch)"),
                    mpOk ? Misc.getPositiveHighlightColor() : Misc.getNegativeHighlightColor(), 2f);
            p.addUIElement(header).inTL(16f, 14f);

            // Column headers
            float innerW = w - 44f;
            float[] cols = computeTableColumns(innerW);
            float headerY = 112f;
            addTextCell(p, 16f + cols[0], headerY, cols[1], 18f, "Mod (A-Z)", Misc.getHighlightColor(), Fonts.DEFAULT_SMALL);
            addTextCell(p, 16f + cols[2], headerY, cols[3], 18f, "Host Version", Misc.getHighlightColor(), Fonts.DEFAULT_SMALL);
            addTextCell(p, 16f + cols[4], headerY, cols[5], 18f, "Your Version", Misc.getHighlightColor(), Fonts.DEFAULT_SMALL);
            addTextCell(p, 16f + cols[6], headerY, cols[7], 18f, "Status", Misc.getHighlightColor(), Fonts.DEFAULT_SMALL);

            // Scrollable alphabetical mod rows
            float listTop = headerY + 22f;
            float listH = Math.max(120f, h - listTop - 58f);
            TooltipMakerAPI list = p.createUIElement(w - 32f, listH, true);
            for (ModCompareRow r : report.rows) {
                Color rowColor = statusColor(r.status);
                CustomPanelAPI row = p.createCustomPanel(innerW, 20f, null);
                addTextCell(row, cols[0], 0f, cols[1], 18f, clip(r.modId, 34), Color.WHITE, Fonts.DEFAULT_SMALL);
                addTextCell(row, cols[2], 0f, cols[3], 18f, r.hostVersion.isEmpty() ? "-" : clip(r.hostVersion, 16),
                        r.status == ModRowStatus.EXTRA ? Misc.getGrayColor() : Color.WHITE, Fonts.DEFAULT_SMALL);
                addTextCell(row, cols[4], 0f, cols[5], 18f, r.clientVersion.isEmpty() ? "-" : clip(r.clientVersion, 16),
                        r.status == ModRowStatus.MISSING ? Misc.getNegativeHighlightColor() : Color.WHITE, Fonts.DEFAULT_SMALL);
                addTextCell(row, cols[6], 0f, cols[7], 18f, statusLabel(r.status), rowColor, Fonts.DEFAULT_SMALL);
                list.addCustom(row, 2f);
            }
            p.addUIElement(list).inTL(16f, listTop);

            // Native vanilla action buttons (Close = default vanilla cyan; Return to Main Menu = destructive red)
            boolean showMenuBtn = inCampaignNow();
            float[] cb = showMenuBtn ? computeCloseButtonBoundsWithMenu(w) : computeCloseButtonBounds(w);
            TooltipMakerAPI closeHost = p.createUIElement(cb[2], cb[3], false);
            ButtonAPI closeBtn = MpUiPrimitives.addVanillaButton(closeHost, "Close", BTN_CLOSE, cb[2], cb[3], 0f, false);
            if (closeBtn != null) closeBtn.setShortcut(Keyboard.KEY_ESCAPE, true);
            p.addUIElement(closeHost).inBL(cb[0], cb[1]);

            if (showMenuBtn) {
                float[] mb = computeReturnMenuButtonBounds(w);
                TooltipMakerAPI menuHost = p.createUIElement(mb[2], mb[3], false);
                MpUiPrimitives.addDestructiveButton(menuHost, "Return to Main Menu", BTN_RETURN_MENU, mb[2], mb[3], 0f);
                p.addUIElement(menuHost).inBL(mb[0], mb[1]);
            }

            p.getPosition().inBL(b[0], b[1]);
            screen.addComponent(p);
            panel = p;
            parent = screen;
        } catch (RuntimeException ignored) {}
    }

    private static void addTextCell(CustomPanelAPI p, float x, float yFromTop, float w, float h,
                                    String text, Color color, String font) {
        TooltipMakerAPI tm = p.createUIElement(w, h, false);
        tm.setParaFont(font);
        tm.addPara(text == null ? "" : text, color, 0f);
        p.addUIElement(tm).inTL(x, yFromTop);
    }

    private static Color statusColor(ModRowStatus st) {
        if (st == ModRowStatus.MISSING) return Misc.getNegativeHighlightColor();
        if (st == ModRowStatus.VERSION_MISMATCH) return Misc.getNegativeHighlightColor();
        if (st == ModRowStatus.EXTRA) return new Color(255, 200, 80);
        return Misc.getPositiveHighlightColor();
    }

    private static String safeVer(String v) {
        return (v == null || v.isEmpty()) ? "Unknown" : v;
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "..";
    }

    private static final class DialogPlugin extends BaseCustomUIPanelPlugin {
        private PositionAPI pos;
        @Override public void positionChanged(PositionAPI position) { this.pos = position; }

        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            MpUiPrimitives.drawNineSlicePanel(
                    pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(), alphaMult, MISMATCH_TINT);
        }

        @Override public void buttonPressed(Object buttonId) {
            if (BTN_CLOSE.equals(buttonId)) {
                close();
            } else if (BTN_RETURN_MENU.equals(buttonId)) {
                returnToMainMenu();
            }
        }

        @Override public void processInput(List<InputEventAPI> events) {
            if (events == null) return;
            for (InputEventAPI e : events) {
                if (e == null || e.isConsumed()) continue;
                if (e.isKeyboardEvent() && e.isKeyDownEvent() && e.getEventValue() == Keyboard.KEY_ESCAPE) {
                    e.consume();
                    close();
                    return;
                }
            }
        }
    }
}
