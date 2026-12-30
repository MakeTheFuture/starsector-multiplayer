package com.makethefuture.multiplayer;

import java.util.Collections;
import java.util.List;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.UIComponentAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;

/**
 * Layout of the native "Multiplayer" button section (containing PvP Concede) on the combat tactical map.
 * Matches vanilla Starsector's {@code Assignments}, {@code Other}, and {@code Direct Orders} section
 * geometry (64x64 octagonal icon tile, 3px label gap, 15px Orbitron 12 label, 20px inter-section gap)
 * in native UI units with a bottom-left origin; Starsector scales these units automatically with UI scale.
 */
public final class ConcedeTacticalLayout {
    private static final Logger log = Global.getLogger(ConcedeTacticalLayout.class);

    public static final float VANILLA_MARGIN = 20f;
    public static final float VANILLA_BUTTON = 64f;
    public static final float VANILLA_GAP = 3f;
    public static final float VANILLA_TOOLBAR_HEIGHT = 1000f;
    /** Exact vanilla horizontal gap between adjacent bottom-row tactical sections (leftOfBottom 20f). */
    public static final float SECTION_GAP = 20f;
    public static final float LABEL_HEIGHT = 15f;
    public static final float OCTAGON_CHAMFER = 10f;
    public static final float ICON_SIZE = 56f;
    public static final String SECTION_LABEL = "Multiplayer";
    public static final String CONCEDE_ICON = "graphics/icons/intel/peace.png";
    public static final String TILE_BORDER_SPRITE = "graphics/ui/mp_tactical_tile_border.png";

    /** Width fits the "Multiplayer" Orbitron 12 label with the 64x64 octagonal button right-aligned. */
    public static final float SECTION_WIDTH = 112f;
    /** Exact height of a vanilla tactical section: 15px label + 3px gap + 64px button = 82px. */
    public static final float SECTION_HEIGHT = LABEL_HEIGHT + VANILLA_GAP + VANILLA_BUTTON;
    public static final float BUTTON_WIDTH = SECTION_WIDTH;
    public static final float BUTTON_HEIGHT = SECTION_HEIGHT;
    public static final float BUTTON_BOTTOM = VANILLA_MARGIN;

    private UIPanelAPI screen;
    private UIPanelAPI map;
    private UIPanelAPI toolbar;
    private boolean warned;

    /** Default bottom-right anchor used when no vanilla tactical groups are visible. */
    public static float[] bounds(float screenW) {
        float x = Math.max(16f, screenW - VANILLA_MARGIN - SECTION_WIDTH);
        return new float[] {x, BUTTON_BOTTOM, SECTION_WIDTH, SECTION_HEIGHT};
    }

    /** Top of the two vanilla tactical rows (Assignments above Direct Orders/Other). */
    public static float raisedToolbarTop() {
        return VANILLA_MARGIN + SECTION_HEIGHT + 10f + SECTION_HEIGHT;
    }

    private static List<UIComponentAPI> children(UIPanelAPI panel) {
        if (panel == null) return Collections.emptyList();
        List<UIComponentAPI> list = panel.getChildrenCopy2();
        return list == null ? Collections.<UIComponentAPI>emptyList() : list;
    }

    private static boolean attached(UIPanelAPI parent, UIComponentAPI child) {
        if (parent == null || child == null) return false;
        for (UIComponentAPI c : children(parent)) if (c == child) return true;
        return false;
    }

    private static String label(UIPanelAPI group) {
        for (UIComponentAPI c : children(group)) {
            if (c instanceof LabelAPI) {
                String text = ((LabelAPI) c).getText();
                if ("Direct Orders".equals(text) || "Assignments".equals(text) || "Other".equals(text)) return text;
            }
        }
        return null;
    }

    private static boolean isMainToolbar(UIPanelAPI candidate, float screenW) {
        PositionAPI p = candidate.getPosition();
        if (p == null) return false;
        // Context menus reuse the same groups, but only the main toolbar spans the tactical map.
        if (Math.abs(p.getWidth() - (screenW - 2f * VANILLA_MARGIN)) > 2f) return false;
        for (UIComponentAPI c : children(candidate)) {
            if (c instanceof UIPanelAPI && !(c instanceof CustomPanelAPI)) {
                if (label((UIPanelAPI) c) != null) return true;
            }
        }
        // Before the first selection the toolbar has no groups.
        return Math.abs(p.getHeight() - VANILLA_TOOLBAR_HEIGHT) < 0.5f
                && candidate.getParent() != null
                && Math.abs(candidate.getParent().getPosition().getWidth() - screenW) < 2f;
    }

