package com.makethefuture.multiplayer;

import org.lwjgl.opengl.GL11;

import com.fs.starfarer.api.ui.PositionAPI;

/**
 * Draws an opaque dark Starsector navy panel with a subtle vertical gradient,
 * inner 1 px bevel highlight, and crisp cyan border behind the Multiplayer window and chat bar.
 */
final class MultiplayerPanelBackground {
    private MultiplayerPanelBackground() {}

    static void draw(PositionAPI pos, float alphaMult) {
        if (pos == null) return;
        float x = pos.getX();
        float y = pos.getY();
        float w = pos.getWidth();
        float h = pos.getHeight();
        if (w <= 0f || h <= 0f) return;
        float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);

        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);

            // Vertical dark Starsector navy gradient (slightly lighter at top for depth).
            GL11.glShadeModel(GL11.GL_SMOOTH);
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glColor4f(0.035f, 0.070f, 0.115f, a);
            GL11.glVertex2f(x, y);
            GL11.glVertex2f(x + w, y);
            GL11.glColor4f(0.055f, 0.115f, 0.180f, a);
            GL11.glVertex2f(x + w, y + h);
            GL11.glVertex2f(x, y + h);
            GL11.glEnd();

            // Subtle inner top/left bevel highlight & bottom/right shadow.
            GL11.glLineWidth(1f);
            GL11.glBegin(GL11.GL_LINES);
            GL11.glColor4f(0.45f, 0.85f, 0.98f, 0.32f * a);
            GL11.glVertex2f(x + 1.5f, y + h - 1.5f);
            GL11.glVertex2f(x + w - 1.5f, y + h - 1.5f);
            GL11.glVertex2f(x + 1.5f, y + 1.5f);
            GL11.glVertex2f(x + 1.5f, y + h - 1.5f);
            GL11.glColor4f(0.01f, 0.02f, 0.04f, 0.65f * a);
            GL11.glVertex2f(x + 1.5f, y + 1.5f);
            GL11.glVertex2f(x + w - 1.5f, y + 1.5f);
            GL11.glVertex2f(x + w - 1.5f, y + 1.5f);
            GL11.glVertex2f(x + w - 1.5f, y + h - 1.5f);
            GL11.glEnd();

            // Crisp Starsector cyan outer border.
            GL11.glColor4f(0.28f, 0.72f, 0.86f, 0.92f * a);
            GL11.glBegin(GL11.GL_LINE_LOOP);
            GL11.glVertex2f(x + 0.5f, y + 0.5f);
            GL11.glVertex2f(x + w - 0.5f, y + 0.5f);
            GL11.glVertex2f(x + w - 0.5f, y + h - 0.5f);
            GL11.glVertex2f(x + 0.5f, y + h - 0.5f);
            GL11.glEnd();
        } finally {
            GL11.glPopAttrib();
        }
    }
}
