package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GL11;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.CutStyle;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TextFieldAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIComponentAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Shared vanilla-styled UI builders, pure layout metrics, and formatting helpers
 * for the redesigned 1120 x 660 Multiplayer window.
 */
public final class MultiplayerMenuShared {
    static final Color HEAD_BG = new Color(16, 56, 72, 225);
    static final Color COL_HEAD_TEXT = new Color(145, 220, 242);
    static final Color SUB_TEXT = new Color(175, 208, 222);
    static final Color ACTIVE_BG = new Color(36, 114, 142, 235);
    static final Color ACTIVE_TEXT = new Color(235, 255, 255);
    static final Color PRIMARY_BG = new Color(30, 108, 136, 235);
    static final Color MUTED_BG = new Color(18, 40, 48, 180);
    static final Color MUTED_TEXT = new Color(115, 140, 152);
    static final Color CHECK_ON_BG = new Color(26, 86, 108, 230);
    static final Color CHECK_OFF_BG = new Color(14, 44, 56, 225);
    static final Color CARD_SEL_BORDER = new Color(110, 228, 255);

    private MultiplayerMenuShared() {}

    static String clean(String s) {
        return s == null ? "" : s;
    }

    /** Creates an inner vanilla ui_border4 pane inside parent at (x, y) with size (w, h). */
    interface ButtonSink { void onButton(Object buttonId); }
    static volatile ButtonSink activeButtonSink;

    static CustomPanelAPI createInnerPane(CustomPanelAPI parent, float x, float y, float w, float h, final boolean selected) {
        CustomPanelAPI pane = Global.getSettings().createCustom(w, h, new BaseCustomUIPanelPlugin() {
            private PositionAPI pos;
            @Override public void positionChanged(PositionAPI position) { this.pos = position; }
            @Override public void renderBelow(float alphaMult) {
                if (pos == null) return;
                MpUiPrimitives.drawVanillaInnerPanel(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(),
                        alphaMult, selected ? CARD_SEL_BORDER : null);
            }
            @Override public void buttonPressed(Object buttonId) {
                ButtonSink sink = activeButtonSink;
                if (sink != null) sink.onButton(buttonId);
            }
        });
        parent.addComponent(pane).inTL(x, y);
        return pane;
    }

    private static final class PortraitSpritePlugin extends BaseCustomUIPanelPlugin {
        private final String path;
        PositionAPI pos;
        PortraitSpritePlugin(String path) { this.path = path; }
        @Override public void positionChanged(PositionAPI position) { this.pos = position; }
        @Override public void renderBelow(float alphaMult) {
            if (pos == null) return;
            try {
                float sh = Global.getSettings().getScreenHeight();
                if (pos.getY() + pos.getHeight() < -8f || pos.getY() > sh + 8f) return;
            } catch (Throwable ignored) {}
            MpUiPrimitives.drawNativeSprite(path, pos.getX() + pos.getWidth() * 0.5f,
                    pos.getY() + pos.getHeight() * 0.5f, pos.getWidth(), pos.getHeight(), alphaMult);
        }
    }

    /** Draws either a validated vanilla portrait or the Multiplayer emblem inside a CustomPanelAPI. */
    static CustomPanelAPI addPortraitOrEmblem(CustomPanelAPI parent, String rawPath, float x, float y, float size) {
        PortraitSpritePlugin plug = new PortraitSpritePlugin(MultiplayerMetadata.validatePortraitOrEmblem(rawPath));
        CustomPanelAPI p = Global.getSettings().createCustom(size, size, plug);
        plug.pos = p.getPosition();
        parent.addComponent(p).inTL(x, y);
        return p;
    }

