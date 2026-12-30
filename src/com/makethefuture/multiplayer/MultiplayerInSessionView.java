package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;

import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.CutStyle;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.TextFieldAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * View 5 (In-Session Multiplayer window) + Connection Settings sub-view.
 * Includes Players list, Host-only Blocked Players (with portrait, name, friendly timestamp,
 * optional short reason, vanilla cyan Unblock), Ping Location & Distress Beacon buttons,
 * Save Debug Bundle, Leave Game / Stop Hosting, and destructive red Return to Main Menu.
 */
final class MultiplayerInSessionView {
    private static final org.apache.log4j.Logger LOG = org.apache.log4j.Logger.getLogger(MultiplayerInSessionView.class);
    static final String BTN_COPY_CODE = "session_copy_code";
    static final String BTN_PING_LOCATION = "ping_waypoint";
    static final String BTN_DISTRESS_BEACON = "ping_distress";
    static final String BTN_SHOW_TEAMMATE_CONTRACTS = "show_teammate_contracts";
    static final String BTN_DEBUG_BUNDLE = "debug_bundle";
    static final String BTN_LEAVE_ASK = "session_leave_ask";
    static final String BTN_LEAVE_CONFIRM = "session_leave_confirm";
    static final String BTN_LEAVE_CANCEL = "session_leave_cancel";
    static final String BTN_RETURN_TITLE = "session_return_title";
    static final String BTN_RETURN_TITLE_ASK = "session_return_title_ask";
    static final String BTN_RETURN_TITLE_CONFIRM = "session_return_title_confirm";
    static final String BTN_RETURN_TITLE_CANCEL = "session_return_title_cancel";
    static final String KICK_ASK_PREFIX = "session_kick_ask:";
    static final String BTN_KICK_BLOCK_TOGGLE = "session_kick_block_toggle";
    static final String BTN_KICK_CONFIRM = "session_kick_confirm";
    static final String BTN_KICK_CANCEL = "session_kick_cancel";
    static final String UNBLOCK_PREFIX = "session_unblock:";

    // Connection Settings sub-view buttons
    static final String BTN_ROLE = "role";
    static final String BTN_CHAT_HOTKEY = "chat_hotkey";
    static final String BTN_SAVE_CONN = "save";

    static final class SessionFields {
        TextFieldAPI kickReasonField;
    }

    static final class ConnFields {
        TextFieldAPI hostField;
        TextFieldAPI portField;
        TextFieldAPI passwordField;
        TextFieldAPI helperPortField;
    }

    private MultiplayerInSessionView() {}

    /** One In-Session Players entry: either the local player or a remote peer. */
    static final class PlayerEntry {
        final boolean local;
        final MultiplayerSession.RemotePeer peer;
        final PlayerListOrder.Role role;
        final PlayerListOrder.Key key;

        final PlayerListOrder.Branch branch;

        PlayerEntry(boolean local, MultiplayerSession.RemotePeer peer, PlayerListOrder.Role role,
                    String name, String peerId) {
            this(local, peer, new PlayerListOrder.Key(role, name, peerId), PlayerListOrder.Branch.NONE);
        }

        PlayerEntry(boolean local, MultiplayerSession.RemotePeer peer, PlayerListOrder.Key key,
                    PlayerListOrder.Branch branch) {
            this.local = local;
            this.peer = peer;
            this.role = key.role;
            this.key = key;
            this.branch = branch == null ? PlayerListOrder.Branch.NONE : branch;
        }
    }

