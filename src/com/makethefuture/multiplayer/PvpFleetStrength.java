package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PvP fleet strength bars and balance-of-forces slider (1.1.0).
 *
 * Pure rules and layout. Rendering and combat reads live in {@link PvpFleetStrengthOverlay}.
 *
 * Bars: each player's deployed vanilla deployment points. A ship counts for its full
 * {@code FleetMemberAPI.getDeploymentPointsCost()} until it is destroyed, disabled, or retreating.
 * Hull damage does not scale the contribution. Fighter wings and station modules are excluded;
 * carriers count for their own ship cost.
 *
 * Slider: each side's total remaining deployment points, deployed plus reserves.
 */
public final class PvpFleetStrength {
    private PvpFleetStrength() {}

    /** Disabled for 1.1.0 live combat; scheduled for redesign after 1.1.1 (code and unit tests kept intact). */
    public static final boolean ENABLED_FOR_RELEASE = false;

    /** Conservative right edge of the vanilla bottom-left ship status panel, in UI units. */
    public static final float LEFT_HUD_RIGHT = 560f;
    /** Top of the bottom-centre FPS readout, in UI units from the bottom. */
    public static final float FPS_TOP = 46f;
    public static final float BOTTOM_GAP = 6f;
    public static final float CONCEDE_RESERVE = 160f;
    public static final float SIDE_MARGIN = 8f;

    public static final Color SILVER = new Color(198, 204, 210);
    public static final Color TRACK = new Color(12, 16, 22, 190);
    public static final Color TICK = new Color(210, 216, 222, 220);

    /** One ship or reserve member considered for the overlay. */
    public static final class Sample {
        public String peerId = "";
        public int side = 0;
        public float dp = 0f;
        public boolean fighterWing = false;
        public boolean stationModule = false;
        public boolean shuttle = false;
        public boolean reserve = false;
        public boolean alive = true;
        public boolean hulk = false;
        public boolean retreating = false;
        public float hullLevel = 1f;

        public Sample() {}

        public Sample(String peerId, int side, float dp) {
            this.peerId = peerId == null ? "" : peerId;
            this.side = side == 1 ? 1 : 0;
            this.dp = dp;
        }
    }

    public static final class PlayerBar {
        public String peerId = "";
        public int side = 0;
        public float deployedDp = 0f;
        public Color color = Color.WHITE;
    }

    public static final class Snapshot {
        public final List<PlayerBar> bars = new ArrayList<PlayerBar>();
        public float localSideRemaining = 0f;
        public float opponentSideRemaining = 0f;
        public float peakDeployed = 0f;
    }

    /** True for Real PvP and Simulated PvP. Co-op stays off. */
    public static boolean isPvpScope(boolean pvp) {
        return pvp;
    }

    public static boolean shouldShow(boolean enabled, boolean pvp, boolean inLiveBattle, boolean combatOver) {
        return enabled && isPvpScope(pvp) && inLiveBattle && !combatOver;
    }

    /** Ships that are not counted at all: fighter wings, station modules, shuttle pods. */
    public static boolean excluded(Sample s) {
        return s == null || s.fighterWing || s.stationModule || s.shuttle;
    }

    /**
     * Deployed contribution. Full vanilla DP while the ship is on the field and fighting.
     * Destroyed, disabled (hulk), and retreating ships contribute nothing.
     * Hull level is ignored.
     */
    public static boolean countsAsDeployed(Sample s) {
        if (excluded(s) || s.reserve) return false;
        if (!s.alive || s.hulk || s.retreating) return false;
        return s.dp > 0f;
    }

    /** Reserve contribution: still waiting to deploy, not lost. */
    public static boolean countsAsReserve(Sample s) {
        if (excluded(s) || !s.reserve) return false;
        return s.dp > 0f;
    }

    public static float deployedDp(Sample s) {
        return countsAsDeployed(s) ? Math.max(0f, s.dp) : 0f;
    }

    public static float remainingDp(Sample s) {
        if (countsAsDeployed(s) || countsAsReserve(s)) return Math.max(0f, s.dp);
        return 0f;
    }

