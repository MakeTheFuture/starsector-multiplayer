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
 * Uses vanilla window border sprites ({@code ui_border1_*} and {@code ui_border4_*})
 * over {@code scanline11.png} with subtle teal tint, vanilla icons, and
 * {@code VANILLA_BUTTON_SPEC.md} styling: default vanilla cyan for all standard buttons,
 * destructive red ONLY for Concede, Kick Player, Stop Hosting, and Return to Main Menu.
 */
public final class MpUiPrimitives {
    // Verified vanilla outer window border sprites (ui_border1, 7-unit inset).
    public static final String BORDER1_NW = "graphics/ui/bgs/ui_border1_nw.png";
    public static final String BORDER1_N  = "graphics/ui/bgs/ui_border1_n.png";
    public static final String BORDER1_NE = "graphics/ui/bgs/ui_border1_ne.png";
    public static final String BORDER1_W  = "graphics/ui/bgs/ui_border1_w.png";
    public static final String BORDER1_E  = "graphics/ui/bgs/ui_border1_e.png";
    public static final String BORDER1_SW = "graphics/ui/bgs/ui_border1_sw.png";
    public static final String BORDER1_S  = "graphics/ui/bgs/ui_border1_s.png";
    public static final String BORDER1_SE = "graphics/ui/bgs/ui_border1_se.png";

    // Verified vanilla inner pane border sprites (ui_border4).
    public static final String BORDER4_NW = "graphics/ui/bgs/ui_border4_nw.png";
    public static final String BORDER4_N  = "graphics/ui/bgs/ui_border4_n.png";
    public static final String BORDER4_NE = "graphics/ui/bgs/ui_border4_ne.png";
    public static final String BORDER4_W  = "graphics/ui/bgs/ui_border4_w.png";
    public static final String BORDER4_E  = "graphics/ui/bgs/ui_border4_e.png";
    public static final String BORDER4_SW = "graphics/ui/bgs/ui_border4_sw.png";
    public static final String BORDER4_S  = "graphics/ui/bgs/ui_border4_s.png";
    public static final String BORDER4_SE = "graphics/ui/bgs/ui_border4_se.png";

    public static final String SCANLINE_BG       = "graphics/fx/scanline11.png";
    public static final String LOADING_WIDGET    = "graphics/ui/loading_widget.png";
    public static final String ICON_MOD_OK       = "graphics/icons/intel/log_checkmark.png";
    public static final String ICON_MOD_MISMATCH = "graphics/ui/icons/codex_close_x.png";
    public static final String ICON_WARNING      = "graphics/icons/intel/important.png";
    public static final String ICON_INFO         = "graphics/ui/icons/fleettab/more_info.png";
    /** Vanilla padlock (settings.json "locked_entry" / "checkmark_locked"), 20 x 20. */
    public static final String ICON_PASSWORD_LOCK = "graphics/ui/buttons/lock20.png";

    // Verified vanilla icon sprites.
    public static final String ICON_CLOSE_X    = "graphics/ui/icons/codex_close_x.png";
    public static final String ICON_PAUSE      = "graphics/warroom/pause_34x.png";
    public static final String ICON_PLAY       = "graphics/warroom/play_34x.png";
    public static final String ICON_SHIP       = "graphics/icons/fleet_triangle.png";
    public static final String ICON_DISTANCE   = "graphics/icons/intel/log_go_here.png";
    public static final String ICON_ARROW_DOWN = "graphics/ui/buttons/arrow_down2.png";
    public static final String ICON_ARROW_UP   = "graphics/ui/icons/codex_arrow_up.png";
    public static final String ICON_CHAT       = "graphics/icons/intel/comms.png";

    // Destructive action button palette (used ONLY for Concede, Kick Player, Stop Hosting, Return to Main Menu).
    public static final Color DESTRUCTIVE_TEXT = new Color(255, 175, 165);
    public static final Color DESTRUCTIVE_BG   = new Color(135, 32, 30, 210);

