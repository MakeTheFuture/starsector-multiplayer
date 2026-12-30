package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.TreeSet;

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
    static final Color CARD_SEL_BORDER = new Color(110, 228, 255);

    private MultiplayerMenuShared() {}

    static String clean(String s) {
        return s == null ? "" : s;
    }

    /** Creates an inner vanilla ui_border4 pane inside parent at (x, y) with size (w, h). */
    interface ButtonSink { void onButton(Object buttonId); }
    static volatile ButtonSink activeButtonSink;

    /**
     * Creates a layout container panel that forwards {@code buttonPressed} to {@link #activeButtonSink}.
     * Always prefer this over {@code createCustom(w, h, null)} inside Multiplayer menus/views so nested
     * buttons never have their clicks silently swallowed by a null plugin.
     */
    static CustomPanelAPI createForwardingCustom(float w, float h) {
        return Global.getSettings().createCustom(w, h, new BaseCustomUIPanelPlugin() {
            @Override public void buttonPressed(Object buttonId) {
                ButtonSink sink = activeButtonSink;
                if (sink != null) sink.onButton(buttonId);
            }
        });
    }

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
            } catch (RuntimeException ignored) {}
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
        Color fg = MpUiPrimitives.safeButtonTextColor();
        Color bg = MpUiPrimitives.safeButtonBgDarkColor();
        ButtonAPI b = t.addButton(text, id, fg, bg, Alignment.MID, cut, w, h, pad);
        if (b != null) {
            b.setShortcut(Keyboard.KEY_NONE, false);
            try { b.setChecked(active); } catch (RuntimeException ignored) {}
            try { if (active) b.highlight(); else b.unhighlight(); } catch (RuntimeException ignored) {}
        }
        return b;
    }

    /** Footer primary/destructive button using native vanilla disabled styling. */
    static ButtonAPI footerActionBtn(TooltipMakerAPI t, String text, Object id, float w, float h,
                                     boolean enabled, boolean destructive) {
        if (destructive) {
            ButtonAPI b = destructiveBtn(t, text, id, w, h, 0f);
            if (b != null) b.setEnabled(enabled);
            return b;
        }
        ButtonAPI b = vanillaBtn(t, text, id, w, h, 0f, CutStyle.ALL, false, true);
        if (b != null) b.setEnabled(enabled);
        return b;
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
                } catch (RuntimeException ignored) {}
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

    /** Native Starsector checkbox row; the owning tooltip dispatches the supplied id on click. */
    static ButtonAPI checkboxBtn(TooltipMakerAPI t, String label, Object id, float w, float h, float pad, boolean checked) {
        ButtonAPI b = t.addCheckbox(w, h, label, id, ButtonAPI.UICheckboxSize.SMALL, pad);
        b.setChecked(checked);
        return b;
    }

    /** Destructive red button — ONLY for Concede, Kick Player, Stop Hosting, and Return to Main Menu. */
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

    /** Local enabled mod IDs for the helper's fallback lobby hash. */
    static List<String> localEnabledModIds() {
        List<String> out = new ArrayList<String>();
        for (String entry : MultiplayerSession.localModList()) {
            out.add(com.makethefuture.multiplayer.net.MultiplayerProtocol.modId(entry));
        }
        return out;
    }

    /** Pre-join mod compatibility state for a lobby row. */
    public enum ModMatchState { MATCH, MISMATCH, UNKNOWN }

    public static final String TOOLTIP_MOD_MATCH = "Your enabled mods match the host's.";
    public static final String TOOLTIP_MOD_MISMATCH =
            "Your mods differ from the host's. Select this game and click Compare Mods in the Selected Game Details panel to see the differences.";
    public static final String TOOLTIP_MOD_UNKNOWN = "Could not load the mod list for this lobby. Your mods will be checked when you join.";
    static final String HOST_MODS_UNAVAILABLE = "Could not load the mod list for this lobby, so you can't compare mods before joining.";
    static final String LOCAL_MODS_UNAVAILABLE = "Your enabled mods could not be read, so the mod lists can't be compared right now.";
    static final String MOD_VERSIONS_UNKNOWN = "Some mod versions are unavailable, so the mod lists can't be fully compared before joining.";

    /** One advertised mod. A null version means the entry listed only the mod ID. */
    private static final class LobbyMod {
        final String id;
        final String version;
        boolean conflicting;
        LobbyMod(String id, String version) { this.id = id; this.version = version; }
    }

    private static Map<String, LobbyMod> lobbyMods(List<String> entries) {
        Map<String, LobbyMod> out = new TreeMap<String, LobbyMod>();
        if (entries == null) return out;
        for (String raw : entries) {
            if (raw == null || raw.trim().isEmpty()) continue;
            String entry = raw.trim();
            int at = entry.lastIndexOf('@');
            String id = (at < 0 ? entry : entry.substring(0, at)).trim();
            if (id.isEmpty()) continue;
            String version = at < 0 ? null : entry.substring(at + 1).trim();
            String key = id.toLowerCase(Locale.ROOT);
            LobbyMod prev = out.get(key);
            if (prev == null) {
                out.put(key, new LobbyMod(id, version));
            } else if (!java.util.Objects.equals(prev.version, version)) {
                prev.conflicting = true;
            }
        }
        return out;
    }

    /** Adds the installed versions to local entries that contain only a mod ID. */
    private static Map<String, LobbyMod> localLobbyMods(List<String> entries) {
        Map<String, LobbyMod> local = lobbyMods(entries);
        boolean bare = false;
        for (LobbyMod m : local.values()) {
            if (m.version == null) { bare = true; break; }
        }
        if (bare) {
            Map<String, LobbyMod> installed = lobbyMods(MultiplayerSession.localModList());
            for (Map.Entry<String, LobbyMod> e : local.entrySet()) {
                LobbyMod m = e.getValue();
                LobbyMod actual = installed.get(e.getKey());
                if (m.version == null && actual != null && actual.version != null) {
                    LobbyMod resolved = new LobbyMod(m.id, actual.version);
                    resolved.conflicting = m.conflicting || actual.conflicting;
                    e.setValue(resolved);
                }
            }
        }
        return local;
    }

    static boolean hasHostModList(MultiplayerHelperClient.Lobby lobby) {
        return lobby != null && !lobbyMods(lobby.enabledMods).isEmpty();
    }

    private static boolean sameVersion(LobbyMod a, LobbyMod b) {
        return a.version != null && b.version != null && a.version.equalsIgnoreCase(b.version);
    }

    /** Comparison of local mod hash / enabled mod list against a lobby's advertised mod info. */
    public static ModMatchState modMatchState(MultiplayerHelperClient.Lobby lobby, String localHash, List<String> localMods) {
        if (lobby == null) return ModMatchState.UNKNOWN;
        Map<String, LobbyMod> host = lobbyMods(lobby.enabledMods);
        if (host.isEmpty()) return ModMatchState.UNKNOWN;
        Map<String, LobbyMod> local = localLobbyMods(localMods);
        if (local.isEmpty()) return ModMatchState.UNKNOWN;

        // Only the Host's cosmeticMods list counts; a Guest's own config is never consulted here.
        java.util.Set<String> exempt = com.makethefuture.multiplayer.net.MultiplayerProtocol
                .normalizeCosmeticMods(lobby.cosmeticMods);
        boolean unknownVersion = false;
        TreeSet<String> allKeys = new TreeSet<String>();
        allKeys.addAll(local.keySet());
        allKeys.addAll(host.keySet());
        for (String key : allKeys) {
            if (exempt.contains(key)) continue;
            LobbyMod l = local.get(key);
            LobbyMod h = host.get(key);
            if (l == null || h == null) return ModMatchState.MISMATCH;
            if (l.conflicting || h.conflicting) return ModMatchState.MISMATCH;
            if (l.version == null && h.version == null) continue; // Both lists contain IDs only.
            if (l.version == null || h.version == null) {
                unknownVersion = true;
            } else if (!sameVersion(l, h)) {
                return ModMatchState.MISMATCH;
            }
        }

        String rh = lobby.modListHash == null ? "" : lobby.modListHash.trim();
        String lh = localHash == null ? "" : localHash.trim();
        if (!rh.isEmpty() && !lh.isEmpty() && !rh.equalsIgnoreCase(lh)) {
            // A differing hash that does not describe the published list means that list may be incomplete.
            String published = MultiplayerHelperClient.computeModListHash(lobby.enabledMods);
            if (!rh.equalsIgnoreCase(published)) return ModMatchState.MISMATCH;
        }
        return unknownVersion ? ModMatchState.UNKNOWN : ModMatchState.MATCH;
    }

    /** Plain-English hover tooltip for the lobby row mod-compatibility icon. */
    public static String modCompatibilityTooltip(ModMatchState state) {
        if (state == ModMatchState.MISMATCH) return TOOLTIP_MOD_MISMATCH;
        if (state == ModMatchState.MATCH) return TOOLTIP_MOD_MATCH;
        return TOOLTIP_MOD_UNKNOWN;
    }

    static String modCompatibilityTooltip(MultiplayerHelperClient.Lobby lobby, ModMatchState state) {
        if (state == ModMatchState.UNKNOWN && hasHostModList(lobby)) {
            return modCompatibilityMessage(lobby, state);
        }
        return modCompatibilityTooltip(state);
    }

    /** Convenience check for the current local client against a lobby. */
    public static ModMatchState modMatchState(MultiplayerHelperClient.Lobby lobby) {
        return modMatchState(lobby, MultiplayerHelperClient.localModListHash(), MultiplayerSession.localModList());
    }

    static String modCompatibilityMessage(MultiplayerHelperClient.Lobby lobby, ModMatchState state) {
        if (state == ModMatchState.MATCH) return TOOLTIP_MOD_MATCH;
        if (state == ModMatchState.MISMATCH) return "Your enabled mods differ from this room.";
        if (!hasHostModList(lobby)) return HOST_MODS_UNAVAILABLE;
        if (lobbyMods(MultiplayerSession.localModList()).isEmpty()) return LOCAL_MODS_UNAVAILABLE;
        return MOD_VERSIONS_UNKNOWN;
    }

    private static boolean reportHasHostMods(MultiplayerSession.ModMismatchReport report) {
        if (report == null || report.rows == null) return false;
        for (com.makethefuture.multiplayer.net.MultiplayerProtocol.ModCompareRow r : report.rows) {
            if (r != null && r.status != com.makethefuture.multiplayer.net.MultiplayerProtocol.ModRowStatus.EXTRA) return true;
        }
        return false;
    }

    private static String versionLabel(LobbyMod m, String absent) {
        if (m == null) return absent;
        return m.version == null || m.version.isEmpty() ? "Enabled" : m.version;
    }

    /** Suffix appended to a Compare Mods row name when the Host's cosmeticMods allows it to differ. */
    static final String HOST_ALLOWED_SUFFIX = " (Allowed by host)";

    /** Returns the normalized Host cosmeticMods list from a mismatch report or selected lobby. */
    static java.util.Set<String> hostCosmeticMods(MultiplayerHelperClient.Lobby lobby,
                                                  MultiplayerSession.ModMismatchReport report) {
        if (report != null && report.hostCosmeticMods != null && !report.hostCosmeticMods.isEmpty()) {
            return report.hostCosmeticMods;
        }
        if (lobby != null && lobby.cosmeticMods != null && !lobby.cosmeticMods.isEmpty()) {
            return lobby.cosmeticMods;
        }
        return java.util.Collections.emptySet();
    }

    /** Formats the Host's allowed cosmetic mods list for Compare Mods display (empty string when none). */
    static String formatAllowedCosmeticMods(java.util.Set<String> cosmeticMods) {
        if (cosmeticMods == null || cosmeticMods.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String id : cosmeticMods) {
            if (sb.length() > 0) sb.append(", ");
            String name = resolveModDisplayName(id, null);
            if (!name.isEmpty() && !name.equalsIgnoreCase(id)) {
                sb.append(name).append(" (").append(id).append(")");
            } else {
                sb.append(id);
            }
        }
        return sb.toString();
    }

    /** Builds plain-English mod diff rows (Mod, Yours, Host) for Compare Mods view (blocking diffs only). */
    static List<String[]> buildModDiffRows(MultiplayerHelperClient.Lobby lobby, MultiplayerSession.ModMismatchReport report) {
        return buildModComparisonRows(lobby, report, false);
    }

    /** Builds the side-by-side comparison, optionally including mods that match. */
    static List<String[]> buildModComparisonRows(MultiplayerHelperClient.Lobby lobby, MultiplayerSession.ModMismatchReport report,
                                                 boolean includeMatching) {
        List<String[]> rows = new ArrayList<String[]>();
        java.util.Set<String> exempt = hostCosmeticMods(lobby, report);
        if (report != null && report.rows != null && !report.rows.isEmpty()) {
            if (!reportHasHostMods(report)) return rows;
            for (com.makethefuture.multiplayer.net.MultiplayerProtocol.ModCompareRow r : report.rows) {
                if (r == null) continue;
                boolean isExempt = r.cosmeticExempt || exempt.contains(r.modId.toLowerCase(Locale.ROOT));
                boolean differs = r.status != com.makethefuture.multiplayer.net.MultiplayerProtocol.ModRowStatus.MATCH;
                if (!includeMatching && (!differs || isExempt)) continue;
                String display = resolveModDisplayName(r.modId, null);
                if (isExempt) display = display + HOST_ALLOWED_SUFFIX;
                rows.add(new String[] {
                    display,
                    r.clientVersion != null && !r.clientVersion.isEmpty() ? r.clientVersion : "Missing",
                    r.hostVersion != null && !r.hostVersion.isEmpty() ? r.hostVersion : "Not used"
                });
            }
            return rows;
        }
        Map<String, LobbyMod> host = lobby == null ? new TreeMap<String, LobbyMod>() : lobbyMods(lobby.enabledMods);
        Map<String, LobbyMod> local = lobbyMods(MultiplayerSession.localModList());
        if (host.isEmpty() || local.isEmpty()) return rows;

        TreeSet<String> all = new TreeSet<String>();
        all.addAll(local.keySet());
        all.addAll(host.keySet());
        for (String key : all) {
            LobbyMod l = local.get(key);
            LobbyMod h = host.get(key);
            boolean isExempt = exempt.contains(key);
            boolean differs = l == null || h == null || l.conflicting || h.conflicting;
            if (!differs) {
                if (l.version == null && h.version == null) differs = false;
                else differs = !sameVersion(l, h);
            }
            if (includeMatching || (differs && !isExempt)) {
                String id = h != null ? h.id : l.id;
                String display = resolveModDisplayName(id, null);
                if (isExempt) display = display + HOST_ALLOWED_SUFFIX;
                rows.add(new String[] { display, versionLabel(l, "Missing"), versionLabel(h, "Not used") });
            }
        }
        return rows;
    }

    /** Resolves a mod ID to its human-readable display name (ModSpecAPI.getName()), falling back to modId. */
    static String resolveModDisplayName(String modId, Map<String, String> remoteNames) {
        if (modId == null) return "";
        String id = modId.trim();
        if (id.isEmpty()) return "";
        if (remoteNames != null) {
            String remote = remoteNames.get(id.toLowerCase(Locale.ROOT));
            if (remote != null && !remote.trim().isEmpty()) return remote.trim();
        }
        String local = MultiplayerSession.localModDisplayName(id);
        return !local.isEmpty() ? local : id;
    }

    static String compareModsUnavailableMessage(MultiplayerHelperClient.Lobby lobby, MultiplayerSession.ModMismatchReport report) {
        if (report != null && report.rows != null && !report.rows.isEmpty()) {
            return reportHasHostMods(report) ? null : HOST_MODS_UNAVAILABLE;
        }
        if (!hasHostModList(lobby)) return HOST_MODS_UNAVAILABLE;
        if (lobbyMods(MultiplayerSession.localModList()).isEmpty()) return LOCAL_MODS_UNAVAILABLE;
        return null;
    }

    /** Plain-English rules description for a lobby (zero programmer jargon). */
    static String rulesSummary(MultiplayerHelperClient.Lobby l) {
        if (l == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("Co-op & duels");
        if (l.sharedRadar) sb.append(" - Shared radar");
        if (l.sharedSurveys) sb.append(" - Shared surveys");
        if (l.lootSplit) sb.append(" - Split loot");
        if (l.hasPassword) sb.append(" - Password");
        return sb.toString();
    }

}