    /** Unified local + remote roster, using the same ordering as the Players HUD. */
    static List<PlayerEntry> playerEntries(MultiplayerSession session) {
        List<PlayerEntry> entries = new ArrayList<PlayerEntry>();
        if (session == null) return entries;
        PlayerListOrder.Role localRole = PlayerListOrder.localRole(session);
        entries.add(new PlayerEntry(true, null, new PlayerListOrder.Key(localRole,
                session.myDisplayName(), session.getMyPeerId(), PlayerListOrder.localParent(session)),
                PlayerListOrder.Branch.NONE));
        List<MultiplayerSession.RemotePeer> peers = session.getRemotePeers();
        if (peers != null) {
            for (MultiplayerSession.RemotePeer rp : peers) {
                if (rp != null) {
                    PlayerListOrder.Role role = PlayerListOrder.remoteRole(rp);
                    entries.add(new PlayerEntry(false, rp, new PlayerListOrder.Key(role, rp.name, rp.id,
                            PlayerListOrder.remoteParent(rp)), PlayerListOrder.Branch.NONE));
                }
            }
        }
        List<PlayerEntry> out = new ArrayList<PlayerEntry>();
        for (PlayerListOrder.Placed<PlayerEntry> pl : PlayerListOrder.arrange(entries,
                new PlayerListOrder.KeyExtractor<PlayerEntry>() {
                    @Override public PlayerListOrder.Key key(PlayerEntry entry) { return entry.key; }
                })) {
            PlayerEntry e = pl.item;
            out.add(new PlayerEntry(e.local, e.peer, e.key, pl.branch));
        }
        return out;
    }

    static String distressButtonLabel(boolean distressActive) {
        return distressActive ? "Cancel Distress Beacon" : "Distress Beacon";
    }

    static SessionFields buildSession(CustomPanelAPI body, float w, float h,
                                      MultiplayerSession session,
                                      String roomCode,
                                      String copyNote,
                                      boolean copyNoteError,
                                      String kickTargetPeerId,
                                      String kickTargetName,
                                      boolean kickBlockRejoin,
                                      String kickReason,
                                      boolean confirmLeave,
                                      boolean confirmReturnTitle,
                                      boolean debugBusy,
                                      String debugNote,
                                      boolean debugNoteError) {
        boolean distressActive = false;
        try { distressActive = MapPingController.get().isLocalDistressActive(System.currentTimeMillis()); }
        catch (RuntimeException e) {
            LOG.warn("Multiplayer: could not read local Distress Beacon state; showing the default button", e);
        }
        return buildSession(body, w, h, session, roomCode, copyNote, copyNoteError,
                kickTargetPeerId, kickTargetName, kickBlockRejoin, kickReason,
                confirmLeave, confirmReturnTitle, debugBusy, debugNote, debugNoteError, distressActive);
    }

    static SessionFields buildSession(CustomPanelAPI body, float w, float h,
                                      MultiplayerSession session,
                                      String roomCode,
                                      String copyNote,
                                      boolean copyNoteError,
                                      String kickTargetPeerId,
                                      String kickTargetName,
                                      boolean kickBlockRejoin,
                                      String kickReason,
                                      boolean confirmLeave,
                                      boolean confirmReturnTitle,
                                      boolean debugBusy,
                                      String debugNote,
                                      boolean debugNoteError,
                                      boolean distressActive) {
        SessionFields out = new SessionFields();
        boolean isHost = session != null && session.isHostSide();
        float gap = 14f;
        float leftW = Math.round((w - gap) * 0.62f);
        float rightW = w - leftW - gap;

        // Left pane: Room code + Players list + Host-only Blocked Players
        CustomPanelAPI leftPane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, leftW, h, false);
        float lw = leftW - 24f;
        TooltipMakerAPI lt = leftPane.createUIElement(lw + 8f, h - 20f, true);

        // Room code bar
        String displayCode = MultiplayerMenuUI.displayRoomCode(roomCode);
        lt.setParaFont(Fonts.ORBITRON_16);
        lt.addPara(isHost ? "Hosting Session" : "Connected Session", MpUiPrimitives.safeBrightPlayerColor(), 0f);
        lt.setParaFont(Fonts.DEFAULT_SMALL);

        if (!displayCode.isEmpty()) {
            CustomPanelAPI codeRow = MultiplayerMenuShared.createForwardingCustom(lw, 28f);
            TooltipMakerAPI ct = codeRow.createUIElement(Math.max(120f, lw - 108f), 26f, false);
            ct.addPara("Room code: " + displayCode, MpUiPrimitives.safeBrightPlayerColor(), 4f);
            codeRow.addUIElement(ct).inTL(0f, 0f);
            TooltipMakerAPI cb = codeRow.createUIElement(100f, 26f, false);
            MultiplayerMenuShared.vanillaBtn(cb, "Copy", BTN_COPY_CODE, 96f, 24f, 0f, CutStyle.ALL, false, false);
            codeRow.addUIElement(cb).inTR(0f, 1f);
            lt.addCustom(codeRow, 6f);
            if (copyNote != null && !copyNote.isEmpty()) {
                lt.addPara(copyNote, copyNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 4f);
            }
        }

