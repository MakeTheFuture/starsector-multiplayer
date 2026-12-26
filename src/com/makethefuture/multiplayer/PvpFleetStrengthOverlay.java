package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;
import org.lwjgl.opengl.GL11;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.makethefuture.multiplayer.net.CombatProtocol.Participant;
import com.makethefuture.multiplayer.net.CombatProtocol.RosterShip;

/**
 * Draws the PvP fleet strength bars and the balance-of-forces slider during Real PvP
 * and Simulated PvP. Hidden in co-op, and hidden when the player turns the option off.
 */
public final class PvpFleetStrengthOverlay extends BaseEveryFrameCombatPlugin {
    private static final Logger log = Global.getLogger(PvpFleetStrengthOverlay.class);

    private CombatEngineAPI engine;
    private boolean active;
    private String battleId = "";
    private float peakDeployed = 0f;
    private Boolean lastShown = null;

    /** Opponent ships seen on the field, by identity, mapped to the roster key they matched. */
    private final Map<ShipAPI, String> seenRemote = new IdentityHashMap<ShipAPI, String>();
    private final Set<String> seenRosterKeys = new HashSet<String>();

    @Override
    public void init(CombatEngineAPI engine) {
        this.engine = engine;
        this.active = engine != null && engine.isInCampaign() && !engine.isSimulation() && !engine.isMission();
        this.battleId = "";
        this.peakDeployed = 0f;
        this.lastShown = null;
        this.seenRemote.clear();
        this.seenRosterKeys.clear();
    }

    @Override
    public void advance(float amount, List<com.fs.starfarer.api.input.InputEventAPI> events) {
        if (!active || engine == null) return;
        try {
            LiveCombatController c = LiveCombatController.get();
            String id = c == null ? "" : String.valueOf(c.getBattleId());
            if (!id.equals(battleId)) {
                battleId = id;
                peakDeployed = 0f;
                seenRemote.clear();
                seenRosterKeys.clear();
                lastShown = null;
            }
        } catch (RuntimeException ignored) {}
    }

    @Override
    public void renderInUICoords(ViewportAPI viewport) {
        if (!active || engine == null) return;
        try {
            LiveCombatController c = LiveCombatController.get();
            if (c == null) return;
            boolean enabled = PvpFleetStrength.ENABLED_FOR_RELEASE && MultiplayerConfig.get().isShowPvpFleetStrength();
            boolean over = false;
            try { over = engine.isCombatOver(); } catch (RuntimeException ignored) {}
            boolean show = PvpFleetStrength.shouldShow(enabled, c.isPvp(), c.isInLiveBattle(), over);
            if (lastShown == null || lastShown.booleanValue() != show) {
                lastShown = Boolean.valueOf(show);
                log.info("Multiplayer: pvp_strength_overlay | battleId=" + c.getBattleId()
                        + " kind=" + c.getKind()
                        + " shown=" + show
                        + " enabled=" + enabled);
            }
            if (!show) {
                removeLabelPanels();
                return;
            }
            try {
                if (engine.getCombatUI() != null && engine.getCombatUI().isShowingDeploymentDialog()) return;
            } catch (RuntimeException ignored) {}

            PvpFleetStrength.Snapshot snap = collect(c);
            peakDeployed = Math.max(peakDeployed, snap.peakDeployed);
            snap.peakDeployed = peakDeployed;
            PvpFleetStrength.Slider slider = PvpFleetStrength.slider(snap.localSideRemaining, snap.opponentSideRemaining);

            float sw = Global.getSettings().getScreenWidth();
            float sh = Global.getSettings().getScreenHeight();
            int n = Math.max(1, snap.bars.size());
            PvpFleetStrength.Layout lay = PvpFleetStrength.layout(sw, sh, n, slider.pipFromLeft);
            draw(lay, snap, slider, viewport == null ? 1f : viewport.getAlphaMult());
            updateLabelPanels(lay);
        } catch (RuntimeException ignored) {}
    }

