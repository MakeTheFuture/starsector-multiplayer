package com.makethefuture.multiplayer;

import java.awt.Color;

import org.lwjgl.opengl.GL11;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.graphics.SpriteAPI;
import com.fs.starfarer.api.ui.CutStyle;

/**
 * Shared vanilla Starsector OpenGL button renderer for lightweight HUD overlay controls
 * that cannot host native TooltipMakerAPI buttons across frequent rebuilds
 * (per VANILLA_BUTTON_SPEC.md sections 1.1 and 3.2).
 *
 * Geometry, animation, and color math are pure functions that run without OpenGL.
 */
public final class VanillaButtonRenderer {
    public static final float FADE_IN_SEC  = 0.05f;
    public static final float FADE_OUT_SEC = 0.25f;
    public static final float DEFAULT_HIGHLIGHT_BRIGHTNESS = 0.85f;
    public static final Color DISABLED_GRAY = new Color(125, 125, 125);

    public static final String SOUND_HOVER    = "ui_button_mouseover";
    public static final String SOUND_PRESS    = "ui_button_pressed";
    public static final String SOUND_DISABLED = "ui_button_disabled_pressed";

    private VanillaButtonRenderer() {}

    /** Per-button interaction and fade state (pure, GL-free). */
    public static final class ButtonState {
        public boolean hovered;
        public boolean armed;
        public boolean enabled = true;
        public float hoverFade;
        public float pressFade;
        public float highlightFade;
        public float highlightBrightness = DEFAULT_HIGHLIGHT_BRIGHTNESS;
        public long lastUpdateNanos;

        public void reset() {
            hovered = false;
            armed = false;
            hoverFade = 0f;
            pressFade = 0f;
            highlightFade = 0f;
            lastUpdateNanos = 0L;
        }
    }

    /** Pure: vanilla cut size for a given CutStyle and logical button height. */
    public static float cutSize(CutStyle style, float h) {
        if (style == null || h <= 0f) return 0f;
        switch (style) {
            case ALL:
            case NONE:
                return Math.round(h * 0.25f);
            case TL_BR:
            case BL_TR:
            case TOP:
            case BOTTOM:
            case C2_MENU:
                return Math.round(h * 0.33333f);
            default:
                return Math.round(h * 0.25f);
        }
    }

    /**
     * Pure: counter-clockwise polygon vertices [x0, y0, x1, y1, ...] in OpenGL bottom-left
     * coordinates matching vanilla o0o0 cut-corner geometry.
     */
    public static float[] polygonVertices(CutStyle style, float x, float y, float w, float h) {
        if (style == null || w <= 0f || h <= 0f) return new float[0];
        if (style == CutStyle.NONE) {
            return new float[] { x, y, x + w, y, x + w, y + h, x, y + h };
        }
        float c = Math.min(cutSize(style, h), Math.min(w * 0.45f, h * 0.45f));
        float x1 = x + w;
        float y1 = y + h;
        switch (style) {
            case ALL: {
                float lowY = Math.max(y, y + c - 1f);
                return new float[] {
                    x + c, y,
                    x1 - c, y,
                    x1, lowY,
                    x1, y1 - c,
                    x1 - c, y1,
                    x + c, y1,
                    x, y1 - c,
                    x, lowY
                };
            }
            case TL_BR:
                return new float[] {
                    x, y,
                    x1 - c, y,
                    x1, y + c,
                    x1, y1,
                    x + c, y1,
                    x, y1 - c
                };
            case BL_TR:
                return new float[] {
                    x + c, y,
                    x1, y,
                    x1, y1 - c,
                    x1 - c, y1,
                    x, y1,
                    x, y + c
                };
            case TOP:
                return new float[] {
                    x, y,
                    x1, y,
                    x1, y1 - c,
                    x1 - c, y1,
                    x + c, y1,
                    x, y1 - c
                };
            case BOTTOM:
                return new float[] {
                    x + c, y,
                    x1 - c, y,
                    x1, y + c,
                    x1, y1,
                    x, y1,
                    x, y + c
                };
            case C2_MENU: {
                float bl = c * 0.75f;
                float tr = c * 1.5f;
                return new float[] {
                    x + bl, y,
                    x1, y,
                    x1, y1 - tr,
                    x1 - tr, y1,
                    x, y1,
                    x, y + bl
                };
            }
            default:
                return new float[] { x, y, x1, y, x1, y1, x, y1 };
        }
    }

    /** Pure: rectangular hit test (vanilla OooO uses rectangular bounds including cut corners). */
    public static boolean hitTest(float mx, float my, float x, float y, float w, float h) {
        return w > 0f && h > 0f && mx >= x && mx <= x + w && my >= y && my <= y + h;
    }