    // Vanilla main-menu window backdrop: subtle teal tint (10, 38, 44) over dark scanlines.
    public static final Color WINDOW_TINT  = new Color(10, 38, 44, 238);
    public static final Color INNER_FILL   = new Color(6, 22, 28, 195);
    public static final float BORDER1_INSET = 7f;

    /** Title-screen-safe vanilla cyan colors (Misc.get*PlayerColor NPEs when Global.getSector() is null). */
    public static Color safeBrightPlayerColor() {
        try { if (Global.getSector() != null) return Misc.getBrightPlayerColor(); } catch (RuntimeException ignored) {}
        return new Color(170, 222, 255);
    }
    public static Color safeBasePlayerColor() {
        try { if (Global.getSector() != null) return Misc.getBasePlayerColor(); } catch (RuntimeException ignored) {}
        return new Color(71, 184, 219);
    }
    public static Color safeDarkPlayerColor() {
        try { if (Global.getSector() != null) return Misc.getDarkPlayerColor(); } catch (RuntimeException ignored) {}
        return new Color(31, 94, 112);
    }
    public static Color safeButtonTextColor() {
        try {
            Color c = Global.getSettings().getColor("buttonText");
            if (c != null) return c;
        } catch (RuntimeException ignored) {}
        try { if (Global.getSector() != null) return Misc.getButtonTextColor(); } catch (RuntimeException ignored) {}
        return new Color(170, 222, 255);
    }
    /** Vanilla default button fill color (buttonBgDark = (31, 94, 112, 175); safe on title screen). */
    public static Color safeButtonBgDarkColor() {
        try {
            Color c = Global.getSettings().getColor("buttonBgDark");
            if (c != null) return c;
        } catch (RuntimeException ignored) {}
        return new Color(31, 94, 112, 175);
    }

    private MpUiPrimitives() {}

    private static final java.util.Set<String> LOADED_TEXTURES = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    /** Lazily fetches a vanilla sprite (loading its texture once if needed); returns null safely in headless unit tests. */
    public static SpriteAPI getSprite(String path) {
        if (path == null || path.isEmpty()) return null;
        if (!LOADED_TEXTURES.contains(path)) {
            try { Global.getSettings().loadTexture(path); } catch (Exception ignored) {}
            LOADED_TEXTURES.add(path);
        }
        try {
            SpriteAPI sp = Global.getSettings().getSprite(path);
            if (sp != null) return sp;
        } catch (RuntimeException ignored) {}
        return null;
    }

    /**
     * Draws a vanilla Starsector window frame ({@code ui_border1_*} with 7-unit inset over
     * {@code scanline11} + subtle teal tint {@code (10, 38, 44)}).
     */
    public static void drawVanillaWindowFrame(PositionAPI pos, float alphaMult) {
        if (pos == null) return;
        drawVanillaWindowFrame(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(), alphaMult, null);
    }

    public static void drawVanillaWindowFrame(float x, float y, float w, float h, float alphaMult, Color tint) {
        if (w <= 0f || h <= 0f) return;
        float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
        float in = Math.min(BORDER1_INSET, Math.min(w, h) * 0.1f);
        float ix = x + in, iy = y + in, iw = Math.max(0f, w - in * 2f), ih = Math.max(0f, h - in * 2f);

        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);

            // Base subtle teal fill inside the 7-unit border inset.
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glColor4f(WINDOW_TINT.getRed() / 255f, WINDOW_TINT.getGreen() / 255f,
                    WINDOW_TINT.getBlue() / 255f, (WINDOW_TINT.getAlpha() / 255f) * a);
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(ix, iy);
            GL11.glVertex2f(ix + iw, iy);
            GL11.glVertex2f(ix + iw, iy + ih);
            GL11.glVertex2f(ix, iy + ih);
            GL11.glEnd();

            // Subtle vanilla scanline11 overlay inside the frame.
            SpriteAPI scan = getSprite(SCANLINE_BG);
            if (scan != null && iw > 0f && ih > 0f) {
                GL11.glEnable(GL11.GL_TEXTURE_2D);
                scan.setColor(new Color(40, 140, 165));
                scan.setAlphaMult(0.14f * a);
                scan.setSize(iw, ih);
                scan.render(ix, iy);
            }