    // 1.1.0: plain-English labels above the bars and the slider, plus a mouseover explanation line.
    private com.fs.starfarer.api.ui.CustomPanelAPI barsLabelPanel;
    private com.fs.starfarer.api.ui.CustomPanelAPI sliderLabelPanel;
    private com.fs.starfarer.api.ui.CustomPanelAPI tooltipPanel;
    private com.fs.starfarer.api.campaign.CustomUIPanelPlugin tooltipPlugin;
    private String tooltipText = null;

    private com.fs.starfarer.api.ui.CustomPanelAPI makeLabelPanel(float[] b, String text, boolean rightAlign) {
        com.fs.starfarer.api.ui.CustomPanelAPI panel = Global.getSettings().createCustom(b[2], b[3], null);
        com.fs.starfarer.api.ui.TooltipMakerAPI t = panel.createUIElement(b[2], b[3], false);
        com.fs.starfarer.api.ui.LabelAPI l = t.addPara(text, new Color(220, 226, 232), 0f);
        l.setAlignment(rightAlign ? com.fs.starfarer.api.ui.Alignment.RMID : com.fs.starfarer.api.ui.Alignment.LMID);
        panel.addUIElement(t).inBL(0f, 0f);
        panel.getPosition().inBL(b[0], b[1]);
        Global.getSettings().getScreenPanel().addComponent(panel);
        return panel;
    }

    /** 1.1.0: LWJGL mouse coordinates are in pixels; UI coordinates are pixels / screen scale. */
    public static float scaledMouse(float pixel, float scale) {
        if (!(scale > 0f) || Float.isInfinite(scale)) return pixel;
        return pixel / scale;
    }

    private void updateLabelPanels(PvpFleetStrength.Layout lay) {
        try {
            if (Global.getSettings().getScreenPanel() == null || lay.barsLabel == null) return;
            if (barsLabelPanel == null) barsLabelPanel = makeLabelPanel(lay.barsLabel, PvpFleetStrength.BARS_LABEL, true);
            if (sliderLabelPanel == null) sliderLabelPanel = makeLabelPanel(lay.sliderLabel, PvpFleetStrength.SLIDER_LABEL, true);
            int hover = -1;
            if (org.lwjgl.input.Mouse.isCreated()) {
                float scale = 1f;
                try {
                    float sc = Global.getSettings().getScreenScaleMult();
                    if (sc > 0f && !Float.isNaN(sc) && !Float.isInfinite(sc)) scale = sc;
                } catch (RuntimeException ignored) {}
                float mx = scaledMouse(org.lwjgl.input.Mouse.getX(), scale);
                float my = scaledMouse(org.lwjgl.input.Mouse.getY(), scale);
                hover = PvpFleetStrength.hoverTarget(lay, mx, my);
            }
            String want = hover >= 0 ? PvpFleetStrength.BARS_TOOLTIP : (hover == -2 ? PvpFleetStrength.SLIDER_TOOLTIP : null);
            if (want == null) {
                if (tooltipPanel != null) {
                    Global.getSettings().getScreenPanel().removeComponent(tooltipPanel);
                    tooltipPanel = null;
                    tooltipText = null;
                }
                return;
            }
            if (tooltipPanel != null && want.equals(tooltipText)) return;
            if (tooltipPanel != null) Global.getSettings().getScreenPanel().removeComponent(tooltipPanel);
            float tw = 300f;
            float th = 64f;
            float tx = Math.max(4f, lay.x + lay.w - tw);
            float ty = lay.barsLabel[1] + lay.barsLabel[3] + 6f;
            tooltipPanel = makeLabelPanel(new float[] { tx, ty, tw, th }, want, true);
            tooltipText = want;
        } catch (RuntimeException ignored) {}
    }

