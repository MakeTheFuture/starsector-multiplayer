package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

import org.apache.log4j.Logger;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.GL11;

import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TextFieldAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.9.0: In-game Multiplayer chat box with:
 *  - Scrollable session chat history log (retaining up to 200 player & session entries)
 *  - Visually distinct system/session notifications (joins, leaves, kicks, trades, battles, pauses, loot/surveys)
 *  - Crisp Starsector-style speech-bubble icon in the header bar
 *  - Rebindable in-game chat hotkey (default Enter in open flight)
 *  - Full foreground keyboard authority while open so typed keys never leak to Starsector hotkeys
 */
public final class MultiplayerChatUI {
    private static final Logger log = Global.getLogger(MultiplayerChatUI.class);
    private static final MultiplayerChatUI INSTANCE = new MultiplayerChatUI();

    public static MultiplayerChatUI get() { return INSTANCE; }

    /** 1.1.0 lifecycle (HIGH #9): Detaches transient UI panel references on game load. */
    public void reset() {
        attachedTo = null;
        bar = null;
        logElement = null;
        field = null;
        sendBtn = null;
        cancelBtn = null;
        renderedSerial = -1;
        pendingScrollToBottom = false;
    }

    public static final float BAR_W = 540f;
    public static final float BAR_H = 264f;
    private static final float HEADER_H = 26f;
    private static final float INPUT_ROW_H = 34f;
    /** Milestone H: compact filter tab strip (All / Chat / Activity) between the header and the log. */
    public static final float TAB_STRIP_H = 20f;
    public static final float TAB_H = 16f;
    public static final float TAB_GAP = 4f;
    public static final float TAB_X = 8f;
    public static final String[] TAB_LABELS = {"All", "Chat", "Activity"};
    public static final float[] TAB_WIDTHS = {36f, 44f, 62f};
    private static final float LOG_H = BAR_H - HEADER_H - TAB_STRIP_H - INPUT_ROW_H - 18f;
    private static final float LOG_TOP = HEADER_H + TAB_STRIP_H + 6f;
    private static final int MAX_HISTORY = 200;

    private static final Color HEADER_TITLE_COLOR = new Color(165, 240, 255);
    private static final Color HEADER_HINT_COLOR = new Color(125, 170, 190);
    private static final Color PLAYER_SENDER_COLOR = new Color(130, 230, 255);
    private static final Color PLAYER_TEXT_COLOR = new Color(235, 245, 250);
    private static final Color SYSTEM_MSG_COLOR = new Color(175, 200, 175);
    private static final Color EMPTY_LOG_COLOR = new Color(120, 150, 165);

    /** Milestone H: which messages the chat log shows. ALL is the default. */
    public enum ChatFilter { ALL, CHAT, ACTIVITY }

    private static ChatFilter filter = ChatFilter.ALL;

    public static ChatFilter getFilter() { return filter; }

    public static void setFilter(ChatFilter f) {
        filter = f == null ? ChatFilter.ALL : f;
        INSTANCE.renderedSerial = -1;
        INSTANCE.refreshHistoryIfNeeded();
            if (INSTANCE.pendingScrollToBottom && INSTANCE.logElement != null) {
                scrollLogElementToBottom(INSTANCE.logElement);
                INSTANCE.pendingScrollToBottom = false;
            }
    }

    /** Pure plain-English controls & shortcuts reference shown on the Chat header info icon tooltip. */
    public static String controlsTooltipText(String chatKeyLabel) {
        String key = (chatKeyLabel == null || chatKeyLabel.trim().isEmpty()) ? "Enter" : chatKeyLabel.trim();
        return "Multiplayer Controls & Shortcuts\n"
                + "  " + key + " — Open chat\n"
                + "  Right-click teammate fleet — Follow teammate\n"
                + "  Space / Shift — Shared Pause / 2x Speed\n"
                + "  Alt + P — Ping your current location\n"
                + "  Alt + B — Send a Distress Beacon\n"
                + "  Click teammate in Players panel — Set course (or trade)";
    }