    /** Draws a small vanilla sprite icon (e.g. log_checkmark.png or log_x_mark.png) inline inside a CustomPanelAPI. */
    static CustomPanelAPI addIconPanel(CustomPanelAPI parent, final String spritePath, float x, float y, float size) {
        CustomPanelAPI p = Global.getSettings().createCustom(size, size, new BaseCustomUIPanelPlugin() {
            private PositionAPI pos;
            @Override public void positionChanged(PositionAPI position) { this.pos = position; }
            @Override public void renderBelow(float alphaMult) {
                if (pos == null) return;
                MpUiPrimitives.drawNativeSprite(spritePath, pos.getX() + pos.getWidth() * 0.5f,
                        pos.getY() + pos.getHeight() * 0.5f, pos.getWidth(), pos.getHeight(), alphaMult);
            }
        });
        parent.addComponent(p).inTL(x, y);
        return p;
    }

    /** Standard vanilla cyan button. Never uses destructive red fill. */
    /**
     * Adds a full-row/card clickable area checkbox UNDERNEATH portraits and text so the
     * vanilla hover/selection highlight never covers labels or portraits.
     */
    static ButtonAPI addRowHitArea(CustomPanelAPI box, Object id, float w, float h, boolean selected) {
        TooltipMakerAPI hit = box.createUIElement(w + 10f, h + 4f, false);
        Color base = MpUiPrimitives.safeBasePlayerColor();
        Color bg = selected ? new Color(26, 86, 108, 130) : new Color(8, 28, 34, 40);
        Color bright = MpUiPrimitives.safeBrightPlayerColor();
        ButtonAPI b = hit.addAreaCheckbox("", id, base, bg, bright, Math.max(20f, w - 2f), Math.max(16f, h - 2f), 0f);
        b.setChecked(selected);
        b.getPosition().inTL(1f, 1f);
        box.addUIElement(hit).inTL(0f, 0f);
        return b;
    }

    static ButtonAPI vanillaBtn(TooltipMakerAPI t, String text, Object id, float w, float h, float pad,
                                CutStyle cut, boolean active, boolean primary) {
        Color fg = (active || primary) ? ACTIVE_TEXT : MpUiPrimitives.safeButtonTextColor();
        Color bg = active ? ACTIVE_BG : (primary ? PRIMARY_BG : MpUiPrimitives.safeDarkPlayerColor());
        ButtonAPI b = t.addButton(text, id, fg, bg, Alignment.MID, cut, w, h, pad);
        b.setShortcut(Keyboard.KEY_NONE, false);
        return b;
    }

    /** Footer primary/destructive button with clean muted disabled state. */
    static ButtonAPI footerActionBtn(TooltipMakerAPI t, String text, Object id, float w, float h,
                                     boolean enabled, boolean destructive) {
        if (destructive) {
            ButtonAPI b = destructiveBtn(t, text, id, w, h, 0f);
            b.setEnabled(enabled);
            return b;
        }
        if (!enabled) {
            ButtonAPI b = t.addButton(text, id, MUTED_TEXT, MUTED_BG, Alignment.MID, CutStyle.ALL, w, h, 0f);
            b.setShortcut(Keyboard.KEY_NONE, false);
            b.setEnabled(false);
            return b;
        }
        return vanillaBtn(t, text, id, w, h, 0f, CutStyle.ALL, false, true);
    }

    /** Crisp 1px inset GL outline helper (never blurs or overflows). */
    static void drawCrispRectOutline(float x, float y, float w, float h, float lineW, Color col, float alphaMult) {
        if (w <= 0f || h <= 0f || col == null) return;
        float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
        GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
        try {
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL11.glLineWidth(lineW);
            GL11.glColor4f(col.getRed() / 255f, col.getGreen() / 255f, col.getBlue() / 255f, (col.getAlpha() / 255f) * a);
            float o = lineW * 0.5f;
            GL11.glBegin(GL11.GL_LINE_LOOP);
            GL11.glVertex2f(x + o, y + o);
            GL11.glVertex2f(x + w - o, y + o);
            GL11.glVertex2f(x + w - o, y + h - o);
            GL11.glVertex2f(x + o, y + h - o);
            GL11.glEnd();
        } finally {
            GL11.glPopAttrib();
        }
    }