    private void discover(UIPanelAPI root, float screenW) {
        if (root == screen && map != null && toolbar != null
                && attached(root, map) && attached(map, toolbar)) return;
        restore();
        screen = root;
        for (UIComponentAPI c : children(root)) {
            if (!(c instanceof UIPanelAPI) || c instanceof CustomPanelAPI) continue;
            UIPanelAPI candidateMap = (UIPanelAPI) c;
            for (UIComponentAPI d : children(candidateMap)) {
                if (!(d instanceof UIPanelAPI) || d instanceof CustomPanelAPI) continue;
                UIPanelAPI candidate = (UIPanelAPI) d;
                if (isMainToolbar(candidate, screenW)) {
                    map = candidateMap;
                    toolbar = candidate;
                    return;
                }
            }
        }
    }

    /** Finds the tactical map without moving the vanilla toolbar, and returns the parent for the Multiplayer section. */
    public UIPanelAPI prepare(UIPanelAPI root, float screenW, boolean tacticalOpen) {
        try {
            discover(root, screenW);
            return tacticalOpen && map != null ? map : root;
        } catch (RuntimeException e) {
            warn(e);
            return root;
        }
    }

    /**
     * Live bounds for the "Multiplayer" section: placed 20px to the left of the leftmost bottom-row
     * vanilla section (Other, or Direct Orders / Assignments when Other is absent) at the exact same
     * baseline, or at the bottom-right anchor when no vanilla sections are currently shown.
     */
    public float[] currentBounds(float screenW) {
        float[] fallback = bounds(screenW);
        if (toolbar == null || map == null || screen == null) return fallback;
        try {
            float minGroupY = Float.POSITIVE_INFINITY;
            for (UIComponentAPI c : children(toolbar)) {
                if (!(c instanceof UIPanelAPI) || c instanceof CustomPanelAPI) continue;
                UIPanelAPI group = (UIPanelAPI) c;
                if (label(group) == null || group.getPosition() == null) continue;
                float gy = group.getPosition().getY();
                if (gy < minGroupY) minGroupY = gy;
            }
            if (!Float.isFinite(minGroupY)) return fallback;

            float leftmostTileX = Float.POSITIVE_INFINITY;
            float bottomRowY = minGroupY;
            for (UIComponentAPI c : children(toolbar)) {
                if (!(c instanceof UIPanelAPI) || c instanceof CustomPanelAPI) continue;
                UIPanelAPI group = (UIPanelAPI) c;
                if (label(group) == null || group.getPosition() == null) continue;
                PositionAPI gp = group.getPosition();
                if (Math.abs(gp.getY() - minGroupY) > 20f) continue;
                float groupTileX = Float.POSITIVE_INFINITY;
                for (UIComponentAPI d : children(group)) {
                    if (d instanceof ButtonAPI && d.getPosition() != null) {
                        float bx = d.getPosition().getX();
                        if (bx < groupTileX) groupTileX = bx;
                    }
                }
                if (!Float.isFinite(groupTileX)) groupTileX = gp.getX() + VANILLA_GAP;
                if (groupTileX < leftmostTileX) {
                    leftmostTileX = groupTileX;
                    bottomRowY = gp.getY();
                }
            }
            if (!Float.isFinite(leftmostTileX)) return fallback;

            float screenX = screen.getPosition().getX();
            float screenY = screen.getPosition().getY();
            // Exact vanilla tile-to-tile section gap: 20px section gap + 3px left strip = 23px (Other <-> Direct Orders).
            float x = Math.max(16f, (leftmostTileX - screenX) - (SECTION_GAP + VANILLA_GAP) - SECTION_WIDTH);
            float y = bottomRowY - screenY;
            if (y >= 0f && x + SECTION_WIDTH <= screenW) {
                return new float[] {x, y, SECTION_WIDTH, SECTION_HEIGHT};
            }
        } catch (RuntimeException e) {
            warn(e);
        }
        return fallback;
    }

    public static void place(CustomPanelAPI panel, UIPanelAPI parent, UIPanelAPI root, float[] b) {
        float dx = parent.getPosition().getX() - root.getPosition().getX();
        float dy = parent.getPosition().getY() - root.getPosition().getY();
        float x = b[0] - dx;
        float y = b[1] - dy;
        PositionAPI p = panel.getPosition();
        if (Math.abs(p.getX() - (root.getPosition().getX() + b[0])) > 0.5f
                || Math.abs(p.getY() - (root.getPosition().getY() + b[1])) > 0.5f) {
            p.inBL(x, y);
        }
    }

    public static boolean contains(UIPanelAPI parent, UIComponentAPI child) {
        return attached(parent, child);
    }

    /** Clears cached tactical map references. Safe to call repeatedly. */
    public void restore() {
        toolbar = null;
        map = null;
        screen = null;
    }

    private void warn(RuntimeException e) {
        if (!warned) {
            warned = true;
            log.warn("Multiplayer: could not align Multiplayer section with the tactical map", e);
        }
    }
}
