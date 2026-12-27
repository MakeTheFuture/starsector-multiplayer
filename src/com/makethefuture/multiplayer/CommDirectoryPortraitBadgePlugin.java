package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.lwjgl.opengl.GL11;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CustomUIPanelPlugin;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.VoterEntry;

/**
 * Compact portrait-corner vote badge overlay for Comm Directory contact cards (both Host
 * native Comm Directory and Rider mirrored Comm Directory).
 *
 * Draws one crisp colored '*' mark per voting player in that player's multiplayer color
 * over a subtle dark backing pill in the top-right corner of the 64x64 contact portrait.
 * Never consumes input events so clicking the underlying contact card behaves normally.
 */
public final class CommDirectoryPortraitBadgePlugin implements CustomUIPanelPlugin {

    private static final float MARK_STEP = 11f;
    private static final float MARK_RADIUS = 3.8f;
    private static final float PILL_PAD_X = 3.5f;
    private static final float PILL_PAD_Y = 2.5f;
    private static final int MAX_MARKS_PER_ROW = 5;

    private volatile PositionAPI position;
    private volatile List<VoterEntry> voters = Collections.emptyList();

    public CommDirectoryPortraitBadgePlugin() {}

    public CommDirectoryPortraitBadgePlugin(List<VoterEntry> initialVoters) {
        setVoters(initialVoters);
    }

    public void setVoters(List<VoterEntry> newVoters) {
        if (newVoters == null || newVoters.isEmpty()) {
            this.voters = Collections.emptyList();
        } else {
            this.voters = Collections.unmodifiableList(new ArrayList<VoterEntry>(newVoters));
        }
    }

    public List<VoterEntry> getVoters() {
        return voters;
    }

    public boolean hasVoters() {
        return !voters.isEmpty();
    }

    @Override
    public void positionChanged(PositionAPI position) {
        this.position = position;
    }

    @Override
    public void renderBelow(float alphaMult) {}

