package com.makethefuture.multiplayer;

import com.fs.starfarer.api.ui.PositionAPI;

/**
 * Draws the shared vanilla Starsector nine-slice panel chrome ({@code panel00_*})
 * behind the Multiplayer window, chat bar, and modal dialogs.
 */
final class MultiplayerPanelBackground {
    private MultiplayerPanelBackground() {}

    static void draw(PositionAPI pos, float alphaMult) {
        MpUiPrimitives.drawNineSlicePanel(pos, alphaMult);
    }
}