        // Players section
        lt.addPara("Players", MultiplayerMenuShared.COL_HEAD_TEXT, 10f);
        if (session != null) {
            for (PlayerEntry entry : playerEntries(session)) {
                if (entry.local) {
                    String myId = session.getMyPeerId();
                    String myPortrait = session.portraitForPeer(myId);
                    String myMode = entry.role == PlayerListOrder.Role.HOST ? "Host"
                            : entry.role == PlayerListOrder.Role.SPECTATOR ? "Spectator"
                            : entry.role == PlayerListOrder.Role.RIDE_ALONG ? "Ride-Along" : "Own Fleet";
                    if (myPortrait == null || myPortrait.isEmpty()) {
                        PlayerProfileConfig.Profile lp = PlayerProfileConfig.get();
                        myPortrait = lp != null ? lp.portraitPath : PlayerProfileConfig.DEFAULT_PORTRAIT;
                    }
                    CustomPanelAPI selfRow = MultiplayerMenuShared.createForwardingCustom(lw, 46f);
                    CustomPanelAPI selfBox = MultiplayerMenuShared.createInnerPane(selfRow, 0f, 0f, lw, 44f, false);
                    MultiplayerMenuShared.addPortraitOrEmblem(selfBox, myPortrait, 10f, 8f, 28f);
                    TooltipMakerAPI st = selfBox.createUIElement(Math.max(100f, lw - 58f), 32f, false);
                    st.addPara(session.myDisplayName() + " (You)   -   " + myMode, MpUiPrimitives.safeBrightPlayerColor(), 8f);
                    selfBox.addUIElement(st).inTL(46f, 6f);
                    lt.addCustom(selfRow, 6f);
                } else {
                    MultiplayerSession.RemotePeer rp = entry.peer;
                    boolean remoteIsHost = MultiplayerSession.HOST_PEER_ID.equals(rp.id);
                    boolean canKick = isHost && !remoteIsHost && rp.id != null && !rp.id.isEmpty();
                    String rpPort = session.portraitForPeer(rp.id);
                    if (rpPort == null || rpPort.isEmpty()) rpPort = PlayerProfileConfig.DEFAULT_PORTRAIT;
                    CustomPanelAPI row = MultiplayerMenuShared.createForwardingCustom(lw, 46f);
                    CustomPanelAPI box = MultiplayerMenuShared.createInnerPane(row, 0f, 0f, lw, 44f, false);
                    MultiplayerMenuShared.addPortraitOrEmblem(box, rpPort, 10f, 8f, 28f);

                    String mode = remoteIsHost ? "Host"
                            : entry.role == PlayerListOrder.Role.SPECTATOR ? "Spectator"
                            : entry.role == PlayerListOrder.Role.RIDE_ALONG ? "Ride-Along" : "Own Fleet";
                    String ping = rp.pingMs >= 0 ? (rp.pingMs + " ms") : "--";
                    float infoW = Math.max(100f, lw - (canKick ? 148f : 58f));
                    TooltipMakerAPI it = box.createUIElement(infoW, 32f, false);
                    it.addPara(rp.name + "   -   " + mode + "   -   " + ping, Misc.getTextColor(), 8f);
                    box.addUIElement(it).inTL(46f, 6f);

                    if (canKick) {
                        TooltipMakerAPI kb = box.createUIElement(82f, 28f, false);
                        MultiplayerMenuShared.destructiveBtn(kb, "Kick", KICK_ASK_PREFIX + rp.id, 74f, 24f, 0f);
                        box.addUIElement(kb).inTR(12f, 10f);
                    }
                    lt.addCustom(row, 6f);
                }
            }
        }

