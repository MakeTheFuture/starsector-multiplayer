package com.makethefuture.multiplayer;

import java.awt.Color;

import org.lwjgl.opengl.GL11;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;

/**
 * 0.7.2: Top-of-screen campaign toast matching Starsector's native speed-up banner style.
 * Used for:
 *  - Holding Shift: "Time speed-up is disabled in Multiplayer"
 *  - Pressing Space: "Pausing is disabled in Multiplayer" (3.5 seconds)
 */
public final class MultiplayerToastOverlay {
    public static final String MSG_SPEEDUP_DISABLED = "Time speed-up is disabled in Multiplayer";
    public static final String MSG_PAUSE_DISABLED = "Pausing is disabled in Multiplayer";
    public static final long PAUSE_TOAST_MS = 3500L;
    public static final long SPEEDUP_HOLD_GRACE_MS = 250L;

    private static final MultiplayerToastOverlay INSTANCE = new MultiplayerToastOverlay();
    public static MultiplayerToastOverlay get() { return INSTANCE; }

    private String currentText = null;
    private long expiresAtMs = 0L;
    private UIPanelAPI attachedTo = null;
    private CustomPanelAPI panel = null;
    private String shownText = null;

    private MultiplayerToastOverlay() {}

    /** Pure: returns the active toast text at nowMs, or null if expired. */
    public static String activeMessage(String text, long expiresAtMs, long nowMs) {
        if (text == null || text.isEmpty() || nowMs >= expiresAtMs) return null;
        return text;
    }

    public void showSpeedUpDisabled(long nowMs) {
        currentText = MSG_SPEEDUP_DISABLED;
        expiresAtMs = Math.max(expiresAtMs, nowMs + SPEEDUP_HOLD_GRACE_MS);
    }

    public void showPauseDisabled(long nowMs) {
        currentText = MSG_PAUSE_DISABLED;
        expiresAtMs = nowMs + PAUSE_TOAST_MS;
    }

    /** 0.9.0: Shows or updates an in-place top-of-screen banner (used by Shared Speed-Up & Shared Pause). */
    public void showBanner(String text, long durationMs, long nowMs) {
        if (text == null || text.isEmpty()) return;
        currentText = text;
        expiresAtMs = nowMs + Math.max(250L, durationMs);
    }

    /** Pure: reconnecting countdown banner text, e.g. "Host disconnected — reconnecting... 24s". */
    public static String countdownText(long elapsedMs, long windowMs) {
        long left = windowMs - Math.max(0L, elapsedMs);
        long secs = Math.max(0L, (left + 999L) / 1000L);
        return "Host disconnected — reconnecting... " + secs + "s";
    }