    /** Crisp filled + 1px inset-bordered pill/bar helper. */
    static void drawCrispBox(float x, float y, float w, float h, Color fill, Color border, float alphaMult) {
        if (w <= 0f || h <= 0f) return;
        float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
        if (fill != null) {
            GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_CURRENT_BIT);
            try {
                GL11.glEnable(GL11.GL_BLEND);
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GL11.glDisable(GL11.GL_TEXTURE_2D);
                GL11.glColor4f(fill.getRed() / 255f, fill.getGreen() / 255f, fill.getBlue() / 255f, (fill.getAlpha() / 255f) * a);
                GL11.glBegin(GL11.GL_QUADS);
                GL11.glVertex2f(x + 1f, y + 1f);
                GL11.glVertex2f(x + w - 1f, y + 1f);
                GL11.glVertex2f(x + w - 1f, y + h - 1f);
                GL11.glVertex2f(x + 1f, y + h - 1f);
                GL11.glEnd();
            } finally {
                GL11.glPopAttrib();
            }
        }
        if (border != null) {
            drawCrispRectOutline(x, y, w, h, 1f, border, a);
        }
    }

    /** Framed status pill/badge for the top header bar (e.g. Helper: Connected / Not Running). */
    static CustomPanelAPI createStatusPill(CustomPanelAPI parent, float x, float y, float w, float h,
                                           String text, Color textColor, final Color borderColor, final Color fillColor) {
        CustomPanelAPI pill = Global.getSettings().createCustom(w, h, new BaseCustomUIPanelPlugin() {
            private PositionAPI pos;
            @Override public void positionChanged(PositionAPI position) { this.pos = position; }
            @Override public void renderBelow(float alphaMult) {
                if (pos == null) return;
                drawCrispBox(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(), fillColor, borderColor, alphaMult);
            }
        });
        TooltipMakerAPI pt = pill.createUIElement(w - 8f, h - 2f, false);
        LabelAPI lbl = pt.addPara(text, textColor, 0f);
        lbl.setAlignment(Alignment.MID);
        pill.addUIElement(pt).inTL(4f, Math.max(2f, (h - 16f) * 0.5f));
        parent.addComponent(pill).inTL(x, y);
        return pill;
    }

    /** Portrait with crisp 1px inset border (for top-right chip and preview card). */
    static CustomPanelAPI addFramedPortrait(CustomPanelAPI parent, String rawPath, float x, float y, float size,
                                            final Color borderColor) {
        final String path = MultiplayerMetadata.validatePortraitOrEmblem(rawPath);
        CustomPanelAPI p = Global.getSettings().createCustom(size, size, new BaseCustomUIPanelPlugin() {
            private PositionAPI pos;
            @Override public void positionChanged(PositionAPI position) { this.pos = position; }
            @Override public void renderBelow(float alphaMult) {
                if (pos == null) return;
                MpUiPrimitives.drawNativeSprite(path, pos.getX() + pos.getWidth() * 0.5f,
                        pos.getY() + pos.getHeight() * 0.5f, pos.getWidth() - 2f, pos.getHeight() - 2f, alphaMult);
            }
            @Override public void render(float alphaMult) {
                if (pos == null) return;
                drawCrispRectOutline(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(), 1f,
                        borderColor != null ? borderColor : MpUiPrimitives.safeBasePlayerColor(), alphaMult);
            }
        });
        parent.addComponent(p).inTL(x, y);
        return p;
    }

    /** Selectable portrait grid cell with crisp 2px vanilla cyan highlight frame when selected. */
    static CustomPanelAPI addPortraitTile(CustomPanelAPI parent, String rawPath, Object id,
                                          float x, float y, float size, final boolean selected) {
        CustomPanelAPI cell = Global.getSettings().createCustom(size, size, new BaseCustomUIPanelPlugin() {
            private PositionAPI pos;
            @Override public void positionChanged(PositionAPI position) { this.pos = position; }
            @Override public void render(float alphaMult) {
                if (pos == null) return;
                try {
                    float sh = Global.getSettings().getScreenHeight();
                    if (pos.getY() + pos.getHeight() < -8f || pos.getY() > sh + 8f) return;
                } catch (Throwable ignored) {}
                if (selected) {
                    drawCrispRectOutline(pos.getX() + 1f, pos.getY() + 1f, pos.getWidth() - 2f, pos.getHeight() - 2f,
                            2f, CARD_SEL_BORDER, alphaMult);
                } else {
                    drawCrispRectOutline(pos.getX() + 1f, pos.getY() + 1f, pos.getWidth() - 2f, pos.getHeight() - 2f,
                            1f, new Color(36, 98, 118, 145), alphaMult);
                }
            }
            @Override public void buttonPressed(Object buttonId) {
                ButtonSink sink = activeButtonSink;
                if (sink != null) sink.onButton(buttonId);
            }
        });
        parent.addComponent(cell).inTL(x, y);
        addRowHitArea(cell, id, size, size, selected);
        addPortraitOrEmblem(cell, rawPath, 4f, 4f, size - 8f);
        return cell;
    }

    /**
     * Vanilla-native checkbox toggle row (replaces jet-black unchecked addAreaCheckbox bars).
     * Renders a crisp dark-teal vanilla button with a 14x14 framed checkbox indicator on the left.
     */
    static ButtonAPI checkboxBtn(TooltipMakerAPI t, String label, Object id, float w, float h, float pad, final boolean checked) {
        CustomPanelAPI row = Global.getSettings().createCustom(w, h, new BaseCustomUIPanelPlugin() {
            private PositionAPI pos;
            @Override public void positionChanged(PositionAPI position) { this.pos = position; }
            @Override public void render(float alphaMult) {
                if (pos == null) return;
                float boxSize = 14f;
                float bx = pos.getX() + 10f;
                float by = pos.getY() + (pos.getHeight() - boxSize) * 0.5f;
                Color fill = checked ? new Color(26, 96, 118, 235) : new Color(8, 26, 34, 235);
                Color border = checked ? CARD_SEL_BORDER : MpUiPrimitives.safeBasePlayerColor();
                drawCrispBox(bx, by, boxSize, boxSize, fill, border, alphaMult);
                if (checked) {
                    MpUiPrimitives.drawNativeSprite(MpUiPrimitives.ICON_MOD_OK,
                            bx + boxSize * 0.5f, by + boxSize * 0.5f, 11f, 11f, alphaMult);
                }
            }
            @Override public void buttonPressed(Object buttonId) {
                ButtonSink sink = activeButtonSink;
                if (sink != null) sink.onButton(buttonId);
            }
        });
        TooltipMakerAPI bt = row.createUIElement(w + 6f, h + 2f, false);
        Color fg = checked ? ACTIVE_TEXT : MpUiPrimitives.safeButtonTextColor();
        Color bg = checked ? CHECK_ON_BG : CHECK_OFF_BG;
        ButtonAPI b = bt.addButton(label, id, fg, bg, Alignment.MID, CutStyle.ALL, w, h, 0f);
        b.setShortcut(Keyboard.KEY_NONE, false);
        b.getPosition().inTL(0f, 0f);
        row.addUIElement(bt).inTL(0f, 0f);
        t.addCustom(row, pad);
        return b;
    }

    /** Destructive red button — ONLY for Kick Player and Return to Main Menu. */
    static ButtonAPI destructiveBtn(TooltipMakerAPI t, String text, Object id, float w, float h, float pad) {
        return MpUiPrimitives.addDestructiveButton(t, text, id, w, h, pad);
    }

    static TextFieldAPI addTextField(TooltipMakerAPI t, String value, float w, float pad) {
        TextFieldAPI f = Global.getSettings().createTextField(clean(value), Fonts.DEFAULT_SMALL);
        f.setBgColor(new Color(8, 22, 32, 235));
        f.setBorderColor(MpUiPrimitives.safeBasePlayerColor());
        t.addCustom(f, pad).getPosition().setSize(w, 24f);
        return f;
    }

    static TextFieldAPI addLabeledField(TooltipMakerAPI t, String label, String value, float w, float pad) {
        LabelAPI l = t.addPara(label, SUB_TEXT, pad);
        l.setAlignment(Alignment.LMID);
        return addTextField(t, value, w, 3f);
    }

    static void addHover(TooltipMakerAPI t, UIComponentAPI c, String tip) {
        if (tip != null && !tip.isEmpty()) {
            MpUiPrimitives.addHoverTooltip(t, c, tip, 300f);
        }
    }

    /** Pure layout metrics for the 6-column scrolling portrait grid. */
    static final class PortraitGridMetrics {
        final int cols;
        final float tileSize;
        final float gap;
        PortraitGridMetrics(int cols, float tileSize, float gap) {
            this.cols = cols;
            this.tileSize = tileSize;
            this.gap = gap;
        }
    }

    static PortraitGridMetrics computePortraitGridMetrics(float paneW) {
        int cols = 6;
        float gap = 6f;
        float avail = Math.max(240f, paneW - 28f);
        float tile = Math.min(96f, Math.max(36f, (float) Math.floor((avail - gap * (cols - 1)) / cols)));
        return new PortraitGridMetrics(cols, tile, gap);
    }

    /** Pure column widths for the inline Compare Mods table inside the 1120 x 660 frame. */
    static float[] computeCompareModsColumns(float innerW) {
        float w = Math.max(300f, innerW);
        float c0 = Math.round(w * 0.44f);
        float c1 = Math.round(w * 0.28f);
        float c2 = Math.max(80f, w - c0 - c1);
        return new float[] { c0, c1, c2 };
    }

    /** Local enabled mod IDs (lowercased) for pre-join lobby compatibility ticks. */
    static List<String> localEnabledModIds() {
        List<String> out = new ArrayList<String>();
        try {
            if (Global.getSettings() != null && Global.getSettings().getModManager() != null) {
                for (com.fs.starfarer.api.ModSpecAPI m : Global.getSettings().getModManager().getEnabledModsCopy()) {
                    if (m != null && m.getId() != null && !m.getId().trim().isEmpty()) {
                        out.add(m.getId().trim());
                    }
                }
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    /** Pre-join mod compatibility state for a lobby row. */
    public enum ModMatchState { MATCH, MISMATCH, UNKNOWN }

    public static final String TOOLTIP_MOD_MATCH = "Your enabled mods match the host's.";
    public static final String TOOLTIP_MOD_MISMATCH = "Mod list mismatch — click Join to see which mods differ";
    public static final String TOOLTIP_MOD_UNKNOWN = "Mod list will be checked when you join.";

    /** Pure comparison of local mod hash / enabled mod list against a lobby's advertised mod info. */
    public static ModMatchState modMatchState(MultiplayerHelperClient.Lobby lobby, String localHash, List<String> localMods) {
        if (lobby == null) return ModMatchState.UNKNOWN;
        String rh = lobby.modListHash == null ? "" : lobby.modListHash.trim();
        String lh = localHash == null ? "" : localHash.trim();
        if (!rh.isEmpty() && !lh.isEmpty()) {
            return rh.equalsIgnoreCase(lh) ? ModMatchState.MATCH : ModMatchState.MISMATCH;
        }
        if (lobby.enabledMods != null && !lobby.enabledMods.isEmpty() && localMods != null && !localMods.isEmpty()) {
            Set<String> a = new HashSet<String>();
            for (String s : localMods) {
                if (s != null && !s.trim().isEmpty()) a.add(s.trim().toLowerCase(Locale.ROOT));
            }
            Set<String> b = new HashSet<String>();
            for (String s : lobby.enabledMods) {
                if (s != null && !s.trim().isEmpty()) b.add(s.trim().toLowerCase(Locale.ROOT));
            }
            if (!a.isEmpty() && !b.isEmpty()) {
                return a.equals(b) ? ModMatchState.MATCH : ModMatchState.MISMATCH;
            }
        }
        return ModMatchState.UNKNOWN;
    }

    /** Plain-English hover tooltip for the lobby row mod-compatibility icon. */
    public static String modCompatibilityTooltip(ModMatchState state) {
        if (state == ModMatchState.MISMATCH) return TOOLTIP_MOD_MISMATCH;
        if (state == ModMatchState.MATCH) return TOOLTIP_MOD_MATCH;
        return TOOLTIP_MOD_UNKNOWN;
    }

    /** Convenience check for the current local client against a lobby. */
    public static ModMatchState modMatchState(MultiplayerHelperClient.Lobby lobby) {
        return modMatchState(lobby, MultiplayerHelperClient.localModListHash(), localEnabledModIds());
    }

    /**
     * Compares local enabled mods against a lobby's advertised mod hash or mod list.
     * Returns true when they match (or when the lobby did not advertise mod info yet).
     */
    static boolean modListMatchesHost(MultiplayerHelperClient.Lobby lobby) {
        return modMatchState(lobby) != ModMatchState.MISMATCH;
    }

    /** Renders a vanilla icon with a hover tooltip inside a parent panel. */
    static void addIconPanelWithTooltip(CustomPanelAPI parent, String spritePath, float x, float y, float size, String tooltip) {
        addIconPanel(parent, spritePath, x, y, size);
        if (tooltip != null && !tooltip.isEmpty()) {
            TooltipMakerAPI tz = parent.createUIElement(size + 4f, size + 4f, false);
            addHover(tz, tz, tooltip);
            parent.addUIElement(tz).inTL(Math.max(0f, x - 2f), Math.max(0f, y - 2f));
        }
    }

    /** Builds plain-English mod diff rows (Mod, Yours, Host) for Compare Mods view. */
    static List<String[]> buildModDiffRows(MultiplayerHelperClient.Lobby lobby, MultiplayerSession.ModMismatchReport report) {
        List<String[]> rows = new ArrayList<String[]>();
        if (report != null && report.rows != null && !report.rows.isEmpty()) {
            for (com.makethefuture.multiplayer.net.MultiplayerProtocol.ModCompareRow r : report.rows) {
                rows.add(new String[] {
                    r.modId,
                    r.clientVersion != null && !r.clientVersion.isEmpty() ? r.clientVersion : "Not enabled",
                    r.hostVersion != null && !r.hostVersion.isEmpty() ? r.hostVersion : "Not enabled"
                });
            }
            return rows;
        }
        if (lobby != null && lobby.enabledMods != null && !lobby.enabledMods.isEmpty()) {
            Set<String> localSet = new HashSet<String>();
            for (String s : localEnabledModIds()) localSet.add(s.toLowerCase(Locale.ROOT));
            Set<String> hostSet = new HashSet<String>();
            for (String s : lobby.enabledMods) hostSet.add(s.toLowerCase(Locale.ROOT));
            Set<String> all = new HashSet<String>();
            all.addAll(localSet);
            all.addAll(hostSet);
            List<String> sorted = new ArrayList<String>(all);
            java.util.Collections.sort(sorted);
            for (String id : sorted) {
                boolean hasLocal = localSet.contains(id);
                boolean hasHost = hostSet.contains(id);
                if (hasLocal != hasHost) {
                    rows.add(new String[] { id, hasLocal ? "Enabled" : "Missing", hasHost ? "Enabled" : "Not used" });
                }
            }
        }
        return rows;
    }

    /** Plain-English rules description for a lobby (zero programmer jargon). */
    static String rulesSummary(MultiplayerHelperClient.Lobby l) {
        if (l == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append(l.pvpEnabled ? "Co-op & duels" : "Co-op");
        if (l.sharedRadar) sb.append(" - Shared radar");
        if (l.sharedSurveys) sb.append(" - Shared surveys");
        if (l.lootSplit) sb.append(" - Split loot");
        if (l.hasPassword) sb.append(" - Password");
        return sb.toString();
    }

    /** Short rule tag for the lobby list row. */
    static String rulesTag(MultiplayerHelperClient.Lobby l) {
        if (l == null) return "Co-op";
        return l.pvpEnabled ? "Co-op & duels" : "Co-op";
    }
}
