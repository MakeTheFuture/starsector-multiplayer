package com.makethefuture.multiplayer;

import java.awt.Color;

import org.lwjgl.opengl.GL11;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.graphics.SpriteAPI;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CutStyle;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIComponentAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Shared vanilla-first UI rendering and button helpers for Starsector Multiplayer.
 * Uses vanilla nine-slice panel sprites ({@code graphics/ui/bgs/panel00_*.png}),
 * vanilla icons, and {@code VANILLA_BUTTON_SPEC.md} styling:
 * default vanilla cyan for all standard buttons, destructive red ONLY for
 * Concede, Kick Player, and Return to Main Menu.
 */
public final class MpUiPrimitives {
    // Verified preloaded vanilla nine-slice panel sprites (data/config/settings.json).
    public static final String PANEL_TL = "graphics/ui/bgs/panel00_top_left.png";
    public static final String PANEL_T  = "graphics/ui/bgs/panel00_top.png";
    public static final String PANEL_TR = "graphics/ui/bgs/panel00_top_right.png";
    public static final String PANEL_L  = "graphics/ui/bgs/panel00_left.png";
    public static final String PANEL_C  = "graphics/ui/bgs/panel00_center.png";
    public static final String PANEL_R  = "graphics/ui/bgs/panel00_right.png";
    public static final String PANEL_BL = "graphics/ui/bgs/panel00_bot_left.png";
    public static final String PANEL_B  = "graphics/ui/bgs/panel00_bot.png";
    public static final String PANEL_BR = "graphics/ui/bgs/panel00_bot_right.png";

    // Verified vanilla icon sprites.
    public static final String ICON_CLOSE_X    = "graphics/ui/icons/codex_close_x.png";
    public static final String ICON_PAUSE      = "graphics/warroom/pause_34x.png";
    public static final String ICON_PLAY       = "graphics/warroom/play_34x.png";
    public static final String ICON_SHIP       = "graphics/icons/reports/fleet24b.png";
    public static final String ICON_DISTANCE   = "graphics/icons/intel/log_go_here.png";
    public static final String ICON_ARROW_DOWN = "graphics/ui/buttons/arrow_down2.png";
    public static final String ICON_ARROW_UP   = "graphics/ui/icons/codex_arrow_up.png";
    public static final String ICON_CHAT       = "graphics/icons/intel/comms.png";

    // Destructive action button palette (used ONLY for Concede, Kick Player, Return to Main Menu).
    public static final Color DESTRUCTIVE_TEXT = new Color(255, 175, 165);
    public static final Color DESTRUCTIVE_BG   = new Color(135, 32, 30, 210);

    // Vanilla panel tint & dark opaque fill behind nine-slice so map/stars stay readable.
    private static final Color PANEL_BACKDROP = new Color(10, 20, 33, 238);

    private MpUiPrimitives() {}

    /** Lazily fetches a vanilla sprite; returns null safely in headless unit tests. */
    public static SpriteAPI getSprite(String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            SpriteAPI sp = Global.getSettings().getSprite(path);
            if (sp != null) return sp;
        } catch (Throwable ignored) {}
        try {
            Global.getSettings().loadTexture(path);
            return Global.getSettings().getSprite(path);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Draws a vanilla Starsector nine-slice panel ({@code panel00_*}) at {@code pos}.
     * Falls back cleanly to a dark panel + border if sprites are unavailable (headless tests).
     */
    public static void drawNineSlicePanel(PositionAPI pos, float alphaMult) {
        if (pos == null) return;
        drawNineSlicePanel(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(), alphaMult, null);
    }

    /** Draws a vanilla nine-slice panel with optional border tint (null = default vanilla cyan). */
    public static void drawNineSlicePanel(float x, float y, float w, float h, float alphaMult, Color tint) {
        if (w <= 0f || h <= 0f) return;
        float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);

        SpriteAPI tl = getSprite(PANEL_TL);
        SpriteAPI t  = getSprite(PANEL_T);
        SpriteAPI tr = getSprite(PANEL_TR);
        SpriteAPI l  = getSprite(PANEL_L);
        SpriteAPI c  = getSprite(PANEL_C);
        SpriteAPI r  = getSprite(PANEL_R);
        SpriteAPI bl = getSprite(PANEL_BL);
        SpriteAPI b  = getSprite(PANEL_B);
        SpriteAPI br = getSprite(PANEL_BR);

        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);

