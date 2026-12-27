package com.makethefuture.multiplayer;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.PositionAPI;

/** Native sprite preview for a validated captain portrait, shared by the menu and Players HUD. */
final class PlayerPortraitPicker {
    static final String BTN_PREV = "profile_prev";
    static final String BTN_NEXT = "profile_next";
    static final String BTN_SAVE = "profile_save";

    private PlayerPortraitPicker() {}

    static CustomPanelAPI addPreview(CustomPanelAPI parent, String path, float x, float y, float size) {
        if (parent == null || !PlayerProfileConfig.isAllowedPortrait(path)) return null;
        Preview preview = new Preview(path);
        CustomPanelAPI p = Global.getSettings().createCustom(size, size, preview);
        preview.pos = p.getPosition();
        parent.addComponent(p).inTL(x, y);
        return p;
    }

    private static final class Preview extends BaseCustomUIPanelPlugin {
        private final String path;
        private PositionAPI pos;

        Preview(String path) { this.path = path; }

        @Override public void positionChanged(PositionAPI position) { pos = position; }

        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            float w = pos.getWidth(), h = pos.getHeight();
            if (!PlayerProfileConfig.isAllowedPortrait(path)) return;
            MpUiPrimitives.drawNativeSprite(path, pos.getX() + w * 0.5f, pos.getY() + h * 0.5f,
                    w, h, alphaMult);
        }
    }
}