        // Inline Kick confirmation with "Block from rejoining" checkbox + optional short reason
        if (isHost && kickTargetPeerId != null && !kickTargetPeerId.isEmpty()) {
            CustomPanelAPI kBox = MultiplayerMenuShared.createForwardingCustom(lw, 172f);
            CustomPanelAPI inner = MultiplayerMenuShared.createInnerPane(kBox, 0f, 0f, lw, 168f, true);
            TooltipMakerAPI kt = inner.createUIElement(lw - 20f, 156f, false);
            kt.addPara("Remove " + (kickTargetName == null || kickTargetName.isEmpty() ? "this player" : kickTargetName) + " from the game?",
                    MpUiPrimitives.safeBrightPlayerColor(), 2f);
            MultiplayerMenuShared.checkboxBtn(kt, "Block from rejoining this session", BTN_KICK_BLOCK_TOGGLE,
                    lw - 24f, 24f, 6f, kickBlockRejoin);
            out.kickReasonField = MultiplayerMenuShared.addLabeledField(kt, "Optional short reason (up to 60 characters)",
                    kickReason, lw - 24f, 6f);

            CustomPanelAPI btnRow = MultiplayerMenuShared.createForwardingCustom(lw - 24f, 28f);
            TooltipMakerAPI b1 = btnRow.createUIElement(140f, 26f, false);
            MultiplayerMenuShared.destructiveBtn(b1, "Kick Player", BTN_KICK_CONFIRM, 136f, 24f, 0f);
            btnRow.addUIElement(b1).inTL(0f, 0f);
            TooltipMakerAPI b2 = btnRow.createUIElement(100f, 26f, false);
            MultiplayerMenuShared.vanillaBtn(b2, "Cancel", BTN_KICK_CANCEL, 96f, 24f, 0f, CutStyle.ALL, false, false);
            btnRow.addUIElement(b2).inTL(146f, 0f);
            kt.addCustom(btnRow, 8f);
            inner.addUIElement(kt).inTL(10f, 6f);
            lt.addCustom(kBox, 8f);
        }

        // Host-only Blocked Players section (hidden when empty; zero raw node IDs!)
        if (isHost && session != null) {
            List<MultiplayerSession.BlockedPlayer> blocked = session.blockedPlayersForHost();
            if (blocked != null && !blocked.isEmpty()) {
                lt.addPara("Blocked Players", MultiplayerMenuShared.COL_HEAD_TEXT, 14f);
                for (MultiplayerSession.BlockedPlayer b : blocked) {
                    boolean hasReason = b.reason() != null && !b.reason().isEmpty();
                    float rowH = hasReason ? 58f : 44f;
                    CustomPanelAPI row = MultiplayerMenuShared.createForwardingCustom(lw, rowH);
                    CustomPanelAPI box = MultiplayerMenuShared.createInnerPane(row, 0f, 0f, lw, rowH - 2f, false);
                    MultiplayerMenuShared.addPortraitOrEmblem(box, b.portrait(), 6f, 7f, 28f);

                    float infoW = Math.max(100f, lw - 134f);
                    TooltipMakerAPI bt = box.createUIElement(infoW, rowH - 6f, false);
                    bt.addPara(b.name() + "   -   " + MultiplayerMetadata.formatBlockedTime(b.blockedAt()),
                            Misc.getTextColor(), 4f);
                    if (hasReason) {
                        bt.addPara("Reason: " + b.reason(), MultiplayerMenuShared.SUB_TEXT, 3f);
                    }
                    box.addUIElement(bt).inTL(40f, 3f);

                    TooltipMakerAPI ub = box.createUIElement(86f, 26f, false);
                    MultiplayerMenuShared.vanillaBtn(ub, "Unblock", UNBLOCK_PREFIX + b.key(), 82f, 24f, 0f, CutStyle.ALL, false, false);
                    box.addUIElement(ub).inTR(6f, (rowH - 26f) * 0.5f);
                    lt.addCustom(row, 4f);
                }
            }
        }
        leftPane.addUIElement(lt).inTL(10f, 10f);

        // Right pane: Team Signals (Ping Location, Distress Beacon) + Debug Bundle + Session Actions
        CustomPanelAPI rightPane = MultiplayerMenuShared.createInnerPane(body, leftW + gap, 0f, rightW, h, false);
        float rw = rightW - 24f;
        TooltipMakerAPI rt = rightPane.createUIElement(rw, h - 20f, false);