            // Vanilla ui_border1 8-piece border.
            drawEightSliceBorder(
                    BORDER1_NW, BORDER1_N, BORDER1_NE, BORDER1_W, BORDER1_E, BORDER1_SW, BORDER1_S, BORDER1_SE,
                    x, y, w, h, a, tint != null ? tint : safeBasePlayerColor());
        } finally {
            GL11.glPopAttrib();
        }
    }

    /** Draws a vanilla inner sub-panel ({@code ui_border4_*}) over a dark translucent fill. */
    public static void drawVanillaInnerPanel(PositionAPI pos, float alphaMult) {
        if (pos == null) return;
        drawVanillaInnerPanel(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(), alphaMult, null);
    }

    public static void drawVanillaInnerPanel(float x, float y, float w, float h, float alphaMult, Color tint) {
        if (w <= 0f || h <= 0f) return;
        float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glColor4f(INNER_FILL.getRed() / 255f, INNER_FILL.getGreen() / 255f,
                    INNER_FILL.getBlue() / 255f, (INNER_FILL.getAlpha() / 255f) * a);
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(x + 2f, y + 2f);
            GL11.glVertex2f(x + w - 2f, y + 2f);
            GL11.glVertex2f(x + w - 2f, y + h - 2f);
            GL11.glVertex2f(x + 2f, y + h - 2f);
            GL11.glEnd();

            drawEightSliceBorder(
                    BORDER4_NW, BORDER4_N, BORDER4_NE, BORDER4_W, BORDER4_E, BORDER4_SW, BORDER4_S, BORDER4_SE,
                    x, y, w, h, a, tint != null ? tint : safeDarkPlayerColor());
        } finally {
            GL11.glPopAttrib();
        }
    }

    private static void drawEightSliceBorder(
            String pNw, String pN, String pNe, String pW, String pE, String pSw, String pS, String pSe,
            float x, float y, float w, float h, float alpha, Color tint) {
        SpriteAPI nw = getSprite(pNw);
        SpriteAPI n  = getSprite(pN);
        SpriteAPI ne = getSprite(pNe);
        SpriteAPI we = getSprite(pW);
        SpriteAPI ea = getSprite(pE);
        SpriteAPI sw = getSprite(pSw);
        SpriteAPI so = getSprite(pS);
        SpriteAPI se = getSprite(pSe);
        if (nw != null && n != null && ne != null && we != null && ea != null && sw != null && so != null && se != null) {
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            float cw = Math.min(Math.max(6f, nw.getWidth()), w * 0.5f);
            float ch = Math.min(Math.max(6f, nw.getHeight()), h * 0.5f);
            float midW = Math.max(0f, w - cw * 2f);
            float midH = Math.max(0f, h - ch * 2f);
            Color col = tint != null ? tint : Color.WHITE;

            renderSlice(sw, x, y, cw, ch, alpha, col);
            renderSlice(se, x + w - cw, y, cw, ch, alpha, col);
            renderSlice(nw, x, y + h - ch, cw, ch, alpha, col);
            renderSlice(ne, x + w - cw, y + h - ch, cw, ch, alpha, col);
            if (midW > 0f) {
                renderSlice(so, x + cw, y, midW, ch, alpha, col);
                renderSlice(n,  x + cw, y + h - ch, midW, ch, alpha, col);
            }
            if (midH > 0f) {
                renderSlice(we, x, y + ch, cw, midH, alpha, col);
                renderSlice(ea, x + w - cw, y + ch, cw, midH, alpha, col);
            }
        } else {
            // Headless fallback border when textures are absent.
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            Color bc = tint != null ? tint : new Color(71, 184, 219);
            GL11.glLineWidth(1f);
            GL11.glColor4f(bc.getRed() / 255f, bc.getGreen() / 255f, bc.getBlue() / 255f, 0.90f * alpha);
            GL11.glBegin(GL11.GL_LINE_LOOP);
            GL11.glVertex2f(x + 0.5f, y + 0.5f);
            GL11.glVertex2f(x + w - 0.5f, y + 0.5f);
            GL11.glVertex2f(x + w - 0.5f, y + h - 0.5f);
            GL11.glVertex2f(x + 0.5f, y + h - 0.5f);
            GL11.glEnd();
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
        } catch (RuntimeException ignored) {
            return false;
        } finally {
            GL11.glPopAttrib();
        }
    }

    /** Draws a native sprite using the sprite API's own rendering state. */
    public static boolean drawNativeSprite(String path, float cx, float cy, float w, float h, float alpha) {
        SpriteAPI sp = getSprite(path);
        if (sp == null && path != null && !PlayerProfileConfig.DEFAULT_PORTRAIT.equals(path)
                && PlayerProfileConfig.isAllowedPortrait(path)) {
            sp = getSprite(PlayerProfileConfig.DEFAULT_PORTRAIT);
        }
        return drawNativeSprite(sp, cx, cy, w, h, alpha);
    }

    /** Draws a Multiplayer sprite registered under graphics.multiplayer in settings.json. */
    public static boolean drawRegisteredSprite(String path, float cx, float cy, float w, float h, float alpha) {
        if (path == null || !path.startsWith("graphics/ui/") || !path.endsWith(".png")) return false;
        String key = path.substring("graphics/ui/".length(), path.length() - ".png".length());
        SpriteAPI sp = null;
        try {
            sp = Global.getSettings().getSprite("multiplayer", key);
        } catch (RuntimeException ignored) {}
        return drawNativeSprite(sp, cx, cy, w, h, alpha);
    }

    private static boolean drawNativeSprite(SpriteAPI sp, float cx, float cy, float w, float h, float alpha) {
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
        if (b != null) {
            try { b.setChecked(active); } catch (RuntimeException ignored) {}
            try { if (active) b.highlight(); else b.unhighlight(); } catch (RuntimeException ignored) {}
        }
        return b;
    }

    /**
     * Destructive action button (red fill &amp; text, CutStyle.ALL, Alignment.MID).
     * Per locked user decision, use ONLY for Concede, Kick Player, Stop Hosting, and Return to Main Menu.
     */
    public static ButtonAPI addDestructiveButton(TooltipMakerAPI t, String text, Object id,
                                                 float w, float h, float pad) {
        return t.addButton(text, id, DESTRUCTIVE_TEXT, DESTRUCTIVE_BG, Alignment.MID, CutStyle.ALL, w, h, pad);
    }

    /** Attaches a concise vanilla Starsector hover tooltip below {@code comp}. */
    public static void addHoverTooltip(TooltipMakerAPI parent, UIComponentAPI comp, final String text, final float width) {
        addHoverTooltip(parent, comp, text, width, TooltipMakerAPI.TooltipLocation.BELOW);
    }

    /** Attaches a concise vanilla Starsector hover tooltip at {@code location} relative to {@code comp}. */
    public static void addHoverTooltip(TooltipMakerAPI parent, UIComponentAPI comp, final String text, final float width,
                                       TooltipMakerAPI.TooltipLocation location) {
        if (parent == null || comp == null || text == null || text.isEmpty()) return;
        TooltipMakerAPI.TooltipLocation loc = location == null ? TooltipMakerAPI.TooltipLocation.BELOW : location;
        try {
            parent.addTooltipTo(new TooltipMakerAPI.TooltipCreator() {
                public boolean isTooltipExpandable(Object tooltipParam) { return false; }
                public float getTooltipWidth(Object tooltipParam) { return width; }
                public void createTooltip(TooltipMakerAPI tooltip, boolean expanded, Object tooltipParam) {
                    tooltip.addPara(text, Misc.getHighlightColor(), 0f);
                }
            }, comp, loc);
        } catch (RuntimeException ignored) {}
    }
}
