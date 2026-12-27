package com.makethefuture.multiplayer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.lwjgl.opengl.GL11;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.listeners.CampaignUIRenderingListener;
import com.fs.starfarer.api.combat.ViewportAPI;

/**
 * Draws a light dashed follow line for EVERY active follow link (fol/folTo) between players in the current
 * star system or hyperspace, so everyone in the same location sees the whole convoy.
 *
 * Registered as a transient CampaignUIRenderingListener through Global.getSector().getListenerManager();
 * vanilla calls renderInUICoordsBelowUI from CampaignEngine.renderInScreenCoordsUnderUI with the campaign
 * viewport, so the lines are drawn over the campaign map but under the campaign UI.
 */
public final class FollowLinesRenderer implements CampaignUIRenderingListener {
    private static final FollowLinesRenderer INSTANCE = new FollowLinesRenderer();
    private PartnerFleetRegistry registry;

    private FollowLinesRenderer() {}

    public static FollowLinesRenderer get() { return INSTANCE; }

    /** Registers (or re-registers) the transient listener for the current sector. */
    public void ensureRegistered(PartnerFleetRegistry registry) {
        this.registry = registry;
        try {
            if (Global.getSector() == null || Global.getSector().getListenerManager() == null) return;
            if (!Global.getSector().getListenerManager().hasListener(this)) {
                Global.getSector().getListenerManager().removeListenerOfClass(FollowLinesRenderer.class);
                Global.getSector().getListenerManager().addListener(this, true);
            }
        } catch (RuntimeException ignored) {}
    }

    /** 1.1.0 lifecycle (HIGH #9): Clears sector listener and registry reference on game load. */
    public void reset() {
        unregister();
        this.registry = null;
    }

    public void unregister() {
        try {
            if (Global.getSector() != null && Global.getSector().getListenerManager() != null) {
                Global.getSector().getListenerManager().removeListener(this);
            }
        } catch (RuntimeException ignored) {}
    }

    @Override public void renderInUICoordsBelowUI(ViewportAPI viewport) {
        try {
            if (viewport == null || registry == null) return;
            MultiplayerSession session = MultiplayerSession.get();
            if (!session.isLinked()) return;
            if (Global.getSettings().getCurrentState() != GameState.CAMPAIGN) return;
            CampaignFleetAPI me = Global.getSector().getPlayerFleet();
            if (me == null || me.getContainingLocation() == null) return;
            CampaignUIAPI ui = Global.getSector().getCampaignUI();
            if (ui != null && (ui.isShowingDialog() || ui.isShowingMenu() || ui.getCurrentCoreTab() != null)) return;

            Map<String, MultiplayerMessage> states = new LinkedHashMap<String, MultiplayerMessage>();
            Map<String, CampaignFleetAPI> fleets = new LinkedHashMap<String, CampaignFleetAPI>();
            String localId = session.localPeerId();
            for (PartnerFleetController c : registry.all()) {
                if (c == null || c.getPeerId() == null) continue;
                states.put(c.getPeerId(), c.getLastState());
                fleets.put(c.getPeerId(), c.getFleet());
            }
            fleets.put(localId, me);
            String localTo = FollowPartnerController.get().getFollowingPeerId(session);
            Map<String, String> graph = FollowTopology.buildGraph(localId, localTo, states);
            List<FollowTopology.Link> links = FollowTopology.links(graph);
            if (links.isEmpty()) return;

            float scale = 1f;
            try { scale = Global.getSettings().getScreenScaleMult(); } catch (RuntimeException ignored) {}
            if (!(scale > 0f)) scale = 1f;

            GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
            try {
                GL11.glDisable(GL11.GL_TEXTURE_2D);
                GL11.glEnable(GL11.GL_BLEND);
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GL11.glLineWidth(1.5f);
                GL11.glColor4f(0.80f, 0.85f, 0.90f, 0.45f * Math.max(0.2f, viewport.getAlphaMult()));
                GL11.glBegin(GL11.GL_LINES);
                for (FollowTopology.Link l : links) {
                    CampaignFleetAPI a = fleets.get(l.follower);
                    CampaignFleetAPI b = fleets.get(l.leader);
                    if (a == null || b == null || !a.isAlive() || !b.isAlive()) continue;
                    if (a.getContainingLocation() != me.getContainingLocation()) continue;
                    if (b.getContainingLocation() != me.getContainingLocation()) continue;
                    if (a.getLocation() == null || b.getLocation() == null) continue;
                    float x1 = viewport.convertWorldXtoScreenX(a.getLocation().x) / scale;
                    float y1 = viewport.convertWorldYtoScreenY(a.getLocation().y) / scale;
                    float x2 = viewport.convertWorldXtoScreenX(b.getLocation().x) / scale;
                    float y2 = viewport.convertWorldYtoScreenY(b.getLocation().y) / scale;
                    float dx = x2 - x1, dy = y2 - y1;
                    float len = (float) Math.sqrt(dx * dx + dy * dy);
                    if (len < 12f) continue;
                    float ux = dx / len, uy = dy / len;
                    float dash = 10f, step = 17f;
                    for (float d = 14f; d < len - 10f; d += step) {
                        float e = Math.min(d + dash, len - 10f);
                        GL11.glVertex2f(x1 + ux * d, y1 + uy * d);
                        GL11.glVertex2f(x1 + ux * e, y1 + uy * e);
                    }
                }
                GL11.glEnd();
            } finally {
                GL11.glPopAttrib();
            }
        } catch (RuntimeException ignored) {}
    }

    @Override public void renderInUICoordsAboveUIBelowTooltips(ViewportAPI viewport) {}
    @Override public void renderInUICoordsAboveUIAndTooltips(ViewportAPI viewport) {}
}