        rt.setParaFont(Fonts.ORBITRON_16);
        rt.addPara("Team Signals", MpUiPrimitives.safeBrightPlayerColor(), 0f);
        rt.setParaFont(Fonts.DEFAULT_SMALL);
        rt.addPara("Mark your current position for all teammates on the map.", Misc.getGrayColor(), 4f);
        MultiplayerMenuShared.vanillaBtn(rt, "Ping Location", BTN_PING_LOCATION, rw - 4f, 28f, 8f, CutStyle.ALL, false, false);
        ButtonAPI distressBtn = MultiplayerMenuShared.vanillaBtn(rt, distressButtonLabel(distressActive),
                BTN_DISTRESS_BEACON, rw - 4f, 28f, 6f, CutStyle.ALL, distressActive, false);
        MultiplayerMenuShared.addHover(rt, distressBtn, distressActive
                ? "Turn off your active Distress Beacon."
                : "Broadcast a Distress Beacon to all teammates on the map.");
        boolean showTeammateContracts = MultiplayerConfig.get().isShowTeammateContracts();
        ButtonAPI teammateContractsCb = MultiplayerMenuShared.checkboxBtn(rt,
                "Show teammate contracts in Intel", BTN_SHOW_TEAMMATE_CONTRACTS,
                rw - 4f, 24f, 10f, showTeammateContracts);
        MultiplayerMenuShared.addHover(rt, teammateContractsCb,
                "Show other Own-Fleet players' personal bar and contact contracts as read-only cards in your Intel screen. Host storyline missions and shared world events are always shown.");

        rt.setParaFont(Fonts.ORBITRON_16);
        rt.addPara("Troubleshooting", MpUiPrimitives.safeBrightPlayerColor(), 18f);
        rt.setParaFont(Fonts.DEFAULT_SMALL);
        String dbgLabel = debugBusy ? "Saving..." : "Save Debug Bundle";
        MultiplayerMenuShared.vanillaBtn(rt, dbgLabel, BTN_DEBUG_BUNDLE, rw - 4f, 28f, 8f, CutStyle.ALL, false, false);
        if (debugNote != null && !debugNote.isEmpty()) {
            rt.addPara(debugNote, debugNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 6f);
        }

        rt.setParaFont(Fonts.ORBITRON_16);
        rt.addPara("Session", MpUiPrimitives.safeBrightPlayerColor(), 18f);
        rt.setParaFont(Fonts.DEFAULT_SMALL);
        if (confirmLeave) {
            rt.addPara(isHost ? "Stop hosting and disconnect all guests?" : "Leave this multiplayer game?",
                    MpUiPrimitives.safeBrightPlayerColor(), 6f);
            if (isHost) {
                MultiplayerMenuShared.destructiveBtn(rt, "Confirm Stop Hosting", BTN_LEAVE_CONFIRM, rw - 4f, 28f, 6f);
            } else {
                MultiplayerMenuShared.vanillaBtn(rt, "Confirm Leave Game", BTN_LEAVE_CONFIRM, rw - 4f, 28f, 6f, CutStyle.ALL, false, true);
            }
            MultiplayerMenuShared.vanillaBtn(rt, "Cancel", BTN_LEAVE_CANCEL, rw - 4f, 26f, 5f, CutStyle.ALL, false, false);
        } else if (isHost) {
            MultiplayerMenuShared.destructiveBtn(rt, "Stop Hosting", BTN_LEAVE_ASK, rw - 4f, 28f, 8f);
        } else {
            MultiplayerMenuShared.vanillaBtn(rt, "Leave Game", BTN_LEAVE_ASK, rw - 4f, 28f, 8f, CutStyle.ALL, false, false);
        }

