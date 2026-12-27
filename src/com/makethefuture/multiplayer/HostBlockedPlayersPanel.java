package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * M4.3: Host-only "Blocked Players" list shown under the Players HUD while the Host has
 * session-blocked players. Hidden when nobody is blocked and never shown to guests.
 * Each row has a one-click standard vanilla (cyan) Unblock button; unblocking is not destructive,
 * so the red fill stays reserved for Kick, Concede, and Return to Main Menu.
 */
public final class HostBlockedPlayersPanel {
    private static final Logger log = Global.getLogger(HostBlockedPlayersPanel.class);
    private static final HostBlockedPlayersPanel INSTANCE = new HostBlockedPlayersPanel();

    public static final float WIDTH = 250f;
    public static final float PAD = 8f;
    public static final float TITLE_HEIGHT = 22f;
    public static final float ROW_HEIGHT = 28f;
    public static final float BUTTON_WIDTH = 84f;
    public static final float BUTTON_HEIGHT = 22f;
    public static final float GAP_BELOW_HUD = 6f;
    public static final int MAX_VISIBLE_ROWS = 8;
    static final String UNBLOCK_PREFIX = "unblock:";

    private CustomPanelAPI panel;
    private UIPanelAPI attachedTo;
    private String lastSignature = "";

    private HostBlockedPlayersPanel() {}

    public static HostBlockedPlayersPanel get() { return INSTANCE; }

    /** Pure: the Blocked Players list is shown only to the Host, and only while someone is blocked. */
    public static boolean shouldShow(boolean localIsHost, int blockedCount) {
        return localIsHost && blockedCount > 0;
    }

    public static float panelHeight(int blockedCount) {
        int rows = Math.max(1, Math.min(MAX_VISIBLE_ROWS, blockedCount));
        return PAD + TITLE_HEIGHT + rows * ROW_HEIGHT + PAD;
    }

    /** Called from the Players HUD each frame with the HUD's current height. */
    public void tick(UIPanelAPI screen, MultiplayerSession session, float hudHeight) {
        try {
            if (screen == null || session == null) { hide(); return; }
            List<MultiplayerSession.BlockedPlayer> blocked = session.blockedPlayersForHost();
            if (!shouldShow(session.isHostSide(), blocked.size())) { hide(); return; }
            if (panel != null && attachedTo != screen) hide();
            String sig = signature(blocked, hudHeight);
            if (panel == null || !sig.equals(lastSignature)) rebuild(screen, blocked, hudHeight, sig);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not update the Blocked Players list", e);
            hide();
        }
    }

    public void hide() {
        if (panel != null && attachedTo != null) {
            try {
                attachedTo.removeComponent(panel);
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not remove the Blocked Players list", e);
            }
        }
        panel = null;
        attachedTo = null;
        lastSignature = "";
    }

    boolean isShowing() { return panel != null; }

    private static String signature(List<MultiplayerSession.BlockedPlayer> blocked, float hudHeight) {
        StringBuilder sb = new StringBuilder();
        sb.append(Global.getSettings().getScreenWidth()).append('x').append(Global.getSettings().getScreenHeight())
          .append('|').append(Math.round(hudHeight));
        for (MultiplayerSession.BlockedPlayer b : blocked) sb.append('|').append(b.key()).append('=').append(b.name());
        return sb.toString();
    }

    private void rebuild(UIPanelAPI screen, List<MultiplayerSession.BlockedPlayer> blocked, float hudHeight, String sig) {
        hide();
        float sw = Global.getSettings().getScreenWidth();
        float sh = Global.getSettings().getScreenHeight();
        int visible = Math.min(MAX_VISIBLE_ROWS, blocked.size());
        float w = Math.min(WIDTH, Math.max(160f, sw - 2f * MultiplayerHudPanel.MARGIN_RIGHT));
        float h = panelHeight(blocked.size());

        CustomPanelAPI p = Global.getSettings().createCustom(w, h, new BgPlugin());

        TooltipMakerAPI title = p.createUIElement(w - 2f * PAD, TITLE_HEIGHT, false);
        title.addPara("Blocked Players", Misc.getHighlightColor(), 0f);
        p.addUIElement(title).inTL(PAD, PAD);

        float y = PAD + TITLE_HEIGHT;
        float nameW = Math.max(40f, w - 2f * PAD - BUTTON_WIDTH - 8f);
        for (int i = 0; i < visible; i++) {
            MultiplayerSession.BlockedPlayer b = blocked.get(i);
            TooltipMakerAPI name = p.createUIElement(nameW, ROW_HEIGHT, false);
            name.addPara(fitName(b.name(), nameW), Color.WHITE, 4f);
            p.addUIElement(name).inTL(PAD, y);

            TooltipMakerAPI btn = p.createUIElement(BUTTON_WIDTH, BUTTON_HEIGHT, false);
            ButtonAPI ub = MpUiPrimitives.addVanillaButton(btn, "Unblock", UNBLOCK_PREFIX + b.key(),
                    BUTTON_WIDTH, BUTTON_HEIGHT, 0f, false);
            if (ub != null) MpUiPrimitives.addHoverTooltip(btn, ub, "Allow " + b.name() + " to rejoin this session.", 240f);
            p.addUIElement(btn).inTL(w - PAD - BUTTON_WIDTH, y + (ROW_HEIGHT - BUTTON_HEIGHT) * 0.5f);
            y += ROW_HEIGHT;
        }

        float top = MultiplayerHudPanel.MARGIN_TOP + Math.max(0f, hudHeight) + GAP_BELOW_HUD;
        if (top + h > sh - 4f) top = Math.max(4f, sh - 4f - h);
        p.getPosition().inTR(MultiplayerHudPanel.MARGIN_RIGHT, top);
        screen.addComponent(p);
        panel = p;
        attachedTo = screen;
        lastSignature = sig;
    }

    private static String fitName(String name, float width) {
        String n = name == null || name.trim().isEmpty() ? "Player" : name.trim();
        int max = Math.max(4, (int) (width / 7f));
        return n.length() <= max ? n : n.substring(0, Math.max(1, max - 2)) + "..";
    }

    private void handleButton(Object buttonId) {
        if (!(buttonId instanceof String)) return;
        String id = (String) buttonId;
        if (!id.startsWith(UNBLOCK_PREFIX)) return;
        String key = id.substring(UNBLOCK_PREFIX.length());
        MultiplayerSession session = MultiplayerSession.get();
        if (!session.isHostSide()) {
            log.warn("Multiplayer: ignored Unblock click on a non-Host client");
            return;
        }
        if (session.unblockBlockedPlayer(key)) {
            lastSignature = "";
        } else {
            log.warn("Multiplayer: Unblock click did not match a blocked player");
        }
    }

    private final class BgPlugin extends BaseCustomUIPanelPlugin {
        private PositionAPI pos;
        @Override public void positionChanged(PositionAPI position) { this.pos = position; }
        @Override public void renderBelow(float alphaMult) {
            if (pos != null) MultiplayerPanelBackground.draw(pos, alphaMult);
        }
        @Override public void buttonPressed(Object buttonId) {
            handleButton(buttonId);
        }
    }

    static List<String> keysOf(List<MultiplayerSession.BlockedPlayer> blocked) {
        List<String> out = new ArrayList<String>();
        for (MultiplayerSession.BlockedPlayer b : blocked) out.add(b.key());
        return out;
    }
}
