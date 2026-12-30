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
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.7.2: Top-right Player List HUD table with:
 *  - Tight top-right corner placement & persisted minimize triangle (collapses to compact square)
 *  - Separate Distance column with left-aligned "Dist" header
 *  - Green Location highlight for whichever player currently holds world authority (no bottom footer)
 *  - Widened Credits column with whole-thousands formatting for 100K..999K (never wraps)
 *  - Reliable coordinate-based hover tooltips on ALL 8 column headings at 100%, 125%, and 150% scaling
 *  - Follow Partner dashed tether line
 */
public final class MultiplayerHudPanel {
    private static final Logger log = Global.getLogger(MultiplayerHudPanel.class);

    public static final float PANEL_WIDTH = 736f;
    public static final float MINIMIZED_SIZE = 22f;

    /** Pure: distance from the panel's right edge to the minimize/expand toggle icon center (identical in both states). */
    public static float toggleButtonRightInset() { return MINIMIZED_SIZE * 0.5f; }
    /** Pure: distance from the panel's top edge to the minimize/expand toggle icon center (identical in both states). */
    public static float toggleButtonTopInset() { return MINIMIZED_SIZE * 0.5f; }

    /** Pure: screen-space {centerX, centerY} of the minimize/expand toggle button for the given PanelBounds. */
    public static float[] toggleButtonScreenCenter(PanelBounds bounds) {
        if (bounds == null) return new float[] {0f, 0f};
        return new float[] {
            bounds.x + bounds.width - toggleButtonRightInset(),
            bounds.y + bounds.height - toggleButtonTopInset()
        };
    }