        // Return to Main Menu with inline confirmation (prevents accidental misclick)
        if (confirmReturnTitle) {
            rt.addPara("Return to the main menu? Any unsaved progress will be lost.",
                    Misc.getNegativeHighlightColor(), 10f);
            MultiplayerMenuShared.destructiveBtn(rt, "Confirm Return to Main Menu", BTN_RETURN_TITLE_CONFIRM, rw - 4f, 28f, 6f);
            MultiplayerMenuShared.vanillaBtn(rt, "Cancel", BTN_RETURN_TITLE_CANCEL, rw - 4f, 26f, 5f, CutStyle.ALL, false, false);
        } else {
            MultiplayerMenuShared.destructiveBtn(rt, "Return to Main Menu", BTN_RETURN_TITLE_ASK, rw - 4f, 28f, 12f);
        }
        rightPane.addUIElement(rt).inTL(12f, 10f);
        return out;
    }

    /** Sub-view: Connection Settings (tucked in footer, never a top-level tab). */
    static ConnFields buildConnectionSettings(CustomPanelAPI body, float w, float h,
                                              String formRole,
                                              String lanHost,
                                              String lanPort,
                                              String lanPassword,
                                              String helperPortText,
                                              boolean debugBusy,
                                              String debugNote,
                                              boolean debugNoteError) {
        ConnFields out = new ConnFields();
        float gap = 14f;
        float leftW = Math.round((w - gap) * 0.56f);
        float rightW = w - leftW - gap;

        CustomPanelAPI leftPane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, leftW, h, false);
        float lw = leftW - 24f;
        TooltipMakerAPI lt = leftPane.createUIElement(lw, h - 20f, true);
        lt.setParaFont(Fonts.ORBITRON_16);
        lt.addPara("Direct Connection & Controls", MpUiPrimitives.safeBrightPlayerColor(), 0f);
        lt.setParaFont(Fonts.DEFAULT_SMALL);
        lt.addPara("Use these settings only for direct local-network play or custom ports.", Misc.getGrayColor(), 6f);

        String roleLabel = MultiplayerConfig.ROLE_COMMANDER.equals(formRole) ? "Role: Host (Direct)"
                : (MultiplayerConfig.ROLE_OFFICER.equals(formRole) ? "Role: Guest (Direct)" : "Role: Automatic");
        MultiplayerMenuShared.vanillaBtn(lt, roleLabel, BTN_ROLE, lw - 4f, 26f, 10f, CutStyle.ALL, false, false);

        MultiplayerConfig cfg = MultiplayerConfig.get();
        out.hostField = MultiplayerMenuShared.addLabeledField(lt, "Host address",
                lanHost != null ? lanHost : cfg.hostAddress, lw - 4f, 10f);
        out.portField = MultiplayerMenuShared.addLabeledField(lt, "Game port",
                lanPort != null ? lanPort : Integer.toString(cfg.port), lw - 4f, 8f);
        out.passwordField = MultiplayerMenuShared.addLabeledField(lt, "Direct room password (optional)",
                lanPassword != null ? lanPassword : cfg.roomPassword, lw - 4f, 8f);
        out.helperPortField = MultiplayerMenuShared.addLabeledField(lt, "Multiplayer Helper local port",
                helperPortText != null ? helperPortText : Integer.toString(cfg.helperPort), lw - 4f, 8f);

        String chatKey = cfg.chatHotkeyLabel();
        MultiplayerMenuShared.vanillaBtn(lt, "Chat key: " + chatKey, BTN_CHAT_HOTKEY, 200f, 26f, 12f, CutStyle.ALL, false, false);
        MultiplayerMenuShared.vanillaBtn(lt, "Save Settings", BTN_SAVE_CONN, 160f, 28f, 12f, CutStyle.ALL, false, true);
        leftPane.addUIElement(lt).inTL(12f, 10f);

        // Right pane: Troubleshooting & Save Debug Bundle (accessible from main menu too!)
        CustomPanelAPI rightPane = MultiplayerMenuShared.createInnerPane(body, leftW + gap, 0f, rightW, h, false);
        float rw = rightW - 24f;
        TooltipMakerAPI rt = rightPane.createUIElement(rw, h - 20f, false);
        rt.setParaFont(Fonts.ORBITRON_16);
        rt.addPara("Troubleshooting", MpUiPrimitives.safeBrightPlayerColor(), 0f);
        rt.setParaFont(Fonts.DEFAULT_SMALL);
        rt.addPara("Creates a single zip file with recent logs, your enabled mod list, and session details (all passwords and keys are automatically removed).",
                MultiplayerMenuShared.SUB_TEXT, 8f);
        String dbgLabel = debugBusy ? "Saving..." : "Save Debug Bundle";
        MultiplayerMenuShared.vanillaBtn(rt, dbgLabel, BTN_DEBUG_BUNDLE, Math.min(200f, rw - 4f), 28f, 12f, CutStyle.ALL, false, false);
        if (debugNote != null && !debugNote.isEmpty()) {
            rt.addPara(debugNote, debugNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 8f);
        }
        rightPane.addUIElement(rt).inTL(12f, 10f);
        return out;
    }
}