    private static void addHeaderInfoIcon(CustomPanelAPI panel, String tooltip) {
        if (panel == null) return;
        float iconSize = 16f;
        CustomPanelAPI iconPanel = Global.getSettings().createCustom(iconSize, iconSize, new BaseCustomUIPanelPlugin() {
            private PositionAPI ipos;
            @Override public void positionChanged(PositionAPI position) { ipos = position; }
            @Override public void renderBelow(float alphaMult) {
                if (ipos == null) return;
                MpUiPrimitives.drawSprite(MpUiPrimitives.ICON_INFO,
                        ipos.getCenterX(), ipos.getCenterY(), iconSize, iconSize, alphaMult, HEADER_TITLE_COLOR);
            }
        });
        panel.addComponent(iconPanel).inTR(8f, 5f);
        TooltipMakerAPI tipZone = panel.createUIElement(iconSize + 6f, iconSize + 6f, false);
        MpUiPrimitives.addHoverTooltip(tipZone, tipZone, tooltip, 330f, TooltipMakerAPI.TooltipLocation.ABOVE);
        panel.addUIElement(tipZone).inTR(5f, 2f);
    }

    /** Pure: left edge of filter tab i inside the chat bar. */
    public static float tabLeft(int i) {
        float x = TAB_X;
        for (int k = 0; k < i && k < TAB_WIDTHS.length; k++) x += TAB_WIDTHS[k] + TAB_GAP;
        return x;
    }

    /** Pure: filter tab index under a point given from the chat bar's top-left (y downward), or -1. */
    public static int hitTestTab(float localX, float localTopY) {
        float top = HEADER_H + (TAB_STRIP_H - TAB_H) * 0.5f;
        if (localTopY < top || localTopY >= top + TAB_H) return -1;
        for (int i = 0; i < TAB_LABELS.length; i++) {
            float l = tabLeft(i);
            if (localX >= l && localX < l + TAB_WIDTHS[i]) return i;
        }
        return -1;
    }

    /** Pure: does this entry pass the given filter? */
    public static boolean matchesFilter(ChatEntry e, ChatFilter f) {
        if (e == null) return false;
        if (f == ChatFilter.CHAT) return !e.system;
        if (f == ChatFilter.ACTIVITY) return e.system;
        return true;
    }

    /** Pure: entries shown for the given filter, in history order. */
    public static List<ChatEntry> filterEntries(List<ChatEntry> entries, ChatFilter f) {
        List<ChatEntry> out = new ArrayList<ChatEntry>();
        if (entries == null) return out;
        for (ChatEntry e : entries) if (matchesFilter(e, f)) out.add(e);
        return out;
    }