    /** Pure: hit-tests the top-right minimize/expand toggle square in panel-local coords (x from left, y from top). */
    public static boolean hitTestMinimizeToggle(float localX, float localTopY, float panelWidth) {
        return localX >= panelWidth - MINIMIZED_SIZE && localX <= panelWidth
                && localTopY >= 0f && localTopY <= MINIMIZED_SIZE;
    }
    /** 0.10.1: top summary line ("Players (N)  |  Colonies: K") above the column headings. */
    public static final float TOP_PAD = 10f;
    public static final float HEADER_HEIGHT = 26f;
    public static final float COL_HEADER_HEIGHT = 24f;
    public static final float ROW_HEIGHT = 24f;
    public static final float ROW_HEIGHT_COMPACT = 24f;
    public static final long STALL_HEARTBEAT_MS = 2000L;
    public static final float PACKET_LOSS_WARN_PCT = 2.5f;
    public static final float SUMMARY_HEIGHT = 0f;
    public static final float PAD_TOP_BOTTOM = 20f;
    /** 1.1.0: duplicate time-control footer removed; bottom-center banner + per-player icons carry time state. */
    public static final float FOOTER_HEIGHT = 0f;
    /** 1.1.0: width of each narrow time-control icon column (Pause/Play and Speed-Up). */
    public static final float TIME_ICON_W = 18f;
    /** 1.1.0: width reserved left of each player name for the vanilla role sprite icon. */
    public static final float ROLE_ICON_W = 16f;
    /** Approved A-Filled role sprites; colors are embedded in the textures. */
    public static final String SPRITE_ROLE_HOST = "graphics/ui/mp_role_host_16x.png";
    public static final String SPRITE_ROLE_SHIP = "graphics/ui/mp_role_ship_16x.png";
    public static final String SPRITE_ROLE_OWN_FLEET = "graphics/ui/mp_role_fleet_16x.png";
    public static final String SPRITE_ROLE_RIDER = "graphics/ui/mp_role_ride_along_16x.png";
    public static final String SPRITE_ROLE_SPECTATOR = "graphics/ui/mp_role_spectator_16x.png";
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
    /** 1.1.0: Player List status label and distinct muted neutral accent for read-only Spectators. */
    public static final String STATUS_SPECTATING = "Spectating";
    public static final Color SPECTATING_STATUS_COLOR = new Color(165, 175, 195);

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
        /** Spectator's watched fleet owner peer id ("" = the session Host, "-" = no target / free-cam). */
        public final String spectateTarget;
        /** Tree connector assigned by sorting: 0 none, 1 more siblings follow, 2 last child, 3 unattached rider/spectator. */
        public final int treeConnector;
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
            this.spectateTarget = "";
            this.treeConnector = 0;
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
            this.spectateTarget = src.spectateTarget;
            this.treeConnector = src.treeConnector;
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
            this.spectateTarget = src.spectateTarget;
            this.treeConnector = src.treeConnector;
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
            this.spectateTarget = src.spectateTarget;
            this.treeConnector = src.treeConnector;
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
            this.spectateTarget = src.spectateTarget;
            this.treeConnector = src.treeConnector;
            this.supplies = supplies;
            this.supplyDays = supplyDays;
        }

        private PlayerRow(PlayerRow src, int treeConnector, boolean marker) {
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
            this.spectateTarget = src.spectateTarget;
            this.treeConnector = treeConnector;
            this.supplies = src.supplies;
            this.supplyDays = src.supplyDays;
        }

        private PlayerRow(PlayerRow src, String spectateTarget) {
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
            this.spectateTarget = spectateTarget == null ? "" : spectateTarget.trim();
            this.treeConnector = src.treeConnector;
            this.supplies = src.supplies;
            this.supplyDays = src.supplyDays;
        }

        /** Returns a copy of the row tagged with the fleet owner this Spectator is watching. */
        public static PlayerRow withSpectateTarget(PlayerRow r, String spectateTarget) {
            return r == null ? null : new PlayerRow(r, spectateTarget);
        }

        static PlayerRow withTreeConnector(PlayerRow r, int treeConnector) {
            return r == null ? null : new PlayerRow(r, treeConnector, true);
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
        return TOP_PAD + HEADER_HEIGHT + COL_HEADER_HEIGHT;
    }

    /** Pure column geometry for the Player List HUD (also used for hit-testing tooltips & scaling tests). */
    public static final class ColumnLayout {
        public final float padX = 14f;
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
            float innerW = Math.max(180f, minBtnX - padX);

            this.wDist = 72f;
            this.wCred = 54f;
            this.wSup = 84f; // fits the widest "count (days)" text, e.g. "9.9K (99+d)", with margin so it never clips
            this.wShip = 28f;
            this.wPing = showLatency ? PING_COL_MIN_W : 0f;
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
            this.minBtnX = right;
        }
    }

    // ------------------------------------------------------------------ dynamic content-sized columns

    /** Measures rendered text width in the Players HUD font; implementations may return a negative value when unavailable. */
    public interface TextWidth {
        float width(String text);
    }

    /** Legacy fixed-layout Ping width; the live content-sized layout does not use this floor. */
    public static final float PING_COL_MIN_W = 76f;
    /** Width taken by the connection warning icon drawn right of the ping text. */
    public static final float PING_WARNING_ICON_W = 13f;
    public static final float PING_WARNING_GAP = 4f;
    public static final float SHIP_HEADER_ICON_W = 13f;
    public static final String EMPTY_FLEET_CELL = "--";

    private static final float MENU_BTN_W = 54f;
    private static final float DISTRESS_BTN_W = 70f;
    private static final float PING_BTN_W = 50f;
    private static final float TOOLBAR_BTN_GAP = 6f;
    private static final float TOOLBAR_RIGHT_GAP = 8f;
    private static final float TOOLBAR_W = MENU_BTN_W + DISTRESS_BTN_W + PING_BTN_W
            + TOOLBAR_BTN_GAP * 2f + TOOLBAR_RIGHT_GAP;

    /** Horizontal slack added to each text column beyond its widest header/cell text (covers TooltipMakerAPI internal wrap margin at 100-150% UI scale). */
    public static final float COL_TEXT_PAD = 20f;
    /** Right chrome matching the top-right minimize toggle zone (no leftover blank column strip). */
    private static final float PANEL_RIGHT_CHROME = MINIMIZED_SIZE;

    /** Advance widths of printable ASCII in Starsector's default insignia15LTaa font. */
    private static final int[] FALLBACK_ADVANCES = {4, 4, 5, 8, 9, 7, 9, 3, 4, 3, 4, 8, 3, 4, 4, 4, 7, 5, 7, 7, 7, 7, 7, 7, 7, 7, 4, 4, 8, 8, 8, 8, 11, 9, 9, 9, 10, 8, 8, 11, 10, 2, 5, 9, 8, 10, 9, 10, 9, 11, 9, 9, 7, 9, 8, 12, 8, 8, 8, 4, 4, 4, 8, 7, 3, 8, 8, 7, 9, 8, 4, 8, 7, 2, 4, 7, 3, 10, 7, 8, 8, 9, 3, 6, 4, 7, 6, 9, 7, 7, 6, 4, 3, 4, 8};

    /** Headless-safe fallback width estimate for the small HUD font (used when no font measurement is available). */
    public static float estimateTextWidth(String text) {
        if (text == null || text.isEmpty()) return 0f;
        float w = 0f;
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (c >= 32 && c <= 126) w += FALLBACK_ADVANCES[c - 32];
            else if (c == 0x2014) w += 14f;
            else if (c >= 0x2E80) w += 15f;
            else w += 8f;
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

    /** Pure: panel width produced by a content-sized column layout. */
    public static float contentPanelWidth(ColumnLayout lay) {
        return lay.minBtnX + PANEL_RIGHT_CHROME;
    }

    /** Ride-Alongs and Spectators do not own an independent fleet, so they do not repeat fleet totals. */
    public static boolean hidesFleetTotals(PlayerRow r) {
        if (r == null || isRoomHost(r)) return false;
        return isRiderRow(r) || STATUS_SPECTATING.equals(r.statusTag) || isAttachedChildRow(r);
    }

    public static String creditsCellText(PlayerRow r) {
        return hidesFleetTotals(r) || r.credits < 0L ? EMPTY_FLEET_CELL : formatCredits(r.credits);
    }

    public static String suppliesCellText(PlayerRow r) {
        return hidesFleetTotals(r) ? EMPTY_FLEET_CELL : formatSuppliesCell(r);
    }

    public static String shipsCellText(PlayerRow r) {
        return hidesFleetTotals(r) || r.ships < 0 ? EMPTY_FLEET_CELL : Integer.toString(r.ships);
    }

    /** Decides whether a row currently shows a connection warning icon. */
    public interface WarningCheck {
        boolean warning(PlayerRow r);
    }

    private static WarningCheck runtimeWarnings() {
        float loss = -1f;
        try {
            MultiplayerHelperClient.Snapshot snap = MultiplayerHelperClient.session().snapshot();
            if (snap != null && snap.status != null) loss = snap.status.packetLossPct;
        } catch (RuntimeException ignored) {}
        boolean reconnecting = false;
        try { reconnecting = RiderHostDisconnectController.get().isInGrace(); } catch (RuntimeException ignored) {}
        final float lossPct = loss;
        final boolean grace = reconnecting;
        return new WarningCheck() {
            public boolean warning(PlayerRow r) {
                return r != null && !r.isLocal && isConnectionUnhealthy(isRowStalled(r), lossPct, grace);
            }
        };
    }

    /** Left edge of the warning icon, immediately to the right of the rendered ping text. */
    public static float pingWarningLeft(ColumnLayout lay, String pingText, TextWidth tw) {
        return lay.xPing + measure(tw, singleLine(pingText)) + PING_WARNING_GAP;
    }

    /** Centre of the Ships header icon; ship counts are centred directly beneath it. */
    public static float shipCenter(ColumnLayout lay) {
        return lay.xShip + Math.max(SHIP_HEADER_ICON_W, lay.wShip - COL_TEXT_PAD) * 0.5f;
    }

    public static float shipTextX(ColumnLayout lay, String text, TextWidth tw) {
        return Math.max(lay.xShip, shipCenter(lay) - measure(tw, singleLine(text)) * 0.5f);
    }

    /** Per-session widest measured content of every column. Viewport constraints never erase these values. */
    public static final class SessionColumnWidths {
        private final float[] widths = new float[8];
        private final float[] displayed = new float[8];
        private float span;
        private MultiplayerSession session;
        private SectorAPI sector;
        private String sessionId = "";
        private boolean active;

        public void reset() {
            java.util.Arrays.fill(widths, 0f);
            java.util.Arrays.fill(displayed, 0f);
            span = 0f;
        }

        /** Returns true when the previous session's widths were discarded. */
        public boolean observe(MultiplayerSession current, SectorAPI currentSector, boolean grace) {
            boolean linked = current != null && (current.isLinked() || current.isHosting());
            if (!linked && !grace) {
                boolean changed = active;
                reset();
                active = false;
                session = null;
                sector = null;
                sessionId = "";
                return changed;
            }
            String id = current == null ? "" : current.getHostSessionId();
            if (id == null) id = "";
            if (current != null && !current.isHostSide()) {
                id = current.getLastHostSessionId();
                if (id == null) id = "";
            }
            boolean changed = active && ((current != null && session != null && current != session)
                    || (currentSector != null && sector != null && currentSector != sector)
                    || (!id.isEmpty() && !sessionId.isEmpty() && !id.equals(sessionId)));
            if (changed) {
                reset();
                sessionId = "";
            }
            active = true;
            if (current != null) session = current;
            if (currentSector != null) sector = currentSector;
            if (!id.isEmpty()) sessionId = id;
            return changed;
        }
    }

    public static ColumnLayout computeContentColumnLayout(List<PlayerRow> rows, boolean showLatency, float screenW, TextWidth tw) {
        return computeContentColumnLayout(rows, showLatency, screenW, tw, null, runtimeWarnings());
    }

    /**
     * Dynamic content-sized column layout: each column is as wide as its widest header or visible cell,
     * including inline icons and uniform padding. Only the viewport limits the panel.
     */
    public static ColumnLayout computeContentColumnLayout(List<PlayerRow> rows, boolean showLatency, float screenW,
                                                          TextWidth tw, SessionColumnWidths state, WarningCheck warnings) {
        float[] c = new float[] {
            measure(tw, "Player"), measure(tw, "Status"), measure(tw, "Location"), measure(tw, "Dist"),
            measure(tw, "$"), measure(tw, "Supplies"), SHIP_HEADER_ICON_W, showLatency ? measure(tw, "Ping") : 0f
        };
        float span = 0f;
        if (rows != null) {
            for (PlayerRow r : rows) {
                if (r == null) continue;
                if (isHostDisconnectStatusRow(r)) {
                    span = Math.max(span, measure(tw, singleLine(r.name)));
                    continue;
                }
                if ("_waiting".equals(r.peerId)) continue;
                c[0] = Math.max(c[0], nameIndent(r) + measure(tw, singleLine(rowNameText(r))));
                c[1] = Math.max(c[1], measure(tw, singleLine(displayStatusText(r))));
                c[2] = Math.max(c[2], measure(tw, singleLine(splitLocation(r.locationLine))));
                c[3] = Math.max(c[3], measure(tw, singleLine(r.distanceText)));
                c[4] = Math.max(c[4], measure(tw, creditsCellText(r)));
                c[5] = Math.max(c[5], measure(tw, suppliesCellText(r)));
                c[6] = Math.max(c[6], measure(tw, shipsCellText(r)));
                if (showLatency) {
                    float ping = measure(tw, singleLine(compactPing(r.latencyLine)));
                    if (warnings != null && warnings.warning(r)) ping += PING_WARNING_GAP + PING_WARNING_ICON_W;
                    c[7] = Math.max(c[7], ping);
                }
            }
        }
        float[] w = new float[8];
        for (int i = 0; i < 8; i++) {
            w[i] = (float) Math.ceil(c[i]) + COL_TEXT_PAD;
            if (state != null) {
                if (i != 7 || showLatency) state.widths[i] = Math.max(state.widths[i], w[i]);
                w[i] = state.widths[i];
            }
        }
        if (!showLatency) w[7] = 0f;

        int n = rows == null ? 0 : rows.size();
        float toolbarNeed = measure(tw, summaryLine(n, 0)) + COL_TEXT_PAD + TOOLBAR_W;
        float required = Math.max(toolbarNeed, span > 0f ? span + COL_TEXT_PAD : 0f);
        if (state != null) {
            state.span = Math.max(state.span, required);
            required = state.span;
        }
        float total = 0f;
        for (float v : w) total += v;
        if (required > total) {
            // The top toolbar needs room for the summary and all three buttons. Share any extra space
            // between the two flexible columns without storing it, so later content growth absorbs it.
            float extra = (float) Math.ceil(required - total);
            w[0] += extra * 0.5f;
            w[2] += extra * 0.5f;
        }

        if (state != null) {
            // Keep the displayed columns stable too, including space previously given to the top toolbar.
            for (int i = 0; i < 8; i++) {
                if (i == 7 && !showLatency) continue;
                state.displayed[i] = Math.max(state.displayed[i], w[i]);
                w[i] = state.displayed[i];
            }
        }

        float chrome = 14f + PANEL_RIGHT_CHROME + TIME_ICON_W * 2f;
        float maxPanel = screenW > 64f ? screenW - MARGIN_RIGHT * 2f : PANEL_WIDTH;
        float fixed = chrome + w[1] + w[3] + w[4] + w[5] + w[6] + w[7];
        float avail = Math.max(0f, maxPanel - fixed);
        if (w[0] + w[2] > avail) {
            // Water-filling: shorten the wider flexible column first, keeping the shorter one intact when possible.
            float small = Math.min(w[0], w[2]);
            float a, b;
            if (small * 2f <= avail) {
                a = small;
                b = avail - small;
            } else {
                a = avail * 0.5f;
                b = avail * 0.5f;
            }
            if (w[0] <= w[2]) { w[0] = a; w[2] = b; }
            else { w[0] = b; w[2] = a; }
        }
        return new ColumnLayout(showLatency, w[0], w[1], w[2], w[3], w[4], w[5], w[6], w[7]);
    }

    /** Pure: returns true when any column changed and the built HUD must be replaced. */
    public static boolean layoutNeedsRebuild(ColumnLayout built, ColumnLayout needed) {
        if (built == null || needed == null) return true;
        return built.showLatency != needed.showLatency
                || Math.abs(needed.wPlayer - built.wPlayer) > 0.5f
                || Math.abs(needed.wStatus - built.wStatus) > 0.5f
                || Math.abs(needed.wLoc - built.wLoc) > 0.5f
                || Math.abs(needed.wDist - built.wDist) > 0.5f
                || Math.abs(needed.wCred - built.wCred) > 0.5f
                || Math.abs(needed.wSup - built.wSup) > 0.5f
                || Math.abs(needed.wShip - built.wShip) > 0.5f
                || Math.abs(needed.wPing - built.wPing) > 0.5f
                || Math.abs(contentPanelWidth(needed) - contentPanelWidth(built)) > 0.5f;
    }

    /** Panel bounds using the dynamic content-sized width for the given rows. */
    public static PanelBounds computeContentPanelBounds(float screenW, float screenH, List<PlayerRow> rows,
                                                        boolean showLatency, TextWidth tw) {
        ColumnLayout lay = computeContentColumnLayout(rows, showLatency, screenW, tw);
        return boundsForLayout(screenW, screenH, rows, showLatency, lay);
    }

    private static PanelBounds boundsForLayout(float screenW, float screenH, List<PlayerRow> rows,
                                               boolean showLatency, ColumnLayout lay) {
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
    private String lastSignature = "";
    private PartnerFleetRegistry activeRegistry = null;
    private boolean failed = false;
    private final ConnectionHistory connectionHistory = new ConnectionHistory();
    private final List<LiveCell> liveCells = new ArrayList<LiveCell>();
    private boolean updatingCells = false;
    private int cellCursor = 0;
    private HudBgPlugin hudBg = null;
    private ColumnLayout currentLayout = null;
    private TextWidth currentMeasurer = null;
    private float builtScreenW = -1f, builtScreenH = -1f;
    private final java.util.Set<String> warningPeers = new java.util.HashSet<String>();
    private final SessionColumnWidths sessionWidths = new SessionColumnWidths();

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

    /** Pure: formats a player's activity status into a subtle, plain-English cue (Spectators always show "Spectating"). */
    public static String formatPartnerStatusCue(String rawStatus, boolean inBattle, boolean following, boolean riding, boolean spectating) {
        if (spectating) return STATUS_SPECTATING;
        return formatPartnerStatusCue(rawStatus, inBattle, following, riding);
    }

    /** Pure: formats a player's activity status into a subtle, plain-English cue. */
    public static String formatPartnerStatusCue(String rawStatus, boolean inBattle, boolean following, boolean riding) {
        if (inBattle || LocalFleetState.IN_COMBAT.equalsIgnoreCase(rawStatus)) return "In Battle";
        if (riding && LocalFleetState.IN_MARKET.equalsIgnoreCase(rawStatus)) return "Market";
        if (riding) return "Riding";
        if (following) return "Following";
        if (LocalFleetState.IN_MARKET.equalsIgnoreCase(rawStatus)) return "In Market";
        if (LocalFleetState.IN_DIALOG.equalsIgnoreCase(rawStatus)) return "In Dialogue";
        if (LocalFleetState.REFITTING.equalsIgnoreCase(rawStatus)) return "Refitting";
        if (LocalFleetState.PAUSED.equalsIgnoreCase(rawStatus)) return "Paused";
        if (LocalFleetState.IN_MENU.equalsIgnoreCase(rawStatus)) return "In Menu";
        return "";
    }

    /** Pure: returns true when a connection warning icon should appear in the Ping cell. */
    public static boolean isConnectionUnhealthy(boolean stalled, float packetLossPct, boolean reconnecting) {
        return stalled || reconnecting || packetLossPct > PACKET_LOSS_WARN_PCT;
    }

    /** Pure: plain-English multi-line hover tooltip for the Ping cell. */
    public static String formatPingTooltip(int pingMs, float packetLossPct, String connectionType,
                                           boolean stalled, boolean reconnecting) {
        return formatPingTooltip(pingMs, packetLossPct, connectionType, stalled, reconnecting, pingMs, packetLossPct);
    }

    public static String formatPingTooltip(int pingMs, float packetLossPct, String connectionType,
                                           boolean stalled, boolean reconnecting, int peakPing, float peakLoss) {
        StringBuilder sb = new StringBuilder();
        String type = connectionType == null ? "" : connectionType.trim();
        String path;
        if (type.isEmpty() || "none".equalsIgnoreCase(type)) path = reconnecting ? "Reconnecting" : "Unknown";
        else if ("relayed".equalsIgnoreCase(type) || "relay".equalsIgnoreCase(type)) path = "Relay";
        else if ("direct".equalsIgnoreCase(type)) path = "Direct";
        else path = type;
        sb.append("Connection: ").append(path);

        int worstPing = Math.max(pingMs, peakPing);
        float loss = Float.isFinite(packetLossPct) ? packetLossPct : -1f;
        float worstLoss = Float.isFinite(peakLoss) ? Math.max(loss, peakLoss) : loss;
        sb.append("\nPing: ").append(pingMs >= 0 ? (pingMs + " ms") : "--")
          .append(" (30s peak: ").append(worstPing >= 0 ? (worstPing + " ms") : "--").append(')');
        sb.append("\nPacket loss: ").append(loss >= 0f ? String.format(java.util.Locale.ROOT, "%.1f%%", loss) : "--")
          .append(" (30s peak: ").append(worstLoss >= 0f ? String.format(java.util.Locale.ROOT, "%.1f%%", worstLoss) : "--")
          .append(')');
        if (reconnecting) {
            sb.append("\nReconnecting to host...");
        } else if (stalled) {
            sb.append("\nConnection stalled (no heartbeat for over 2s).");
        } else if (loss > PACKET_LOSS_WARN_PCT) {
            sb.append("\nElevated packet loss detected.");
        }
        return sb.toString();
    }

    private static MultiplayerHelperClient.Status helperStatus() {
        try {
            MultiplayerHelperClient.Snapshot hsnap = MultiplayerHelperClient.session().snapshot();
            return hsnap == null ? null : hsnap.status;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void sampleConnections(MultiplayerSession session, long now) {
        MultiplayerHelperClient.Status hst = helperStatus();
        float loss = hst != null ? hst.packetLossPct : -1f;
        java.util.Set<String> ids = new java.util.HashSet<String>();
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp == null || rp.id == null) continue;
            ids.add(rp.id);
            int ping = rp.pingMs >= 0 ? rp.pingMs : (rp.quality != null ? rp.quality.getPingMs() : -1);
            connectionHistory.record(rp.id, now, ping, loss);
        }
        connectionHistory.retainPeers(ids);
        connectionHistory.pruneAll(now);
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
        if (STATUS_SPECTATING.equals(r.statusTag)) return SPECTATING_STATUS_COLOR;
        if ("Market".equals(r.statusTag)) return RESOURCE_ALERT_COLOR;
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
        alert = alert.replace(" | ", "\n");
        String first;
        if (!r.isLocal && overNameCell) {
            if (localIsRider) {
                if (com.makethefuture.multiplayer.net.SharedFleetProtocol.riderMayOpenPartnerMenu(r.peerId, r.riderOf, localRiderOf)) {
                    first = role + " — Click to trade with " + r.name;
                } else {
                    first = alert.isEmpty() ? (r.name + " (" + role + ")") : role;
                }
            } else {
                first = role + " — Click to set course to " + r.name;
            }
        } else if (overNameCell) {
            first = r.name + " (" + role + ")";
        } else {
            first = "";
        }
        StringBuilder sb = new StringBuilder(first);
        if (!alert.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(alert);
        }
        if (isRiderRow(r)) {
            CampaignSpeedAndPauseController.PeerVote v = CampaignSpeedAndPauseController.get().getLastVotes().get(r.peerId);
            if (v != null && v.rider) {
                if (v.pauseVote) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(CampaignSpeedAndPauseController.get().isSharedPaused()
                            ? "Would like to resume (does not vote)" : "Would like to pause (does not vote)");
                }
                if (v.explicitSpeedUp) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append("Would like to speed up (does not vote)");
                }
            }
        }
        return sb.length() == 0 ? null : sb.toString();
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
            if (inCampaign) PlayerProfileConfig.applyCampaign(sector, session, activeRegistry);
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            boolean dialogOpen = ui != null && (ui.isShowingDialog() || ui.getCurrentInteractionDialog() != null);
            boolean menuOpen = (ui != null && ui.isShowingMenu()) || MultiplayerMenuUI.isMenuOpen();
            boolean coreTabOpen = ui != null && ui.getCurrentCoreTab() != null;

            MultiplayerConfig cfg = MultiplayerConfig.get();
            boolean showSession = session != null && (session.isLinked() || session.isHosting());
            // Host disconnect grace window: keep the Player List visible with the reconnecting status row.
            boolean graceStatus = false;
            try { graceStatus = RiderHostDisconnectController.get().shouldShowDisconnectStatus(); } catch (RuntimeException ignored) {}
            if (graceStatus) showSession = true;
            boolean show = shouldShowHud(cfg.isShowHudPanel(), showSession,
                    inCampaign, dialogOpen, menuOpen, coreTabOpen, inCombat);
            if (session != null && (session.isLinked() || session.isHosting())) {
                sampleConnections(session, System.currentTimeMillis());
            } else if (!graceStatus) {
                connectionHistory.clear();
            }
            if (sessionWidths.observe(session, sector, graceStatus)) {
                removePanel();
                log.info("Multiplayer: Players HUD column widths reset for session change");
            }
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
            float sw = Global.getSettings().getScreenWidth();
            float sh = Global.getSettings().getScreenHeight();
            ColumnLayout neededLayout = computeContentColumnLayout(rows, cfg.isShowConnectionQuality(), sw, hudFontMeasurer(), sessionWidths, runtimeWarnings());
            if (panel == null || hudBg == null || !sig.equals(lastSignature)
                    || sw != builtScreenW || sh != builtScreenH
                    || layoutNeedsRebuild(currentLayout, neededLayout)) {
                rebuildPanel(screen, rows, cfg.isShowConnectionQuality(), sig);
            } else {
                updatePanel(rows, cfg.isShowConnectionQuality());
            }
        } catch (RuntimeException e) {
            if (!failed) log.warn("Multiplayer: HUD panel error", e);
            failed = true;
            removePanel();
        }
    }

    public void hide() {
        removePanel();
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

        // Local player; the completed list is sorted by role and display name.
        String selfName = session.myDisplayName();
        String selfRiderOf = "";
        try { selfRiderOf = RiderFleetController.get().getLocalRiderOf(); } catch (RuntimeException ignored) {}
        if (selfRiderOf == null) selfRiderOf = "";
        boolean selfBattle = LiveCombatController.get().isInLiveBattle()
                || Global.getCurrentState() == GameState.COMBAT;
        boolean selfFollowing = FollowPartnerController.get().isFollowing();
        String selfLoc = localLocationName(sector);
        CampaignSpeedAndPauseController sp = CampaignSpeedAndPauseController.get();
        boolean selfSpectator = session.isLocalSpectator();
        boolean selfRider = !selfSpectator && com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(selfRiderOf);
        // 1.1.0: Spectators always show "Spectating"; riders show "Co-Pilot".
        String selfTag = selfSpectator ? STATUS_SPECTATING
                : (selfRider && !selfBattle ? "Co-Pilot"
                : formatPlayerStatusTag(selfBattle, selfFollowing, sp.isPeerSpeedingUp(myPeerId), sp.isSpeedUpActive(), sp.isSharedPaused()));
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
        rows.add(PlayerRow.withSupplies(withPeerId(new PlayerRow(selfName, selfTag, selfSpectator ? false : selfBattle, selfFollowing,
                true, !selfSpectator && localIsAuth, selfLoc, selfSpectator ? "Watching" : (selfRider ? "Aboard" : "--"), "You", ConnectionQuality.Level.GOOD,
                selfSpectator ? -1L : localSummary.credits, selfSpectator ? 0 : localSummary.ships, selfSpectator ? -1 : localSummary.colonies,
                selfSpectator ? -1f : selfFuel, selfSpectator ? -1f : selfSup, !selfSpectator && selfSos),
                myPeerId, selfSpectator ? "" : selfRiderOf), selfSpectator ? -1f : selfSupplies, selfSpectator ? -1f : selfSupplyDays));

        // ALL connected remote peers (never inject a fake "Room <code> Waiting" row).
        List<MultiplayerSession.RemotePeer> peers = session.getRemotePeers();
        for (MultiplayerSession.RemotePeer rp : peers) {
            boolean inBattle = LocalFleetState.IN_COMBAT.equalsIgnoreCase(rp.status);
            boolean peerFollowing = rp.lastState != null && rp.lastState.getBool("fol", false);
            PartnerFleetController rowController = activeRegistry == null ? null : activeRegistry.getForPeer(rp.id);
            String[] locDist = describePeerLocationAndDistance(sector, rowController, rp.lastState, rp.locationId, rp.x, rp.y);
            int pingMs = rp.pingMs >= 0 ? rp.pingMs : rp.quality.getPingMs();
            String lat = pingMs >= 0 ? (pingMs + " ms") : "--";
            boolean peerIsAuth = session.isPeerAnyRegionAuthority(rp.id);
            boolean isSpectator = rp.spectator;
            boolean isRider = !isSpectator && com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(rp.riderOf);
            String pTag = isSpectator ? STATUS_SPECTATING
                    : (isRider && !inBattle ? "Co-Pilot"
                    : formatPlayerStatusTag(inBattle, peerFollowing, sp.isPeerSpeedingUp(rp.id), sp.isSpeedUpActive(), sp.isSharedPaused()));
            // 1.1.0: never show a raw distance to a rider's or spectator's hidden position, on any player's screen.
            String distText = isSpectator ? "Watching" : (isRider ? "Aboard" : locDist[1]);
            rows.add(PlayerRow.withSupplies(withPeerId(new PlayerRow(rp.name, pTag, isSpectator ? false : inBattle, !isSpectator && (peerFollowing || isRider),
                    false, !isSpectator && peerIsAuth, locDist[0], distText, lat, rp.quality.level(),
                    isSpectator ? -1L : rp.credits, isSpectator ? 0 : (isRider ? 1 : rp.ships), isSpectator ? -1 : rp.colonies,
                    isSpectator ? -1f : rp.fuelRatio, isSpectator ? -1f : rp.supplyRatio, !isSpectator && rp.distress),
                    rp.id, isRider ? rp.riderOf : ""), isSpectator ? -1f : rp.supplies, isSpectator ? -1f : rp.supplyDays));
        }
        // Names are already unique: the Host assigns each player a canonical name on join.
        rows = applySharedPoolToRiderRows(rows, session);
        return sortPlayerRows(rows, session);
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

    /** Pure: classifies a HUD row independently of whether it belongs to the local player. */
    public static PlayerListOrder.Role sortRole(PlayerRow r) {
        if (r == null) return PlayerListOrder.Role.OWN_FLEET;
        return PlayerListOrder.classify(isRoomHost(r), r.peerId,
                STATUS_SPECTATING.equals(r.statusTag), isRiderRow(r) ? r.riderOf : "");
    }

    static PlayerListOrder.Key rowKey(PlayerRow r, boolean localHost) {
        PlayerListOrder.Role role = localHost && r.isLocal ? PlayerListOrder.Role.HOST : sortRole(r);
        String parent = "";
        if (role == PlayerListOrder.Role.RIDE_ALONG) parent = r.riderOf;
        else if (role == PlayerListOrder.Role.SPECTATOR) parent = r.spectateTarget;
        String id = r.peerId;
        if (role == PlayerListOrder.Role.HOST && (id == null || id.isEmpty())) id = MultiplayerSession.HOST_PEER_ID;
        return new PlayerListOrder.Key(role, r.name, id, parent);
    }

    /** Pure: role-rank comparator (Host, Own Fleet, Ride-Along, Spectator; alphabetical by name, then peer id). */
    public static final java.util.Comparator<PlayerRow> PLAYER_ROW_ORDER =
            PlayerListOrder.comparator(new PlayerListOrder.KeyExtractor<PlayerRow>() {
                @Override public PlayerListOrder.Key key(PlayerRow r) {
                    return new PlayerListOrder.Key(sortRole(r), r.name, r.peerId);
                }
            });

    public static List<PlayerRow> sortPlayerRows(List<PlayerRow> rows) {
        return sortPlayerRows(rows, null);
    }

    /**
     * Returns a mutable copy in grouped display order: Host, the Host's Ride-Along players, the Host's
     * Spectators, then each Own-Fleet owner followed by its own riders and spectators, then unattached
     * riders/spectators. Each returned row carries its tree connector ({@link PlayerRow#treeConnector}).
     * The local Host is identified by the session even if its row id is empty.
     */
    static List<PlayerRow> sortPlayerRows(List<PlayerRow> rows, final MultiplayerSession session) {
        if (rows == null) return null;
        final boolean localHost = session != null && session.isHostSide();
        List<PlayerRow> out = new ArrayList<PlayerRow>();
        for (PlayerRow r : rows) if (r != null) out.add(r);
        List<PlayerListOrder.Placed<PlayerRow>> placed = PlayerListOrder.arrange(out,
                new PlayerListOrder.KeyExtractor<PlayerRow>() {
                    @Override public PlayerListOrder.Key key(PlayerRow r) { return rowKey(r, localHost); }
                });
        List<PlayerRow> result = new ArrayList<PlayerRow>();
        for (PlayerListOrder.Placed<PlayerRow> pl : placed) {
            PlayerRow r = pl.item;
            PlayerListOrder.Role role = rowKey(r, localHost).role;
            int tc = TREE_NONE;
            if (pl.branch == PlayerListOrder.Branch.MID) tc = TREE_MID;
            else if (pl.branch == PlayerListOrder.Branch.END) tc = TREE_END;
            else if (role == PlayerListOrder.Role.RIDE_ALONG || role == PlayerListOrder.Role.SPECTATOR) tc = TREE_UNATTACHED;
            result.add(r.treeConnector == tc ? r : PlayerRow.withTreeConnector(r, tc));
        }
        return result;
    }

    public static final int TREE_NONE = 0;
    public static final int TREE_MID = 1;
    public static final int TREE_END = 2;
    public static final int TREE_UNATTACHED = 3;

    /** True when this row is drawn indented with a tree branch under its fleet owner. */
    public static boolean isAttachedChildRow(PlayerRow r) {
        return r != null && (r.treeConnector == TREE_MID || r.treeConnector == TREE_END);
    }

    /** Branch glyph for a row: U+251C, U+2514, or empty. */
    public static String branchGlyph(PlayerRow r) {
        if (r == null) return "";
        if (r.treeConnector == TREE_MID) return "├";
        if (r.treeConnector == TREE_END) return "└";
        return "";
    }

    /** Selects the role icon without changing the existing player-column layout. */
    public static String roleSpriteFor(PlayerRow r) {
        if (r == null) return SPRITE_ROLE_OWN_FLEET;
        if (isRoomHost(r)) return SPRITE_ROLE_HOST;
        if (STATUS_SPECTATING.equals(r.statusTag)) return SPRITE_ROLE_SPECTATOR;
        if (isRiderRow(r)) return SPRITE_ROLE_RIDER;
        return r.ships == 1 ? SPRITE_ROLE_SHIP : SPRITE_ROLE_OWN_FLEET;
    }

    /** Pure: true iff this row is the actual network room host ("host"), not merely temporary world-clock authority. */
    public static boolean isRoomHost(PlayerRow r) {
        return r != null && "host".equals(r.peerId);
    }

    /**
     * Name cell text: 1.1.0 uses five filled role icons (Host, single Ship, Fleet, Ride-Along and Spectator)
     * with tree connectors for nested players so every player gets full name width with no "[Host]" suffix.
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

    /** Replaces line breaks and other control characters so every table cell stays on one line. */
    static String singleLine(String text) {
        if (text == null) return "";
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            boolean bad = Character.isISOControl(ch) || ch == '\u2028' || ch == '\u2029';
            if (bad && out == null) {
                out = new StringBuilder(text.length());
                out.append(text, 0, i);
            }
            if (out != null) out.append(bad ? ' ' : ch);
        }
        return out == null ? text : out.toString();
    }

    /** Structural signature: live values update existing cells without replacing the panel. */
    private static String signatureOf(List<PlayerRow> rows, boolean showLatency) {
        StringBuilder sb = new StringBuilder();
        sb.append(showLatency ? '1' : '0');
        for (PlayerRow r : rows) {
            sb.append('|').append(r.peerId.length()).append(':').append(r.peerId)
              .append('#').append(r.riderOf.length()).append(':').append(r.riderOf)
              .append('#').append(isRiderRow(r)).append(r.isLocal)
              .append(isHostDisconnectStatusRow(r));
        }
        return sb.toString();
    }

    /** Native tooltip whose paragraphs follow live values while the player keeps hovering. */
    static final class LiveTooltip implements TooltipMakerAPI.TooltipCreator {
        private String text;
        private final boolean connection;
        private TooltipMakerAPI rendered;
        private final List<com.fs.starfarer.api.ui.LabelAPI> labels = new ArrayList<com.fs.starfarer.api.ui.LabelAPI>();

        LiveTooltip(String text, boolean connection) {
            this.text = text == null ? "" : text;
            this.connection = connection;
        }

        public boolean isTooltipExpandable(Object tooltipParam) { return false; }

        public float getTooltipWidth(Object tooltipParam) {
            if (connection) return 360f;
            float widest = 0f;
            for (String line : text.split("\n", -1)) {
                widest = Math.max(widest, tooltipWidth(line, -1f, 1200f));
            }
            return Math.min(340f, Math.max(TOOLTIP_MIN_W, widest));
        }

        public void createTooltip(TooltipMakerAPI tooltip, boolean expanded, Object tooltipParam) {
            rendered = tooltip;
            labels.clear();
            if (text.isEmpty()) return;
            String[] lines = text.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                labels.add(tooltip.addPara(lines[i], Misc.getHighlightColor(), i == 0 ? 0f : 3f));
            }
        }

        void update(String next) {
            String value = next == null ? "" : next;
            if (value.equals(text)) return;
            text = value;
            if (rendered == null) return;
            String[] lines = value.isEmpty() ? new String[0] : value.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (i < labels.size()) {
                    com.fs.starfarer.api.ui.LabelAPI l = labels.get(i);
                    if (l != null && !lines[i].equals(l.getText())) l.setText(lines[i]);
                } else {
                    labels.add(rendered.addPara(lines[i], Misc.getHighlightColor(), i == 0 ? 0f : 3f));
                }
            }
            for (int i = lines.length; i < labels.size(); i++) {
                com.fs.starfarer.api.ui.LabelAPI l = labels.get(i);
                if (l != null) l.setText("");
            }
        }
    }

    private static final class LiveCell {
        final TooltipMakerAPI cell;
        final com.fs.starfarer.api.ui.LabelAPI label;
        LiveTooltip tip;
        String text;
        Color color;
        float x;
        final float y;

        LiveCell(TooltipMakerAPI cell, com.fs.starfarer.api.ui.LabelAPI label, String text, Color color, float x, float y) {
            this.cell = cell;
            this.label = label;
            this.text = text;
            this.color = color;
            this.x = x;
            this.y = y;
        }
    }

    private void attachLiveTooltip(LiveCell c, String tip, boolean connection) {
        if (c.tip != null) {
            c.tip.update(tip);
        } else if (tip != null && !tip.isEmpty()) {
            LiveTooltip live = new LiveTooltip(tip, connection);
            try {
                c.cell.addTooltipTo(live, c.cell, TooltipMakerAPI.TooltipLocation.BELOW);
                c.tip = live;
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not attach Player List tooltip", e);
            }
        }
    }

    private void addCell(CustomPanelAPI parent, float x, float y, float w, float h, String text, Color color, String font) {
        addCellWithTooltip(parent, x, y, w, h, text, color, font, null);
    }

    private void addCellWithTooltip(CustomPanelAPI parent, float x, float y, float w, float h,
                                    String text, Color color, String font, String tip) {
        putCell(parent, x, y, w, h, text, color, font, tip, false, false);
    }

    private void putCell(CustomPanelAPI parent, float x, float y, float w, float h,
                         String text, Color color, String font, String tip, boolean centered, boolean connection) {
        String value = text == null ? "" : text;
        if (updatingCells) {
            if (cellCursor >= liveCells.size()) throw new IllegalStateException("Player List cell count changed");
            LiveCell c = liveCells.get(cellCursor++);
            if (c.label != null) {
                if (!value.equals(c.text)) c.label.setText(value);
                if (color != null && !color.equals(c.color)) c.label.setColor(color);
            }
            c.text = value;
            c.color = color;
            if (c.x != x) {
                PositionAPI pos = c.cell.getPosition();
                if (pos != null) {
                    pos.setWidth(w);
                    pos.inTL(x, c.y);
                }
                c.x = x;
            }
            attachLiveTooltip(c, tip, connection);
            return;
        }
        TooltipMakerAPI cell = parent.createUIElement(w, h, false);
        if (font != null) cell.setParaFont(font);
        float topPad = Math.max(0f, Math.round((h - 14f) * 0.5f));
        com.fs.starfarer.api.ui.LabelAPI lbl = cell.addPara(value, color, topPad);
        if (centered && lbl != null) lbl.setAlignment(com.fs.starfarer.api.ui.Alignment.MID);
        parent.addUIElement(cell).inTL(x, y);
        LiveCell c = new LiveCell(cell, lbl, value, color, x, y);
        liveCells.add(c);
        attachLiveTooltip(c, tip, connection);
    }

    private void addTooltipZone(CustomPanelAPI parent, float x, float y, float w, float h, String tip) {
        if (tip == null || tip.isEmpty() || w <= 0f || h <= 0f) return;
        TooltipMakerAPI zone = parent.createUIElement(w, h, false);
        parent.addUIElement(zone).inTL(x, y);
        float width = tip.indexOf('\n') >= 0 ? 340f : Math.min(340f, tooltipWidth(tip, -1f, 1200f));
        LiveTooltip live = new LiveTooltip(tip, false);
        try {
            zone.addTooltipTo(live, zone, TooltipMakerAPI.TooltipLocation.BELOW);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not attach Player List tooltip", e);
        }
    }

    private void rebuildMinimizedPanel(UIPanelAPI screen, String sig) {
        removePanel();
        MinimizedPlugin bg = new MinimizedPlugin();
        CustomPanelAPI p = Global.getSettings().createCustom(MINIMIZED_SIZE, MINIMIZED_SIZE, bg);
        addTooltipZone(p, 0f, 0f, MINIMIZED_SIZE, MINIMIZED_SIZE, "Expand player list");
        p.getPosition().inTR(MARGIN_RIGHT, MARGIN_TOP);
        screen.addComponent(p);
        attachedTo = screen;
        panel = p;
        lastSignature = sig;
        failed = false;
    }

    private void rebuildPanel(UIPanelAPI screen, List<PlayerRow> rows, boolean showLatency, String sig) {
        removePanel();
        float sw = Global.getSettings().getScreenWidth();
        float sh = Global.getSettings().getScreenHeight();
        TextWidth tw = hudFontMeasurer();
        ColumnLayout lay = computeContentColumnLayout(rows, showLatency, sw, tw, sessionWidths, runtimeWarnings());
        PanelBounds b = boundsForLayout(sw, sh, rows, showLatency, lay);

        float y = TOP_PAD;
        HudBgPlugin bg = new HudBgPlugin(lay, TOP_PAD + HEADER_HEIGHT + COL_HEADER_HEIGHT * 0.5f, rows, TimeControlView.capture());
        CustomPanelAPI p = Global.getSettings().createCustom(b.width, b.height, bg);

        // 0.10.1: shared colony count shown once in the top summary line (colonies are shared by all players).
        int sharedColonies = 0;
        for (PlayerRow r : rows) sharedColonies = Math.max(sharedColonies, r.colonies);
        float btnGap = TOOLBAR_BTN_GAP;
        float btnH = 20f;
        float btnY = y + Math.round((HEADER_HEIGHT - btnH) * 0.5f);
        float menuBtnW = MENU_BTN_W;
        float distressBtnW = DISTRESS_BTN_W;
        float pingBtnW = PING_BTN_W;
        float menuBtnX = lay.minBtnX - menuBtnW - TOOLBAR_RIGHT_GAP;
        float distressBtnX = menuBtnX - distressBtnW - btnGap;
        float pingBtnX = distressBtnX - pingBtnW - btnGap;
        float summaryW = Math.max(64f, pingBtnX - lay.xPlayer - 8f);
        addCellWithTooltip(p, lay.xPlayer, y, summaryW, HEADER_HEIGHT,
                fitText(summaryLine(rows.size(), sharedColonies), summaryW - 4f, tw), COL_HEADER_COLOR, Fonts.DEFAULT_SMALL,
                "Players in this game");
        if (pingBtnX >= lay.xPlayer + 68f) {
            TooltipMakerAPI pingWrap = p.createUIElement(pingBtnW + 8f, btnH + 4f, false);
            ButtonAPI pingBtn = MpUiPrimitives.addVanillaButton(pingWrap, "Ping", "hud_ping_location",
                    pingBtnW, btnH, 0f, false);
            MpUiPrimitives.addHoverTooltip(pingWrap, pingBtn, "Ping your current location for all teammates (Alt+P).", 270f);
            p.addUIElement(pingWrap).inTL(pingBtnX, btnY);

            TooltipMakerAPI distressWrap = p.createUIElement(distressBtnW + 8f, btnH + 4f, false);
            ButtonAPI distressBtn = MpUiPrimitives.addVanillaButton(distressWrap, "Distress", "hud_distress_beacon",
                    distressBtnW, btnH, 0f, false);
            MpUiPrimitives.addHoverTooltip(distressWrap, distressBtn, "Send a Distress Beacon to all teammates (Alt+B).", 270f);
            p.addUIElement(distressWrap).inTL(distressBtnX, btnY);
        }
        TooltipMakerAPI menuBtnWrap = p.createUIElement(menuBtnW + 8f, btnH + 4f, false);
        ButtonAPI openMenuBtn = MpUiPrimitives.addVanillaButton(menuBtnWrap, "Menu", "open_mp_menu",
                menuBtnW, btnH, 0f, false);
        MpUiPrimitives.addHoverTooltip(menuBtnWrap, openMenuBtn, "Open Multiplayer window (players, room code, profile, debug bundle).", 280f);
        p.addUIElement(menuBtnWrap).inTL(menuBtnX, btnY);
        addTooltipZone(p, b.width - MINIMIZED_SIZE, 0f, MINIMIZED_SIZE, MINIMIZED_SIZE,
                "Minimize player list");
        y += HEADER_HEIGHT;

        addCellWithTooltip(p, lay.xPlayer, y, lay.wPlayer, COL_HEADER_HEIGHT, fitText("Player", lay.wPlayer - COL_TEXT_PAD, tw), COL_HEADER_COLOR, Fonts.DEFAULT_SMALL,
                hitTestHeaderTooltip(lay.xPlayer + 2f, y + 2f, lay));
        addCellWithTooltip(p, lay.xStatus, y, lay.wStatus, COL_HEADER_HEIGHT, "Status", COL_HEADER_COLOR, Fonts.DEFAULT_SMALL,
                hitTestHeaderTooltip(lay.xStatus + 2f, y + 2f, lay));
        addCellWithTooltip(p, lay.xLoc, y, lay.wLoc, COL_HEADER_HEIGHT, fitText("Location", lay.wLoc - COL_TEXT_PAD, tw), COL_HEADER_COLOR, Fonts.DEFAULT_SMALL,
                hitTestHeaderTooltip(lay.xLoc + 2f, y + 2f, lay));
        addCellWithTooltip(p, lay.xDist, y, lay.wDist, COL_HEADER_HEIGHT, "Dist", COL_HEADER_COLOR, Fonts.DEFAULT_SMALL,
                hitTestHeaderTooltip(lay.xDist + 2f, y + 2f, lay));
        addCellWithTooltip(p, lay.xCred, y, lay.wCred, COL_HEADER_HEIGHT, "$", GOLD_CREDITS, Fonts.DEFAULT_SMALL,
                hitTestHeaderTooltip(lay.xCred + 2f, y + 2f, lay));
        addCellWithTooltip(p, lay.xSup, y, lay.wSup, COL_HEADER_HEIGHT, "Supplies", COL_HEADER_COLOR, Fonts.DEFAULT_SMALL,
                hitTestHeaderTooltip(lay.xSup + 2f, y + 2f, lay));
        addTooltipZone(p, lay.xShip, y, lay.wShip, COL_HEADER_HEIGHT, hitTestHeaderTooltip(lay.xShip + 2f, y + 2f, lay));
        addTooltipZone(p, lay.xPause, y, lay.wPause, COL_HEADER_HEIGHT, hitTestHeaderTooltip(lay.xPause + 2f, y + 2f, lay));
        addTooltipZone(p, lay.xSpeed, y, lay.wSpeed, COL_HEADER_HEIGHT, hitTestHeaderTooltip(lay.xSpeed + 2f, y + 2f, lay));
        if (showLatency) {
            addCellWithTooltip(p, lay.xPing, y, lay.wPing, COL_HEADER_HEIGHT, "Ping", COL_HEADER_COLOR, Fonts.DEFAULT_SMALL,
                    hitTestHeaderTooltip(lay.xPing + 2f, y + 2f, lay));
        }
        y += COL_HEADER_HEIGHT;

        headerCellCount = liveCells.size() - 1;
        warningPeers.clear();
        renderRows(p, lay, y, rows, showLatency, tw);
        p.getPosition().inTR(MARGIN_RIGHT, MARGIN_TOP);
        screen.addComponent(p);
        attachedTo = screen;
        panel = p;
        hudBg = bg;
        currentLayout = lay;
        currentMeasurer = tw;
        builtScreenW = sw;
        builtScreenH = sh;
        lastSignature = sig;
        failed = false;
    }

    private void updatePanel(List<PlayerRow> rows, boolean showLatency) {
        hudBg.rows = rows;
        hudBg.time = TimeControlView.capture();
        // The summary cell is the first recorded cell; headers are static.
        updatingCells = true;
        cellCursor = 1 + headerCellCount;
        try {
            renderRows(panel, currentLayout, rowsTopOffset(), rows, showLatency, currentMeasurer);
        } finally {
            updatingCells = false;
        }
    }

    private int headerCellCount = 0;

    private void renderRows(CustomPanelAPI p, ColumnLayout lay, float y, List<PlayerRow> rows,
                            boolean showLatency, TextWidth tw) {
        boolean localRider = RiderFleetController.get().isLocalRider();
        String localRiderOf = localRider ? RiderFleetController.get().getLocalRiderOf() : "";
        for (PlayerRow r : rows) {
            String statusText = singleLine(displayStatusText(r));
            String locText = singleLine(splitLocation(r.locationLine));
            String distText = singleLine(r.distanceText);
            String credText = creditsCellText(r);
            String shipText = shipsCellText(r);
            String pingText = showLatency ? singleLine(compactPing(r.latencyLine)) : "";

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
            float nameW = Math.max(0f, lay.wPlayer - nameIndent);
            String nameTip = playerRowHoverTooltip(r, true, localRider, localRiderOf);
            String rowTip = playerRowHoverTooltip(r, false, localRider, localRiderOf);
            addCellWithTooltip(p, lay.xPlayer + nameIndent, y, nameW, ROW_HEIGHT, fitText(rowNameText(r), nameW - COL_TEXT_PAD, tw), rowNameColor(r), Fonts.DEFAULT_SMALL, nameTip);
            addCellWithTooltip(p, lay.xStatus, y, lay.wStatus, ROW_HEIGHT, statusText, displayStatusColor(r), Fonts.DEFAULT_SMALL, rowTip);
            addCellWithTooltip(p, lay.xLoc, y, lay.wLoc, ROW_HEIGHT, fitText(locText, lay.wLoc - COL_TEXT_PAD, tw), locationColor(r.isAuthority), Fonts.DEFAULT_SMALL, locText);
            addCell(p, lay.xDist, y, lay.wDist, ROW_HEIGHT, distText, DIST_COLOR, Fonts.DEFAULT_SMALL);
            addCell(p, lay.xCred, y, lay.wCred, ROW_HEIGHT, credText, GOLD_CREDITS, Fonts.DEFAULT_SMALL);
            addCell(p, lay.xSup, y, lay.wSup, ROW_HEIGHT, suppliesCellText(r), hidesFleetTotals(r) ? SUPPLY_UNKNOWN_COLOR : suppliesColor(r), Fonts.DEFAULT_SMALL);
            float shipX = shipTextX(lay, shipText, tw);
            addCell(p, shipX, y, lay.xShip + lay.wShip - shipX, ROW_HEIGHT, shipText, SHIPS_COLOR, Fonts.DEFAULT_SMALL);
            if (showLatency) {
                MultiplayerHelperClient.Status hst = null;
                try {
                    MultiplayerHelperClient.Snapshot hsnap = MultiplayerHelperClient.session().snapshot();
                    if (hsnap != null) hst = hsnap.status;
                } catch (RuntimeException ignored) {}
                float lossPct = hst != null ? hst.packetLossPct : -1f;
                String connType = hst != null ? hst.connectionType : "";
                boolean reconnecting = RiderHostDisconnectController.get().isInGrace();
                boolean stalled = isRowStalled(r);
                int parsedPing = parsePingMs(r.latencyLine);
                long now = System.currentTimeMillis();
                int peakPing = parsedPing;
                float peakLoss = lossPct;
                if (r.isLocal) {
                    connType = "Local";
                } else {
                    peakPing = Math.max(peakPing, connectionHistory.peakPing(r.peerId, now));
                    peakLoss = Math.max(peakLoss, connectionHistory.peakLoss(r.peerId, now));
                    if (connType == null || connType.isEmpty() || "none".equalsIgnoreCase(connType)) {
                        for (MultiplayerSession.RemotePeer rp : MultiplayerSession.get().getRemotePeers()) {
                            if (rp != null && r.peerId.equals(rp.id) && rp.quality != null) {
                                connType = rp.quality.getConnectionType();
                                break;
                            }
                        }
                    }
                }
                StringBuilder pingTip = new StringBuilder(formatPingTooltip(parsedPing, lossPct, connType,
                        stalled, reconnecting, peakPing, peakLoss));
                String supplies = suppliesTooltip(r);
                if (supplies != null && !supplies.isEmpty()) pingTip.append('\n').append(supplies);
                boolean warn = !r.isLocal && isConnectionUnhealthy(stalled, lossPct, reconnecting);
                float textX = lay.xPing;
                float textW = warn ? Math.max(0f, lay.wPing - PING_WARNING_GAP - PING_WARNING_ICON_W) : lay.wPing;
                if (warn) warningPeers.add(r.peerId);
                else warningPeers.remove(r.peerId);
                putCell(p, textX, y, textW, ROW_HEIGHT, pingText,
                        r.isLocal ? new Color(130, 195, 175) : latencyColor(r.level), Fonts.DEFAULT_SMALL,
                        pingTip.toString(), false, true);
            }
            y += ROW_HEIGHT;
        }

    }

    /** True when this Player List row belongs to a ride-along co-pilot. */
    public static boolean isRiderRow(PlayerRow r) {
        return r != null && ((r.riderOf != null && !r.riderOf.trim().isEmpty()) || r.riderChild);
    }

    private static int parsePingMs(String latencyLine) {
        if (latencyLine == null) return -1;
        String s = latencyLine.trim().replace("ms", "").trim();
        if (s.isEmpty() || "--".equals(s)) return -1;
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return -1; }
    }

    private static boolean isRowStalled(PlayerRow r) {
        if (r == null || r.isLocal || r.peerId == null || r.peerId.isEmpty() || "_waiting".equals(r.peerId)) return false;
        try {
            long now = System.currentTimeMillis();
            for (MultiplayerSession.RemotePeer rp : MultiplayerSession.get().getRemotePeers()) {
                if (rp != null && r.peerId.equals(rp.id)) {
                    return rp.quality != null && (rp.quality.isStalled(now, STALL_HEARTBEAT_MS) || rp.quality.isBacklogSlow());
                }
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    /** Left offset of the name text: room for the role icon, plus a subtle indent for co-pilots. */
    public static float nameIndent(PlayerRow r) {
        return ROLE_ICON_W + (isIndentedChildRow(r) ? RIDER_INDENT : 0f);
    }

    /**
     * Child rows are indented unless sorting proved they are unattached (no fleet owner in the list).
     * Rows that have not been through sorting keep the rider indent.
     */
    public static boolean isIndentedChildRow(PlayerRow r) {
        if (r == null || r.treeConnector == TREE_UNATTACHED) return false;
        return isRiderRow(r) || isAttachedChildRow(r);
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
        if (rider) {
            if (!pauseVote) return ICON_DASH;
            return sharedPaused ? ICON_PLAY : ICON_PAUSE;
        }
        if (sharedPaused) return pauseVote ? ICON_PAUSE : ICON_PLAY;
        return pauseVote ? ICON_PAUSE : ICON_NONE;
    }

    /** Pure: Speed-Up column icon for one row. */
    public static int speedColumnIcon(boolean rider, boolean speedingUp) {
        if (rider && !speedingUp) return ICON_DASH;
        return speedingUp ? ICON_SPEED : ICON_NONE;
    }

    /** Gray marks a Ride-Along player's non-voting time-control signal. */
    public static final Color NON_VOTING_GRAY = new Color(160, 160, 160);

    public static Color timeIconColor(boolean rider, Color votingColor) {
        return rider ? NON_VOTING_GRAY : votingColor;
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
            CampaignSpeedAndPauseController.PeerVote v = peerId == null ? null : votes.get(peerId);
            if (v != null && v.rider) return v.explicitSpeedUp;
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

    /** Truncates flexible text with "..." only when it is wider than {@code avail} pixels. */
    static String fitText(String text, float avail, TextWidth tw) {
        String value = singleLine(text);
        if (measure(tw, value) <= avail + 0.01f) return value;
        final String ellipsis = "...";
        if (avail <= 0f || measure(tw, ellipsis) > avail + 0.01f) return "";
        int end = value.length();
        while (end > 0) {
            end = value.offsetByCodePoints(end, -1);
            String candidate = value.substring(0, end).trim() + ellipsis;
            if (measure(tw, candidate) <= avail + 0.01f) return candidate;
        }
        return ellipsis;
    }

    private void removePanel() {
        if (panel != null && attachedTo != null) {
            try { attachedTo.removeComponent(panel); } catch (RuntimeException ignored) {}
        }
        panel = null;
        hudBg = null;
        currentLayout = null;
        currentMeasurer = null;
        liveCells.clear();
        warningPeers.clear();
        lastSignature = "";
    }

    /** Vanilla nine-slice Player List panel with vanilla icon sprites and click handlers. */
    private final VanillaButtonRenderer.ButtonState minimizeBtnState = new VanillaButtonRenderer.ButtonState();
    private final VanillaButtonRenderer.ButtonState expandBtnState = new VanillaButtonRenderer.ButtonState();

    private final class HudBgPlugin extends BaseCustomUIPanelPlugin {
        @Override
        public void buttonPressed(Object buttonId) {
            if ("open_mp_menu".equals(buttonId)) {
                MultiplayerMenuUI.openInSession();
            } else if ("hud_ping_location".equals(buttonId)) {
                try { MapPingController.get().sendLocalPing(Global.getSector(), MultiplayerSession.get(), false, ""); }
                catch (RuntimeException ignored) {}
            } else if ("hud_distress_beacon".equals(buttonId)) {
                try { MapPingController.get().sendLocalPing(Global.getSector(), MultiplayerSession.get(), true, ""); }
                catch (RuntimeException ignored) {}
            }
        }
        private PositionAPI pos;
        private final ColumnLayout lay;
        private final float iconTopOffset;
        private List<PlayerRow> rows;
        private TimeControlView time;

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
            float minBx = px + pw - MINIMIZED_SIZE;
            float minBy = py + ph - MINIMIZED_SIZE;
            for (InputEventAPI e : events) {
                if (e == null || e.isConsumed()) continue;
                if (e.isMouseMoveEvent()) {
                    VanillaButtonRenderer.updateHover(minimizeBtnState, e.getX(), e.getY(),
                            minBx, minBy, MINIMIZED_SIZE, MINIMIZED_SIZE);
                    continue;
                }
                if (e.isMouseDownEvent() && e.isLMBDownEvent()) {
                    float mx = e.getX(); // InputEventAPI coords are already UI-scaled by the game
                    float my = e.getY();
                    float localX = mx - px;
                    float localTopY = (py + ph) - my;
                    boolean insidePanel = localX >= 0f && localX <= pw && localTopY >= 0f && localTopY <= ph;
                    if (!insidePanel) continue;

                    if (hitTestMinimizeToggle(localX, localTopY, pw)) {
                        e.consume();
                        VanillaButtonRenderer.handleMouseDown(minimizeBtnState, mx, my,
                                minBx, minBy, MINIMIZED_SIZE, MINIMIZED_SIZE, true);
                        minimizeBtnState.reset();
                        MultiplayerConfig.setHudMinimized(true);
                        lastSignature = "";
                        return;
                    }

                    int rowIdx = hitTestPlayerRowIndex(localX, localTopY, lay, rows.size());
                    if (rowIdx >= 0 && rowIdx < rows.size()) {
                        PlayerRow clicked = rows.get(rowIdx);
                        boolean overName = isOverPlayerNameCell(localX, lay);
                        boolean localRider = RiderFleetController.get().isLocalRider();
                        if (overName && !clicked.isLocal && !"_waiting".equals(clicked.peerId)) {
                            e.consume();
                            if (localRider) {
                                RiderTradeLockController.get().onRiderHudClick(Global.getSector(), clicked.peerId, activeRegistry);
                            } else {
                                navigateToPeer(Global.getSector(), MultiplayerSession.get(), activeRegistry, clicked.peerId);
                            }
                            return;
                        }
                    }
                }
            }
        }

        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            float x = pos.getX(), y = pos.getY(), w = pos.getWidth(), h = pos.getHeight();
            if (w <= 0f || h <= 0f) return;
            float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);

            CampaignSpeedAndPauseController.get().clearMisleadingRiderSpeedText(Global.getSector(), MultiplayerSession.get());
            MpUiPrimitives.drawVanillaWindowFrame(x, y, w, h, a, null);

            float cy = y + h - iconTopOffset;
            // Column header vanilla sprites: Ship count, Pause, Speed-Up
            MpUiPrimitives.drawSprite(MpUiPrimitives.ICON_SHIP, x + shipCenter(lay), cy, SHIP_HEADER_ICON_W, a);

            // Role icons + Pause/Play and Speed-Up vanilla sprites
            if (rows != null) {
                float headerCy = cy;
                Color headerTint = new Color(125, 199, 224);
                MpUiPrimitives.drawSprite(MpUiPrimitives.ICON_PAUSE, x + lay.xPause + lay.wPause * 0.5f, headerCy, 12f, 12f, a, headerTint);
                MpUiPrimitives.drawFastForward(x + lay.xSpeed + lay.wSpeed * 0.5f, headerCy, 11f, a, headerTint);

                Color pauseAmber = new Color(255, 184, 64);
                Color playGreen = new Color(90, 255, 115);
                Color speedCyan = new Color(90, 230, 255);
                for (int ri = 0; ri < rows.size(); ri++) {
                    PlayerRow rr = rows.get(ri);
                    if (rr == null || isHostDisconnectStatusRow(rr) || "_waiting".equals(rr.peerId)) continue;
                    float rcy = (y + h) - (rowsTopOffset() + ri * ROW_HEIGHT + ROW_HEIGHT * 0.5f);
                    boolean rider = isRiderRow(rr);
                    boolean child = isIndentedChildRow(rr);
                    float ix = x + lay.xPlayer + 6f + (child ? RIDER_INDENT : 0f);
                    if (isAttachedChildRow(rr)) {
                        // Right-angle tree connector to the fleet owner above: continues down the spine
                        // for non-last children, ends at the elbow for the last child of that owner.
                        float spineX = x + lay.xPlayer + 6f;
                        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
                        try {
                            GL11.glDisable(GL11.GL_TEXTURE_2D);
                            GL11.glEnable(GL11.GL_BLEND);
                            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                            GL11.glColor4f(0.45f, 0.68f, 0.78f, 0.80f * a);
                            GL11.glLineWidth(1.25f);
                            GL11.glBegin(GL11.GL_LINE_STRIP);
                            GL11.glVertex2f(spineX, rcy + ROW_HEIGHT * 0.5f);
                            GL11.glVertex2f(spineX, rr.treeConnector == TREE_MID ? rcy - ROW_HEIGHT * 0.5f : rcy);
                            GL11.glEnd();
                            GL11.glBegin(GL11.GL_LINES);
                            GL11.glVertex2f(spineX, rcy);
                            GL11.glVertex2f(ix - RIDER_CONNECTOR_END_INSET, rcy);
                            GL11.glEnd();
                        } finally {
                            GL11.glPopAttrib();
                        }
                    }
                    MpUiPrimitives.drawRegisteredSprite(roleSpriteFor(rr), ix, rcy,
                            ROLE_SPRITE_SIZE, ROLE_SPRITE_SIZE, a);

                    if (lay.showLatency && warningPeers.contains(rr.peerId)) {
                        MpUiPrimitives.drawNativeSprite(MpUiPrimitives.ICON_WARNING,
                                    x + pingWarningLeft(lay, compactPing(rr.latencyLine), currentMeasurer) + PING_WARNING_ICON_W * 0.5f,
                                    rcy, PING_WARNING_ICON_W, PING_WARNING_ICON_W, a);
                    }
                    int pi = pauseColumnIcon(rider, time.paused, time.pauseVote(rr.peerId));
                    float pcx = x + lay.xPause + lay.wPause * 0.5f;
                    if (pi == ICON_PAUSE) {
                        MpUiPrimitives.drawSprite(MpUiPrimitives.ICON_PAUSE, pcx, rcy, 13f, 13f, a, timeIconColor(rider, pauseAmber));
                    } else if (pi == ICON_PLAY) {
                        MpUiPrimitives.drawSprite(MpUiPrimitives.ICON_PLAY, pcx, rcy, 13f, 13f, a, timeIconColor(rider, playGreen));
                    } else if (pi == ICON_DASH) {
                        MpUiPrimitives.drawDash(pcx, rcy, a);
                    }

                    int si = speedColumnIcon(rider, time.speeding(rr.peerId));
                    float scx = x + lay.xSpeed + lay.wSpeed * 0.5f;
                    if (si == ICON_SPEED) {
                        MpUiPrimitives.drawFastForward(scx, rcy, 12f, a, timeIconColor(rider, speedCyan));
                    } else if (si == ICON_DASH) {
                        MpUiPrimitives.drawDash(scx, rcy, a);
                    }
                }
            }

            // Top-right minimize button pinned at the exact same screen (x, y) center as the minimized expand square,
            // sized 16x16 so its cut-corner fill sits cleanly inside the ui_border1 outer frame without border collision.
            float minDrawSize = 16f;
            float minBx = x + w - toggleButtonRightInset() - minDrawSize * 0.5f;
            float minBy = y + h - toggleButtonTopInset() - minDrawSize * 0.5f;
            VanillaButtonRenderer.renderIconButton(minBx, minBy, minDrawSize, minDrawSize,
                    com.fs.starfarer.api.ui.CutStyle.ALL,
                    MpUiPrimitives.safeButtonBgDarkColor(), MpUiPrimitives.safeButtonTextColor(),
                    MpUiPrimitives.ICON_ARROW_UP, 10f, a, minimizeBtnState, true);
        }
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
                if (e.isMouseMoveEvent()) {
                    VanillaButtonRenderer.updateHover(expandBtnState, e.getX(), e.getY(), px, py, pw, ph);
                    continue;
                }
                if (e.isMouseDownEvent() && e.isLMBDownEvent()) {
                    float mx = e.getX(); // InputEventAPI coords are already UI-scaled by the game
                    float my = e.getY();
                    if (VanillaButtonRenderer.handleMouseDown(expandBtnState, mx, my, px, py, pw, ph, true)) {
                        e.consume();
                        expandBtnState.reset();
                        MultiplayerConfig.setHudMinimized(false);
                        lastSignature = "";
                        return;
                    }
                }
            }
        }

        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            float x = pos.getX(), y = pos.getY(), w = pos.getWidth(), h = pos.getHeight();
            float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
            VanillaButtonRenderer.renderIconButton(x, y, w, h,
                    com.fs.starfarer.api.ui.CutStyle.ALL,
                    MpUiPrimitives.safeButtonBgDarkColor(), MpUiPrimitives.safeButtonTextColor(),
                    MpUiPrimitives.ICON_ARROW_DOWN, 11f, a, expandBtnState, true);
        }
    }
}
