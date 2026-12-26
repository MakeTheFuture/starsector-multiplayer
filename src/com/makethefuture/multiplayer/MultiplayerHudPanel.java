package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

import org.apache.log4j.Logger;
import org.lwjgl.opengl.GL11;
import org.lwjgl.util.vector.Vector2f;

import com.makethefuture.multiplayer.net.ConnectionQuality;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.7.2: Top-right Player List HUD table with:
 *  - Tight top-right corner placement & persisted minimize triangle (collapses to compact square)
 *  - Separate Distance column with dotted-line vector icon
 *  - Green Location highlight for whichever player currently holds world authority (no bottom footer)
 *  - Widened Credits column with whole-thousands formatting for 100K..999K (never wraps)
 *  - Reliable coordinate-based hover tooltips on ALL 8 column headings at 100%, 125%, and 150% scaling
 *  - Follow Partner dashed tether line
 */
public final class MultiplayerHudPanel {
    private static final Logger log = Global.getLogger(MultiplayerHudPanel.class);

    public static final float PANEL_WIDTH = 736f;
    public static final float MINIMIZED_SIZE = 22f;
    /** 0.10.1: top summary line ("Players (N)  |  Colonies: K") above the column headings. */
    public static final float HEADER_HEIGHT = 16f;
    public static final float COL_HEADER_HEIGHT = 18f;
    public static final float ROW_HEIGHT = 20f;
    public static final float ROW_HEIGHT_COMPACT = 20f;
    public static final float SUMMARY_HEIGHT = 0f;
    public static final float PAD_TOP_BOTTOM = 10f;
    /** 1.1.0: duplicate time-control footer removed; bottom-center banner + per-player icons carry time state. */
    public static final float FOOTER_HEIGHT = 0f;
    /** 1.1.0: width of each narrow time-control icon column (Pause/Play and Speed-Up). */
    public static final float TIME_ICON_W = 18f;
    /** 1.1.0: width reserved left of each player name for the vanilla role sprite icon. */
    public static final float ROLE_ICON_W = 16f;
    /** 1.1.0: vanilla Starsector role sprites for the 3-icon role system in the Players HUD. */
    public static final String SPRITE_ROLE_HOST = "graphics/icons/intel/important_accepted_mission20.png";
    public static final String SPRITE_ROLE_OWN_FLEET = "graphics/icons/fleet_triangle.png";
    public static final String SPRITE_ROLE_RIDER = "graphics/ui/icons/fleettab/crew_24x.png";
    /** 1.1.0: extra indent for ride-along co-pilot rows (leaves room for crisp GL right-angle tree connector). */
    public static final float RIDER_INDENT = 19f;
    /** Horizontal gap between the end of the GL right-angle tree connector and the left edge of the Rider icon. */
    public static final float RIDER_CONNECTOR_GAP = 5f;
    /** Drawn size of each role sprite in the Players HUD. */
    public static final float ROLE_SPRITE_SIZE = 14f;
    /**
     * Distance left of the Rider icon centre where the tree connector's horizontal arm ends:
     * half the sprite size plus the 5px gap.
     */
    public static final float RIDER_CONNECTOR_END_INSET = ROLE_SPRITE_SIZE * 0.5f + RIDER_CONNECTOR_GAP;
    public static final float MARGIN_RIGHT = 8f;
    /** Top-right corner margin matching MARGIN_RIGHT so the Players panel stays tucked in the corner. */
    /** Clears Starsector's top-center status ('Game paused') and top-right version/FPS strip at 100%/125%/150% scaling. */
    public static final float MARGIN_TOP = 38f;
    /** Bottom edge of the top status banner band, measured from the top of the screen. */
    public static final float TOP_BANNER_BOTTOM = 76f;
    /** Starsector hyperspace units per light-year (Misc.getUnitsPerLightYear()). */
    public static final float UNITS_PER_LY = 2000f;

    public static final Color GOLD_CREDITS = new Color(255, 210, 75);
    public static final Color AUTHORITY_LOC_COLOR = new Color(120, 240, 150);
    public static final Color NORMAL_LOC_COLOR = new Color(190, 210, 222);
    private static final Color DIST_COLOR = new Color(165, 195, 212);
    private static final Color SHIPS_COLOR = new Color(165, 225, 245);
    private static final Color COL_HEADER_COLOR = new Color(125, 200, 225);
    private static final Color SELF_NAME_COLOR = new Color(165, 245, 255);
    private static final Color PEER_NAME_COLOR = new Color(215, 230, 240);
    public static final Color DISTRESS_ALERT_COLOR = new Color(255, 95, 80);
    public static final Color RESOURCE_ALERT_COLOR = new Color(255, 195, 75);

    /** A single player row rendered inside the top-right HUD table (local player or remote peer). */
    public static final class PlayerRow {
        public final String name;
        public final String statusTag; // "", "In Battle", "Following", "Ready"
        public final boolean inBattle;
        public final boolean following;
        public final boolean isLocal;
        public final boolean isAuthority;
        public final String locationLine;
        public final String distanceText;
        public final String latencyLine;
        public final ConnectionQuality.Level level;
        public final long credits;
        public final int ships;
        public final int colonies;
        /** Stable peer id ("host" for the Host) used to number duplicate names the same way on every window. */
        public final String peerId;
        public final float fuelRatio;
        public final float supplyRatio;
        public final boolean distress;
        /** Peer id of the fleet this player is riding in ("" when flying their own fleet). */
        public final String riderOf;
        /** True when this row is drawn as an indented child row under its parent fleet's row. */
        public final boolean riderChild;
        /** Milestone H: supplies carried and days of supplies left (-1 = unknown). */
        public final float supplies;
        public final float supplyDays;

        public PlayerRow(String name, String statusTag, boolean inBattle, boolean following,
                         String locationLine, String latencyLine, ConnectionQuality.Level level) {
            this(name, statusTag, inBattle, following, false, false, locationLine, splitDistance(locationLine), latencyLine, level, -1L, -1, -1);
        }

        public PlayerRow(String name, String statusTag, boolean inBattle, boolean following, boolean isLocal,
                         String locationLine, String latencyLine, ConnectionQuality.Level level) {
            this(name, statusTag, inBattle, following, isLocal, false, locationLine, splitDistance(locationLine), latencyLine, level, -1L, -1, -1);
        }

        public PlayerRow(String name, String statusTag, boolean inBattle, boolean following, boolean isLocal,
                         String locationLine, String latencyLine, ConnectionQuality.Level level,
                         long credits, int ships, int colonies) {
            this(name, statusTag, inBattle, following, isLocal, false, locationLine,
                    splitDistance(locationLine), latencyLine, level, credits, ships, colonies);
        }

        public PlayerRow(String name, String statusTag, boolean inBattle, boolean following, boolean isLocal,
                         boolean isAuthority, String locationLine, String distanceText,
                         String latencyLine, ConnectionQuality.Level level,
                         long credits, int ships, int colonies) {
            this(name, statusTag, inBattle, following, isLocal, isAuthority, locationLine, distanceText,
                    latencyLine, level, credits, ships, colonies, -1f, -1f, false);
        }

        public PlayerRow(String name, String statusTag, boolean inBattle, boolean following, boolean isLocal,
                         boolean isAuthority, String locationLine, String distanceText,
                         String latencyLine, ConnectionQuality.Level level,
                         long credits, int ships, int colonies,
                         float fuelRatio, float supplyRatio, boolean distress) {
            this.name = (name == null || name.trim().isEmpty()) ? "Player" : name.trim();
            this.statusTag = statusTag == null ? "" : statusTag;
            this.inBattle = inBattle;
            this.following = following;
            this.isLocal = isLocal;
            this.isAuthority = isAuthority;
            this.locationLine = locationLine == null ? "" : locationLine;
            this.distanceText = (distanceText == null || distanceText.isEmpty()) ? "--" : distanceText;
            this.latencyLine = latencyLine == null ? "" : latencyLine;
            this.level = level == null ? ConnectionQuality.Level.GOOD : level;
            this.credits = credits;
            this.ships = ships;
            this.colonies = colonies;
            this.peerId = "";
            this.riderOf = "";
            this.riderChild = false;
            this.fuelRatio = fuelRatio;
            this.supplyRatio = supplyRatio;
            this.distress = distress;
            this.supplies = -1f;
            this.supplyDays = -1f;
        }

        private PlayerRow(PlayerRow src, String newName, String peerId) {
            this.name = newName == null ? src.name : newName;
            this.statusTag = src.statusTag;
            this.inBattle = src.inBattle;
            this.following = src.following;
            this.isLocal = src.isLocal;
            this.isAuthority = src.isAuthority;
            this.locationLine = src.locationLine;
            this.distanceText = src.distanceText;
            this.latencyLine = src.latencyLine;
            this.level = src.level;
            this.credits = src.credits;
            this.ships = src.ships;
            this.colonies = src.colonies;
            this.peerId = peerId == null ? "" : peerId;
            this.riderOf = src.riderOf;
            this.riderChild = src.riderChild;
            this.fuelRatio = src.fuelRatio;
            this.supplyRatio = src.supplyRatio;
            this.distress = src.distress;
            this.supplies = src.supplies;
            this.supplyDays = src.supplyDays;
        }

        private PlayerRow(PlayerRow src, String peerId, String riderOf, boolean riderChild) {
            this.name = src.name;
            this.statusTag = src.statusTag;
            this.inBattle = src.inBattle;
            this.following = src.following;
            this.isLocal = src.isLocal;
            this.isAuthority = src.isAuthority;
            this.locationLine = src.locationLine;
            this.distanceText = src.distanceText;
            this.latencyLine = src.latencyLine;
            this.level = src.level;
            this.credits = src.credits;
            this.ships = src.ships;
            this.colonies = src.colonies;
            this.peerId = peerId == null ? "" : peerId;
            this.fuelRatio = src.fuelRatio;
            this.supplyRatio = src.supplyRatio;
            this.distress = src.distress;
            this.riderOf = riderOf == null ? "" : riderOf.trim();
            this.riderChild = riderChild;
            this.supplies = src.supplies;
            this.supplyDays = src.supplyDays;
        }

        private PlayerRow(PlayerRow src, PlayerRow pool) {
            this.name = src.name;
            this.statusTag = src.statusTag;
            this.inBattle = src.inBattle;
            this.following = src.following;
            this.isLocal = src.isLocal;
            this.isAuthority = src.isAuthority;
            this.locationLine = src.locationLine;
            this.distanceText = src.distanceText;
            this.latencyLine = src.latencyLine;
            this.level = src.level;
            this.credits = pool.credits;
            this.ships = pool.ships;
            this.colonies = src.colonies;
            this.peerId = src.peerId;
            this.fuelRatio = pool.fuelRatio;
            this.supplyRatio = pool.supplyRatio;
            this.distress = src.distress;
            this.riderOf = src.riderOf;
            this.riderChild = src.riderChild;
            this.supplies = pool.supplies;
            this.supplyDays = pool.supplyDays;
        }

        /** Returns a copy of a rider row showing the shared pool values of the Host row. */
        public static PlayerRow withSharedPool(PlayerRow r, PlayerRow host) {
            return (r == null || host == null) ? r : new PlayerRow(r, host);
        }

        private PlayerRow(PlayerRow src, float supplies, float supplyDays) {
            this.name = src.name;
            this.statusTag = src.statusTag;
            this.inBattle = src.inBattle;
            this.following = src.following;
            this.isLocal = src.isLocal;
            this.isAuthority = src.isAuthority;
            this.locationLine = src.locationLine;
            this.distanceText = src.distanceText;
            this.latencyLine = src.latencyLine;
            this.level = src.level;
            this.credits = src.credits;
            this.ships = src.ships;
            this.colonies = src.colonies;
            this.peerId = src.peerId;
            this.fuelRatio = src.fuelRatio;
            this.supplyRatio = src.supplyRatio;
            this.distress = src.distress;
            this.riderOf = src.riderOf;
            this.riderChild = src.riderChild;
            this.supplies = supplies;
            this.supplyDays = supplyDays;
        }

        /** Returns a copy of the row tagged with the fleet it is riding in. */
        /** Returns a copy of the row carrying the given supplies count and days of supplies left. */
        public static PlayerRow withSupplies(PlayerRow r, float supplies, float supplyDays) {
            return r == null ? null : new PlayerRow(r, supplies, supplyDays);
        }

        public static PlayerRow withRiderOf(PlayerRow r, String riderOf) {
            return r == null ? null : new PlayerRow(r, r.peerId, riderOf, false);
        }
    }

    /** Pure layout rectangle for the HUD panel, used both in-game and by UI scaling tests. */
    public static final class PanelBounds {
        public final float x, y, width, height;
        public PanelBounds(float x, float y, float width, float height) {
            this.x = x; this.y = y; this.width = width; this.height = height;
        }
    }

    /** 0.10.1: distance from the top edge of the expanded panel to the first player row. */
    public static float rowsTopOffset() {
        return 5f + HEADER_HEIGHT + COL_HEADER_HEIGHT;
    }

    /** Pure column geometry for the Player List HUD (also used for hit-testing tooltips & scaling tests). */
    public static final class ColumnLayout {
        public final float padX = 8f;
        public final float xPlayer, wPlayer;
        public final float xStatus, wStatus;
        public final float xLoc, wLoc;
        public final float xDist, wDist;
        public final float xCred, wCred;
        /** Milestone H: dedicated Supplies column directly beside Credits. */
        public final float xSup, wSup;
        public final float xShip, wShip;
        public final float xPing, wPing;
        /** 1.1.0: Pause/Play icon column and Speed-Up icon column, right after Status. */
        public final float xPause, wPause;
        public final float xSpeed, wSpeed;
        public final float minBtnX, minBtnW;
        public final boolean showLatency;

        public ColumnLayout(float panelWidth, boolean showLatency) {
            this.showLatency = showLatency;
            this.minBtnW = 16f;
            this.minBtnX = Math.max(padX, panelWidth - minBtnW - 6f);
            float innerW = Math.max(180f, minBtnX - padX - 6f);

            this.wDist = 72f;
            this.wCred = 54f;
            this.wSup = 84f; // fits the widest "count (days)" text, e.g. "9.9K (99+d)", with margin so it never clips
            this.wShip = 28f;
            this.wPing = showLatency ? 48f : 0f;
            this.wPause = TIME_ICON_W;
            this.wSpeed = TIME_ICON_W;
            float fixed = wDist + wCred + wSup + wShip + wPing + wPause + wSpeed;
            float flex = Math.max(120f, innerW - fixed);
            float statusW = Math.min(Math.max(76f, Math.round(flex * 0.25f)), flex * 0.32f);
            float playerW = Math.round((flex - statusW) * 0.64f);
            float locW = Math.max(36f, flex - statusW - playerW);
            this.wPlayer = playerW;
            this.wStatus = statusW;
            this.wLoc = locW;

            this.xPlayer = padX;
            this.xStatus = xPlayer + wPlayer;
            this.xPause = xStatus + wStatus;
            this.xSpeed = xPause + wPause;
            this.xLoc = xSpeed + wSpeed;
            this.xDist = xLoc + wLoc;
            this.xCred = xDist + wDist;
            this.xSup = xCred + wCred;
            this.xShip = xSup + wSup;
            this.xPing = xShip + wShip;
        }