    /**
     * Build per-player deployed bars and per-side remaining totals.
     * {@code players} lists peer id and team side (0 or 1) in display order.
     * {@code localSide} is the local player's team side, so the slider's left half is the local side.
     */
    public static Snapshot aggregate(List<Sample> samples, List<String> playerIds, List<Integer> playerSides,
                                     int localSide, float previousPeak) {
        Snapshot snap = new Snapshot();
        Map<String, PlayerBar> byPeer = new LinkedHashMap<String, PlayerBar>();
        if (playerIds != null) {
            for (int i = 0; i < playerIds.size(); i++) {
                String id = playerIds.get(i);
                if (id == null || id.isEmpty() || byPeer.containsKey(id)) continue;
                PlayerBar bar = new PlayerBar();
                bar.peerId = id;
                int side = (playerSides != null && i < playerSides.size() && playerSides.get(i) != null)
                        ? playerSides.get(i).intValue() : 0;
                bar.side = side == 1 ? 1 : 0;
                Color c = PlayerColors.colorForPeer(id);
                bar.color = c == null ? Color.WHITE : c;
                byPeer.put(id, bar);
            }
        }
        int localTeam = localSide == 1 ? 1 : 0;
        if (samples != null) {
            for (Sample s : samples) {
                if (s == null) continue;
                float dep = deployedDp(s);
                if (dep > 0f && s.peerId != null && !s.peerId.isEmpty()) {
                    PlayerBar bar = byPeer.get(s.peerId);
                    if (bar == null) {
                        bar = new PlayerBar();
                        bar.peerId = s.peerId;
                        bar.side = s.side == 1 ? 1 : 0;
                        Color c = PlayerColors.colorForPeer(s.peerId);
                        bar.color = c == null ? Color.WHITE : c;
                        byPeer.put(s.peerId, bar);
                    }
                    bar.deployedDp += dep;
                }
                float rem = remainingDp(s);
                if (rem <= 0f) continue;
                int team = s.side == 1 ? 1 : 0;
                if (team == localTeam) snap.localSideRemaining += rem;
                else snap.opponentSideRemaining += rem;
            }
        }
        snap.bars.addAll(byPeer.values());
        float peak = Math.max(0f, previousPeak);
        for (PlayerBar b : snap.bars) peak = Math.max(peak, b.deployedDp);
        snap.peakDeployed = peak;
        return snap;
    }

    /** Bar fill fraction against the peak deployed DP seen for any one player this battle. */
    public static float barFraction(float deployedDp, float peakDeployed) {
        if (!(peakDeployed > 0f) || !(deployedDp > 0f)) return 0f;
        float f = deployedDp / peakDeployed;
        if (f > 1f) return 1f;
        return f;
    }

    public static final class Slider {
        /** 0 = pip at the left end, 0.5 = centre, 1 = pip at the right end. */
        public float pipFromLeft = 0.5f;
        public boolean tie = true;
        public boolean silverPip = true;
    }

    /**
     * Pip drifts toward the side with more remaining DP.
     * Left is the local side. Exact ties, including 0 vs 0, sit on the centre with a silver pip.
     */
    public static Slider slider(float localRemaining, float opponentRemaining) {
        Slider s = new Slider();
        float left = Math.max(0f, localRemaining);
        float right = Math.max(0f, opponentRemaining);
        float total = left + right;
        if (total <= 0f || Math.abs(left - right) <= 0.001f) {
            s.pipFromLeft = 0.5f;
            s.tie = true;
            s.silverPip = true;
            return s;
        }
        s.tie = false;
        s.silverPip = false;
        // More local remaining -> smaller fraction from the left -> pip moves left.
        s.pipFromLeft = right / total;
        if (s.pipFromLeft < 0f) s.pipFromLeft = 0f;
        if (s.pipFromLeft > 1f) s.pipFromLeft = 1f;
        return s;
    }

    public static final class Layout {
        public float x, y, w, h;
        public float[][] bars;
        public float[] slider;
        public float tickX;
        public float pipX;
        public boolean shifted;
        public float[] barsLabel;
        public float[] sliderLabel;
    }

    public static final float LABEL_H = 14f;
    public static final float CONCEDE_GAP = 8f;
    public static final String BARS_LABEL = "Ships in battle";
    public static final String SLIDER_LABEL = "Fleet strength left";
    public static final String BARS_TOOLTIP = "Each bar shows how many of that player's ships are fighting right now. A bar drops when one of their ships is destroyed, disabled, or retreats.";
    public static final String SLIDER_TOOLTIP = "Compares both sides' remaining fleets, including ships not yet deployed. The marker sits in the middle when both sides are even.";