    /** Pure: advances linear fade value (0.05s in, 0.25s out). */
    public static float stepFade(float current, boolean active, float dtSec) {
        if (dtSec <= 0f) return clamp01(current);
        float next = active ? current + dtSec / FADE_IN_SEC : current - dtSec / FADE_OUT_SEC;
        return clamp01(next);
    }

    /** Pure: advances hover, press, and highlight fades in ButtonState. */
    public static void advanceState(ButtonState state, boolean highlighted, float dtSec) {
        if (state == null) return;
        float dt = Math.max(0f, Math.min(0.25f, dtSec));
        state.hoverFade = stepFade(state.hoverFade, state.enabled && state.hovered, dt);
        state.pressFade = stepFade(state.pressFade, state.enabled && state.armed && state.hovered, dt);
        state.highlightFade = stepFade(state.highlightFade, highlighted, dt);
    }

    /** Pure: vanilla glow mix formula (0.67 * glow + 0.33 * press in normal mode; glow in quick mode). */
    public static float glowMix(ButtonState state, boolean quickMode) {
        if (state == null) return 0f;
        float hl = state.highlightFade * state.highlightBrightness;
        float glow = Math.max(state.hoverFade, hl);
        return clamp01(quickMode ? glow : (0.67f * glow + 0.33f * state.pressFade));
    }

    /** Pure: linear RGBA color interpolation. */
    public static Color lerpColor(Color a, Color b, float t) {
        float k = clamp01(t);
        int r = Math.round(a.getRed() + (b.getRed() - a.getRed()) * k);
        int g = Math.round(a.getGreen() + (b.getGreen() - a.getGreen()) * k);
        int bl = Math.round(a.getBlue() + (b.getBlue() - a.getBlue()) * k);
        int al = Math.round(a.getAlpha() + (b.getAlpha() - a.getAlpha()) * k);
        return new Color(clampByte(r), clampByte(g), clampByte(bl), clampByte(al));
    }

    /** Pure: glow alpha multiplier per VANILLA_BUTTON_SPEC.md section 1.1. */
    public static float glowAlphaMult(float panelAlpha, float g, int fillAlpha) {
        float factor = Math.min(1f, (fillAlpha + 50f) / 255f);
        return clamp01(panelAlpha) * clamp01(g) * 0.5f * factor;
    }

    /**
     * Updates hover state from cursor coordinates and plays vanilla mouseover sound once on enter.
     */
    public static void updateHover(ButtonState state, float mx, float my, float x, float y, float w, float h) {
        if (state == null) return;
        boolean inside = hitTest(mx, my, x, y, w, h);
        boolean wasHovered = state.hovered;
        state.hovered = inside;
        if (inside && !wasHovered && state.enabled) {
            playUiSound(SOUND_HOVER);
        }
    }

    /**
     * Handles mouse-down in quick or normal mode. Returns true if the button activated immediately
     * (quickMode == true and enabled).
     */
    public static boolean handleMouseDown(ButtonState state, float mx, float my,
                                          float x, float y, float w, float h, boolean quickMode) {
        if (state == null || !hitTest(mx, my, x, y, w, h)) return false;
        state.hovered = true;
        if (!state.enabled) {
            playUiSound(SOUND_DISABLED);
            return false;
        }
        if (quickMode) {
            playUiSound(SOUND_PRESS);
            return true;
        }
        state.armed = true;
        return false;
    }

    /**
     * Handles mouse-up in normal mode. Returns true if the button was armed and released inside.
     */
    public static boolean handleMouseUp(ButtonState state, float mx, float my,
                                        float x, float y, float w, float h) {
        if (state == null || !state.armed) return false;
        state.armed = false;
        boolean inside = hitTest(mx, my, x, y, w, h);
        if (inside && state.enabled) {
            playUiSound(SOUND_PRESS);
            return true;
        }
        return false;
    }