    /** Countdown text while a guest waits for the Host to come back, otherwise null. */
    public static String hostDisconnectCountdownText() {
        try {
            RiderHostDisconnectController d = RiderHostDisconnectController.get();
            if (!d.isInGrace()) return null;
            return countdownText(d.getGraceElapsedMs(), RiderHostDisconnectController.GRACE_WINDOW_MS);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Pure: left edge of the banner, centred in the gap between the screen centre and the left edge
     * of the top-right Player List, so it never sits under vanilla's "Game paused" banner.
     */
    /** 1.1.0: bottom-center clearance above Starsector's ability bar / action buttons at 100%/125%/150% UI scaling. */
    public static final float BOTTOM_CENTER_Y = 146f;

    /** Pure: left edge for the bottom-center Multiplayer status banner (centered horizontally on screen). */
    public static float bannerBottomCenterLeft(float screenW, float bannerW) {
        return Math.max(8f, (screenW - bannerW) * 0.5f);
    }

    public static float bannerLeft(float screenW, float playerListLeft, float bannerW) {
        float centre = screenW * 0.5f;
        float gapRight = Math.max(centre, playerListLeft - 8f);
        float mid = (centre + gapRight) * 0.5f;
        float left = mid - bannerW * 0.5f;
        if (left + bannerW > playerListLeft - 8f) left = playerListLeft - 8f - bannerW;
        if (left < 8f) left = 8f;
        return left;
    }

    /** 0.9.0: Returns the currently active toast text for diagnostics/tests. */
    public String getCurrentText() {
        return activeMessage(currentText, expiresAtMs, System.currentTimeMillis());
    }

    public void clear() {
        currentText = null;
        expiresAtMs = 0L;
        removePanel();
    }

    public void hide() {
        removePanel();
    }

    public void tick(SectorAPI sector, MultiplayerSession session, long nowMs) {
        try {
            boolean inCampaign = Global.getCurrentState() == GameState.CAMPAIGN;
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            boolean blocked = ui != null && (ui.isShowingDialog() || ui.getCurrentInteractionDialog() != null
                    || ui.isShowingMenu() || ui.getCurrentCoreTab() != null);
            // 1.1.0: the 30-second Host disconnect countdown has top priority in this banner slot and
            // must stay visible while the guest is not linked during reconnect recovery.
            String countdown = hostDisconnectCountdownText();
            String want = countdown != null ? (inCampaign ? countdown : null)
                    : (inCampaign && !blocked && session != null && session.isLinked())
                    ? activeMessage(currentText, expiresAtMs, nowMs) : null;
            if (want == null) {
                removePanel();
                return;
            }
            UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) return;
            if (panel != null && attachedTo != screen) removePanel();
            if (panel == null || !want.equals(shownText)) {
                showPanel(screen, want);
            }
        } catch (RuntimeException ignored) {
            removePanel();
        }
    }

    private void showPanel(UIPanelAPI screen, String text) {
        removePanel();
        float sw = Global.getSettings().getScreenWidth();
        float w = Math.min(sw - 32f, Math.max(260f, text.length() * 7.5f + 36f));
        float h = 28f;
        float left = bannerBottomCenterLeft(sw, w);
        float bottomY = BOTTOM_CENTER_Y;

        CustomPanelAPI p = Global.getSettings().createCustom(w, h, new ToastBgPlugin());
        TooltipMakerAPI tm = p.createUIElement(w - 16f, h - 6f, false);
        tm.setParaFont(Fonts.DEFAULT_SMALL);
        tm.addPara(text, new Color(255, 220, 120), 0f).setAlignment(Alignment.MID);
        p.addUIElement(tm).inTL(8f, 5f);
        p.getPosition().inBL(left, bottomY);
        screen.addComponent(p);
        attachedTo = screen;
        panel = p;
        shownText = text;
    }

    private void removePanel() {
        if (panel != null && attachedTo != null) {
            try { attachedTo.removeComponent(panel); } catch (RuntimeException ignored) {}
        }
        panel = null;
        shownText = null;
    }

    private static final class ToastBgPlugin extends BaseCustomUIPanelPlugin {
        private PositionAPI pos;
        @Override public void positionChanged(PositionAPI position) { this.pos = position; }

        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            float x = pos.getX(), y = pos.getY(), w = pos.getWidth(), h = pos.getHeight();
            float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
            GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
            try {
                GL11.glDisable(GL11.GL_TEXTURE_2D);
                GL11.glEnable(GL11.GL_BLEND);
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GL11.glColor4f(0.05f, 0.09f, 0.14f, 0.88f * a);
                GL11.glBegin(GL11.GL_QUADS);
                GL11.glVertex2f(x, y); GL11.glVertex2f(x + w, y);
                GL11.glVertex2f(x + w, y + h); GL11.glVertex2f(x, y + h);
                GL11.glEnd();
                GL11.glLineWidth(1f);
                GL11.glColor4f(0.95f, 0.78f, 0.35f, 0.78f * a);
                GL11.glBegin(GL11.GL_LINE_LOOP);
                GL11.glVertex2f(x + 0.5f, y + 0.5f); GL11.glVertex2f(x + w - 0.5f, y + 0.5f);
                GL11.glVertex2f(x + w - 0.5f, y + h - 0.5f); GL11.glVertex2f(x + 0.5f, y + h - 0.5f);
                GL11.glEnd();
            } finally {
                GL11.glPopAttrib();
            }
        }
    }
}