            // Solid dark navy backdrop so campaign map/stars never bleed through modal chrome.
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glColor4f(PANEL_BACKDROP.getRed() / 255f, PANEL_BACKDROP.getGreen() / 255f,
                    PANEL_BACKDROP.getBlue() / 255f, (PANEL_BACKDROP.getAlpha() / 255f) * a);
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(x, y);
            GL11.glVertex2f(x + w, y);
            GL11.glVertex2f(x + w, y + h);
            GL11.glVertex2f(x, y + h);
            GL11.glEnd();

            if (tl != null && t != null && tr != null && l != null && c != null
                    && r != null && bl != null && b != null && br != null) {
                GL11.glEnable(GL11.GL_TEXTURE_2D);
                float cw = Math.min(Math.max(4f, tl.getWidth()), w * 0.5f);
                float ch = Math.min(Math.max(4f, tl.getHeight()), h * 0.5f);
                float midW = Math.max(0f, w - cw * 2f);
                float midH = Math.max(0f, h - ch * 2f);
                Color col = tint != null ? tint : Color.WHITE;

                renderSlice(bl, x, y, cw, ch, a, col);
                renderSlice(br, x + w - cw, y, cw, ch, a, col);
                renderSlice(tl, x, y + h - ch, cw, ch, a, col);
                renderSlice(tr, x + w - cw, y + h - ch, cw, ch, a, col);
                if (midW > 0f) {
                    renderSlice(b, x + cw, y, midW, ch, a, col);
                    renderSlice(t, x + cw, y + h - ch, midW, ch, a, col);
                }
                if (midH > 0f) {
                    renderSlice(l, x, y + ch, cw, midH, a, col);
                    renderSlice(r, x + w - cw, y + ch, cw, midH, a, col);
                }
                if (midW > 0f && midH > 0f) {
                    renderSlice(c, x + cw, y + ch, midW, midH, a, col);
                }
            } else {
                // Headless fallback border when textures are absent.
                Color bc = tint != null ? tint : new Color(71, 184, 219);
                GL11.glLineWidth(1f);
                GL11.glColor4f(bc.getRed() / 255f, bc.getGreen() / 255f, bc.getBlue() / 255f, 0.90f * a);
                GL11.glBegin(GL11.GL_LINE_LOOP);
                GL11.glVertex2f(x + 0.5f, y + 0.5f);
                GL11.glVertex2f(x + w - 0.5f, y + 0.5f);
                GL11.glVertex2f(x + w - 0.5f, y + h - 0.5f);
                GL11.glVertex2f(x + 0.5f, y + h - 0.5f);
                GL11.glEnd();
            }
        } finally {
            GL11.glPopAttrib();
        }
    }

    private static void renderSlice(SpriteAPI sp, float x, float y, float w, float h, float alpha, Color tint) {
        sp.setColor(tint);
        sp.setAlphaMult(alpha);
        sp.setSize(w, h);
        sp.render(x, y);
    }

    /**
     * Draws a vanilla Starsector sprite centered at (cx, cy) scaled to {@code size}x{@code size}.
     * Returns true if rendered, false if unavailable (e.g. headless unit tests).
     */
    public static boolean drawSprite(String path, float cx, float cy, float size, float alpha) {
        return drawSprite(path, cx, cy, size, size, alpha, null);
    }

    /** Draws a vanilla Starsector sprite centered at (cx, cy) with optional color tint. */
    public static boolean drawSprite(String path, float cx, float cy, float w, float h, float alpha, Color tint) {
        SpriteAPI sp = getSprite(path);
        if (sp == null) return false;
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            sp.setColor(tint != null ? tint : Color.WHITE);
            sp.setAlphaMult(alpha <= 0f ? 1f : Math.min(1f, alpha));
            sp.setSize(w, h);
            sp.renderAtCenter(cx, cy);
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            GL11.glPopAttrib();
        }
    }

    /** Draws a native sprite using the sprite API's own rendering state. */
    public static boolean drawNativeSprite(String path, float cx, float cy, float w, float h, float alpha) {
        SpriteAPI sp = getSprite(path);
        if (sp == null) return false;
        float oldW = sp.getWidth(), oldH = sp.getHeight(), oldAlpha = sp.getAlphaMult();
        java.awt.Color oldColor = sp.getColor();
        try {
            sp.setColor(java.awt.Color.WHITE);
            sp.setAlphaMult(alpha <= 0f ? 1f : Math.min(1f, alpha));
            sp.setSize(w, h);
            sp.renderAtCenter(cx, cy);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        } finally {
            sp.setSize(oldW, oldH);
            sp.setAlphaMult(oldAlpha);
            if (oldColor != null) sp.setColor(oldColor);
        }
    }

    /** Draws a fast-forward double-play icon by stamping two half-offset vanilla play sprites. */
    public static boolean drawFastForward(float cx, float cy, float size, float alpha, Color tint) {
        float offset = size * 0.24f;
        boolean a = drawSprite(ICON_PLAY, cx - offset, cy, size * 0.82f, size * 0.82f, alpha, tint);
        boolean b = drawSprite(ICON_PLAY, cx + offset, cy, size * 0.82f, size * 0.82f, alpha, tint);
        return a && b;
    }

    /** Draws a subtle horizontal dash (used for inactive HUD time-control cells). */
    public static void drawDash(float cx, float cy, float alpha) {
        float a = alpha <= 0f ? 1f : Math.min(1f, alpha);
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glLineWidth(1.5f);
            GL11.glColor4f(0.55f, 0.62f, 0.68f, 0.70f * a);
            GL11.glBegin(GL11.GL_LINES);
            GL11.glVertex2f(cx - 3.5f, cy);
            GL11.glVertex2f(cx + 3.5f, cy);
            GL11.glEnd();
        } finally {
            GL11.glPopAttrib();
        }
    }

    /** Draws a crisp vanilla cyan divider line. */
    public static void drawDividerLine(float x0, float y0, float x1, float y1, float alpha) {
        float a = alpha <= 0f ? 1f : Math.min(1f, alpha);
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glLineWidth(1f);
            GL11.glColor4f(0.32f, 0.75f, 0.88f, 0.45f * a);
            GL11.glBegin(GL11.GL_LINES);
            GL11.glVertex2f(x0, y0);
            GL11.glVertex2f(x1, y1);
            GL11.glEnd();
        } finally {
            GL11.glPopAttrib();
        }
    }

    /** Draws a subtle tactical header plate with left cyan bar and bottom divider. */
    public static void drawHeaderPlate(float x, float y, float w, float h, float alpha) {
        float a = alpha <= 0f ? 1f : Math.min(1f, alpha);
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColor4f(0.05f, 0.12f, 0.18f, 0.72f * a);
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(x, y); GL11.glVertex2f(x + w, y);
            GL11.glVertex2f(x + w, y + h); GL11.glVertex2f(x, y + h);
            GL11.glEnd();
            GL11.glColor4f(0.32f, 0.88f, 0.96f, 0.95f * a);
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(x, y); GL11.glVertex2f(x + 3f, y);
            GL11.glVertex2f(x + 3f, y + h); GL11.glVertex2f(x, y + h);
            GL11.glEnd();
            GL11.glLineWidth(1.25f);
            GL11.glColor4f(0.28f, 0.75f, 0.88f, 0.82f * a);
            GL11.glBegin(GL11.GL_LINES);
            GL11.glVertex2f(x, y); GL11.glVertex2f(x + w, y);
            GL11.glEnd();
        } finally {
            GL11.glPopAttrib();
        }
    }

    /** Draws a vanilla-styled cyan progress bar (pct in 0..100). */
    public static void drawProgressBar(float x, float y, float w, float h, float pct, float alpha) {
        float a = alpha <= 0f ? 1f : Math.min(1f, alpha);
        float p = Math.max(0f, Math.min(100f, pct));
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glColor4f(0.06f, 0.14f, 0.22f, 0.92f * a);
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(x, y); GL11.glVertex2f(x + w, y);
            GL11.glVertex2f(x + w, y + h); GL11.glVertex2f(x, y + h);
            GL11.glEnd();
            float fillW = Math.max(0f, (w - 2f) * (p / 100f));
            if (fillW > 0.5f) {
                GL11.glColor4f(0.24f, 0.76f, 0.92f, 0.95f * a);
                GL11.glBegin(GL11.GL_QUADS);
                GL11.glVertex2f(x + 1f, y + 1f); GL11.glVertex2f(x + 1f + fillW, y + 1f);
                GL11.glVertex2f(x + 1f + fillW, y + h - 1f); GL11.glVertex2f(x + 1f, y + h - 1f);
                GL11.glEnd();
            }
            GL11.glLineWidth(1f);
            GL11.glColor4f(0.35f, 0.78f, 0.92f, 0.85f * a);
            GL11.glBegin(GL11.GL_LINE_LOOP);
            GL11.glVertex2f(x + 0.5f, y + 0.5f); GL11.glVertex2f(x + w - 0.5f, y + 0.5f);
            GL11.glVertex2f(x + w - 0.5f, y + h - 0.5f); GL11.glVertex2f(x + 0.5f, y + h - 0.5f);
            GL11.glEnd();
        } finally {
            GL11.glPopAttrib();
        }
    }

    /**
     * Standard vanilla Starsector button (default cyan fill &amp; text, CutStyle.ALL, Alignment.MID).
     * Active/selected tabs or toggles use native {@code setChecked(true)} + {@code highlight()}.
     */
    public static ButtonAPI addVanillaButton(TooltipMakerAPI t, String text, Object id,
                                             float w, float h, float pad, boolean active) {
        ButtonAPI b = t.addButton(text, id, w, h, pad);
        if (b != null && active) {
            try { b.setChecked(true); } catch (Throwable ignored) {}
            try { b.highlight(); } catch (Throwable ignored) {}
        }
        return b;
    }

    /**
     * Destructive action button (red fill &amp; text, CutStyle.ALL, Alignment.MID).
     * Per locked user decision, use ONLY for Concede, Kick Player, and Return to Main Menu.
     */
    public static ButtonAPI addDestructiveButton(TooltipMakerAPI t, String text, Object id,
                                                 float w, float h, float pad) {
        return t.addButton(text, id, DESTRUCTIVE_TEXT, DESTRUCTIVE_BG, Alignment.MID, CutStyle.ALL, w, h, pad);
    }

    /** Attaches a concise vanilla Starsector hover tooltip below {@code comp}. */
    public static void addHoverTooltip(TooltipMakerAPI parent, UIComponentAPI comp, final String text, final float width) {
        if (parent == null || comp == null || text == null || text.isEmpty()) return;
        try {
            parent.addTooltipTo(new TooltipMakerAPI.TooltipCreator() {
                public boolean isTooltipExpandable(Object tooltipParam) { return false; }
                public float getTooltipWidth(Object tooltipParam) { return width; }
                public void createTooltip(TooltipMakerAPI tooltip, boolean expanded, Object tooltipParam) {
                    tooltip.addPara(text, Misc.getHighlightColor(), 0f);
                }
            }, comp, TooltipMakerAPI.TooltipLocation.BELOW);
        } catch (Throwable ignored) {}
    }
}
