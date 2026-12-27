package com.makethefuture.multiplayer;

import com.fs.starfarer.api.ui.PositionAPI;

/**
 * Draws the shared vanilla Starsector window chrome ({@code ui_border1_*} over
 * {@code scanline11} + subtle teal tint) behind the Multiplayer window and chat bar.
 */
final class MultiplayerPanelBackground {
    private MultiplayerPanelBackground() {}

    static void draw(PositionAPI pos, float alphaMult) {
        MpUiPrimitives.drawVanillaWindowFrame(pos, alphaMult);
    }
}