    /**
     * Pure: colour of a chat sender's name. With player colours on, the sender's stable player colour
     * (matched by the name shown in the Players panel); otherwise the plain chat sender colour.
     */
    public static Color senderColor(String sender, boolean colorCode) {
        if (!colorCode || sender == null || sender.trim().isEmpty()) return PLAYER_SENDER_COLOR;
        try {
            MultiplayerSession session = MultiplayerSession.get();
            String key = sender.trim();
            String myName = session.myDisplayName();
            if (myName != null && key.equalsIgnoreCase(myName.trim())) {
                Color c = PlayerColors.colorForPeer(session.getMyPeerId());
                if (c != null) return c;
            }
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp != null && rp.name != null && key.equalsIgnoreCase(rp.name.trim())) {
                    Color c = PlayerColors.colorForPeer(rp.id);
                    if (c != null) return c;
                }
            }
        } catch (RuntimeException ignored) {}
        // Not a connected player right now: stable colour from the name itself.
        int h = 0;
        for (int k = 0; k < sender.length(); k++) h = h * 31 + Character.toLowerCase(sender.charAt(k));
        return PlayerColors.PALETTE[Math.floorMod(h, PlayerColors.PALETTE.length)];
    }

    /** One entry in the session chat history log. */
    public static final class ChatEntry {
        public final String sender;
        public final String text;
        public final boolean system;
        public final long timeMs;

        public ChatEntry(String sender, String text, boolean system, long timeMs) {
            this.sender = sender == null ? "" : sender;
            this.text = text == null ? "" : text;
            this.system = system;
            this.timeMs = timeMs;
        }
    }

    private static final List<ChatEntry> HISTORY = new ArrayList<ChatEntry>();
    private static int historySerial = 0;

    private UIPanelAPI attachedTo;
    private CustomPanelAPI bar;
    private TooltipMakerAPI logElement;
    private TextFieldAPI field;
    private ButtonAPI sendBtn;
    private ButtonAPI cancelBtn;
    private boolean ignoreTriggerUntilReleased = false;
    private int triggerKeyCode = Keyboard.KEY_RETURN;
    private long openedAtMs = 0L;
    /** 0.10.1: guards against one Enter press being handled twice (chat bar + campaign hotkey listener). */
    private static long lastSendMs = 0L;
    private static final long DUPLICATE_SEND_GUARD_MS = 50L;
    private int renderedSerial = -1;
    private boolean pendingScrollToBottom = false;
    /** Single-Enter fix: Enter / Esc key state and field focus seen on the previous frame. */
    private boolean enterWasDown = false;
    private boolean escWasDown = false;
    private boolean fieldHadFocus = false;

    private MultiplayerChatUI() {}

    /** Records a player chat line (parsing "[Multiplayer] Sender: text" if formatted). */
    public static synchronized void recordPlayerOrRawLine(String rawLine) {
        if (rawLine == null || rawLine.trim().isEmpty()) return;
        String s = rawLine.trim();
        if (s.startsWith("[Multiplayer] ")) {
            s = s.substring("[Multiplayer] ".length()).trim();
        }
        int colon = s.indexOf(": ");
        if (colon > 0 && colon < 48) {
            String sender = s.substring(0, colon).trim();
            String body = s.substring(colon + 2).trim();
            appendEntryLocked(new ChatEntry(sender, body, false, System.currentTimeMillis()));
        } else {
            appendEntryLocked(new ChatEntry("", s, true, System.currentTimeMillis()));
        }
    }

    /** Records a session notification (joins, leaves, kicks, trades, battles, pauses, loot/surveys). */
    public static synchronized void recordSystemMessage(String text) {
        String clean = MultiplayerProtocol.cleanChatText(text);
        if (clean.isEmpty()) return;
        appendEntryLocked(new ChatEntry("", clean, true, System.currentTimeMillis()));
    }

    private static final long NOTICE_DEDUP_MS = 2500L;
    private static final java.util.LinkedHashMap<String, Long> RECENT_SYSTEM = new java.util.LinkedHashMap<String, Long>();

    /**
     * 0.10.1: Records any multiplayer campaign-feed event (join/leave, trade, vault, blueprints, quests,
     * pings, combat, colony/reputation) in the chat history. Events that were already written to the
     * chat history (for example blueprint unlocks that also call addSystemChatLine) are not repeated.
     */
    public static synchronized void recordSystemNotice(String msg) {
        String clean = MultiplayerProtocol.cleanChatText(msg);
        if (clean.startsWith("Multiplayer: ")) clean = clean.substring("Multiplayer: ".length()).trim();
        // 0.10.1: the campaign feed says "Player Connected: X joined the game." while chat history already
        // records "X joined the game."; drop the prefix so the join is recorded once, in the clean form.
        if (clean.startsWith("Player Connected: ")) clean = clean.substring("Player Connected: ".length()).trim();
        if (clean.isEmpty()) return;
        long now = System.currentTimeMillis();
        java.util.Iterator<java.util.Map.Entry<String, Long>> it = RECENT_SYSTEM.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() > NOTICE_DEDUP_MS) it.remove();
        }
        if (RECENT_SYSTEM.containsKey(clean)) return;
        // Also skip if the same system line is already the most recent history entry.
        if (!HISTORY.isEmpty()) {
            ChatEntry last = HISTORY.get(HISTORY.size() - 1);
            if (last.system && clean.equals(last.text) && now - last.timeMs <= NOTICE_DEDUP_MS) {
                RECENT_SYSTEM.put(clean, now);
                return;
            }
        }
        RECENT_SYSTEM.put(clean, now);
        appendEntryLocked(new ChatEntry("", clean, true, now));
    }

    private static void appendEntryLocked(ChatEntry entry) {
        if (entry.system) RECENT_SYSTEM.put(entry.text, entry.timeMs);
        HISTORY.add(entry);
        while (HISTORY.size() > MAX_HISTORY) HISTORY.remove(0);
        historySerial++;
    }

    public static synchronized List<ChatEntry> getHistorySnapshot() {
        return new ArrayList<ChatEntry>(HISTORY);
    }

    public static synchronized int getHistoryCount() {
        return HISTORY.size();
    }

    public static synchronized void clearHistory() {
        HISTORY.clear();
        RECENT_SYSTEM.clear();
        historySerial++;
    }

    public static boolean isOpen() { return INSTANCE.bar != null; }
    public static void tick() { INSTANCE.refreshHistoryIfNeeded(); }
    public static void close() { INSTANCE.closeBar(); }
    public static void openChatBar() { open(); }
    public static boolean open() { return INSTANCE.openBar(Global.getSettings().getScreenPanel(), false, Keyboard.KEY_RETURN); }
    public static boolean open(UIPanelAPI parent) { return INSTANCE.openBar(parent, false, Keyboard.KEY_RETURN); }
    public static boolean open(UIPanelAPI parent, boolean ignoreTrigger, int openedKeyCode) {
        return INSTANCE.openBar(parent, ignoreTrigger, openedKeyCode);
    }

    /** Pure: can Enter open chat right now? */
    public static boolean canEnterOpenChat(boolean enterEnabled, boolean showingDialog, boolean showingMenu,
                                           boolean coreTabOpen, boolean menuOverlayOpen, boolean chatAlreadyOpen) {
        return enterEnabled && !showingDialog && !showingMenu && !coreTabOpen && !menuOverlayOpen && !chatAlreadyOpen;
    }

    /** Pure: is this key event a plain (unmodified) Enter key press? */
    public static boolean isPlainEnter(boolean keyDown, boolean consumed, boolean ctrl, boolean shift, boolean alt, int keyCode) {
        return keyDown && !consumed && !ctrl && !shift && !alt
                && (keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER);
    }

    /**
     * Pure check: should this key press open chat?
     * Supports the player's configured chat hotkey during open campaign flight.
     */
    public static boolean shouldOpenChat(boolean ctrl, boolean shift, int keyCode,
                                         boolean enterToChatEnabled, int configuredKeyCode,
                                         boolean openFlight) {
        if (!enterToChatEnabled || !openFlight || ctrl || shift || configuredKeyCode < 0) return false;
        if (configuredKeyCode == Keyboard.KEY_RETURN) {
            return keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER;
        }
        return keyCode == configuredKeyCode;
    }

    /**
     * Opens the chat box on the configured chat key (default Enter) during open campaign flight.
     * Returns true if the hotkey was handled.
     */
    public static boolean handleHotkey(List<InputEventAPI> events) {
        if (events == null || events.isEmpty()) return false;
        boolean kbReady = false;
        try { kbReady = Keyboard.isCreated(); } catch (Throwable ignored) {}
        boolean kbCtrl = kbReady && (Keyboard.isKeyDown(Keyboard.KEY_LCONTROL) || Keyboard.isKeyDown(Keyboard.KEY_RCONTROL));
        boolean kbShift = kbReady && (Keyboard.isKeyDown(Keyboard.KEY_LSHIFT) || Keyboard.isKeyDown(Keyboard.KEY_RSHIFT));
        MultiplayerConfig cfg = MultiplayerConfig.get();
        int chatKey = cfg.chatHotkeyCode();
        for (InputEventAPI e : events) {
            if (e == null || e.isConsumed() || !e.isKeyDownEvent() || e.isRepeat()) continue;
            boolean ctrl = kbCtrl || e.isCtrlDown();
            boolean shift = kbShift || e.isShiftDown();
            boolean alt = (kbReady && (Keyboard.isKeyDown(Keyboard.KEY_LMENU) || Keyboard.isKeyDown(Keyboard.KEY_RMENU))) || e.isAltDown();
            if (alt) continue;
            int k = e.getEventValue();
            boolean openFlight = isOpenCampaignFlight();
            if (isOpen()) {
                boolean isEnter = k == Keyboard.KEY_RETURN || k == Keyboard.KEY_NUMPADENTER;
                boolean isEsc = k == Keyboard.KEY_ESCAPE;
                if (isEsc) {
                    e.consume();
                    close();
                    return true;
                }
                if (isEnter && !INSTANCE.ignoreTriggerUntilReleased) {
                    e.consume();
                    INSTANCE.sendAndClose();
                    return true;
                }
                if (!isEnter) {
                    INSTANCE.ignoreTriggerUntilReleased = false;
                }
                continue;
            }
            if (shouldOpenChat(ctrl, shift, k, cfg.enterToChat, chatKey, openFlight)) {
                e.consume();
                open(Global.getSettings().getScreenPanel(), true, k);
                return true;
            }
        }
        return false;
    }

    /** True when the player is flying freely on the campaign map with no dialog, menu or sub-tab open. */
    public static boolean isOpenCampaignFlight() {
        try {
            if (Global.getCurrentState() != com.fs.starfarer.api.GameState.CAMPAIGN) return false;
            SectorAPI sector = Global.getSector();
            if (sector == null) return false;
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null) return false;
            if (ui.isShowingDialog() || ui.isShowingMenu() || ui.getCurrentCoreTab() != null) return false;
            if (MultiplayerMenuUI.isMenuOpen()) return false;
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Opens the chat box; ignoreTrigger prevents the opening key from immediately typing or submitting. */
    private boolean openBar(UIPanelAPI parent, boolean ignoreTrigger, int openedKeyCode) {
        if (parent == null) return false;
        if (isOpen()) { close(); return true; }
        // Allow opening chat even if disconnected so players can read earlier session messages.
        try {
            float sw = Global.getSettings().getScreenWidth();
            CustomPanelAPI panel = Global.getSettings().createCustom(BAR_W, BAR_H, new BarPlugin());

            // Header strip
            TooltipMakerAPI header = panel.createUIElement(BAR_W - 36f, HEADER_H, false);
            String keyLabel = MultiplayerConfig.get().chatHotkeyLabel();
            header.setParaFont(Fonts.ORBITRON_12);
            header.addPara("Multiplayer Chat", HEADER_TITLE_COLOR, 3f);
            header.setParaFontDefault();
            // 0.10.1: don't repeat "Key: Enter" when Enter is already the send key.
            String hintText = "Enter: Send  |  Esc: Close";
            if (keyLabel != null && !keyLabel.trim().isEmpty() && !keyLabel.trim().equalsIgnoreCase("Enter")) {
                hintText += "  |  Key: " + keyLabel.trim();
            }
            LabelAPI hint = header.addPara(hintText, HEADER_HINT_COLOR, 0f);
            if (hint != null) {
                hint.setAlignment(Alignment.RMID);
                if (hint.getPosition() != null) hint.getPosition().inTR(26f, 4f);
            }
            panel.addUIElement(header).inTL(28f, 4f);

            // Milestone H: compact filter tabs
            addFilterTabs(panel);

            // Scrollable session chat history log
            logElement = buildHistoryElement(panel);
            panel.addUIElement(logElement).inTL(8f, LOG_TOP);
            scrollLogElementToBottom(logElement);
            pendingScrollToBottom = true;

            // Bottom input row (use Global.getSettings().createTextField for full Starsector compatibility)
            float btnW = 68f;
            float fieldW = BAR_W - 16f - btnW * 2f - 16f;
            field = Global.getSettings().createTextField("", Fonts.DEFAULT_SMALL);
            field.setMaxChars(MultiplayerProtocol.MAX_CHAT_CHARS);
            field.getPosition().setSize(fieldW, 24f);
            panel.addComponent(field).inBL(8f, 10f);
            field.grabFocus();
            // 0.10.1: same 24px height and same bottom offset as the input box so Send/Close line up with it.
            // 0.10.1: each button gets its own 24px element. Adding both to one element stacks them
            // vertically first (Close below Send), which makes that element 48px tall; bottom-anchoring a
            // 48px element then left Send/Close 24px above the input box even after moving Close beside Send.
            TooltipMakerAPI sendHost = panel.createUIElement(btnW, 24f, false);
            sendBtn = sendHost.addButton("Send", "send", btnW, 24f, 0f);
            TooltipMakerAPI closeHost = panel.createUIElement(btnW, 24f, false);
            cancelBtn = closeHost.addButton("Close", "cancel", btnW, 24f, 0f);
            panel.addUIElement(closeHost).inBR(8f, 10f);
            panel.addUIElement(sendHost).inBR(8f + btnW + 6f, 10f);

            // 1.1.0: Add header info icon LAST so its ABOVE tooltip renders on top of all chat panel siblings.
            addHeaderInfoIcon(panel, controlsTooltipText(keyLabel));

            float x = Math.max(16f, (sw - BAR_W) * 0.5f);
            float y = 78f;
            parent.addComponent(panel).inBL(x, y);
            parent.bringComponentToTop(panel);
            attachedTo = parent;
            bar = panel;
            ignoreTriggerUntilReleased = ignoreTrigger;
            triggerKeyCode = openedKeyCode;
            enterWasDown = true; // the Enter that opened the chat must be released before it can send
            escWasDown = false;
            fieldHadFocus = true;
            openedAtMs = System.currentTimeMillis();
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not open chat box", e);
            return false;
        }
    }

    private final List<TooltipMakerAPI> tabHosts = new ArrayList<TooltipMakerAPI>();

    /** Milestone H: draws the All / Chat / Activity filter tabs; the active tab is highlighted. */
    private void addFilterTabs(CustomPanelAPI panel) {
        for (TooltipMakerAPI h : tabHosts) {
            try { panel.removeComponent(h); } catch (RuntimeException ignored) {}
        }
        tabHosts.clear();
        String[] ids = {"chat_filter_all", "chat_filter_chat", "chat_filter_activity"};
        for (int i = 0; i < TAB_LABELS.length; i++) {
            TooltipMakerAPI host = panel.createUIElement(TAB_WIDTHS[i], TAB_H, false);
            ButtonAPI b = host.addButton(TAB_LABELS[i], ids[i], TAB_WIDTHS[i], TAB_H, 0f);
            try {
                boolean active = filter.ordinal() == i;
                b.setChecked(active);
                if (active) b.highlight(); else b.unhighlight();
            } catch (RuntimeException ignored) {}
            panel.addUIElement(host).inTL(tabLeft(i), HEADER_H + (TAB_STRIP_H - TAB_H) * 0.5f);
            tabHosts.add(host);
        }
    }

    /**
     * Escapes literal % so text is safe to pass to a highlight addPara overload,
     * which runs String.format on its first argument. The displayed text is unchanged.
     */
    public static String escapeParaFormat(String s) {
        if (s == null) return "";
        return s.indexOf('%') < 0 ? s : s.replace("%", "%%");
    }

    private TooltipMakerAPI buildHistoryElement(CustomPanelAPI panel) {
        TooltipMakerAPI el = panel.createUIElement(BAR_W - 16f, LOG_H, true);
        List<ChatEntry> entries = filterEntries(getHistorySnapshot(), filter);
        synchronized (MultiplayerChatUI.class) {
            renderedSerial = historySerial;
        }
        if (entries.isEmpty()) {
            String empty = filter == ChatFilter.CHAT ? "No chat messages yet. Type below to chat with connected players."
                    : filter == ChatFilter.ACTIVITY ? "No activity yet. Joins, trades, battles and other events show up here."
                    : "No messages yet. Type below to chat with connected players.";
            el.addPara(empty, EMPTY_LOG_COLOR, 4f);
        } else {
            for (ChatEntry entry : entries) {
                if (entry.system) {
                    el.addPara("• " + entry.text, SYSTEM_MSG_COLOR, 2f);
                } else {
                    Color senderCol = senderColor(entry.sender, MultiplayerConfig.get().isColorCodePlayers());
                    // Highlight addPara runs String.format, so literal % in names or chat text must be escaped.
                    el.addPara(escapeParaFormat(entry.sender + ": " + entry.text), 2f, PLAYER_TEXT_COLOR, senderCol, entry.sender + ":");
                }
            }
        }
        return el;
    }

    private void refreshHistoryIfNeeded() {
        if (bar == null) return;
        int curSerial;
        synchronized (MultiplayerChatUI.class) {
            curSerial = historySerial;
        }
        if (curSerial == renderedSerial) return;
        try {
            removeHistoryLog(bar, logElement);
            logElement = buildHistoryElement(bar);
            bar.addUIElement(logElement).inTL(8f, LOG_TOP);
            scrollLogElementToBottom(logElement);
            pendingScrollToBottom = true;
        } catch (RuntimeException ignored) {}
    }

    /**
     * Removes the chat history log from the chat bar. A scrollable TooltipMakerAPI is wrapped by vanilla in an
     * external scroll panel (CustomPanelAPI.addUIElement adds the scroll panel, not the element itself), so
     * removing the element alone leaves the old scroll panel on screen and the next filtered list is drawn on
     * top of it. Remove the scroll panel when there is one, otherwise the element itself.
     */
    private static void removeHistoryLog(CustomPanelAPI bar, TooltipMakerAPI el) {
        if (bar == null || el == null) return;
        com.fs.starfarer.api.ui.UIComponentAPI target = el;
        try {
            com.fs.starfarer.api.ui.ScrollPanelAPI scroller = el.getExternalScroller();
            if (scroller != null) target = scroller;
        } catch (RuntimeException ignored) {}
        try { bar.removeComponent(target); } catch (RuntimeException ignored) {}
        if (target != el) {
            // Harmless if the element is not a direct child; keeps non-scrollable fallbacks clean.
            try { bar.removeComponent(el); } catch (RuntimeException ignored) {}
        }
    }

    /** Pure: computes the bottom scroll Y offset so the newest chat message is always visible. */
    public static float computeBottomScrollOffset(float contentHeight, float viewportHeight) {
        if (Float.isNaN(contentHeight) || Float.isNaN(viewportHeight)) return 0f;
        return Math.max(0f, contentHeight - viewportHeight);
    }

    private static void scrollLogElementToBottom(TooltipMakerAPI el) {
        if (el == null) return;
        try {
            if (el.getExternalScroller() != null) {
                float off = computeBottomScrollOffset(el.getHeightSoFar(), LOG_H);
                el.getExternalScroller().setYOffset(off);
            }
        } catch (RuntimeException ignored) {}
    }

    /**
     * Host-only chat commands: /kick <name> and /kickblock <name>. Returns true when the text was a
     * kick command (handled locally, never sent as chat).
     */
    static boolean handleHostKickCommand(String text) {
        if (text == null) return false;
        String t = text.trim();
        String lower = t.toLowerCase(java.util.Locale.ROOT);
        boolean block;
        String rest;
        if (lower.equals("/kick") || lower.startsWith("/kick ")) {
            block = false;
            rest = t.substring(5).trim();
        } else if (lower.equals("/kickblock") || lower.startsWith("/kickblock ")) {
            block = true;
            rest = t.substring(10).trim();
        } else {
            return false;
        }
        MultiplayerSession session = MultiplayerSession.get();
        if (!session.isHostSide()) {
            session.addSystemChatLine("Only the Host can use /kick.");
            return true;
        }
        if (rest.isEmpty()) {
            session.addSystemChatLine("Usage: /kick <player name> or /kickblock <player name>");
            return true;
        }
        String targetId = null;
        String targetName = null;
        int matches = 0;
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp == null || rp.name == null) continue;
            if (rp.name.trim().equalsIgnoreCase(rest)) {
                matches++;
                targetId = rp.id;
                targetName = rp.name;
            }
        }
        if (matches == 0) {
            session.addSystemChatLine("No connected player named \"" + rest + "\".");
            return true;
        }
        if (matches > 1) {
            session.addSystemChatLine("More than one connected player is named \"" + rest + "\"; use the Players panel to kick.");
            return true;
        }
        boolean ok = session.kickPeer(targetId, block);
        if (!ok) session.addSystemChatLine("Could not remove " + targetName + ".");
        return true;
    }

    private void closeBar() {
        try {
            if (bar != null && attachedTo != null) attachedTo.removeComponent(bar);
        } catch (RuntimeException ignored) {}
        bar = null;
        logElement = null;
        attachedTo = null;
        field = null;
        sendBtn = null;
        cancelBtn = null;
        ignoreTriggerUntilReleased = false;
    }

    private void sendAndClose() {
        long now = System.currentTimeMillis();
        if (now - lastSendMs < DUPLICATE_SEND_GUARD_MS) {
            close();
            return;
        }
        lastSendMs = now;
        String text = field == null ? "" : field.getText();
        close();
        if (text != null && !text.trim().isEmpty()) {
            if (!handleHostKickCommand(text.trim())) {
                MultiplayerSession.get().sendChat(text);
            }
        }
    }

    private final class BarPlugin extends BaseCustomUIPanelPlugin {
        @Override
        public void buttonPressed(Object buttonId) {
            if ("send".equals(buttonId)) sendAndClose();
            else if ("cancel".equals(buttonId)) close();
            else if ("chat_filter_all".equals(buttonId) || "chat_filter_chat".equals(buttonId)
                    || "chat_filter_activity".equals(buttonId)) {
                setFilter("chat_filter_chat".equals(buttonId) ? ChatFilter.CHAT
                        : "chat_filter_activity".equals(buttonId) ? ChatFilter.ACTIVITY : ChatFilter.ALL);
                if (bar != null) addFilterTabs(bar);
                if (field != null) {
                    try { field.grabFocus(); } catch (RuntimeException ignored) {}
                }
            }
        }

        @Override
        public void processInput(List<InputEventAPI> events) {
            if (events == null) return;
            for (InputEventAPI e : events) {
                if (e == null || e.isConsumed() || !e.isKeyboardEvent()) continue;
                boolean wasConsumed = false;
                int k = e.getEventValue();
                boolean enter = k == Keyboard.KEY_RETURN || k == Keyboard.KEY_NUMPADENTER;
                boolean esc = k == Keyboard.KEY_ESCAPE;
                boolean isTrigger = (triggerKeyCode == Keyboard.KEY_RETURN) ? enter : (k == triggerKeyCode);
                // 0.10.1: Starsector's text field consumes the first Enter key-down, so handle Enter/Esc
                // BEFORE skipping consumed events. Holding a key (key repeat) never sends or closes twice.
                if ((enter || esc) && e.isRepeat()) {
                    e.consume();
                    continue;
                }
                if ((enter || esc) && e.isKeyDownEvent()) {
                    if (ignoreTriggerUntilReleased && isTrigger) {
                        String curText = field == null ? "" : field.getText();
                        if (System.currentTimeMillis() - openedAtMs < 150L && (curText == null || curText.isEmpty())) {
                            e.consume();
                            continue;
                        }
                        ignoreTriggerUntilReleased = false;
                    }
                    e.consume();
                    if (esc) close();
                    else sendAndClose();
                    return;
                }
                if (wasConsumed) continue;
                if (ignoreTriggerUntilReleased && isTrigger) {
                    if (e.isKeyUpEvent()) {
                        ignoreTriggerUntilReleased = false;
                        e.consume();
                        continue;
                    }
                    String curText = field == null ? "" : field.getText();
                    if (System.currentTimeMillis() - openedAtMs < 150L && (curText == null || curText.isEmpty())) {
                        e.consume();
                        continue;
                    }
                    ignoreTriggerUntilReleased = false;
                }
                if (e.isKeyDownEvent() && !isTrigger) ignoreTriggerUntilReleased = false;
                // 0.9.0: Full foreground keyboard authority — consume any unconsumed key event
                // so typed letters/numbers/Space never leak to Starsector campaign or UI hotkeys.
                e.consume();
            }
        }

        @Override
        public void advance(float amount) {
            refreshHistoryIfNeeded();
            if (bar != null && attachedTo != null) attachedTo.bringComponentToTop(bar);
            pollEnterAndEscape();
        }

        /**
         * Single-Enter fix: Starsector's text field swallows the first Enter press and drops focus before the
         * chat bar sees the key. Poll the physical key state each frame instead: an Enter press while the chat
         * is open sends non-empty text and closes the bar; Escape closes without sending.
         */
        private void pollEnterAndEscape() {
            if (bar == null || field == null) return;
            boolean kbReady = false;
            try { kbReady = Keyboard.isCreated(); } catch (Throwable ignored) {}
            if (!kbReady) return;
            boolean enterDown = Keyboard.isKeyDown(Keyboard.KEY_RETURN) || Keyboard.isKeyDown(Keyboard.KEY_NUMPADENTER);
            boolean escDown = Keyboard.isKeyDown(Keyboard.KEY_ESCAPE);
            boolean focused = false;
            try { focused = field.hasFocus(); } catch (RuntimeException ignored) {}
            boolean enterPressed = enterDown && !enterWasDown;
            boolean escPressed = escDown && !escWasDown;
            // The field losing focus while Enter is held down is the same single Enter press.
            boolean enterUnfocused = fieldHadFocus && !focused && enterDown;
            enterWasDown = enterDown;
            escWasDown = escDown;
            fieldHadFocus = focused;
            if (ignoreTriggerUntilReleased) {
                if (!enterDown) ignoreTriggerUntilReleased = false;
                return;
            }
            if (escPressed) {
                close();
                return;
            }
            if (enterPressed || enterUnfocused) {
                String text = field.getText();
                if (text != null && !text.trim().isEmpty()) {
                    sendAndClose();
                } else if (!focused) {
                    // Empty Enter that dropped focus: keep typing possible.
                    try { field.grabFocus(); } catch (RuntimeException ignored) {}
                }
            }
        }

        private PositionAPI pos;

        @Override
        public void positionChanged(PositionAPI position) {
            this.pos = position;
        }

        @Override
        public void renderBelow(float alphaMult) {
            PositionAPI p = pos != null ? pos : (bar == null ? null : bar.getPosition());
            MpUiPrimitives.drawVanillaWindowFrame(p, alphaMult);
            if (p == null) return;
            float x = p.getX(), y = p.getY(), w = p.getWidth(), h = p.getHeight();
            float a = alphaMult <= 0f ? 1f : Math.min(1f, alphaMult);
            float logBottom = y + INPUT_ROW_H + 10f;
            float logTop = y + h - HEADER_H - 4f;
            GL11.glPushAttrib(GL11.GL_ENABLE_BIT | GL11.GL_COLOR_BUFFER_BIT | GL11.GL_LINE_BIT | GL11.GL_CURRENT_BIT);
            try {
                // Header divider & log box subtle backdrop
                GL11.glDisable(GL11.GL_TEXTURE_2D);
                GL11.glEnable(GL11.GL_BLEND);
                GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GL11.glColor4f(0.02f, 0.05f, 0.09f, 0.72f * a);
                GL11.glBegin(GL11.GL_QUADS);
                GL11.glVertex2f(x + 8f, logBottom); GL11.glVertex2f(x + w - 8f, logBottom);
                GL11.glVertex2f(x + w - 8f, logTop); GL11.glVertex2f(x + 8f, logTop);
                GL11.glEnd();
            } finally {
                GL11.glPopAttrib();
            }
            MpUiPrimitives.drawDividerLine(x + 8f, logTop + 1f, x + w - 8f, logTop + 1f, a);
            MpUiPrimitives.drawSprite(MpUiPrimitives.ICON_CHAT, x + 19f, y + h - HEADER_H + 12f, 16f, a);
        }
    }
}