    /**
     * Renders a vanilla cut-corner scanline button with an optional centered native icon sprite.
     * Saves and restores all modified OpenGL state including GL_COLOR_BUFFER_BIT / color mask.
     */
    public static void renderIconButton(float x, float y, float w, float h,
                                        CutStyle style, Color fillColor, Color iconColor,
                                        String iconPath, float iconSize,
                                        float alphaMult, ButtonState state, boolean quickMode) {
        if (w <= 0f || h <= 0f) return;
        float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
        Color baseFill = fillColor != null ? fillColor : MpUiPrimitives.safeButtonBgDarkColor();
        Color baseText = iconColor != null ? iconColor : MpUiPrimitives.safeButtonTextColor();

        if (state != null) {
            long now = System.nanoTime();
            float dt = state.lastUpdateNanos > 0L ? (now - state.lastUpdateNanos) / 1_000_000_000f : 0.016f;
            state.lastUpdateNanos = now;
            advanceState(state, false, dt);
        }

        boolean enabled = state == null || state.enabled;
        float g = glowMix(state, quickMode);
        Color effectiveFill = enabled ? baseFill
                : new Color(
                    (baseFill.getRed() + DISABLED_GRAY.getRed()) / 2,
                    (baseFill.getGreen() + DISABLED_GRAY.getGreen()) / 2,
                    (baseFill.getBlue() + DISABLED_GRAY.getBlue()) / 2,
                    baseFill.getAlpha());
        Color effectiveIcon = enabled ? lerpColor(baseText, Color.WHITE, g)
                : lerpColor(baseText, DISABLED_GRAY, 0.5f);
        float iconAlpha = enabled ? a : a * 0.75f;

        float[] verts = polygonVertices(style != null ? style : CutStyle.ALL, x, y, w, h);
        if (verts.length >= 6) {
            drawCutPolygonPass(verts, x, y, w, h, effectiveFill, a, false);
            if (g > 0.005f && enabled) {
                Color glowCol = lerpColor(baseText, Color.WHITE, 0.5f * g);
                float ga = glowAlphaMult(a, g, effectiveFill.getAlpha());
                drawCutPolygonPass(verts, x, y, w, h, glowCol, ga, true);
            }
        }

        if (iconPath != null && !iconPath.isEmpty() && iconSize > 0f) {
            MpUiPrimitives.drawSprite(iconPath, x + w * 0.5f, y + h * 0.5f,
                    iconSize, iconSize, iconAlpha, effectiveIcon);
        }
    }

    private static void drawCutPolygonPass(float[] verts, float x, float y, float w, float h,
                                           Color col, float alpha, boolean additive) {
        if (col == null || alpha <= 0.001f) return;
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glEnable(GL11.GL_BLEND);

            // Subtle scanline texture pass inside the button bounds (uses vanilla ui/scanline11).
            SpriteAPI scan = getScanlineSprite();
            if (scan != null && !additive) {
                GL11.glColorMask(false, false, false, true);
                GL11.glDisable(GL11.GL_TEXTURE_2D);
                GL11.glBlendFunc(GL11.GL_ONE, GL11.GL_ZERO);
                GL11.glColor4f(0f, 0f, 0f, 0f);
                GL11.glBegin(GL11.GL_QUADS);
                GL11.glVertex2f(x - 1f, y - 1f);
                GL11.glVertex2f(x + w + 1f, y - 1f);
                GL11.glVertex2f(x + w + 1f, y + h + 1f);
                GL11.glVertex2f(x - 1f, y + h + 1f);
                GL11.glEnd();

                GL11.glColor4f(1f, 1f, 1f, 1f);
                drawPolygon(verts);

                GL11.glColorMask(true, true, true, false);
                GL11.glEnable(GL11.GL_TEXTURE_2D);
                GL11.glBlendFunc(GL11.GL_DST_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                float oldW = scan.getWidth(), oldH = scan.getHeight(), oldAlpha = scan.getAlphaMult();
                Color oldCol = scan.getColor();
                try {
                    scan.setColor(col);
                    scan.setAlphaMult(0.32f * alpha);
                    scan.setSize(w, h);
                    scan.render(x, y);
                } finally {
                    scan.setSize(oldW, oldH);
                    scan.setAlphaMult(oldAlpha);
                    if (oldCol != null) scan.setColor(oldCol);
                }
                GL11.glColorMask(true, true, true, true);
            }

            // Colored polygon pass (normal or additive glow).
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, additive ? GL11.GL_ONE : GL11.GL_ONE_MINUS_SRC_ALPHA);
            float fa = (col.getAlpha() / 255f) * alpha;
            GL11.glColor4f(col.getRed() / 255f, col.getGreen() / 255f, col.getBlue() / 255f, fa);
            drawPolygon(verts);
        } catch (RuntimeException ignored) {
        } finally {
            GL11.glColorMask(true, true, true, true);
            GL11.glPopAttrib();
        }
    }

    private static void drawPolygon(float[] verts) {
        GL11.glBegin(GL11.GL_POLYGON);
        for (int i = 0; i + 1 < verts.length; i += 2) {
            GL11.glVertex2f(verts[i], verts[i + 1]);
        }
        GL11.glEnd();
    }

    private static SpriteAPI getScanlineSprite() {
        try {
            SpriteAPI sp = Global.getSettings().getSprite("ui", "scanline11");
            if (sp != null) return sp;
        } catch (RuntimeException ignored) {}
        return MpUiPrimitives.getSprite(MpUiPrimitives.SCANLINE_BG);
    }

    private static void playUiSound(String id) {
        if (id == null || id.isEmpty()) return;
        try {
            if (Global.getSoundPlayer() != null) {
                Global.getSoundPlayer().playUISound(id, 1f, 1f);
            }
        } catch (RuntimeException ignored) {}
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static int clampByte(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