    private void removeLabelPanels() {
        try {
            com.fs.starfarer.api.ui.UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) return;
            if (barsLabelPanel != null) screen.removeComponent(barsLabelPanel);
            if (sliderLabelPanel != null) screen.removeComponent(sliderLabelPanel);
            if (tooltipPanel != null) screen.removeComponent(tooltipPanel);
        } catch (RuntimeException ignored) {}
        barsLabelPanel = null;
        sliderLabelPanel = null;
        tooltipPanel = null;
        tooltipText = null;
    }

    private PvpFleetStrength.Snapshot collect(LiveCombatController c) {
        MultiplayerSession session = MultiplayerSession.get();
        String localPeer = c.getLocalPeerId();
        if (localPeer == null || localPeer.isEmpty()) {
            localPeer = session != null ? session.getLocalPeerId() : "host";
        }
        int localTeam = c.getLocalSide() == 1 ? 1 : 0;

        List<String> ids = new ArrayList<String>();
        List<Integer> sides = new ArrayList<Integer>();
        List<String> known = new ArrayList<String>();
        ids.add(localPeer);
        sides.add(Integer.valueOf(localTeam));
        known.add(localPeer);
        for (Participant p : c.getParticipants()) {
            if (p == null || p.peerId == null || p.peerId.isEmpty()) continue;
            known.add(p.peerId);
            if (p.peerId.equals(localPeer) || ids.contains(p.peerId)) continue;
            ids.add(p.peerId);
            sides.add(Integer.valueOf(p.side == 1 ? 1 : 0));
        }
        String opponent = c.getPvpOpponentPeerId();
        if (opponent != null && !opponent.isEmpty() && !ids.contains(opponent)) {
            ids.add(opponent);
            sides.add(Integer.valueOf(localTeam == 0 ? 1 : 0));
            known.add(opponent);
        }

        List<PvpFleetStrength.Sample> samples = new ArrayList<PvpFleetStrength.Sample>();
        Set<String> deployedRemoteKeys = new HashSet<String>();

        if (engine != null) {
            for (ShipAPI s : engine.getShips()) {
                if (s == null) continue;
                PvpFleetStrength.Sample sample = fromShip(s, c, localPeer, localTeam, known, opponent);
                if (sample == null) continue;
                samples.add(sample);
                if (s.getOwner() == 1) rememberRemote(s, c, known);
            }
        }

        addLocalReserves(samples, localPeer, localTeam);
        addRemoteReserves(samples, c, localPeer, localTeam, known, opponent);

        return PvpFleetStrength.aggregate(samples, ids, sides, localTeam, peakDeployed);
    }

    private PvpFleetStrength.Sample fromShip(ShipAPI s, LiveCombatController c, String localPeer, int localTeam,
                                            List<String> known, String opponent) {
        PvpFleetStrength.Sample sample = new PvpFleetStrength.Sample();
        try {
            sample.fighterWing = s.isFighter();
            sample.shuttle = s.isShuttlePod();
            sample.stationModule = s.isStationModule() || s.getParentStation() != null;
            sample.alive = s.isAlive();
            sample.hulk = s.isHulk();
            sample.retreating = s.isRetreating();
            sample.reserve = false;
            FleetMemberAPI m = s.getFleetMember();
            if (m != null && m.isFighterWing()) sample.fighterWing = true;
            sample.dp = dpOf(m, s);
        } catch (RuntimeException e) {
            return null;
        }
        int owner = s.getOwner();
        if (owner != 0 && owner != 1) return null;
        String key = LiveCombatPlugin.lookupShipKey(s);
        String peer = LiveCombatPlugin.ownerPeerFromKey(key, known);
        if (peer == null || peer.isEmpty()) {
            if (owner == 0) peer = localPeer;
            else peer = opponent == null ? "" : opponent;
        }
        sample.peerId = peer;
        sample.side = teamOf(c, peer, owner, localPeer, localTeam);
        return sample;
    }

    private void rememberRemote(ShipAPI s, LiveCombatController c, List<String> known) {
        if (seenRemote.containsKey(s)) return;
        String key = LiveCombatPlugin.lookupShipKey(s);
        if (key == null) key = "";
        seenRemote.put(s, key);
        if (!key.isEmpty()) seenRosterKeys.add(key);
    }

    private void addLocalReserves(List<PvpFleetStrength.Sample> samples, String localPeer, int localTeam) {
        try {
            CombatFleetManagerAPI fm = engine.getFleetManager(0);
            if (fm == null) return;
            for (FleetMemberAPI m : fm.getReservesCopy()) {
                if (m == null) continue;
                PvpFleetStrength.Sample s = new PvpFleetStrength.Sample();
                s.peerId = localPeer;
                s.side = localTeam;
                s.reserve = true;
                s.fighterWing = m.isFighterWing();
                try { s.dp = Math.max(0f, m.getDeploymentPointsCost()); } catch (RuntimeException e) { s.dp = 0f; }
                samples.add(s);
            }
        } catch (RuntimeException ignored) {}
    }

    private void addRemoteReserves(List<PvpFleetStrength.Sample> samples, LiveCombatController c,
                                   String localPeer, int localTeam, List<String> known, String opponent) {
        Map<String, List<RosterShip>> byPeer = c.getRemoteRostersByPeer();
        if (byPeer == null) return;
        for (Map.Entry<String, List<RosterShip>> e : byPeer.entrySet()) {
            String peer = e.getKey();
            if (peer == null || peer.isEmpty() || peer.equals(localPeer)) continue;
            List<RosterShip> roster = e.getValue();
            if (roster == null) continue;
            int team = teamOf(c, peer, 1, localPeer, localTeam);
            for (RosterShip r : roster) {
                if (r == null || r.key == null || r.key.isEmpty()) continue;
                if (seenRosterKeys.contains(r.key)) continue;
                if (seenBySuffix(r.key)) continue;
                PvpFleetStrength.Sample s = new PvpFleetStrength.Sample();
                s.peerId = peer;
                s.side = team;
                s.reserve = true;
                s.dp = estimateRosterDp(r);
                samples.add(s);
            }
        }
    }

    /** Roster keys are "<peer>_<memberId>"; a seen combat key may match exactly or by the member suffix. */
    private boolean seenBySuffix(String rosterKey) {
        for (String seen : seenRosterKeys) {
            if (seen == null || seen.isEmpty()) continue;
            if (seen.equals(rosterKey)) return true;
            if (rosterKey.endsWith("_" + seen) || seen.endsWith("_" + rosterKey)) return true;
        }
        return false;
    }

    private static int teamOf(LiveCombatController c, String peer, int owner, String localPeer, int localTeam) {
        if (peer != null && !peer.isEmpty()) {
            try {
                for (Participant p : c.getParticipants()) {
                    if (p != null && peer.equals(p.peerId)) return p.side == 1 ? 1 : 0;
                }
            } catch (RuntimeException ignored) {}
            if (peer.equals(localPeer)) return localTeam;
        }
        if (owner == 0) return localTeam;
        return localTeam == 0 ? 1 : 0;
    }

    private static float dpOf(FleetMemberAPI m, ShipAPI s) {
        try {
            if (m != null) return Math.max(0f, m.getDeploymentPointsCost());
        } catch (RuntimeException ignored) {}
        try {
            if (s != null && s.getHullSpec() != null) return Math.max(0f, s.getHullSpec().getFleetPoints());
        } catch (RuntimeException ignored) {}
        return 0f;
    }


    /**
     * Vanilla deployment points for an undeployed ship, from the hull's supplies-to-recover base.
     * FleetMemberAPI.getDeploymentPointsCost() rounds that base after deployment_points_mod.
     * ShipHullSpecAPI.getFleetPoints() is the campaign fleet-point value and often differs.
     */
    public static float vanillaDpFromSupplies(float suppliesToRecover) {
        float dp = Math.round(suppliesToRecover);
        if (dp > 0f && dp < 1f) dp = 1f;
        return Math.max(0f, dp);
    }

    static float estimateRosterDp(RosterShip r) {
        if (r == null) return 0f;
        try {
            if (r.variant != null && !r.variant.isEmpty() && Global.getSettings() != null
                    && Global.getSettings().doesVariantExist(r.variant)) {
                ShipVariantAPI v = Global.getSettings().getVariant(r.variant);
                if (v != null && v.getHullSpec() != null) return vanillaDpFromSupplies(v.getHullSpec().getSuppliesToRecover());
            }
        } catch (RuntimeException ignored) {}
        try {
            if (r.hull != null && !r.hull.isEmpty() && Global.getSettings() != null) {
                ShipHullSpecAPI spec = Global.getSettings().getHullSpec(r.hull);
                if (spec != null) return vanillaDpFromSupplies(spec.getSuppliesToRecover());
            }
        } catch (RuntimeException ignored) {}
        return 0f;
    }

    private void draw(PvpFleetStrength.Layout lay, PvpFleetStrength.Snapshot snap,
                      PvpFleetStrength.Slider slider, float alpha) {
        float a = Math.max(0.15f, Math.min(1f, alpha));
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);

            int n = Math.min(lay.bars.length, snap.bars.size());
            for (int i = 0; i < lay.bars.length; i++) {
                float[] b = lay.bars[i];
                rect(b[0], b[1], b[2], b[3], PvpFleetStrength.TRACK, a);
                if (i < n) {
                    PvpFleetStrength.PlayerBar bar = snap.bars.get(i);
                    float frac = PvpFleetStrength.barFraction(bar.deployedDp, snap.peakDeployed);
                    if (frac > 0f) rect(b[0], b[1], b[2] * frac, b[3], bar.color, a);
                }
                outline(b[0], b[1], b[2], b[3], new Color(180, 190, 200), 0.55f * a);
            }

            float[] sl = lay.slider;
            rect(sl[0], sl[1], sl[2], sl[3], PvpFleetStrength.TRACK, a);
            Color left = sideColor(snap, true);
            Color right = sideColor(snap, false);
            float mid = sl[0] + sl[2] * 0.5f;
            if (!slider.tie) {
                if (lay.pipX < mid) {
                    rect(lay.pipX, sl[1], mid - lay.pipX, sl[3], left, 0.85f * a);
                } else if (lay.pipX > mid) {
                    rect(mid, sl[1], lay.pipX - mid, sl[3], right, 0.85f * a);
                }
            }
            // Thin 50/50 tick.
            GL11.glLineWidth(1f);
            color(PvpFleetStrength.TICK, a);
            GL11.glBegin(GL11.GL_LINES);
            GL11.glVertex2f(lay.tickX, sl[1] - 2f);
            GL11.glVertex2f(lay.tickX, sl[1] + sl[3] + 2f);
            GL11.glEnd();

            Color pip = slider.silverPip ? PvpFleetStrength.SILVER : (slider.pipFromLeft < 0.5f ? left : right);
            float pw = 5f;
            float ph = sl[3] + 4f;
            rect(lay.pipX - pw * 0.5f, sl[1] - 2f, pw, ph, pip, a);
            outline(sl[0], sl[1], sl[2], sl[3], new Color(180, 190, 200), 0.55f * a);
        } finally {
            GL11.glPopAttrib();
        }
    }

    private static Color sideColor(PvpFleetStrength.Snapshot snap, boolean local) {
        // Bars are ordered with the local player first. Side colour follows the first bar of that side.
        if (snap.bars.isEmpty()) return Color.WHITE;
        if (local) return snap.bars.get(0).color;
        int localSide = snap.bars.get(0).side;
        for (PvpFleetStrength.PlayerBar b : snap.bars) {
            if (b.side != localSide) return b.color;
        }
        return snap.bars.size() > 1 ? snap.bars.get(1).color : PvpFleetStrength.SILVER;
    }

    private static void rect(float x, float y, float w, float h, Color c, float a) {
        if (w <= 0f || h <= 0f) return;
        color(c, a);
        GL11.glBegin(GL11.GL_QUADS);
        GL11.glVertex2f(x, y);
        GL11.glVertex2f(x + w, y);
        GL11.glVertex2f(x + w, y + h);
        GL11.glVertex2f(x, y + h);
        GL11.glEnd();
    }

    private static void outline(float x, float y, float w, float h, Color c, float a) {
        GL11.glLineWidth(1f);
        color(c, a);
        GL11.glBegin(GL11.GL_LINE_LOOP);
        GL11.glVertex2f(x + 0.5f, y + 0.5f);
        GL11.glVertex2f(x + w - 0.5f, y + 0.5f);
        GL11.glVertex2f(x + w - 0.5f, y + h - 0.5f);
        GL11.glVertex2f(x + 0.5f, y + h - 0.5f);
        GL11.glEnd();
    }

    private static void color(Color c, float a) {
        float ca = (c.getAlpha() / 255f) * a;
        GL11.glColor4f(c.getRed() / 255f, c.getGreen() / 255f, c.getBlue() / 255f, ca);
    }
}