    /**
     * Layout in UI coordinates (origin bottom-left): the bars and the balance-of-forces slider sit
     * above the tactical map controls, horizontally aligned with the Concede button.
     * Order from the top: bars label, bars (stacked upward), slider label, slider.
     */
    public static Layout layout(float screenW, float screenH, int playerCount, float pipFromLeft) {
        int n = Math.max(1, playerCount);
        Layout L = new Layout();
        float[] cb = LiveCombatPlugin.computeConcedeButtonBounds(screenW, screenH);
        float barH = 6f;
        float barGap = 3f;
        float sliderH = 7f;
        float dockGap = 4f;
        float barsH = n * barH + (n - 1) * barGap;
        L.w = cb[2];
        L.x = cb[0];
        L.shifted = false;
        float sliderY = Math.max(cb[1] + cb[3], ConcedeTacticalLayout.raisedToolbarTop()) + CONCEDE_GAP;
        L.slider = new float[] { L.x, sliderY, L.w, sliderH };
        float sliderLabelY = sliderY + sliderH + dockGap;
        L.sliderLabel = new float[] { L.x, sliderLabelY, L.w, LABEL_H };
        float barsBottom = sliderLabelY + LABEL_H + dockGap;
        L.bars = new float[n][4];
        for (int i = 0; i < n; i++) {
            float by = barsBottom + (n - 1 - i) * (barH + barGap);
            L.bars[i] = new float[] { L.x, by, L.w, barH };
        }
        float barsLabelY = barsBottom + barsH + 2f;
        L.barsLabel = new float[] { L.x, barsLabelY, L.w, LABEL_H };
        L.y = sliderY;
        L.h = (barsLabelY + LABEL_H) - sliderY;
        L.tickX = L.x + L.w * 0.5f;
        float pip = pipFromLeft;
        if (Float.isNaN(pip) || Float.isInfinite(pip)) pip = 0.5f;
        if (pip < 0f) pip = 0f;
        if (pip > 1f) pip = 1f;
        L.pipX = L.x + pip * L.w;
        return L;
    }

    /** Pure: index of the bar under the mouse, -2 for the slider, -1 when outside. */
    public static int hoverTarget(Layout L, float mx, float my) {
        if (L == null) return -1;
        if (L.bars != null) {
            for (int i = 0; i < L.bars.length; i++) {
                float[] b = L.bars[i];
                if (mx >= b[0] && mx <= b[0] + b[2] && my >= b[1] - 2f && my <= b[1] + b[3] + 2f) return i;
            }
        }
        if (L.barsLabel != null && inside(L.barsLabel, mx, my)) return 0;
        if (L.slider != null && mx >= L.slider[0] && mx <= L.slider[0] + L.slider[2]
                && my >= L.slider[1] - 3f && my <= L.slider[1] + L.slider[3] + 3f) return -2;
        if (L.sliderLabel != null && inside(L.sliderLabel, mx, my)) return -2;
        return -1;
    }

    private static boolean inside(float[] b, float mx, float my) {
        return mx >= b[0] && mx <= b[0] + b[2] && my >= b[1] && my <= b[1] + b[3];
    }

    public static boolean overlaps(float[] a, float[] b) {
        if (a == null || b == null) return false;
        return a[0] < b[0] + b[2] && a[0] + a[2] > b[0] && a[1] < b[1] + b[3] && a[1] + a[3] > b[1];
    }

    /** Estimated vanilla bottom-left ship status panel. */
    public static float[] leftHudBounds() {
        return new float[] { 0f, 0f, LEFT_HUD_RIGHT, 280f };
    }

    /** Estimated bottom-centre FPS readout. */
    public static float[] fpsBounds(float screenW) {
        float w = 150f;
        return new float[] { (screenW - w) * 0.5f, 0f, w, FPS_TOP };
    }

    public static float[] concedeBounds(float screenW, float screenH) {
        return LiveCombatPlugin.computeConcedeButtonBounds(screenW, screenH);
    }
}