        /** Content-sized layout: explicit column widths (see {@link #computeContentColumnLayout}). */
        ColumnLayout(boolean showLatency, float wPlayer, float wStatus, float wLoc, float wDist,
                     float wCred, float wSup, float wShip, float wPing) {
            this.showLatency = showLatency;
            this.minBtnW = 16f;
            this.wPlayer = wPlayer;
            this.wStatus = wStatus;
            this.wLoc = wLoc;
            this.wDist = wDist;
            this.wCred = wCred;
            this.wSup = wSup;
            this.wShip = wShip;
            this.wPing = showLatency ? wPing : 0f;
            this.wPause = TIME_ICON_W;
            this.wSpeed = TIME_ICON_W;
            this.xPlayer = padX;
            this.xStatus = xPlayer + wPlayer;
            this.xPause = xStatus + wStatus;
            this.xSpeed = xPause + wPause;
            this.xLoc = xSpeed + wSpeed;
            this.xDist = xLoc + wLoc;
            this.xCred = xDist + wDist;
            this.xSup = xCred + wCred;
            this.xShip = xSup + wSup;
            this.xPing = xShip + wShip;
            float right = showLatency ? this.xPing + this.wPing : this.xShip + this.wShip;
            this.minBtnX = right + 6f;
        }
    }

    // ------------------------------------------------------------------ dynamic content-sized columns

    /** Measures rendered text width in the Players HUD font; implementations may return a negative value when unavailable. */
    public interface TextWidth {
        float width(String text);
    }

    /** Horizontal slack added to each text column beyond its widest header/cell text. */
    public static final float COL_TEXT_PAD = 10f;
    /** Gap between the last column and the minimize button, plus the button's right margin. */
    private static final float PANEL_RIGHT_CHROME = 6f + 16f + 6f;

