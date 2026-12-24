package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.List;

import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GL11;

import com.makethefuture.multiplayer.net.MultiplayerProtocol.ModCompareRow;
import com.makethefuture.multiplayer.net.MultiplayerProtocol.ModRowStatus;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.LabelAPI;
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

            CustomPanelAPI p = Global.getSettings().createCustom(w, h, new DialogPlugin(w));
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

            // Close button label centered vertically
            float[] cb = computeCloseButtonBounds(w);
            TooltipMakerAPI closeLbl = p.createUIElement(cb[2], 18f, false);
            LabelAPI cl = closeLbl.addPara("Close", Color.WHITE, 0f);
            cl.setAlignment(Alignment.MID);
            p.addUIElement(closeLbl).inBL(cb[0], cb[1] + 5f);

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
        private final float panelW;
        private PositionAPI pos;
        DialogPlugin(float panelW) { this.panelW = panelW; }
        @Override public void positionChanged(PositionAPI position) { this.pos = position; }
        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            float x = pos.getX(), y = pos.getY(), w = pos.getWidth(), h = pos.getHeight();
            boolean showMenuBtn = inCampaignNow();
            float[] cb = showMenuBtn ? computeCloseButtonBoundsWithMenu(panelW) : computeCloseButtonBounds(panelW);
            GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColor4f(0.05f, 0.08f, 0.13f, 0.96f * alphaMult);
            quad(x, y, w, h);
            GL11.glLineWidth(1.8f);
            GL11.glColor4f(0.92f, 0.36f, 0.32f, 0.96f * alphaMult);
            border(x, y, w, h);
            // Close button
            GL11.glColor4f(0.14f, 0.30f, 0.44f, 0.95f * alphaMult);
            quad(x + cb[0], y + cb[1], cb[2], cb[3]);
            GL11.glColor4f(0.45f, 0.78f, 0.96f, 0.95f * alphaMult);
            border(x + cb[0], y + cb[1], cb[2], cb[3]);
            if (showMenuBtn) {
                float[] mb = computeReturnMenuButtonBounds(panelW);
                GL11.glColor4f(0.42f, 0.16f, 0.14f, 0.95f * alphaMult);
                quad(x + mb[0], y + mb[1], mb[2], mb[3]);
                GL11.glColor4f(0.95f, 0.45f, 0.40f, 0.95f * alphaMult);
                border(x + mb[0], y + mb[1], mb[2], mb[3]);
            }
            GL11.glPopAttrib();
        }
        private static void quad(float x, float y, float w, float h) {
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(x, y); GL11.glVertex2f(x + w, y);
            GL11.glVertex2f(x + w, y + h); GL11.glVertex2f(x, y + h);
            GL11.glEnd();
        }
        private static void border(float x, float y, float w, float h) {
            GL11.glBegin(GL11.GL_LINE_LOOP);
            GL11.glVertex2f(x, y); GL11.glVertex2f(x + w, y);
            GL11.glVertex2f(x + w, y + h); GL11.glVertex2f(x, y + h);
            GL11.glEnd();
        }
        @Override public void processInput(List<InputEventAPI> events) {
            if (pos == null || events == null) return;
            float x = pos.getX(), y = pos.getY();
            boolean showMenuBtn = inCampaignNow();
            float[] cb = showMenuBtn ? computeCloseButtonBoundsWithMenu(panelW) : computeCloseButtonBounds(panelW);
            float[] mb = showMenuBtn ? computeReturnMenuButtonBounds(panelW) : null;
            for (InputEventAPI e : events) {
                if (e == null || e.isConsumed()) continue;
                if (e.isKeyboardEvent() && e.isKeyDownEvent() && e.getEventValue() == Keyboard.KEY_ESCAPE) {
                    e.consume();
                    close();
                    return;
                }
                if (e.isMouseDownEvent() && e.getEventValue() == 0) {
                    float mx = e.getX(), my = e.getY();
                    if (mx >= x + cb[0] && mx <= x + cb[0] + cb[2] && my >= y + cb[1] && my <= y + cb[1] + cb[3]) {
                        e.consume();
                        close();
                        return;
                    }
                    if (mb != null && mx >= x + mb[0] && mx <= x + mb[0] + mb[2] && my >= y + mb[1] && my <= y + mb[1] + mb[3]) {
                        e.consume();
                        returnToMainMenu();
                        return;
                    }
                }
            }
        }
    }
}