    @Override
    public void render(float alphaMult) {
        PositionAPI pos = this.position;
        List<VoterEntry> list = this.voters;
        if (pos == null || list == null || list.isEmpty() || alphaMult <= 0.01f) return;

        int count = Math.min(list.size(), MAX_MARKS_PER_ROW * 2);
        int cols = Math.min(count, MAX_MARKS_PER_ROW);
        int rows = (count + MAX_MARKS_PER_ROW - 1) / MAX_MARKS_PER_ROW;

        float pillW = cols * MARK_STEP + PILL_PAD_X * 2f - 1f;
        float pillH = rows * MARK_STEP + PILL_PAD_Y * 2f - 1f;
        float rightX = pos.getX() + pos.getWidth() - 2f;
        float topY = pos.getY() + pos.getHeight() - 2f;
        float leftX = rightX - pillW;
        float bottomY = topY - pillH;

        boolean wasTexture = GL11.glIsEnabled(GL11.GL_TEXTURE_2D);
        boolean wasBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_TEXTURE_2D);
        GL11.glEnable(GL11.GL_BLEND);
        GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);

        // Subtle dark backing pill for crisp readability on any portrait background
        GL11.glColor4f(0.03f, 0.05f, 0.09f, 0.84f * alphaMult);
        GL11.glBegin(GL11.GL_QUADS);
        GL11.glVertex2f(leftX, bottomY);
        GL11.glVertex2f(rightX, bottomY);
        GL11.glVertex2f(rightX, topY);
        GL11.glVertex2f(leftX, topY);
        GL11.glEnd();

        // Thin muted border around the pill
        GL11.glLineWidth(1f);
        GL11.glColor4f(0.35f, 0.48f, 0.62f, 0.65f * alphaMult);
        GL11.glBegin(GL11.GL_LINE_LOOP);
        GL11.glVertex2f(leftX, bottomY);
        GL11.glVertex2f(rightX, bottomY);
        GL11.glVertex2f(rightX, topY);
        GL11.glVertex2f(leftX, topY);
        GL11.glEnd();

        // Draw one colored '*' star mark per voting player
        for (int i = 0; i < count; i++) {
            VoterEntry voter = list.get(i);
            Color c = resolveVoterColor(voter);
            int row = i / MAX_MARKS_PER_ROW;
            int col = i % MAX_MARKS_PER_ROW;
            float cx = leftX + PILL_PAD_X + col * MARK_STEP + MARK_STEP * 0.5f - 0.5f;
            float cy = topY - PILL_PAD_Y - row * MARK_STEP - MARK_STEP * 0.5f + 0.5f;

            float r = c.getRed() / 255f;
            float g = c.getGreen() / 255f;
            float b = c.getBlue() / 255f;

            GL11.glColor4f(r, g, b, alphaMult);
            GL11.glLineWidth(1.6f);
            float d = MARK_RADIUS * 0.72f;
            GL11.glBegin(GL11.GL_LINES);
            // Vertical arm
            GL11.glVertex2f(cx, cy - MARK_RADIUS);
            GL11.glVertex2f(cx, cy + MARK_RADIUS);
            // Horizontal arm
            GL11.glVertex2f(cx - MARK_RADIUS, cy);
            GL11.glVertex2f(cx + MARK_RADIUS, cy);
            // Diagonal arms
            GL11.glVertex2f(cx - d, cy - d);
            GL11.glVertex2f(cx + d, cy + d);
            GL11.glVertex2f(cx - d, cy + d);
            GL11.glVertex2f(cx + d, cy - d);
            GL11.glEnd();

            // Bright center dot so the '*' pops cleanly at 100% and 150% UI scale
            GL11.glBegin(GL11.GL_QUADS);
            GL11.glVertex2f(cx - 1.1f, cy - 1.1f);
            GL11.glVertex2f(cx + 1.1f, cy - 1.1f);
            GL11.glVertex2f(cx + 1.1f, cy + 1.1f);
            GL11.glVertex2f(cx - 1.1f, cy + 1.1f);
            GL11.glEnd();
        }

        GL11.glLineWidth(1f);
        if (wasTexture) GL11.glEnable(GL11.GL_TEXTURE_2D);
        if (!wasBlend) GL11.glDisable(GL11.GL_BLEND);
    }

    @Override
    public void advance(float amount) {}

    @Override
    public void processInput(List<InputEventAPI> events) {
        // Never consume input so clicks pass straight through to the contact card button.
    }

    @Override
    public void buttonPressed(Object buttonId) {}

    public static Color resolveVoterColor(VoterEntry voter) {
        if (voter != null && voter.peerId != null && !voter.peerId.isEmpty()) {
            Color c = PlayerColors.colorForPeer(voter.peerId);
            if (c != null) return c;
        }
        return Global.getSettings() != null ? Misc.getHighlightColor() : new Color(255, 210, 100);
    }

    /**
     * Appends a "Suggested by: Name1, Name2" paragraph to a TooltipMakerAPI with each voter's
     * name highlighted in their multiplayer color.
     */
    public static void appendColoredVoterLine(TooltipMakerAPI tooltip, List<VoterEntry> voters, float pad) {
        if (tooltip == null || voters == null || voters.isEmpty()) return;
        String[] names = new String[voters.size()];
        Color[] colors = new Color[voters.size()];
        StringBuilder sb = new StringBuilder("Suggested by: ");
        for (int i = 0; i < voters.size(); i++) {
            VoterEntry v = voters.get(i);
            String nm = (v != null && !v.displayName.isEmpty()) ? v.displayName : "Player";
            if (i > 0) sb.append(", ");
            sb.append(nm);
            names[i] = nm;
            colors[i] = resolveVoterColor(v);
        }
        LabelAPI lbl = tooltip.addPara(sb.toString(), pad);
        if (lbl != null) {
            lbl.setHighlight(names);
            lbl.setHighlightColors(colors);
        }
    }

    /**
     * Creates a 64x64 overlay CustomPanelAPI holding a CommDirectoryPortraitBadgePlugin and
     * optionally attaches a hover tooltip showing voter names in their player colors.
     */
    public static CustomPanelAPI createHostPortraitOverlay(CommDirectoryPortraitBadgePlugin plugin) {
        if (Global.getSettings() == null || plugin == null) return null;
        CustomPanelAPI overlay = Global.getSettings().createCustom(64f, 64f, plugin);
        TooltipMakerAPI holder = overlay.createUIElement(64f, 64f, false);
        holder.addTooltipTo(new TooltipMakerAPI.TooltipCreator() {
            @Override
            public boolean isTooltipExpandable(Object tooltipParam) {
                return false;
            }

            @Override
            public float getTooltipWidth(Object tooltipParam) {
                return 220f;
            }

            @Override
            public void createTooltip(TooltipMakerAPI tooltip, boolean expanded, Object tooltipParam) {
                List<VoterEntry> cur = plugin.getVoters();
                if (cur.isEmpty()) return;
                appendColoredVoterLine(tooltip, cur, 0f);
            }
        }, overlay, TooltipMakerAPI.TooltipLocation.RIGHT);
        overlay.addUIElement(holder).inTL(0f, 0f);
        return overlay;
    }
}