    /** Headless-safe fallback width estimate for the small HUD font (used when no font measurement is available). */
    public static float estimateTextWidth(String text) {
        if (text == null || text.isEmpty()) return 0f;
        float w = 0f;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == ' ') w += 3.5f;
            else if ("iljI.,:;'|!".indexOf(c) >= 0) w += 3.2f;
            else if (Character.isUpperCase(c) || "mwMW@".indexOf(c) >= 0) w += 7.6f;
            else if (Character.isDigit(c)) w += 6.3f;
            else w += 5.9f;
        }
        return w;
    }

    private static float measure(TextWidth tw, String text) {
        if (tw != null) {
            try {
                float w = tw.width(text == null ? "" : text);
                if (w >= 0f && !Float.isNaN(w) && !Float.isInfinite(w) && (w > 0f || text == null || text.isEmpty())) return w;
            } catch (Throwable ignored) {}
        }
        return estimateTextWidth(text);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** Pure: panel width produced by a content-sized column layout. */
    public static float contentPanelWidth(ColumnLayout lay) {
        return lay.minBtnX + PANEL_RIGHT_CHROME;
    }

    /**
     * Dynamic content-sized column layout: each text column is as wide as its widest header or visible cell
     * (plus icon space and padding), clamped to sensible per-column min/max, and the whole panel is clamped
     * to the screen. {@code tw} measures text in the HUD font; null falls back to {@link #estimateTextWidth}.
     */
    public static ColumnLayout computeContentColumnLayout(List<PlayerRow> rows, boolean showLatency, float screenW, TextWidth tw) {
        float player = measure(tw, "Player");
        float status = measure(tw, "Status");
        float loc = measure(tw, "Location");
        float dist = 16f; // dotted-line distance icon header
        float cred = measure(tw, "$") + 2f;
        float sup = measure(tw, "Supplies");
        float ship = 16f; // ship icon header
        float ping = showLatency ? measure(tw, "Ping") : 0f;
        float span = 0f;
        if (rows != null) {
            for (PlayerRow r : rows) {
                if (r == null) continue;
                if (isHostDisconnectStatusRow(r)) {
                    span = Math.max(span, measure(tw, r.name));
                    continue;
                }
                if ("_waiting".equals(r.peerId)) continue;
                player = Math.max(player, nameIndent(r) + measure(tw, rowNameText(r)));
                status = Math.max(status, measure(tw, clip(displayStatusText(r), 12)));
                loc = Math.max(loc, measure(tw, clip(splitLocation(r.locationLine), 12)));
                dist = Math.max(dist, measure(tw, clip(r.distanceText, 8)));
                cred = Math.max(cred, measure(tw, clip(r.credits >= 0L ? formatCredits(r.credits) : "--", 6)));
                sup = Math.max(sup, measure(tw, clip(formatSuppliesCell(r), 14)));
                ship = Math.max(ship, measure(tw, clip(r.ships >= 0 ? Integer.toString(r.ships) : "--", 3)));
                if (showLatency) ping = Math.max(ping, measure(tw, clip(compactPing(r.latencyLine), 7)));
            }
        }
        float wPlayer = clamp(player + COL_TEXT_PAD, 70f, 250f);
        float wStatus = clamp(status + COL_TEXT_PAD, 56f, 150f);
        float wLoc = clamp(loc + COL_TEXT_PAD, 56f, 210f);
        float wDist = clamp(dist + COL_TEXT_PAD, 40f, 90f);
        float wCred = clamp(cred + COL_TEXT_PAD, 30f, 70f);
        float wSup = clamp(sup + COL_TEXT_PAD, 56f, 110f);
        float wShip = clamp(ship + COL_TEXT_PAD, 26f, 44f);
        float wPing = showLatency ? clamp(ping + COL_TEXT_PAD, 36f, 70f) : 0f;

        float chrome = 8f + PANEL_RIGHT_CHROME + TIME_ICON_W * 2f;
        float fixed = wDist + wCred + wSup + wShip + wPing;
        float maxPanel = screenW > 64f ? screenW - MARGIN_RIGHT * 2f : PANEL_WIDTH;
        float avail = maxPanel - chrome - fixed;
        float flex = wPlayer + wStatus + wLoc;
        if (flex > avail && avail > 0f) {
            // Shrink the flexible text columns proportionally, never below their minimums.
            float minP = 60f, minS = 48f, minL = 44f;
            float over = flex - avail;
            float room = (wPlayer - minP) + (wStatus - minS) + (wLoc - minL);
            float k = room > 0f ? Math.min(1f, over / room) : 1f;
            wPlayer -= (wPlayer - minP) * k;
            wStatus -= (wStatus - minS) * k;
            wLoc -= (wLoc - minL) * k;
        }
        ColumnLayout lay = new ColumnLayout(showLatency, wPlayer, wStatus, wLoc, wDist, wCred, wSup, wShip, wPing);
        if (span > 0f) {
            float need = span + COL_TEXT_PAD - (lay.minBtnX - lay.xPlayer - 4f);
            if (need > 0f && contentPanelWidth(lay) + need <= maxPanel) {
                lay = new ColumnLayout(showLatency, wPlayer + need, wStatus, wLoc, wDist, wCred, wSup, wShip, wPing);
            }
        }
        int n = rows == null ? 0 : rows.size();
        float summary = measure(tw, summaryLine(n, 0)) + COL_TEXT_PAD;
        float have = lay.minBtnX - lay.xPlayer - 4f;
        if (summary > have && contentPanelWidth(lay) + (summary - have) <= maxPanel) {
            lay = new ColumnLayout(showLatency, wPlayer + (lay.wPlayer - wPlayer) + (summary - have), wStatus, wLoc, wDist, wCred, wSup, wShip, wPing);
        }
        return lay;
    }

    /** Panel bounds using the dynamic content-sized width for the given rows. */
    public static PanelBounds computeContentPanelBounds(float screenW, float screenH, List<PlayerRow> rows,
                                                        boolean showLatency, TextWidth tw) {
        ColumnLayout lay = computeContentColumnLayout(rows, showLatency, screenW, tw);
        int rows_ = Math.max(1, rows == null ? 0 : rows.size());
        float rowH = showLatency ? ROW_HEIGHT : ROW_HEIGHT_COMPACT;
        float maxPanel = Math.max(200f, screenW - MARGIN_RIGHT * 2f);
        float w = Math.min(contentPanelWidth(lay), maxPanel);
        float h = HEADER_HEIGHT + COL_HEADER_HEIGHT + rows_ * rowH + FOOTER_HEIGHT + PAD_TOP_BOTTOM;
        float maxH = Math.max(COL_HEADER_HEIGHT + rowH, screenH * 0.50f);
        if (h > maxH) h = maxH;
        float x = Math.max(MARGIN_RIGHT, screenW - w - MARGIN_RIGHT);
        float y = Math.max(10f, screenH - h - MARGIN_TOP);
        return new PanelBounds(x, y, w, h);
    }

    /** Pure summary snapshot of a player's fleet/empire. */
    public static final class ScoreSummary {
        public final long credits;
        public final int ships;
        public final int colonies;
        public ScoreSummary(long credits, int ships, int colonies) {
            this.credits = Math.max(0L, credits);
            this.ships = Math.max(0, ships);
            this.colonies = Math.max(0, colonies);
        }
    }

    private static final MultiplayerHudPanel INSTANCE = new MultiplayerHudPanel();
    public static MultiplayerHudPanel get() { return INSTANCE; }

    private UIPanelAPI attachedTo;
    private CustomPanelAPI panel;
    private CustomPanelAPI tooltipPanel;
    private CustomPanelAPI tetherLayer;
    /** 0.9.0: Host-only kick confirmation overlay. */
    private CustomPanelAPI kickPromptPanel;
    private String pendingKickPeerId = null;
    private String pendingKickName = null;
    private boolean pendingKickBlockRejoin = false;
    private String lastSignature = "";
    private PartnerFleetRegistry activeRegistry = null;
    private String activeTooltipText = null;
    private float activeTooltipCenterX = 0f;
    private float activeTooltipTopY = 0f;
    private boolean failed = false;

    private MultiplayerHudPanel() {}

    /** Pure: should the top-right Multiplayer HUD panel be visible right now? */
    public static boolean shouldShowHud(boolean enabled, boolean linked, boolean inCampaign,
                                        boolean dialogOpen, boolean menuOpen, boolean coreTabOpen,
                                        boolean inCombat) {
        return enabled && linked && inCampaign && !dialogOpen && !menuOpen && !coreTabOpen && !inCombat;
    }

    /** Pure: computes the top-right HUD panel bounds so it fits cleanly at 100%, 125% and 150% UI scaling. */
    public static PanelBounds computePanelBounds(float screenW, float screenH, int playerCount, boolean showLatency) {
        return computePanelBounds(screenW, screenH, playerCount, showLatency, false);
    }

    public static PanelBounds computePanelBounds(float screenW, float screenH, int playerCount, boolean showLatency, boolean minimized) {
        if (minimized) {
            float x = Math.max(MARGIN_RIGHT, screenW - MINIMIZED_SIZE - MARGIN_RIGHT);
            float y = Math.max(10f, screenH - MINIMIZED_SIZE - MARGIN_TOP);
            return new PanelBounds(x, y, MINIMIZED_SIZE, MINIMIZED_SIZE);
        }
        int rows = Math.max(1, playerCount);
        float rowH = showLatency ? ROW_HEIGHT : ROW_HEIGHT_COMPACT;
        float w = Math.min(PANEL_WIDTH, Math.max(320f, screenW - MARGIN_RIGHT * 2f));
        float h = HEADER_HEIGHT + COL_HEADER_HEIGHT + rows * rowH + FOOTER_HEIGHT + PAD_TOP_BOTTOM;
        float maxH = Math.max(COL_HEADER_HEIGHT + rowH, screenH * 0.50f);
        if (h > maxH) h = maxH;
        float x = Math.max(MARGIN_RIGHT, screenW - w - MARGIN_RIGHT);
        float y = Math.max(10f, screenH - h - MARGIN_TOP);
        return new PanelBounds(x, y, w, h);
    }

    /** Pure: computes the 8-column layout for a given panel width. */
    public static ColumnLayout computeColumnLayout(float panelWidth, boolean showLatency) {
        return new ColumnLayout(panelWidth, showLatency);
    }

    /**
     * Pure: hit-tests a pointer coordinate relative to the top-left of the expanded panel
     * (localX from left edge, localTopY downward from top edge) and returns the column tooltip text,
     * or null if not over any heading or toggle.
     */
    public static String hitTestHeaderTooltip(float localX, float localTopY, ColumnLayout lay) {
        if (lay == null) return null;
        if (localTopY < HEADER_HEIGHT || localTopY > HEADER_HEIGHT + COL_HEADER_HEIGHT + 6f) return null;
        if (localX >= lay.minBtnX && localX <= lay.minBtnX + lay.minBtnW + 4f) return "Minimize player list";
        if (localX >= lay.xPlayer && localX < lay.xStatus) return "Player";
        if (localX >= lay.xStatus && localX < lay.xPause) return "Status";
        if (localX >= lay.xPause && localX < lay.xSpeed) return "Pause requests and who is ready to resume";
        if (localX >= lay.xSpeed && localX < lay.xLoc) return "Who is holding Shift to speed up";
        if (localX >= lay.xLoc && localX < lay.xDist) return "Location (green = hosting local area)";
        if (localX >= lay.xDist && localX < lay.xCred) return "Distance from your fleet";
        if (localX >= lay.xCred && localX < lay.xSup) return "Credits";
        if (localX >= lay.xSup && localX < lay.xShip) return "Supplies (days left)";
        if (localX >= lay.xShip && localX < (lay.showLatency ? lay.xPing : lay.minBtnX)) return "Ships in fleet";
        if (lay.showLatency && localX >= lay.xPing && localX < lay.minBtnX) return "Ping";
        return null;
    }

    /** Pure: strips trailing " Star System" / "Star System" from star-system names so they never wrap. */
    public static String stripStarSystemSuffix(String locName) {
        if (locName == null) return "";
        String s = locName.trim();
        if (s.endsWith(" Star System")) s = s.substring(0, s.length() - " Star System".length()).trim();
        else if (s.endsWith("Star System") && s.length() > "Star System".length()) {
            s = s.substring(0, s.length() - "Star System".length()).trim();
        }
        return s.isEmpty() ? locName.trim() : s;
    }

    /**
     * Pure: formats credits compactly so values NEVER wrap onto a second line at any UI scaling.
     * Examples: 125,000,000 -> "125M", 1,250,000 -> "1.3M", 996,600 -> "997K",
     *           100,000 -> "100K", 48,500 -> "48.5K", 850 -> "850".
     */
    public static String formatCredits(long credits) {
        if (credits < 0L) credits = 0L;
        if (credits >= 100_000_000L) {
            return Math.round(credits / 1_000_000.0) + "M";
        }
        if (credits >= 1_000_000L) {
            long tenths = Math.round(credits / 100_000.0);
            if (tenths >= 1000L) return (tenths / 10L) + "M";
            return (tenths / 10L) + "." + (tenths % 10L) + "M";
        }
        if (credits >= 100_000L) {
            long k = Math.round(credits / 1_000.0);
            if (k >= 1000L) return "1.0M";
            return k + "K";
        }
        if (credits >= 10_000L) {
            long tenths = Math.round(credits / 100.0);
            if (tenths >= 1000L) return "100K";
            return (tenths / 10L) + "." + (tenths % 10L) + "K";
        }
        return formatWithCommas((int) credits);
    }

    /** Pure: formats just the distance text ("Nearby", "6,954 u", "1.2 ly", or "--"). */
    public static String formatDistanceOnly(boolean partnerInHyperspace, boolean sameLocation, float distanceUnits) {
        if (Float.isNaN(distanceUnits) || Float.isInfinite(distanceUnits) || distanceUnits < 0f) {
            return "--";
        }
        if (sameLocation && !partnerInHyperspace) {
            int u = Math.round(distanceUnits);
            if (u < 300) return "Nearby";
            return formatWithCommas(u) + " u";
        }
        float ly = distanceUnits / UNITS_PER_LY;
        if (ly < 0.1f) return "<0.1 ly";
        int tenths = Math.round(ly * 10f);
        return (tenths / 10) + "." + (tenths % 10) + " ly";
    }

    /** Pure: formats location and distance together (retained for back-compat / tests). */
    public static String formatLocationDistance(String partnerLocName, boolean partnerInHyperspace,
                                                boolean sameLocation, float distanceUnits) {
        String loc = (partnerLocName == null || partnerLocName.isEmpty())
                ? (partnerInHyperspace ? "Hyperspace" : "Unknown")
                : (partnerInHyperspace ? "Hyperspace" : stripStarSystemSuffix(partnerLocName));
        String dist = formatDistanceOnly(partnerInHyperspace, sameLocation, distanceUnits);
        return "--".equals(dist) ? loc : (loc + " - " + dist);
    }

    /** Pure: extracts just the clean location name from a combined "Corvus - 6,954 u" string. */
    public static String splitLocation(String locLine) {
        if (locLine == null || locLine.isEmpty()) return "";
        int i = locLine.lastIndexOf(" - ");
        String sys = i < 0 ? locLine : locLine.substring(0, i);
        return stripStarSystemSuffix(sys);
    }

    /** Pure: extracts just the distance portion from a combined "Corvus - 6,954 u" string, or "--". */
    public static String splitDistance(String locLine) {
        if (locLine == null || locLine.isEmpty()) return "--";
        int i = locLine.lastIndexOf(" - ");
        if (i < 0) return "--";
        String d = locLine.substring(i + 3).trim();
        return d.isEmpty() ? "--" : d;
    }

    public static String statusTag(boolean inBattle, boolean following) {
        if (inBattle) return "In Battle";
        if (following) return "Following";
        return "";
    }

    public static Color latencyColor(ConnectionQuality.Level level) {
        if (level == ConnectionQuality.Level.SLOW) return new Color(250, 100, 90);
        if (level == ConnectionQuality.Level.RELAY) return new Color(255, 190, 85);
        return new Color(145, 205, 220);
    }

    public static Color statusTagColor(boolean inBattle, boolean following) {
        if (inBattle) return new Color(255, 130, 85);
        if (following) return new Color(110, 235, 205);
        return new Color(155, 185, 200);
    }


    // ------------------------------------------------------------------ Milestone H: Supplies column & player colours

    /** Supply level for the colour-coded Supplies column. */
    public enum SupplyLevel { UNKNOWN, PLENTY, LOW, SHORT, CRITICAL }

    public static final Color SUPPLY_PLENTY_COLOR = new Color(120, 230, 130);
    public static final Color SUPPLY_LOW_COLOR = new Color(240, 230, 100);
    public static final Color SUPPLY_SHORT_COLOR = new Color(255, 165, 70);
    public static final Color SUPPLY_CRITICAL_COLOR = new Color(255, 85, 75);
    public static final Color SUPPLY_UNKNOWN_COLOR = new Color(150, 170, 180);
    /** Plenty above 60 days, low from 30 to 60, short from 15 to 30, critical below 15 days of supplies. */
    public static final float SUPPLY_PLENTY_DAYS = 60f;
    public static final float SUPPLY_LOW_DAYS = 30f;
    public static final float SUPPLY_SHORT_DAYS = 15f;

    /**
     * Pure: days of supplies left for a row. Uses the synced days when known; otherwise estimates from the
     * synced supply ratio (days / 30-day reserve) for players on an older version; -1 when unknown.
     */
    public static float rowSupplyDays(PlayerRow r) {
        if (r == null) return -1f;
        if (Float.isFinite(r.supplyDays) && r.supplyDays >= 0f) return r.supplyDays;
        if (Float.isFinite(r.supplyRatio) && r.supplyRatio >= 0f) {
            if (r.supplyRatio >= 1f) return SUPPLY_PLENTY_DAYS + 1f;
            return r.supplyRatio * com.makethefuture.multiplayer.net.MultiplayerQolProtocol.SUPPLY_RESERVE_DAYS;
        }
        if (Float.isFinite(r.supplies) && r.supplies == 0f) return 0f;
        return -1f;
    }

    /** Pure: supply level from days of supplies left. */
    public static SupplyLevel supplyLevel(float days) {
        if (!Float.isFinite(days) || days < 0f) return SupplyLevel.UNKNOWN;
        if (days > SUPPLY_PLENTY_DAYS) return SupplyLevel.PLENTY;
        if (days >= SUPPLY_LOW_DAYS) return SupplyLevel.LOW;
        if (days >= SUPPLY_SHORT_DAYS) return SupplyLevel.SHORT;
        return SupplyLevel.CRITICAL;
    }

    /** Pure: Supplies column colour, green -> yellow -> orange -> red as supplies run lower. */
    public static Color suppliesColor(PlayerRow r) {
        switch (supplyLevel(rowSupplyDays(r))) {
            case PLENTY: return SUPPLY_PLENTY_COLOR;
            case LOW: return SUPPLY_LOW_COLOR;
            case SHORT: return SUPPLY_SHORT_COLOR;
            case CRITICAL: return SUPPLY_CRITICAL_COLOR;
            default: return SUPPLY_UNKNOWN_COLOR;
        }
    }

    private static String compactSupplyCount(float supplies) {
        int n = Math.round(supplies);
        if (n < 1000) return Integer.toString(n);
        if (n < 10_000) {
            int tenths = Math.round(n / 100f);
            if (tenths >= 100) return "10K";
            return (tenths / 10) + "." + (tenths % 10) + "K";
        }
        if (n < 1_000_000) return Math.round(n / 1000f) + "K";
        return Math.round(n / 1_000_000f) + "M";
    }

    private static String compactDays(float days) {
        if (days >= com.makethefuture.multiplayer.net.MultiplayerQolProtocol.SUPPLY_DAYS_UNLIMITED) return "99+d";
        int d = (int) Math.floor(days);
        if (d > 99) return "99+d";
        return d + "d";
    }

    /**
     * Pure: Supplies cell text in the "count (days)" format, e.g. "40 (18d)". Days are rounded down so the
     * column never overstates how long supplies last. Falls back to just "18d" when the count is unknown,
     * just the count when days are unknown, and "--" when nothing is known.
     */
    public static String formatSuppliesCell(PlayerRow r) {
        if (r == null) return "--";
        float days = rowSupplyDays(r);
        boolean haveDays = Float.isFinite(days) && days >= 0f;
        boolean haveCount = Float.isFinite(r.supplies) && r.supplies >= 0f;
        if (haveCount && haveDays) return compactSupplyCount(r.supplies) + " (" + compactDays(days) + ")";
        if (haveDays) return compactDays(days);
        if (haveCount) return compactSupplyCount(r.supplies);
        return "--";
    }

    /** Pure: hover tooltip for a row's Supplies cell. */
    public static String suppliesTooltip(PlayerRow r) {
        if (r == null) return null;
        float days = rowSupplyDays(r);
        String who = r.isLocal ? "Your fleet" : r.name;
        if (!Float.isFinite(days) || days < 0f) {
            if (Float.isFinite(r.supplies) && r.supplies >= 0f) return who + ": " + Math.round(r.supplies) + " supplies";
            return who + ": supplies unknown";
        }
        String count = Float.isFinite(r.supplies) && r.supplies >= 0f ? Math.round(r.supplies) + " supplies, " : "";
        String left = days >= com.makethefuture.multiplayer.net.MultiplayerQolProtocol.SUPPLY_DAYS_UNLIMITED
                ? "no daily supply use" : "about " + (int) Math.floor(days) + " days of supplies left";
        return who + ": " + count + left;
    }

    /** Pure: name colour for a Players HUD row. Player colours when enabled, otherwise the plain local/teammate colours. */
    public static Color rowNameColor(PlayerRow r) {
        if (r == null) return PEER_NAME_COLOR;
        if (!"_waiting".equals(r.peerId) && MultiplayerConfig.get().isColorCodePlayers()) {
            Color c = PlayerColors.colorForPeer(r.peerId);
            if (c != null) return c;
        }
        return r.isLocal ? SELF_NAME_COLOR : PEER_NAME_COLOR;
    }

    /** Pure: formats a player's activity status into a subtle, plain-English cue. */
    public static String formatPartnerStatusCue(String rawStatus, boolean inBattle, boolean following, boolean riding) {
        if (inBattle || LocalFleetState.IN_COMBAT.equalsIgnoreCase(rawStatus)) return "In Battle";
        if (riding) return "Riding";
        if (following) return "Following";
        if (LocalFleetState.IN_MARKET.equalsIgnoreCase(rawStatus)) return "In Market";
        if (LocalFleetState.IN_DIALOG.equalsIgnoreCase(rawStatus)) return "In Dialogue";
        if (LocalFleetState.REFITTING.equalsIgnoreCase(rawStatus)) return "Refitting";
        if (LocalFleetState.PAUSED.equalsIgnoreCase(rawStatus)) return "Paused";
        if (LocalFleetState.IN_MENU.equalsIgnoreCase(rawStatus)) return "In Menu";
        return "";
    }

    /** Pure: should this Player List row show the Host-only red × kick button? */
    public static boolean shouldShowKickButton(PlayerRow row, boolean localIsHost) {
        return localIsHost && row != null && !row.isLocal
                && row.peerId != null && !row.peerId.isEmpty()
                && !"_waiting".equals(row.peerId)
                && !MultiplayerSession.HOST_PEER_ID.equals(row.peerId);
    }

    /** Pure: returns the guest row index if the pointer is over that row's Host-only × kick button, or -1. */
    public static int hitTestKickButtonRow(float localX, float localTopY, ColumnLayout lay,
                                           List<PlayerRow> rows, boolean localIsHost) {
        if (!localIsHost || lay == null || rows == null || rows.isEmpty()) return -1;
        if (localX < lay.minBtnX - 2f || localX > lay.minBtnX + lay.minBtnW + 4f) return -1;
        float rowsTop = rowsTopOffset();
        if (localTopY < rowsTop) return -1;
        int idx = (int) ((localTopY - rowsTop) / ROW_HEIGHT);
        if (idx < 0 || idx >= rows.size()) return -1;
        return shouldShowKickButton(rows.get(idx), true) ? idx : -1;
    }

    /** Display text for the Status cell: shows compact warning badges (SOS / FUEL) or subtle activity cues.
     *  Milestone H: low supplies are shown by the colour-coded Supplies column, never as a "SUP" tag. */
    public static String displayStatusText(PlayerRow r) {
        if (r == null) return "Ready";
        String badge = com.makethefuture.multiplayer.net.MultiplayerQolProtocol.formatAlertBadges(r.distress, r.fuelRatio, -1f);
        if (!badge.isEmpty()) return badge;
        if (r.statusTag != null && !r.statusTag.isEmpty()) return r.statusTag;
        return "Ready";
    }

    /** Display color for the Status cell, highlighting distress in red-orange, low fuel in amber, and subtle activity cues. */
    public static Color displayStatusColor(PlayerRow r) {
        if (r == null) return statusTagColor(false, false);
        if (r.distress) return DISTRESS_ALERT_COLOR;
        if ("In Market".equals(r.statusTag) || "In Dialogue".equals(r.statusTag)) return new Color(210, 200, 145);
        if ("Riding".equals(r.statusTag)) return new Color(145, 225, 255);
        if (com.makethefuture.multiplayer.net.MultiplayerQolProtocol.isLowFuel(r.fuelRatio)) {
            return RESOURCE_ALERT_COLOR;
        }
        return statusTagColor(r.inBattle, r.following);
    }

    /** Pure: returns the 0-based player row index under (localX, localTopY), or -1 if not over a player row. */
    public static int hitTestPlayerRowIndex(float localX, float localTopY, ColumnLayout lay, int rowCount) {
        if (lay == null || rowCount <= 0) return -1;
        float topY = rowsTopOffset();
        if (localTopY < topY) return -1;
        int idx = (int) Math.floor((localTopY - topY) / ROW_HEIGHT);
        if (idx < 0 || idx >= rowCount) return -1;
        if (localX < lay.xPlayer || localX >= lay.xLoc) return -1;
        return idx;
    }

    /** Pure: true when a pointer position is over the clickable Player Name cell of a row. */
    public static boolean isOverPlayerNameCell(float localX, ColumnLayout lay) {
        return lay != null && localX >= lay.xPlayer && localX < lay.xStatus;
    }

    /** Pure: hover tooltip for a player row (click-to-navigate hint + any low-fuel/supply/distress alert details). */
    public static String playerRowHoverTooltip(PlayerRow r, boolean overNameCell) {
        return playerRowHoverTooltip(r, overNameCell, false, "");
    }

    /** Pure: plain-English role label for the 3-icon role system ("Host", "Own Fleet", or "Ride-Along"). */
    public static String roleLabel(PlayerRow r) {
        if (r == null) return "";
        if (isRiderRow(r)) return "Ride-Along";
        if (isRoomHost(r)) return "Host";
        return "Own Fleet";
    }

    /** Pure: hover tooltip for a player row, including plain-English role + click-to-navigate/trade hint + alerts. */
    public static String playerRowHoverTooltip(PlayerRow r, boolean overNameCell, boolean localIsRider, String localRiderOf) {
        if (r == null || "_waiting".equals(r.peerId)) return null;
        String role = roleLabel(r);
        String alert = com.makethefuture.multiplayer.net.MultiplayerQolProtocol.formatAlertTooltip(r.name, r.distress, r.fuelRatio, r.supplyRatio);
        if (!r.isLocal && overNameCell) {
            if (localIsRider) {
                if (com.makethefuture.multiplayer.net.SharedFleetProtocol.riderMayOpenPartnerMenu(r.peerId, r.riderOf, localRiderOf)) {
                    String action = role + " — Click to trade with " + r.name;
                    return alert.isEmpty() ? action : (action + " (" + alert + ")");
                }
                return alert.isEmpty() ? (r.name + " (" + role + ")") : (role + " — " + alert);
            }
            String nav = role + " — Click to set course to " + r.name;
            return alert.isEmpty() ? nav : (nav + " (" + alert + ")");
        }
        if (overNameCell) {
            return alert.isEmpty() ? (r.name + " (" + role + ")") : (r.name + " (" + role + ") — " + alert);
        }
        return alert.isEmpty() ? null : alert;
    }

    /** Lays in a native Starsector course to a remote teammate (stand-in fleet if same location, else star system / hyperspace). */
    public static boolean navigateToPeer(SectorAPI sector, MultiplayerSession session,
                                         PartnerFleetRegistry registry, String peerId) {
        if (sector == null || session == null || peerId == null || peerId.isEmpty() || "_waiting".equals(peerId)) {
            return false;
        }
        try {
            String riderOf = session.getPeerRiderOf(peerId);
            String effectivePeerId = com.makethefuture.multiplayer.net.RiderProtocol.effectiveNavigateTargetPeer(
                    peerId, riderOf, session.getMyPeerId());
            if (effectivePeerId.isEmpty()) {
                CampaignUIAPI ui = sector.getCampaignUI();
                if (ui != null) {
                    MultiplayerChatUI.recordSystemNotice(session.displayNameForPeer(peerId) + " is riding in your fleet.");
                    ui.addMessage(session.displayNameForPeer(peerId) + " is riding in your fleet.", Misc.getHighlightColor());
                }
                return false;
            }
            peerId = effectivePeerId;
            CampaignFleetAPI me = sector.getPlayerFleet();
            LocationAPI myLoc = me == null ? null : me.getContainingLocation();
            PartnerFleetController pfc = registry == null ? null : registry.getForPeer(peerId);
            CampaignFleetAPI standIn = pfc == null ? null : pfc.getFleet();
            boolean standInAlive = standIn != null && standIn.isAlive() && standIn.getContainingLocation() != null;

            String peerLocId = "";
            float px = 0f, py = 0f;
            String peerName = session.displayNameForPeer(peerId);
            if (pfc != null && pfc.getLastState() != null) {
                peerLocId = pfc.getLastState().get("loc", "");
                px = pfc.getLastState().getFloat("x", 0f);
                py = pfc.getLastState().getFloat("y", 0f);
            }
            if (peerLocId.isEmpty()) {
                for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                    if (peerId.equals(rp.id)) {
                        peerLocId = rp.locationId;
                        px = rp.x;
                        py = rp.y;
                        if (rp.name != null && !rp.name.isEmpty()) peerName = rp.name;
                        break;
                    }
                }
            }

            LocationAPI targetLoc = standInAlive ? standIn.getContainingLocation()
                    : PartnerFleetController.resolveLocation(sector, peerLocId);
            boolean sameLocation = myLoc != null && targetLoc != null && myLoc == targetLoc;
            boolean isStarSys = targetLoc instanceof com.fs.starfarer.api.campaign.StarSystemAPI;
            boolean isHyper = targetLoc != null && targetLoc.isHyperspace();
            com.makethefuture.multiplayer.net.MultiplayerQolProtocol.NavigateTargetKind kind =
                    com.makethefuture.multiplayer.net.MultiplayerQolProtocol.resolveNavigateTargetKind(sameLocation, standInAlive, isStarSys, isHyper);

            SectorEntityToken target = null;
            if (kind == com.makethefuture.multiplayer.net.MultiplayerQolProtocol.NavigateTargetKind.STAND_IN_FLEET) {
                target = standIn;
            } else if (kind == com.makethefuture.multiplayer.net.MultiplayerQolProtocol.NavigateTargetKind.STAR_SYSTEM_ANCHOR) {
                com.fs.starfarer.api.campaign.StarSystemAPI sys = (com.fs.starfarer.api.campaign.StarSystemAPI) targetLoc;
                target = sys.getHyperspaceAnchor() != null ? sys.getHyperspaceAnchor() : sys.getCenter();
            } else if (kind == com.makethefuture.multiplayer.net.MultiplayerQolProtocol.NavigateTargetKind.HYPERSPACE_POINT) {
                LocationAPI hyper = sector.getHyperspace();
                if (hyper != null) target = hyper.createToken(px, py);
            }
            if (target == null) return false;
            sector.layInCourseFor(target);
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                String locLabel = isStarSys ? stripStarSystemSuffix(targetLoc.getName())
                        : (isHyper ? "Hyperspace" : "");
                String msg = locLabel.isEmpty() || sameLocation
                        ? "Course set to " + peerName + "."
                        : "Course set to " + peerName + " in " + locLabel + ".";
                MultiplayerChatUI.recordSystemNotice(msg);
                ui.addMessage(msg, Misc.getHighlightColor());
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not set course to teammate", e);
            return false;
        }
    }

    public static Color locationColor(boolean isAuthority) {
        return isAuthority ? AUTHORITY_LOC_COLOR : NORMAL_LOC_COLOR;
    }

    private static String formatWithCommas(int n) {
        String s = Integer.toString(n);
        if (s.length() <= 3) return s;
        StringBuilder sb = new StringBuilder();
        int rem = s.length() % 3;
        if (rem > 0) sb.append(s, 0, rem);
        for (int i = rem; i < s.length(); i += 3) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s, i, i + 3);
        }
        return sb.toString();
    }

    /** Called every frame from MultiplayerCampaignScript. */
    public void tick(SectorAPI sector, MultiplayerSession session, PartnerFleetRegistry registry) {
        this.activeRegistry = registry;
        tick(sector, session, (PartnerFleetController) null);
    }

    /** Called every frame from MultiplayerCampaignScript. */
    public void tick(SectorAPI sector, MultiplayerSession session, PartnerFleetController partner) {
        try {
            boolean inCampaign = Global.getCurrentState() == GameState.CAMPAIGN;
            boolean inCombat = Global.getCurrentState() == GameState.COMBAT;
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            boolean dialogOpen = ui != null && (ui.isShowingDialog() || ui.getCurrentInteractionDialog() != null);
            boolean menuOpen = ui != null && ui.isShowingMenu();
            boolean coreTabOpen = ui != null && ui.getCurrentCoreTab() != null;

            boolean showBattleVisual = LiveCombatController.get().getPhase() == LiveCombatController.Phase.CAN_JOIN
                    && !LiveCombatController.get().isPvp();
            boolean showTether = inCampaign && !dialogOpen && !menuOpen && !coreTabOpen && !inCombat
                    && session != null && session.isLinked()
                    && (FollowPartnerController.get().shouldShowTether() || showBattleVisual);
            if (showTether) ensureTetherLayer();
            else removeTetherLayer();

            MultiplayerConfig cfg = MultiplayerConfig.get();
            boolean showSession = session != null && (session.isLinked() || session.isHosting());
            // Host disconnect grace window: keep the Player List visible with the reconnecting status row.
            boolean graceStatus = false;
            try { graceStatus = RiderHostDisconnectController.get().shouldShowDisconnectStatus(); } catch (RuntimeException ignored) {}
            if (graceStatus) showSession = true;
            boolean show = shouldShowHud(cfg.isShowHudPanel(), showSession,
                    inCampaign, dialogOpen, menuOpen, coreTabOpen, inCombat);
            if (!show) {
                removePanel();
                return;
            }
            UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) return;
            if (panel != null && attachedTo != screen) removePanel();

            boolean minimized = cfg.isHudMinimized();
            if (minimized) {
                String sig = "MIN";
                if (panel == null || !sig.equals(lastSignature)) {
                    rebuildMinimizedPanel(screen, sig);
                }
                return;
            }

            ScoreSummary localSummary = captureLocalSummary(sector);
            List<PlayerRow> rows = buildRows(sector, session, partner, localSummary);
            if (graceStatus) rows.add(hostDisconnectStatusRow());
            String sig = signatureOf(rows, cfg.isShowConnectionQuality());
            if (panel == null || !sig.equals(lastSignature)) {
                rebuildPanel(screen, rows, cfg.isShowConnectionQuality(), sig);
            }
        } catch (RuntimeException e) {
            if (!failed) log.warn("Multiplayer: HUD panel error", e);
            failed = true;
            removePanel();
        }
    }

    public void hide() {
        removePanel();
        removeTetherLayer();
    }

    static ScoreSummary captureLocalSummary(SectorAPI sector) {
        long credits = 0L;
        int ships = 0;
        int colonies = 0;
        try {
            CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            if (me != null) {
                if (me.getCargo() != null && me.getCargo().getCredits() != null) {
                    credits = Math.round(me.getCargo().getCredits().get());
                }
                if (me.getFleetData() != null) {
                    ships = me.getFleetData().getNumMembers();
                }
            }
            if (sector != null && sector.getEconomy() != null) {
                for (MarketAPI m : sector.getEconomy().getMarketsCopy()) {
                    if (m != null && m.isPlayerOwned()) colonies++;
                }
            }
        } catch (RuntimeException ignored) {}
        return new ScoreSummary(credits, ships, colonies);
    }

    /** True for the synthetic Player List row shown while a guest waits for the Host to come back. */
    public static boolean isHostDisconnectStatusRow(PlayerRow r) {
        return r != null && RiderHostDisconnectController.PLAYER_LIST_STATUS.equals(r.name);
    }

    /** Width available to the reconnecting status text: the whole row up to the minimize button. */
    public static float hostDisconnectStatusSpanWidth(ColumnLayout lay) {
        return Math.max(lay.wPlayer, lay.minBtnX - lay.xPlayer - 4f);
    }

    /** Player List status row shown while a guest waits for the Host to come back. */
    public static PlayerRow hostDisconnectStatusRow() {
        return new PlayerRow(RiderHostDisconnectController.PLAYER_LIST_STATUS, "", false, false,
                "", "", ConnectionQuality.Level.GOOD);
    }

    private List<PlayerRow> buildRows(SectorAPI sector, MultiplayerSession session, PartnerFleetController partner,
                                      ScoreSummary localSummary) {
        List<PlayerRow> rows = new ArrayList<PlayerRow>();
        String myPeerId = session.getMyPeerId();
        boolean localIsAuth = session.isPeerAnyRegionAuthority(myPeerId);

        // Row 0: Local player
        String selfName = session.myDisplayName();
        String selfRiderOf = "";
        try { selfRiderOf = RiderFleetController.get().getLocalRiderOf(); } catch (RuntimeException ignored) {}
        if (selfRiderOf == null) selfRiderOf = "";
        boolean selfBattle = LiveCombatController.get().isInLiveBattle()
                || Global.getCurrentState() == GameState.COMBAT;
        boolean selfFollowing = FollowPartnerController.get().isFollowing();
        String selfLoc = localLocationName(sector);
        CampaignSpeedAndPauseController sp = CampaignSpeedAndPauseController.get();
        boolean selfRider = com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(selfRiderOf);
        // 1.1.0: the rider's own row shows Co-Pilot too, matching what the Host and other players see.
        String selfTag = selfRider && !selfBattle ? "Co-Pilot"
                : formatPlayerStatusTag(selfBattle, selfFollowing, sp.isPeerSpeedingUp(myPeerId), sp.isSpeedUpActive(), sp.isSharedPaused());
        float selfFuel = -1f, selfSup = -1f;
        float selfSupplies = -1f, selfSupplyDays = -1f;
        boolean selfSos = MapPingController.get().isLocalDistressActive(System.currentTimeMillis());
        try {
            CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            if (me != null && me.getCargo() != null) {
                selfFuel = com.makethefuture.multiplayer.net.MultiplayerQolProtocol.computeFuelRatio(me.getCargo().getFuel(), me.getCargo().getMaxFuel());
                selfSup = com.makethefuture.multiplayer.net.MultiplayerQolProtocol.computeSupplyRatio(
                        me.getCargo().getSupplies(), me.getTotalSupplyCostPerDay(), me.getCargo().getMaxCapacity());
                selfSupplies = Math.max(0f, me.getCargo().getSupplies());
                selfSupplyDays = com.makethefuture.multiplayer.net.MultiplayerQolProtocol.computeSupplyDays(
                        me.getCargo().getSupplies(), me.getTotalSupplyCostPerDay());
            }
        } catch (RuntimeException ignored) {}
        rows.add(PlayerRow.withSupplies(withPeerId(new PlayerRow(selfName, selfTag, selfBattle, selfFollowing,
                true, localIsAuth, selfLoc, selfRider ? "Aboard" : "--", "You", ConnectionQuality.Level.GOOD,
                localSummary.credits, localSummary.ships, localSummary.colonies, selfFuel, selfSup, selfSos),
                myPeerId, selfRiderOf), selfSupplies, selfSupplyDays));

        // Rows 1..N: ALL connected remote peers (never inject a fake "Room <code> Waiting" row).
        List<MultiplayerSession.RemotePeer> peers = session.getRemotePeers();
        for (MultiplayerSession.RemotePeer rp : peers) {
            boolean inBattle = LocalFleetState.IN_COMBAT.equalsIgnoreCase(rp.status);
            boolean peerFollowing = rp.lastState != null && rp.lastState.getBool("fol", false);
            PartnerFleetController rowController = activeRegistry == null ? null : activeRegistry.getForPeer(rp.id);
            String[] locDist = describePeerLocationAndDistance(sector, rowController, rp.lastState, rp.locationId, rp.x, rp.y);
            int pingMs = rp.pingMs >= 0 ? rp.pingMs : rp.quality.getPingMs();
            String lat = pingMs >= 0 ? (pingMs + " ms") : "--";
            boolean peerIsAuth = session.isPeerAnyRegionAuthority(rp.id);
            boolean isRider = com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(rp.riderOf);
            String pTag = isRider && !inBattle ? "Co-Pilot"
                    : formatPlayerStatusTag(inBattle, peerFollowing, sp.isPeerSpeedingUp(rp.id), sp.isSpeedUpActive(), sp.isSharedPaused());
            // 1.1.0: never show a raw distance to a rider's hidden position, on any player's screen.
            String distText = isRider ? "Aboard" : locDist[1];
            rows.add(PlayerRow.withSupplies(withPeerId(new PlayerRow(rp.name, pTag, inBattle, peerFollowing || isRider,
                    false, peerIsAuth, locDist[0], distText, lat, rp.quality.level(),
                    rp.credits, isRider ? 1 : rp.ships, rp.colonies, rp.fuelRatio, rp.supplyRatio, rp.distress),
                    rp.id, isRider ? rp.riderOf : ""), rp.supplies, rp.supplyDays));
        }
        // Names are already unique: the Host assigns each player a canonical name on join.
        rows = applySharedPoolToRiderRows(rows, session);
        return nestRidersUnderParents(rows);
    }

    private static String formatPlayerStatusTag(boolean inBattle, boolean following, boolean speedingUp, boolean active2x, boolean paused) {
        // 1.1.0: pause and speed-up requests live in their own icon columns, so Status stays free for
        // Co-Pilot, In Battle, Docked, Reconnecting and the other activity cues.
        if (inBattle) return "In Battle";
        return following ? "Following" : "Ready";
    }

    private static String localLocationName(SectorAPI sector) {
        try {
            CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            LocationAPI loc = me == null ? null : me.getContainingLocation();
            if (loc == null) return "Unknown";
            if (loc.isHyperspace()) return "Hyperspace";
            return stripStarSystemSuffix(loc.getName() == null ? "Star System" : loc.getName());
        } catch (RuntimeException e) {
            return "Unknown";
        }
    }

    private static String[] describePeerLocationAndDistance(SectorAPI sector, PartnerFleetController partner,
                                                            MultiplayerMessage st, String fallbackLocId, float fx, float fy) {
        if (sector == null) return new String[] {"Locating...", "--"};
        String locId = st != null ? st.get("loc", "") : (fallbackLocId == null ? "" : fallbackLocId);
        if (locId.isEmpty()) return new String[] {"Locating...", "--"};
        CampaignFleetAPI me = sector.getPlayerFleet();
        LocationAPI myLoc = me == null ? null : me.getContainingLocation();
        LocationAPI pLoc = PartnerFleetController.resolveLocation(sector, locId);
        if (pLoc == null) return new String[] {"Unknown", "--"};
        boolean pHyper = pLoc.isHyperspace();
        String pName = pHyper ? "Hyperspace"
                : stripStarSystemSuffix(pLoc.getName() == null ? "Star System" : pLoc.getName());
        boolean same = myLoc != null && myLoc == pLoc;
        float dist = -1f;
        try {
            float sx = st != null ? st.getFloat("x", fx) : fx;
            float sy = st != null ? st.getFloat("y", fy) : fy;
            if (same && me != null && me.getLocation() != null) {
                float px = sx, py = sy;
                CampaignFleetAPI pf = partner == null ? null : partner.getFleet();
                if (pf != null && pf.getLocation() != null) { px = pf.getLocation().x; py = pf.getLocation().y; }
                float dx = px - me.getLocation().x, dy = py - me.getLocation().y;
                dist = (float) Math.sqrt(dx * dx + dy * dy);
            } else if (me != null) {
                Vector2f myHyper = me.getLocationInHyperspace();
                Vector2f theirHyper = null;
                if (pHyper) {
                    theirHyper = new Vector2f(sx, sy);
                } else if (pLoc instanceof com.fs.starfarer.api.campaign.StarSystemAPI) {
                    theirHyper = ((com.fs.starfarer.api.campaign.StarSystemAPI) pLoc).getLocation();
                }
                if (myHyper != null && theirHyper != null) {
                    dist = Misc.getDistance(myHyper, theirHyper);
                }
            }
        } catch (RuntimeException e) {
            dist = -1f;
        }
        return new String[] {pName, formatDistanceOnly(pHyper, same, dist)};
    }


    /**
     * 0.7.4: When two or more connected players share the same display name (case-insensitive),
     * appends a short deterministic disambiguator like "Name (1)" / "Name (2)" (Host first, then peer order).
     * Unique names are left completely untouched.
     */
    /** Returns a copy of the row tagged with its stable peer id. */
    public static PlayerRow withPeerId(PlayerRow r, String peerId) {
        return r == null ? null : new PlayerRow(r, null, peerId);
    }

    /** Returns a copy of the row tagged with its peer id and the fleet it is riding in. */
    public static PlayerRow withPeerId(PlayerRow r, String peerId, String riderOf) {
        return r == null ? null : new PlayerRow(r, peerId, riderOf, false);
    }

    /**
     * Pure: places every rider directly underneath the row of the player whose fleet they ride in,
     * marking them as indented child rows. Riders whose parent is not listed stay at the top level.
     * Top-level order is otherwise preserved.
     */

    /**
     * Rider rows show the Host's shared credits, ship count, fuel, and supplies (shared fleet economy)
     * instead of the rider's own reported values.
     */
    static List<PlayerRow> applySharedPoolToRiderRows(List<PlayerRow> rows, MultiplayerSession session) {
        if (rows == null || rows.isEmpty()) return rows;
        PlayerRow host = null;
        for (PlayerRow r : rows) {
            if (r != null && MultiplayerSession.HOST_PEER_ID.equals(r.peerId) && (r.riderOf == null || r.riderOf.isEmpty())) {
                host = r;
                break;
            }
        }
        if (host == null) return rows;
        List<PlayerRow> out = new ArrayList<PlayerRow>();
        for (PlayerRow r : rows) {
            boolean rider = r != null && r != host && r.riderOf != null && !r.riderOf.isEmpty();
            out.add(rider ? PlayerRow.withSharedPool(r, host) : r);
        }
        return out;
    }

    public static List<PlayerRow> nestRidersUnderParents(List<PlayerRow> rows) {
        if (rows == null) return rows;
        java.util.Set<String> ids = new java.util.HashSet<String>();
        for (PlayerRow r : rows) if (r != null && r.peerId != null && !r.peerId.isEmpty()) ids.add(r.peerId);
        java.util.Map<String, List<PlayerRow>> children = new java.util.LinkedHashMap<String, List<PlayerRow>>();
        List<PlayerRow> top = new ArrayList<PlayerRow>();
        for (PlayerRow r : rows) {
            if (r == null) continue;
            String parent = r.riderOf == null ? "" : r.riderOf.trim();
            boolean nested = !parent.isEmpty() && !parent.equals(r.peerId) && ids.contains(parent)
                    && com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(parent);
            if (nested) {
                List<PlayerRow> c = children.get(parent);
                if (c == null) { c = new ArrayList<PlayerRow>(); children.put(parent, c); }
                c.add(new PlayerRow(r, r.peerId, parent, true));
            } else {
                top.add(r.riderChild ? new PlayerRow(r, r.peerId, r.riderOf, false) : r);
            }
        }
        List<PlayerRow> out = new ArrayList<PlayerRow>(rows.size());
        for (PlayerRow r : top) {
            out.add(r);
            List<PlayerRow> c = children.remove(r.peerId);
            if (c != null) out.addAll(c);
        }
        // Riders of a parent that is itself nested (should not happen) are appended in order.
        for (List<PlayerRow> c : children.values()) out.addAll(c);
        return out;
    }

    /** Pure: true iff this row is the actual network room host ("host"), not merely temporary world-clock authority. */
    public static boolean isRoomHost(PlayerRow r) {
        return r != null && "host".equals(r.peerId);
    }

    /**
     * Name cell text: 1.1.0 uses the 3-icon role system (gold crown for Host, cyan ship chevron for Own Fleet,
     * GL tree connector + co-pilot icon for Ride-Along) so every player gets full name width with no "[Host]" suffix.
     */
    public static String rowNameText(PlayerRow r) {
        if (r == null) return "";
        return r.name == null ? "" : r.name;
    }

    /** Host first, then peers ordered by peer id, so every window numbers duplicate names identically. */
    private static int comparePeerOrder(PlayerRow a, PlayerRow b) {
        boolean ah = "host".equals(a.peerId), bh = "host".equals(b.peerId);
        if (ah != bh) return ah ? -1 : 1;
        return a.peerId.compareTo(b.peerId);
    }

    public static List<PlayerRow> disambiguateDuplicateNames(List<PlayerRow> rows) {
        if (rows == null || rows.size() < 2) return rows;
        java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<String, Integer>();
        for (PlayerRow r : rows) {
            if (r == null) continue;
            String k = (r.name == null ? "" : r.name.trim()).toLowerCase(java.util.Locale.ROOT);
            Integer c = counts.get(k);
            counts.put(k, Integer.valueOf(c == null ? 1 : c.intValue() + 1));
        }
        boolean anyDup = false;
        for (Integer c : counts.values()) {
            if (c.intValue() > 1) { anyDup = true; break; }
        }
        if (!anyDup) return rows;

        boolean haveIds = true;
        for (PlayerRow r : rows) if (r != null && r.peerId.isEmpty()) haveIds = false;
        java.util.Map<PlayerRow, Integer> number = new java.util.IdentityHashMap<PlayerRow, Integer>();
        java.util.Map<String, List<PlayerRow>> groups = new java.util.LinkedHashMap<String, List<PlayerRow>>();
        for (PlayerRow r : rows) {
            if (r == null) continue;
            String k = (r.name == null ? "" : r.name.trim()).toLowerCase(java.util.Locale.ROOT);
            List<PlayerRow> g = groups.get(k);
            if (g == null) { g = new ArrayList<PlayerRow>(); groups.put(k, g); }
            g.add(r);
        }
        for (List<PlayerRow> g : groups.values()) {
            if (g.size() < 2) continue;
            List<PlayerRow> ordered = new ArrayList<PlayerRow>(g);
            if (haveIds) {
                java.util.Collections.sort(ordered, new java.util.Comparator<PlayerRow>() {
                    @Override public int compare(PlayerRow a, PlayerRow b) { return comparePeerOrder(a, b); }
                });
            }
            for (int i = 0; i < ordered.size(); i++) number.put(ordered.get(i), Integer.valueOf(i + 1));
        }
        List<PlayerRow> out = new ArrayList<PlayerRow>(rows.size());
        for (PlayerRow r : rows) {
            if (r == null) continue;
            Integer n = number.get(r);
            if (n != null) {
                String disambig = (r.name == null ? "Player" : r.name.trim()) + " (" + n.intValue() + ")";
                out.add(new PlayerRow(r, disambig, r.peerId));
            } else {
                out.add(r);
            }
        }
        return out;
    }

    public static String playerLine(PlayerRow r, boolean showLatency) {
        StringBuilder sb = new StringBuilder();
        sb.append(r.name);
        if (!r.statusTag.isEmpty()) sb.append(" [").append(r.statusTag).append("]");
        String loc = splitLocation(r.locationLine);
        if (!loc.isEmpty()) sb.append(" - ").append(loc);
        if (r.isAuthority) sb.append("*");
        if (!"--".equals(r.distanceText)) sb.append(" (").append(r.distanceText).append(")");
        if (r.credits >= 0L) sb.append(" - ").append(formatCredits(r.credits));
        if (r.ships >= 0) sb.append(" - ").append(r.ships).append("s");
        if (showLatency && !r.latencyLine.isEmpty()) {
            sb.append(" - ").append(compactPing(r.latencyLine));
        }
        return sb.toString();
    }

    /** 0.10.1: top summary line of the Player List, cleanly showing only "Players (N)". */
    public static String summaryLine(int playerCount, int sharedColonies) {
        return "Players (" + Math.max(0, playerCount) + ")";
    }

    /** Pure: hover tooltip for the top summary line, or null when the pointer is not over it. */
    public static String hitTestSummaryTooltip(float localTopY) {
        return localTopY >= 0f && localTopY < HEADER_HEIGHT ? "Players in this game" : null;
    }

    public static String compactLocation(String locLine) {
        return splitLocation(locLine);
    }

    public static String compactPing(String latencyLine) {
        if (latencyLine == null || latencyLine.trim().isEmpty()) return "--";
        return latencyLine.replace(" - ", " ").replace("Direct ", "").trim();
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        return s.substring(0, Math.max(1, max - 2)) + "..";
    }

    private static String signatureOf(List<PlayerRow> rows, boolean showLatency) {
        StringBuilder sb = new StringBuilder();
        sb.append(showLatency ? '1' : '0');
        sb.append(MultiplayerConfig.get().isColorCodePlayers() ? 'c' : 'n');
        for (PlayerRow r : rows) {
            sb.append('|').append(playerLine(r, showLatency))
              .append('#').append(displayStatusText(r))
              .append('#').append(formatSuppliesCell(r)).append('@').append(supplyLevel(rowSupplyDays(r)))
              .append('#').append(r.riderOf);
        }
        sb.append('|').append(TimeControlView.capture().signature());
        return sb.toString();
    }

    private static void addCell(CustomPanelAPI parent, float x, float y, float w, float h, String text, Color color, String font) {
        TooltipMakerAPI cell = parent.createUIElement(w, h, false);
        if (font != null) cell.setParaFont(font);
        cell.addPara(text == null ? "" : text, color, 0f);
        parent.addUIElement(cell).inTL(x, y);
    }

    private void rebuildMinimizedPanel(UIPanelAPI screen, String sig) {
        removePanel();
        MinimizedPlugin bg = new MinimizedPlugin();
        CustomPanelAPI p = Global.getSettings().createCustom(MINIMIZED_SIZE, MINIMIZED_SIZE, bg);
        p.getPosition().inTR(MARGIN_RIGHT, MARGIN_TOP);
        screen.addComponent(p);
        attachedTo = screen;
        panel = p;
        raiseTooltip(tooltipPanel);
        lastSignature = sig;
        failed = false;
    }

    private void rebuildPanel(UIPanelAPI screen, List<PlayerRow> rows, boolean showLatency, String sig) {
        removePanel(false);
        float sw = Global.getSettings().getScreenWidth();
        float sh = Global.getSettings().getScreenHeight();
        TextWidth tw = hudFontMeasurer();
        PanelBounds b = computeContentPanelBounds(sw, sh, rows, showLatency, tw);
        ColumnLayout lay = computeContentColumnLayout(rows, showLatency, sw, tw);

        float y = 5f;
        HudBgPlugin bg = new HudBgPlugin(lay, y + HEADER_HEIGHT + 8f, rows, TimeControlView.capture());
        CustomPanelAPI p = Global.getSettings().createCustom(b.width, b.height, bg);

        // 0.10.1: shared colony count shown once in the top summary line (colonies are shared by all players).
        int sharedColonies = 0;
        for (PlayerRow r : rows) sharedColonies = Math.max(sharedColonies, r.colonies);
        addCell(p, lay.xPlayer, y, Math.max(60f, lay.minBtnX - lay.xPlayer - 4f), HEADER_HEIGHT,
                summaryLine(rows.size(), sharedColonies), COL_HEADER_COLOR, Fonts.DEFAULT_SMALL);
        y += HEADER_HEIGHT;

        addCell(p, lay.xPlayer, y, lay.wPlayer, COL_HEADER_HEIGHT, "Player", COL_HEADER_COLOR, Fonts.DEFAULT_SMALL);
        addCell(p, lay.xStatus, y, lay.wStatus, COL_HEADER_HEIGHT, "Status", COL_HEADER_COLOR, Fonts.DEFAULT_SMALL);
        addCell(p, lay.xLoc, y, lay.wLoc, COL_HEADER_HEIGHT, "Location", COL_HEADER_COLOR, Fonts.DEFAULT_SMALL);
        // Distance column header: drawn dotted-line vector icon in HudBgPlugin
        // Credits column header: gold "$"
        addCell(p, lay.xCred + 2f, y, lay.wCred, COL_HEADER_HEIGHT, "$", GOLD_CREDITS, Fonts.DEFAULT_SMALL);
        addCell(p, lay.xSup, y, lay.wSup, COL_HEADER_HEIGHT, "Supplies", COL_HEADER_COLOR, Fonts.DEFAULT_SMALL);
        // Ships icon column header drawn in HudBgPlugin
        if (showLatency) {
            addCell(p, lay.xPing, y, lay.wPing, COL_HEADER_HEIGHT, "Ping", COL_HEADER_COLOR, Fonts.DEFAULT_SMALL);
        }
        y += COL_HEADER_HEIGHT;

        TimeControlView tv = TimeControlView.capture();
        for (PlayerRow r : rows) {
            String statusText = displayStatusText(r);
            String locText = splitLocation(r.locationLine);
            String distText = r.distanceText;
            String credText = r.credits >= 0L ? formatCredits(r.credits) : "--";
            String shipText = r.ships >= 0 ? Integer.toString(r.ships) : "--";
            String pingText = showLatency ? compactPing(r.latencyLine) : "";

            if (isHostDisconnectStatusRow(r)) {
                // The reconnecting status text is a full sentence, so it spans the whole row instead of
                // being clipped to the Player column ("Host disconne..").
                float spanW = hostDisconnectStatusSpanWidth(lay);
                addCell(p, lay.xPlayer, y, spanW, ROW_HEIGHT, RiderHostDisconnectController.PLAYER_LIST_STATUS,
                        rowNameColor(r), Fonts.DEFAULT_SMALL);
                y += ROW_HEIGHT;
                continue;
            }
            float nameIndent = nameIndent(r);
            float nameW = Math.max(20f, lay.wPlayer - nameIndent);
            addCell(p, lay.xPlayer + nameIndent, y, nameW, ROW_HEIGHT, fitText(rowNameText(r), nameW - 4f, tw), rowNameColor(r), Fonts.DEFAULT_SMALL);
            addCell(p, lay.xStatus, y, lay.wStatus, ROW_HEIGHT, fitText(clip(statusText, 12), lay.wStatus - 4f, tw), displayStatusColor(r), Fonts.DEFAULT_SMALL);
            addCell(p, lay.xLoc, y, lay.wLoc, ROW_HEIGHT, fitText(clip(locText, 12), lay.wLoc - 4f, tw), locationColor(r.isAuthority), Fonts.DEFAULT_SMALL);
            addCell(p, lay.xDist, y, lay.wDist, ROW_HEIGHT, fitText(clip(distText, 8), lay.wDist - 2f, tw), DIST_COLOR, Fonts.DEFAULT_SMALL);
            addCell(p, lay.xCred, y, lay.wCred, ROW_HEIGHT, fitText(clip(credText, 6), lay.wCred - 2f, tw), GOLD_CREDITS, Fonts.DEFAULT_SMALL);
            addCell(p, lay.xSup, y, lay.wSup, ROW_HEIGHT, fitText(clip(formatSuppliesCell(r), 14), lay.wSup - 2f, tw), suppliesColor(r), Fonts.DEFAULT_SMALL);
            addCell(p, lay.xShip, y, lay.wShip, ROW_HEIGHT, fitText(clip(shipText, 3), lay.wShip - 2f, tw), SHIPS_COLOR, Fonts.DEFAULT_SMALL);
            if (showLatency) {
                addCell(p, lay.xPing, y, lay.wPing, ROW_HEIGHT, fitText(clip(pingText, 7), lay.wPing - 2f, tw),
                        r.isLocal ? new Color(130, 195, 175) : latencyColor(r.level), Fonts.DEFAULT_SMALL);
            }
            y += ROW_HEIGHT;
        }
        // Duplicate consensus footer removed in 1.1.0 (bottom-center status banner + per-player icons cover time state).

        p.getPosition().inTR(MARGIN_RIGHT, MARGIN_TOP);
        screen.addComponent(p);
        attachedTo = screen;
        panel = p;
        raiseTooltip(tooltipPanel);
        lastSignature = sig;
        failed = false;
    }

    private static final Color FOOTER_COLOR = new Color(170, 200, 215);

    /** True when this Player List row belongs to a ride-along co-pilot. */
    public static boolean isRiderRow(PlayerRow r) {
        return r != null && ((r.riderOf != null && !r.riderOf.trim().isEmpty()) || r.riderChild);
    }

    /** Left offset of the name text: room for the role icon, plus a subtle indent for co-pilots. */
    public static float nameIndent(PlayerRow r) {
        return ROLE_ICON_W + (isRiderRow(r) ? RIDER_INDENT : 0f);
    }

    public static final int ICON_NONE = 0;
    public static final int ICON_PAUSE = 1;
    public static final int ICON_PLAY = 2;
    public static final int ICON_SPEED = 3;
    public static final int ICON_DASH = 4;

    /**
     * Pure: Pause/Play column icon for one row.
     * Running: amber pause when the captain asks to pause, otherwise blank.
     * Paused: amber pause while the captain still holds pause, bright green play when ready to resume.
     * Co-pilots: muted dash (they follow the Host).
     */
    public static int pauseColumnIcon(boolean rider, boolean sharedPaused, boolean pauseVote) {
        if (rider) return ICON_DASH;
        if (sharedPaused) return pauseVote ? ICON_PAUSE : ICON_PLAY;
        return pauseVote ? ICON_PAUSE : ICON_NONE;
    }

    /** Pure: Speed-Up column icon for one row. */
    public static int speedColumnIcon(boolean rider, boolean speedingUp) {
        if (rider) return ICON_DASH;
        return speedingUp ? ICON_SPEED : ICON_NONE;
    }

    /** Snapshot of campaign time-control votes used to draw the icon columns and footer. */
    static final class TimeControlView {
        final java.util.Map<String, CampaignSpeedAndPauseController.PeerVote> votes;
        final boolean paused;
        final String footer;
        TimeControlView(java.util.Map<String, CampaignSpeedAndPauseController.PeerVote> votes, boolean paused, String footer) {
            this.votes = votes; this.paused = paused; this.footer = footer;
        }
        static TimeControlView capture() {
            try {
                CampaignSpeedAndPauseController sp = CampaignSpeedAndPauseController.get();
                return new TimeControlView(sp.getLastVotes(), sp.isSharedPaused(), sp.currentFooterText());
            } catch (RuntimeException e) {
                return new TimeControlView(java.util.Collections.<String, CampaignSpeedAndPauseController.PeerVote>emptyMap(), false, "1x Normal");
            }
        }
        boolean pauseVote(String peerId) {
            CampaignSpeedAndPauseController.PeerVote v = peerId == null ? null : votes.get(peerId);
            return v != null && v.pauseVote;
        }
        boolean speeding(String peerId) {
            try { return CampaignSpeedAndPauseController.get().isPeerSpeedingUp(peerId); } catch (RuntimeException e) { return false; }
        }
        String signature() {
            StringBuilder sb = new StringBuilder(paused ? "P" : "R").append(footer);
            for (java.util.Map.Entry<String, CampaignSpeedAndPauseController.PeerVote> e : votes.entrySet()) {
                sb.append('|').append(e.getKey()).append(e.getValue().pauseVote ? 'p' : '-').append(speeding(e.getKey()) ? 'f' : '-');
            }
            return sb.toString();
        }
    }

    /** Horizontal padding inside the tooltip box: 6px left inset plus 6px right, plus 4px slack against rounding. */
    public static final float TOOLTIP_PAD_X = 16f;
    public static final float TOOLTIP_MIN_W = 76f;
    public static final float TOOLTIP_LINE_H = 22f;
    /** Clean padding above and below tooltip text inside the tooltip box. */
    public static final float TOOLTIP_PAD_TOP = 4f;
    public static final float TOOLTIP_PAD_BOTTOM = 5f;

    /**
     * Pure: width of a hover tooltip box that fits {@code text} on one line. {@code measuredWidth} is the
     * font-measured width from TooltipMakerAPI.computeStringWidth, or negative when unavailable (headless
     * tests), in which case a generous per-character estimate is used. Capped to the screen width.
     */
    public static float tooltipWidth(String text, float measuredWidth, float screenW) {
        if (text == null) text = "";
        float textW = measuredWidth;
        if (!(textW > 0f) || Float.isNaN(textW) || Float.isInfinite(textW)) {
            textW = text.length() * 7.6f;
        }
        float w = Math.max(TOOLTIP_MIN_W, textW + TOOLTIP_PAD_X);
        float cap = screenW > 32f ? screenW - 16f : 1200f;
        return Math.min(w, cap);
    }

    /**
     * Pure: height of a hover tooltip box. One line unless the text is wider than the screen allows, in which
     * case extra lines are reserved so wrapped text is never clipped.
     */
    public static float tooltipHeight(String text, float measuredWidth, float boxW) {
        if (text == null) text = "";
        float textW = measuredWidth;
        if (!(textW > 0f) || Float.isNaN(textW) || Float.isInfinite(textW)) {
            textW = text.length() * 7.6f;
        }
        float avail = Math.max(20f, boxW - 10f);
        int lines = (int) Math.ceil(textW / avail - 0.001f);
        if (lines < 1) lines = 1;
        return TOOLTIP_LINE_H + (lines - 1) * 16f;
    }

    private void showHeaderTooltip(String text, float screenCenterX, float screenTopY) {
        if (text == null || text.isEmpty()) {
            removeTooltipPanel();
            return;
        }
        if (text.equals(activeTooltipText) && tooltipPanel != null
                && Math.abs(screenCenterX - activeTooltipCenterX) < 4f) {
            return;
        }
        removeTooltipPanel();
        if (attachedTo == null) return;
        try {
            float sw = Global.getSettings().getScreenWidth();
            float sh = Global.getSettings().getScreenHeight();
            float measured = -1f;
            try {
                CustomPanelAPI probe = panel != null ? panel : Global.getSettings().createCustom(10f, 10f, new BaseCustomUIPanelPlugin());
                TooltipMakerAPI pm = probe.createUIElement(10f, 10f, false);
                pm.setParaFont(Fonts.DEFAULT_SMALL);
                measured = pm.computeStringWidth(text);
            } catch (Throwable ignored) {
                measured = -1f;
            }
            float sw0 = Global.getSettings().getScreenWidth();
            float tw = tooltipWidth(text, measured, sw0);
            float th = tooltipHeight(text, measured, tw);
            float contentH = -1f;
            CustomPanelAPI probePanel = null;
            try {
                // Measure the real wrapped height: populate a scratch tooltip at the final text width.
                probePanel = Global.getSettings().createCustom(tw, 600f, new BaseCustomUIPanelPlugin());
                TooltipMakerAPI pm = probePanel.createUIElement(tw - 12f, 600f, false);
                pm.setParaFont(Fonts.DEFAULT_SMALL);
                pm.addPara(text, Misc.getHighlightColor(), 0f);
                contentH = pm.getHeightSoFar();
            } catch (Throwable ignored) {
                contentH = -1f;
            }
            if (contentH > 0f && !Float.isNaN(contentH) && !Float.isInfinite(contentH)) {
                th = Math.max(TOOLTIP_LINE_H, contentH + TOOLTIP_PAD_TOP + TOOLTIP_PAD_BOTTOM);
            }
            // Keep every hover tooltip below the Player List so it never overlaps the panel's own rows,
            // headers, or icons (header tooltips used to open over the player rows).
            float pb = panelBottomY();
            if (!Float.isNaN(pb) && pb - 2f < screenTopY) screenTopY = pb - 2f;
            float left = Math.max(8f, Math.min(sw - tw - 8f, screenCenterX - tw * 0.5f));
            float topOffset = Math.min(sh - th - 8f, Math.max(8f, sh - screenTopY + 4f));

            CustomPanelAPI tp = Global.getSettings().createCustom(tw, th, new TooltipBgPlugin());
            TooltipMakerAPI tm = tp.createUIElement(tw - 12f, Math.max(4f, th - TOOLTIP_PAD_TOP), false);
            tm.setParaFont(Fonts.DEFAULT_SMALL);
            tm.addPara(text, Misc.getHighlightColor(), 0f);
            tp.addUIElement(tm).inTL(6f, TOOLTIP_PAD_TOP);
            tp.getPosition().inTL(left, topOffset);
            attachedTo.addComponent(tp);
            raiseTooltip(tp);
            tooltipPanel = tp;
            activeTooltipText = text;
            activeTooltipCenterX = screenCenterX;
            activeTooltipTopY = screenTopY;
        } catch (RuntimeException ignored) {
            removeTooltipPanel();
        }
    }


    /**
     * Keeps the hover tooltip above every other screen child. The Player List panel is removed and re-added on
     * routine data updates (status, ping, time icons) while a tooltip stays open, which put the re-added panel
     * (and its row text) on top of the tooltip.
     */
    private void raiseTooltip(CustomPanelAPI tp) {
        if (tp == null || attachedTo == null) return;
        // NOTE: the panel API's raise-to-top call is unusable here: in 0.98.5a it re-parents the component into the
        // screen panel's parent (it recurses with the child instead of itself), which left the tooltip UNDER the
        // Player List. Removing and re-adding on the same parent appends it last, so it renders on top.
        try {
            attachedTo.removeComponent(tp);
            attachedTo.addComponent(tp);
        } catch (RuntimeException ignored) {}
    }

    /** Bottom edge (UI y) of the Player List panel, or NaN when it is not attached. */
    private float panelBottomY() {
        try {
            if (panel != null && panel.getPosition() != null) return panel.getPosition().getY();
        } catch (RuntimeException ignored) {}
        return Float.NaN;
    }

    /** Font measurer for the small HUD font, or null when unavailable (falls back to an estimate). */
    private static TextWidth hudFontMeasurer() {
        try {
            CustomPanelAPI probe = panel0();
            if (probe == null) return null;
            final TooltipMakerAPI pm = probe.createUIElement(10f, 10f, false);
            pm.setParaFont(Fonts.DEFAULT_SMALL);
            return new TextWidth() {
                public float width(String text) {
                    try { return pm.computeStringWidth(text == null ? "" : text); } catch (Throwable t) { return -1f; }
                }
            };
        } catch (Throwable t) {
            return null;
        }
    }

    private static CustomPanelAPI panel0() {
        MultiplayerHudPanel h = get();
        if (h.panel != null) return h.panel;
        return Global.getSettings().createCustom(10f, 10f, new BaseCustomUIPanelPlugin());
    }

    /** Truncates {@code text} with ".." only when it is wider than {@code avail} pixels. */
    static String fitText(String text, float avail, TextWidth tw) {
        if (text == null) return "";
        if (measure(tw, text) <= avail) return text;
        String t = text;
        while (t.length() > 1 && measure(tw, t + "..") > avail) t = t.substring(0, t.length() - 1);
        return t + "..";
    }

    private void removeTooltipPanel() {
        if (tooltipPanel != null && attachedTo != null) {
            try { attachedTo.removeComponent(tooltipPanel); } catch (RuntimeException ignored) {}
        }
        tooltipPanel = null;
        activeTooltipText = null;
    }

    public void closeKickConfirmPrompt() {
        try {
            if (kickPromptPanel != null && attachedTo != null) {
                attachedTo.removeComponent(kickPromptPanel);
            }
        } catch (RuntimeException ignored) {}
        kickPromptPanel = null;
        pendingKickPeerId = null;
        pendingKickName = null;
        pendingKickBlockRejoin = false;
    }

    public boolean isKickPromptOpen() {
        return kickPromptPanel != null;
    }

    /** 0.9.0: Opens the Host-only "Are you sure you want to kick <Player>?" confirmation prompt. */
    public void openKickConfirmPrompt(UIPanelAPI screen, String peerId, String playerName) {
        if (screen == null || peerId == null || peerId.isEmpty() || !MultiplayerSession.get().isHostSide()) return;
        closeKickConfirmPrompt();
        pendingKickPeerId = peerId;
        pendingKickName = (playerName == null || playerName.trim().isEmpty()) ? "this player" : playerName.trim();
        pendingKickBlockRejoin = false;
        rebuildKickPrompt(screen);
    }

    private void rebuildKickPrompt(final UIPanelAPI screen) {
        if (screen == null || pendingKickPeerId == null) return;
        try {
            if (kickPromptPanel != null) screen.removeComponent(kickPromptPanel);
        } catch (RuntimeException ignored) {}
        try {
            float mw = 390f;
            float mh = 152f;
            float sw = Global.getSettings().getScreenWidth();
            float sh = Global.getSettings().getScreenHeight();
            CustomPanelAPI prompt = Global.getSettings().createCustom(mw, mh, new BaseCustomUIPanelPlugin() {
                private PositionAPI mpos;
                @Override public void positionChanged(PositionAPI position) { mpos = position; }
                @Override public void renderBelow(float alphaMult) {
                    MultiplayerPanelBackground.draw(mpos != null ? mpos : (kickPromptPanel == null ? null : kickPromptPanel.getPosition()), alphaMult);
                }
                @Override public void buttonPressed(Object buttonId) {
                    if ("toggle_block".equals(buttonId)) {
                        pendingKickBlockRejoin = !pendingKickBlockRejoin;
                        rebuildKickPrompt(screen);
                    } else if ("confirm_kick".equals(buttonId)) {
                        String pid = pendingKickPeerId;
                        boolean block = pendingKickBlockRejoin;
                        closeKickConfirmPrompt();
                        if (pid != null) MultiplayerSession.get().kickPeer(pid, block);
                    } else if ("cancel_kick".equals(buttonId)) {
                        closeKickConfirmPrompt();
                    }
                }
                @Override public void processInput(List<InputEventAPI> events) {
                    if (events == null) return;
                    for (InputEventAPI e : events) {
                        if (e == null || e.isConsumed()) continue;
                        if (e.isKeyDownEvent() && e.getEventValue() == org.lwjgl.input.Keyboard.KEY_ESCAPE) {
                            e.consume();
                            closeKickConfirmPrompt();
                            return;
                        }
                    }
                }
                @Override public void advance(float amount) {
                    if (kickPromptPanel != null) screen.bringComponentToTop(kickPromptPanel);
                }
            });
            TooltipMakerAPI body = prompt.createUIElement(mw - 24f, mh - 16f, false);
            body.setParaFont(Fonts.ORBITRON_16);
            body.addPara("Remove Player", new Color(255, 130, 115), 2f);
            body.setParaFontDefault();
            body.addPara("Are you sure you want to kick " + pendingKickName + "?", Color.WHITE, 6f);
            String chkLabel = (pendingKickBlockRejoin ? "[x] " : "[ ] ") + "Block from rejoining this session";
            com.fs.starfarer.api.ui.ButtonAPI blockBtn = body.addButton(chkLabel, "toggle_block", mw - 32f, 24f, 8f);
            blockBtn.setHighlightBrightness(pendingKickBlockRejoin ? 0.5f : 0f);
            com.fs.starfarer.api.ui.ButtonAPI kickBtn = body.addButton("Kick Player", "confirm_kick",
                    new Color(255, 160, 150), new Color(115, 28, 28), 140f, 26f, 10f);
            com.fs.starfarer.api.ui.ButtonAPI cancelBtn = body.addButton("Cancel", "cancel_kick", 110f, 26f, 0f);
            cancelBtn.getPosition().rightOfMid(kickBtn, 12f);
            prompt.addUIElement(body).inTL(12f, 8f);

            float mx = Math.max(16f, (sw - mw) * 0.5f);
            float my = Math.max(16f, (sh - mh) * 0.5f);
            screen.addComponent(prompt).inBL(mx, my);
            screen.bringComponentToTop(prompt);
            kickPromptPanel = prompt;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not open kick confirmation prompt", e);
        }
    }

    private void removePanel() {
        removePanel(true);
    }

    /**
     * Removes the Player List panel. {@code dropTooltip} is false for routine rebuilds caused by data updates
     * (status, supplies, ping, time-control icons), so a hover tooltip the player is reading is not torn down
     * and recreated every time the rows change, which made it flicker.
     */
    private void removePanel(boolean dropTooltip) {
        if (dropTooltip) removeTooltipPanel();
        if (panel != null && attachedTo != null) {
            try { attachedTo.removeComponent(panel); } catch (RuntimeException ignored) {}
        }
        panel = null;
        lastSignature = "";
    }

    private void ensureTetherLayer() {
        UIPanelAPI screen = Global.getSettings().getScreenPanel();
        if (screen == null) return;
        if (tetherLayer != null && attachedTo == screen) return;
        removeTetherLayer();
        float sw = Global.getSettings().getScreenWidth();
        float sh = Global.getSettings().getScreenHeight();
        CustomPanelAPI layer = Global.getSettings().createCustom(sw, sh, new TetherPlugin());
        layer.getPosition().inBL(0f, 0f);
        screen.addComponent(layer);
        attachedTo = screen;
        tetherLayer = layer;
    }

    private void removeTetherLayer() {
        if (tetherLayer != null && attachedTo != null) {
            try { attachedTo.removeComponent(tetherLayer); } catch (RuntimeException ignored) {}
        }
        tetherLayer = null;
    }

    private static float uiScale() {
        try {
            float s = Global.getSettings().getScreenScaleMult();
            if (s > 0.01f && !Float.isNaN(s) && !Float.isInfinite(s)) return s;
        } catch (RuntimeException ignored) {}
        return 1f;
    }

    /** Translucent dark Starsector navy card with cyan border, vector column icons, hover tooltips, and minimize triangle. */
    private final class HudBgPlugin extends BaseCustomUIPanelPlugin {
        private PositionAPI pos;
        private final ColumnLayout lay;
        private final float iconTopOffset;
        private final List<PlayerRow> rows;
        private final TimeControlView time;

        HudBgPlugin(ColumnLayout lay, float iconTopOffset, List<PlayerRow> rows) {
            this(lay, iconTopOffset, rows, TimeControlView.capture());
        }

        HudBgPlugin(ColumnLayout lay, float iconTopOffset, List<PlayerRow> rows, TimeControlView time) {
            this.lay = lay;
            this.iconTopOffset = iconTopOffset;
            this.rows = rows == null ? java.util.Collections.<PlayerRow>emptyList() : rows;
            this.time = time == null ? TimeControlView.capture() : time;
        }

        @Override public void positionChanged(PositionAPI position) { this.pos = position; }

        @Override public void processInput(List<InputEventAPI> events) {
            if (pos == null || events == null) return;
            float px = pos.getX(), py = pos.getY(), pw = pos.getWidth(), ph = pos.getHeight();
            for (InputEventAPI e : events) {
                if (e == null || e.isConsumed()) continue;
                if (e.isMouseMoveEvent() || e.isMouseDownEvent()) {
                    float mx = e.getX(); // InputEventAPI coords are already UI-scaled by the game
                    float my = e.getY();
                    float localX = mx - px;
                    float localTopY = (py + ph) - my;
                    boolean insidePanel = localX >= 0f && localX <= pw && localTopY >= 0f && localTopY <= ph;

                    if (e.isMouseDownEvent() && e.isLMBDownEvent() && insidePanel
                            && localX >= lay.minBtnX && localX <= pw && localTopY <= HEADER_HEIGHT + COL_HEADER_HEIGHT + 4f) {
                        e.consume();
                        removeTooltipPanel();
                        MultiplayerConfig.setHudMinimized(true);
                        lastSignature = "";
                        return;
                    }

                    if (insidePanel) {
                        boolean localIsHost = MultiplayerSession.get().isHostSide();
                        int kickIdx = hitTestKickButtonRow(localX, localTopY, lay, rows, localIsHost);
                        if (kickIdx >= 0) {
                            PlayerRow targetRow = rows.get(kickIdx);
                            if (e.isMouseDownEvent() && e.isLMBDownEvent()) {
                                e.consume();
                                removeTooltipPanel();
                                openKickConfirmPrompt(attachedTo, targetRow.peerId, targetRow.name);
                                return;
                            }
                            float rowBottomY = py + ph - (rowsTopOffset() + (kickIdx + 1) * ROW_HEIGHT) - 4f;
                            showHeaderTooltip("Remove " + targetRow.name + " from the game", mx, rowBottomY);
                            continue;
                        }
                        int rowIdx = hitTestPlayerRowIndex(localX, localTopY, lay, rows.size());
                        if (rowIdx >= 0 && rowIdx < rows.size()) {
                            PlayerRow clicked = rows.get(rowIdx);
                            boolean overName = isOverPlayerNameCell(localX, lay);
                            boolean localRider = RiderFleetController.get().isLocalRider();
                            String localRiderOf = localRider ? RiderFleetController.get().getLocalRiderOf() : "";
                            if (e.isMouseDownEvent() && e.isLMBDownEvent() && overName
                                    && !clicked.isLocal && !"_waiting".equals(clicked.peerId)) {
                                e.consume();
                                if (localRider) {
                                    RiderTradeLockController.get().onRiderHudClick(Global.getSector(), clicked.peerId, activeRegistry);
                                } else {
                                    navigateToPeer(Global.getSector(), MultiplayerSession.get(), activeRegistry, clicked.peerId);
                                }
                                return;
                            }
                            String rowTip = playerRowHoverTooltip(clicked, overName, localRider, localRiderOf);
                            if (rowTip != null) {
                                float rowBottomY = py + ph - (rowsTopOffset() + (rowIdx + 1) * ROW_HEIGHT) - 4f;
                                showHeaderTooltip(rowTip, mx, rowBottomY);
                            } else {
                                removeTooltipPanel();
                            }
                        } else {
                            String tip = hitTestHeaderTooltip(localX, localTopY, lay);
                            if (tip == null) tip = hitTestSummaryTooltip(localTopY);
                            if (tip != null) {
                                showHeaderTooltip(tip, mx, py + ph - HEADER_HEIGHT - COL_HEADER_HEIGHT - 6f);
                            } else {
                                removeTooltipPanel();
                            }
                        }
                    } else if (activeTooltipText != null) {
                        removeTooltipPanel();
                    }
                }
            }
        }

        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            float x = pos.getX(), y = pos.getY(), w = pos.getWidth(), h = pos.getHeight();
            if (w <= 0f || h <= 0f) return;
            float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
            GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
            try {
                GL11.glDisable(GL11.GL_TEXTURE_2D);
                GL11.glEnable(GL11.GL_BLEND);
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GL11.glColor4f(0.04f, 0.08f, 0.13f, 0.84f * a);
                GL11.glBegin(GL11.GL_QUADS);
                GL11.glVertex2f(x, y); GL11.glVertex2f(x + w, y);
                GL11.glVertex2f(x + w, y + h); GL11.glVertex2f(x, y + h);
                GL11.glEnd();
                GL11.glLineWidth(1f);
                GL11.glColor4f(0.35f, 0.75f, 0.90f, 0.72f * a);
                GL11.glBegin(GL11.GL_LINE_LOOP);
                GL11.glVertex2f(x + 0.5f, y + 0.5f); GL11.glVertex2f(x + w - 0.5f, y + 0.5f);
                GL11.glVertex2f(x + w - 0.5f, y + h - 0.5f); GL11.glVertex2f(x + 0.5f, y + h - 0.5f);
                GL11.glEnd();

                float cy = y + h - iconTopOffset;

                // Distance dotted-line / range marker icon
                float dx0 = x + lay.xDist + 4f;
                float dx1 = x + lay.xDist + 24f;
                GL11.glColor4f(0.65f, 0.82f, 0.92f, 0.95f * a);
                GL11.glLineWidth(1.5f);
                GL11.glBegin(GL11.GL_LINES);
                for (float d = dx0 + 3f; d < dx1 - 3f; d += 4.5f) {
                    GL11.glVertex2f(d, cy);
                    GL11.glVertex2f(Math.min(d + 2.2f, dx1 - 3f), cy);
                }
                GL11.glEnd();
                // Two small endpoint diamonds
                drawDiamond(dx0, cy, 2.2f);
                drawDiamond(dx1, cy, 2.2f);

                // Ship chevron icon (cyan)
                float sx = x + lay.xShip + 7f;
                GL11.glColor4f(0.65f, 0.88f, 0.96f, 0.95f * a);
                GL11.glBegin(GL11.GL_TRIANGLES);
                GL11.glVertex2f(sx, cy + 5.5f);
                GL11.glVertex2f(sx - 4.5f, cy - 4.5f);
                GL11.glVertex2f(sx, cy - 2.0f);
                GL11.glVertex2f(sx, cy + 5.5f);
                GL11.glVertex2f(sx, cy - 2.0f);
                GL11.glVertex2f(sx + 4.5f, cy - 4.5f);
                GL11.glEnd();

                // 0.9.0: Host-only red × kick button on the right edge of each guest row
                boolean localIsHost = MultiplayerSession.get().isHostSide();
                if (localIsHost && rows != null) {
                    GL11.glLineWidth(1.6f);
                    for (int ri = 0; ri < rows.size(); ri++) {
                        PlayerRow kr = rows.get(ri);
                        if (!shouldShowKickButton(kr, true)) continue;
                        float rCenterY = (y + h) - (rowsTopOffset() + ri * ROW_HEIGHT + ROW_HEIGHT * 0.5f);
                        float kx = x + lay.minBtnX + lay.minBtnW * 0.5f;
                        float hs = 4.0f;
                        GL11.glColor4f(0.95f, 0.30f, 0.28f, 0.88f * a);
                        GL11.glBegin(GL11.GL_LINES);
                        GL11.glVertex2f(kx - hs, rCenterY - hs); GL11.glVertex2f(kx + hs, rCenterY + hs);
                        GL11.glVertex2f(kx - hs, rCenterY + hs); GL11.glVertex2f(kx + hs, rCenterY - hs);
                        GL11.glEnd();
                    }
                    GL11.glLineWidth(1f);
                }

                // 1.1.0: role icons left of each name, plus Pause/Play and Speed-Up icon columns.
                if (rows != null) {
                    float headerCy = (y + h) - (HEADER_HEIGHT + COL_HEADER_HEIGHT * 0.5f) - 1f;
                    GL11.glColor4f(0.49f, 0.78f, 0.88f, 0.9f * a);
                    drawPauseBars(x + lay.xPause + lay.wPause * 0.5f, headerCy, 0.8f);
                    drawFastForward(x + lay.xSpeed + lay.wSpeed * 0.5f, headerCy, 0.8f);
                    for (int ri = 0; ri < rows.size(); ri++) {
                        PlayerRow rr = rows.get(ri);
                        if (rr == null || isHostDisconnectStatusRow(rr) || "_waiting".equals(rr.peerId)) continue;
                        float rcy = (y + h) - (rowsTopOffset() + ri * ROW_HEIGHT + ROW_HEIGHT * 0.5f);
                        boolean rider = isRiderRow(rr);
                        float ix = x + lay.xPlayer + 5f + (rider ? RIDER_INDENT : 0f);
                        if (rider) {
                            // Crisp GL right-angle tree connector (└) under parent fleet row
                            float spineX = x + lay.xPlayer + 5f;
                            GL11.glColor4f(0.45f, 0.68f, 0.78f, 0.80f * a);
                            GL11.glLineWidth(1.25f);
                            GL11.glBegin(GL11.GL_LINE_STRIP);
                            GL11.glVertex2f(spineX, rcy + ROW_HEIGHT * 0.45f);
                            GL11.glVertex2f(spineX, rcy);
                            GL11.glVertex2f(ix - RIDER_CONNECTOR_END_INSET, rcy);
                            GL11.glEnd();
                            // Vanilla officer sprite for Ride-Along Co-Pilot (GL double-chevron fallback)
                            if (!drawVanillaRoleSprite(SPRITE_ROLE_RIDER, ix, rcy, 14f, a)) {
                                GL11.glColor4f(0.55f, 0.78f, 0.88f, 0.92f * a);
                                GL11.glLineWidth(1.4f);
                                GL11.glBegin(GL11.GL_LINE_STRIP);
                                GL11.glVertex2f(ix - 3.5f, rcy - 3.5f); GL11.glVertex2f(ix, rcy + 0.5f); GL11.glVertex2f(ix + 3.5f, rcy - 3.5f);
                                GL11.glEnd();
                                GL11.glBegin(GL11.GL_LINE_STRIP);
                                GL11.glVertex2f(ix - 3.5f, rcy + 0.5f); GL11.glVertex2f(ix, rcy + 4.5f); GL11.glVertex2f(ix + 3.5f, rcy + 0.5f);
                                GL11.glEnd();
                            }
                        } else if (isRoomHost(rr)) {
                            // Vanilla mission star sprite for Room Host (GL gold crown fallback)
                            if (!drawVanillaRoleSprite(SPRITE_ROLE_HOST, ix, rcy, 14f, a)) {
                                drawHostCrown(ix, rcy, a);
                            }
                        } else {
                            // Vanilla fleet sprite for Own-Fleet Guest (GL cyan chevron fallback)
                            if (!drawVanillaRoleSprite(SPRITE_ROLE_OWN_FLEET, ix, rcy, 14f, a)) {
                                GL11.glColor4f(0.50f, 0.88f, 1.0f, 0.95f * a);
                                GL11.glBegin(GL11.GL_TRIANGLES);
                                GL11.glVertex2f(ix, rcy + 5f);
                                GL11.glVertex2f(ix - 4f, rcy - 4f);
                                GL11.glVertex2f(ix + 4f, rcy - 4f);
                                GL11.glEnd();
                            }
                        }
                        int pi = pauseColumnIcon(rider, time.paused, time.pauseVote(rr.peerId));
                        float pcx = x + lay.xPause + lay.wPause * 0.5f;
                        if (pi == ICON_PAUSE) {
                            GL11.glColor4f(1.0f, 0.72f, 0.25f, 0.98f * a);
                            drawPauseBars(pcx, rcy, 1f);
                        } else if (pi == ICON_PLAY) {
                            GL11.glColor4f(0.35f, 1.0f, 0.45f, 0.98f * a);
                            GL11.glBegin(GL11.GL_TRIANGLES);
                            GL11.glVertex2f(pcx - 3.5f, rcy + 5f); GL11.glVertex2f(pcx - 3.5f, rcy - 5f); GL11.glVertex2f(pcx + 4.5f, rcy);
                            GL11.glEnd();
                        } else if (pi == ICON_DASH) {
                            GL11.glColor4f(0.55f, 0.62f, 0.68f, 0.7f * a);
                            drawDash(pcx, rcy);
                        }
                        int si = speedColumnIcon(rider, time.speeding(rr.peerId));
                        float scx = x + lay.xSpeed + lay.wSpeed * 0.5f;
                        if (si == ICON_SPEED) {
                            GL11.glColor4f(0.35f, 0.90f, 1.0f, 0.98f * a);
                            drawFastForward(scx, rcy, 1f);
                        } else if (si == ICON_DASH) {
                            GL11.glColor4f(0.55f, 0.62f, 0.68f, 0.7f * a);
                            drawDash(scx, rcy);
                        }
                    }
                    GL11.glLineWidth(1f);
                }

                // Top-right minimize triangle: aligned vertically with MinimizedPlugin's 22x22 top-right button so toggling never shifts vertically
                float mx = (x + w) - MINIMIZED_SIZE * 0.5f;
                float minCy = (y + h) - MINIMIZED_SIZE * 0.5f;
                GL11.glColor4f(0.60f, 0.88f, 0.98f, 0.92f * a);
                GL11.glBegin(GL11.GL_TRIANGLES);
                GL11.glVertex2f(mx - 4.5f, minCy + 3.5f);
                GL11.glVertex2f(mx + 4.5f, minCy + 3.5f);
                GL11.glVertex2f(mx + 4.5f, minCy - 4.5f);
                GL11.glEnd();
            } finally {
                GL11.glPopAttrib();
            }
        }
    }

    /**
     * Draws a vanilla Starsector icon sprite centered at (cx, cy), scaled to {@code size}x{@code size} UI units.
     * Re-enables GL_TEXTURE_2D for the sprite draw and restores GL_TEXTURE_2D disabled for subsequent GL primitives.
     * Returns false if the sprite is unavailable (e.g. headless unit tests), allowing the GL fallback to run.
     */
    private static boolean drawVanillaRoleSprite(String path, float cx, float cy, float size, float alpha) {
        if (path == null || path.isEmpty()) return false;
        try {
            com.fs.starfarer.api.graphics.SpriteAPI sp = Global.getSettings().getSprite(path);
            if (sp == null) return false;
            sp.setSize(size, size);
            sp.setAlphaMult(alpha);
            GL11.glEnable(GL11.GL_TEXTURE_2D);
            try {
                sp.renderAtCenter(cx, cy);
            } finally {
                GL11.glDisable(GL11.GL_TEXTURE_2D);
            }
            return true;
        } catch (Throwable ignored) {
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            return false;
        }
    }

    /** Crisp gold crown icon fallback for the Room Host in the 3-icon role system. */
    private static void drawHostCrown(float cx, float cy, float a) {
        GL11.glColor4f(1.0f, 0.82f, 0.29f, 0.96f * a);
        // Base band
        GL11.glBegin(GL11.GL_QUADS);
        GL11.glVertex2f(cx - 4.5f, cy - 4.0f);
        GL11.glVertex2f(cx + 4.5f, cy - 4.0f);
        GL11.glVertex2f(cx + 4.5f, cy - 1.5f);
        GL11.glVertex2f(cx - 4.5f, cy - 1.5f);
        GL11.glEnd();
        // Three crown points (left, center tall, right)
        GL11.glBegin(GL11.GL_TRIANGLES);
        GL11.glVertex2f(cx - 4.5f, cy - 1.5f); GL11.glVertex2f(cx - 4.5f, cy + 3.0f); GL11.glVertex2f(cx - 1.5f, cy - 1.5f);
        GL11.glVertex2f(cx - 2.2f, cy - 1.5f); GL11.glVertex2f(cx, cy + 4.8f);       GL11.glVertex2f(cx + 2.2f, cy - 1.5f);
        GL11.glVertex2f(cx + 1.5f, cy - 1.5f); GL11.glVertex2f(cx + 4.5f, cy + 3.0f); GL11.glVertex2f(cx + 4.5f, cy - 1.5f);
        GL11.glEnd();
    }

    private static void drawPauseBars(float cx, float cy, float k) {
        float bw = 2.2f * k, bh = 5f * k, gap = 1.6f * k;
        GL11.glBegin(GL11.GL_QUADS);
        GL11.glVertex2f(cx - gap - bw, cy - bh); GL11.glVertex2f(cx - gap, cy - bh);
        GL11.glVertex2f(cx - gap, cy + bh); GL11.glVertex2f(cx - gap - bw, cy + bh);
        GL11.glVertex2f(cx + gap, cy - bh); GL11.glVertex2f(cx + gap + bw, cy - bh);
        GL11.glVertex2f(cx + gap + bw, cy + bh); GL11.glVertex2f(cx + gap, cy + bh);
        GL11.glEnd();
    }

    private static void drawFastForward(float cx, float cy, float k) {
        float tw = 4.5f * k, th = 4.5f * k;
        GL11.glBegin(GL11.GL_TRIANGLES);
        GL11.glVertex2f(cx - tw, cy + th); GL11.glVertex2f(cx - tw, cy - th); GL11.glVertex2f(cx, cy);
        GL11.glVertex2f(cx, cy + th); GL11.glVertex2f(cx, cy - th); GL11.glVertex2f(cx + tw, cy);
        GL11.glEnd();
    }

    private static void drawDash(float cx, float cy) {
        GL11.glLineWidth(1.5f);
        GL11.glBegin(GL11.GL_LINES);
        GL11.glVertex2f(cx - 3.5f, cy); GL11.glVertex2f(cx + 3.5f, cy);
        GL11.glEnd();
    }

    /** Compact square shown when the Player List HUD is minimized; click to restore. */
    private final class MinimizedPlugin extends BaseCustomUIPanelPlugin {
        private PositionAPI pos;
        @Override public void positionChanged(PositionAPI position) { this.pos = position; }

        @Override public void processInput(List<InputEventAPI> events) {
            if (pos == null || events == null) return;
            float px = pos.getX(), py = pos.getY(), pw = pos.getWidth(), ph = pos.getHeight();
            for (InputEventAPI e : events) {
                if (e == null || e.isConsumed()) continue;
                if (e.isMouseMoveEvent() || e.isMouseDownEvent()) {
                    float mx = e.getX(); // InputEventAPI coords are already UI-scaled by the game
                    float my = e.getY();
                    boolean inside = mx >= px && mx <= px + pw && my >= py && my <= py + ph;
                    if (e.isMouseDownEvent() && e.isLMBDownEvent() && inside) {
                        e.consume();
                        removeTooltipPanel();
                        MultiplayerConfig.setHudMinimized(false);
                        lastSignature = "";
                        return;
                    }
                    if (inside) {
                        showHeaderTooltip("Expand player list", px + pw * 0.5f, py - 2f);
                    } else if (activeTooltipText != null) {
                        removeTooltipPanel();
                    }
                }
            }
        }

        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            float x = pos.getX(), y = pos.getY(), w = pos.getWidth(), h = pos.getHeight();
            float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
            GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
            try {
                GL11.glDisable(GL11.GL_TEXTURE_2D);
                GL11.glEnable(GL11.GL_BLEND);
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GL11.glColor4f(0.04f, 0.08f, 0.13f, 0.84f * a);
                GL11.glBegin(GL11.GL_QUADS);
                GL11.glVertex2f(x, y); GL11.glVertex2f(x + w, y);
                GL11.glVertex2f(x + w, y + h); GL11.glVertex2f(x, y + h);
                GL11.glEnd();
                GL11.glLineWidth(1f);
                GL11.glColor4f(0.35f, 0.75f, 0.90f, 0.78f * a);
                GL11.glBegin(GL11.GL_LINE_LOOP);
                GL11.glVertex2f(x + 0.5f, y + 0.5f); GL11.glVertex2f(x + w - 0.5f, y + 0.5f);
                GL11.glVertex2f(x + w - 0.5f, y + h - 0.5f); GL11.glVertex2f(x + 0.5f, y + h - 0.5f);
                GL11.glEnd();

                // Expand triangle pointing down-left
                float cx = x + w * 0.5f, cy = y + h * 0.5f;
                GL11.glColor4f(0.65f, 0.90f, 1.0f, 0.95f * a);
                GL11.glBegin(GL11.GL_TRIANGLES);
                GL11.glVertex2f(cx - 4.5f, cy - 4.5f);
                GL11.glVertex2f(cx + 4.5f, cy - 4.5f);
                GL11.glVertex2f(cx - 4.5f, cy + 4.5f);
                GL11.glEnd();
            } finally {
                GL11.glPopAttrib();
            }
        }
    }

    /** Crisp dark navy/cyan background for the column-header hover tooltip box. */
    private static final class TooltipBgPlugin extends BaseCustomUIPanelPlugin {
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
                GL11.glColor4f(0.03f, 0.07f, 0.12f, 1.0f * a);
                GL11.glBegin(GL11.GL_QUADS);
                GL11.glVertex2f(x, y); GL11.glVertex2f(x + w, y);
                GL11.glVertex2f(x + w, y + h); GL11.glVertex2f(x, y + h);
                GL11.glEnd();
                GL11.glLineWidth(1f);
                GL11.glColor4f(0.45f, 0.85f, 0.98f, 0.85f * a);
                GL11.glBegin(GL11.GL_LINE_LOOP);
                GL11.glVertex2f(x + 0.5f, y + 0.5f); GL11.glVertex2f(x + w - 0.5f, y + 0.5f);
                GL11.glVertex2f(x + w - 0.5f, y + h - 0.5f); GL11.glVertex2f(x + 0.5f, y + h - 0.5f);
                GL11.glEnd();
            } finally {
                GL11.glPopAttrib();
            }
        }
    }

    private static void drawDiamond(float cx, float cy, float r) {
        GL11.glBegin(GL11.GL_QUADS);
        GL11.glVertex2f(cx, cy + r);
        GL11.glVertex2f(cx + r, cy);
        GL11.glVertex2f(cx, cy - r);
        GL11.glVertex2f(cx - r, cy);
        GL11.glEnd();
    }

    /**
     * Legacy subtle translucent light-gray dashed tether line from player fleet to current follow target.
     * While a multiplayer session is linked this layer draws nothing: every active follow link is drawn by
     * FollowLinesRenderer instead, identically for the Host, Own-Fleet guests and riders. It draws no chevrons
     * or animated triangles, so an animated chevron line seen in play is not produced here.
     */

    private static final class TetherPlugin extends BaseCustomUIPanelPlugin {
        @Override public void renderBelow(float alphaMult) {
            try {
                SectorAPI sector = Global.getSector();
                if (sector == null) return;
                ViewportAPI vp = sector.getViewport();
                if (vp == null) return;
                // Follow lines for every active link are drawn by FollowLinesRenderer (campaign UI render listener).
                if (MultiplayerSession.get().isLinked()) return;
                float scale = uiScale();
                // 0.10.0: campaign skirmish visuals are driven natively via BattleAPI in LiveCombatGame.

                CampaignFleetAPI me = sector.getPlayerFleet();
                SectorEntityToken target = FollowPartnerController.get().getCurrentTetherTarget();
                if (me == null || target == null || me.getLocation() == null || target.getLocation() == null) return;
                if (me.getContainingLocation() != target.getContainingLocation()) return;
                float sx1 = vp.convertWorldXtoScreenX(me.getLocation().x) / scale;
                float sy1 = vp.convertWorldYtoScreenY(me.getLocation().y) / scale;
                float sx2 = vp.convertWorldXtoScreenX(target.getLocation().x) / scale;
                float sy2 = vp.convertWorldYtoScreenY(target.getLocation().y) / scale;
                float dx = sx2 - sx1, dy = sy2 - sy1;
                float len = (float) Math.sqrt(dx * dx + dy * dy);
                if (len < 12f) return;
                float ux = dx / len, uy = dy / len;
                float a = (alphaMult <= 0f ? 1f : Math.min(1f, alphaMult)) * 0.45f;
                float dash = 10f, gap = 7f, step = dash + gap;

                GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
                try {
                    GL11.glDisable(GL11.GL_TEXTURE_2D);
                    GL11.glEnable(GL11.GL_BLEND);
                    GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                    GL11.glLineWidth(1.5f);
                    GL11.glColor4f(0.80f, 0.85f, 0.90f, a);
                    GL11.glBegin(GL11.GL_LINES);
                    for (float d = 14f; d < len - 10f; d += step) {
                        float e = Math.min(d + dash, len - 10f);
                        GL11.glVertex2f(sx1 + ux * d, sy1 + uy * d);
                        GL11.glVertex2f(sx1 + ux * e, sy1 + uy * e);
                    }
                    GL11.glEnd();
                } finally {
                    GL11.glPopAttrib();
                }
            } catch (RuntimeException ignored) {}
        }

    }
}
