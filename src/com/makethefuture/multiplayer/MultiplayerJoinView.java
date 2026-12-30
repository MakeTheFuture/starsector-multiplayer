package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.CutStyle;
import com.fs.starfarer.api.ui.Fonts;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.TextFieldAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * View 1 (Join Game) + Sub-views (Choose How to Play, Compare Mods, Live Download Progress,
 * Plain-English Disconnect / Error Notice) inside the 1120 x 660 Multiplayer window.
 */
public final class MultiplayerJoinView {
    static final String BTN_REJOIN_LAST = "join_rejoin_last";
    static final String BTN_FORGET_LAST = "join_forget_last";
    static final String BTN_REFRESH_LIST = "refresh_list";
    static final String BTN_FIND_CODE = "join_find_code";
    static final String BTN_COMPARE_MODS = "join_compare_mods";
    static final String BTN_BACK_TO_JOIN = "join_back_to_list";
    static final String BTN_CHOOSE_RIDE = "join_mode_ride";
    static final String BTN_CHOOSE_OWN = "join_mode_own";
    static final String BTN_CHOOSE_SPECTATE = "join_mode_spectate";
    static final String BTN_FLEET_CLONE = "fleet_clone";
    static final String BTN_FLEET_FRESH = "fleet_fresh";
    static final String BTN_FLEET_IMPORT = "fleet_import";
    static final String BTN_CANCEL_JOIN = "cancel_join";
    static final String LOBBY_PREFIX = "lobby:";
    static final String PRESET_PREFIX = "starter_preset:";
    static final String IMPORT_SAVE_PREFIX = "import_save:";

    static final class JoinFields {
        TextFieldAPI searchField;
        TextFieldAPI codeField;
        TextFieldAPI passwordField;
    }

    private MultiplayerJoinView() {}

    /** Pure: clamps the Join Game details Password field cleanly inside rightPane padding + scrollbar gutter. */
    public static float detailPasswordFieldWidth(float detailsInnerWidth) {
        return Math.max(120f, detailsInnerWidth - 16f);
    }

    static JoinFields buildMain(CustomPanelAPI body, float w, float h,
                                MultiplayerHelperClient.Snapshot snap,
                                boolean helperOnline,
                                String searchQuery,
                                String joinCode,
                                String joinPassword,
                                String joinNote,
                                boolean joinNoteError,
                                MultiplayerMenuStorage.Prefs prefs) {
        JoinFields out = new JoinFields();
        float gap = 14f;
        float leftW = Math.round((w - gap) * 0.60f);
        float rightW = w - leftW - gap;

        CustomPanelAPI leftPane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, leftW, h, false);
        CustomPanelAPI rightPane = MultiplayerMenuShared.createInnerPane(body, leftW + gap, 0f, rightW, h, false);

        float ly = 10f;
        float lw = leftW - 20f;

        // Optional Rejoin Last Room banner
        if (prefs != null && prefs.lastRoomCode != null && !prefs.lastRoomCode.isEmpty()) {
            CustomPanelAPI banner = MultiplayerMenuShared.createInnerPane(leftPane, 10f, ly, lw, 34f, false);
            TooltipMakerAPI bt = banner.createUIElement(Math.max(100f, lw - 166f), 26f, false);
            bt.addPara("Last played: " + prefs.lastRoomName, MpUiPrimitives.safeBrightPlayerColor(), 4f);
            banner.addUIElement(bt).inTL(10f, 4f);

            TooltipMakerAPI br = banner.createUIElement(154f, 26f, false);
            MultiplayerMenuShared.vanillaBtn(br, "Rejoin", BTN_REJOIN_LAST, 74f, 22f, 0f, CutStyle.ALL, false, true);
            banner.addUIElement(br).inTR(82f, 6f);

            TooltipMakerAPI bf = banner.createUIElement(74f, 26f, false);
            MultiplayerMenuShared.vanillaBtn(bf, "Forget", BTN_FORGET_LAST, 70f, 22f, 0f, CutStyle.ALL, false, false);
            banner.addUIElement(bf).inTR(6f, 6f);
            ly += 42f;
        }

        // Labeled Search bar + Refresh button (aligned cleanly with Room code below)
        float lblW = 108f;
        float refreshW = 92f;
        float searchW = Math.max(120f, lw - lblW - refreshW - 18f);
        TooltipMakerAPI searchLbl = leftPane.createUIElement(lblW, 24f, false);
        searchLbl.addPara("Search games", MultiplayerMenuShared.SUB_TEXT, 4f);
        leftPane.addUIElement(searchLbl).inTL(10f, ly);

        TooltipMakerAPI searchWrap = leftPane.createUIElement(searchW + 8f, 26f, false);
        out.searchField = MultiplayerMenuShared.addTextField(searchWrap, searchQuery, searchW - 4f, 0f);
        leftPane.addUIElement(searchWrap).inTL(10f + lblW + 4f, ly);

        TooltipMakerAPI refWrap = leftPane.createUIElement(refreshW + 10f, 26f, false);
        MultiplayerMenuShared.vanillaBtn(refWrap, "Refresh", BTN_REFRESH_LIST, refreshW - 4f, 24f, 0f, CutStyle.ALL, false, false);
        leftPane.addUIElement(refWrap).inTL(10f + lblW + 4f + searchW + 8f, ly);
        ly += 32f;

        // Room code quick-find (left-aligned with Search games input)
        TooltipMakerAPI codeLbl = leftPane.createUIElement(lblW, 24f, false);
        codeLbl.addPara("Room code", MultiplayerMenuShared.SUB_TEXT, 4f);
        leftPane.addUIElement(codeLbl).inTL(10f, ly);

        float findW = 72f;
        float codeW = Math.max(100f, Math.min(200f, lw - lblW - findW - 22f));
        TooltipMakerAPI codeWrap = leftPane.createUIElement(codeW + 8f, 26f, false);
        out.codeField = MultiplayerMenuShared.addTextField(codeWrap, joinCode, codeW - 4f, 0f);
        leftPane.addUIElement(codeWrap).inTL(10f + lblW + 4f, ly);

        TooltipMakerAPI findWrap = leftPane.createUIElement(findW + 10f, 26f, false);
        MultiplayerMenuShared.vanillaBtn(findWrap, "Find", BTN_FIND_CODE, findW - 4f, 24f, 0f, CutStyle.ALL, false, false);
        leftPane.addUIElement(findWrap).inTL(10f + lblW + 4f + codeW + 8f, ly);
        ly += 34f;

        // Room-list column header bar aligned directly above rows
        float colBarH = 24f;
        float colRoomW = Math.round(lw * 0.31f);
        float colHostW = Math.round(lw * 0.21f);
        float colPlW = Math.round(lw * 0.12f);
        float colModW = Math.round(lw * 0.10f);
        float colPingW = Math.round(lw * 0.13f);
        float colStatW = Math.max(48f, lw - colRoomW - colHostW - colPlW - colModW - colPingW - 12f);

        CustomPanelAPI colHeader = Global.getSettings().createCustom(lw, colBarH, new BaseCustomUIPanelPlugin() {
            private PositionAPI pos;
            @Override public void positionChanged(PositionAPI position) { this.pos = position; }
            @Override public void renderBelow(float alphaMult) {
                if (pos == null) return;
                MultiplayerMenuShared.drawCrispBox(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(),
                        MultiplayerMenuShared.HEAD_BG, MpUiPrimitives.safeDarkPlayerColor(), alphaMult);
            }
        });
        float cx = 10f;
        TooltipMakerAPI hRoom = colHeader.createUIElement(colRoomW, 20f, false);
        hRoom.addPara("Room", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        colHeader.addUIElement(hRoom).inTL(cx, 3f);
        cx += colRoomW;

        TooltipMakerAPI hHost = colHeader.createUIElement(colHostW, 20f, false);
        hHost.addPara("Host", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        colHeader.addUIElement(hHost).inTL(cx, 3f);
        cx += colHostW;

        TooltipMakerAPI hPl = colHeader.createUIElement(colPlW, 20f, false);
        hPl.addPara("Players", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        colHeader.addUIElement(hPl).inTL(cx, 3f);
        cx += colPlW;

        TooltipMakerAPI hMod = colHeader.createUIElement(colModW, 20f, false);
        hMod.addPara("Mods", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        colHeader.addUIElement(hMod).inTL(cx, 3f);
        cx += colModW;

        TooltipMakerAPI hPing = colHeader.createUIElement(colPingW, 20f, false);
        hPing.addPara("Ping", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        colHeader.addUIElement(hPing).inTL(cx, 3f);
        cx += colPingW;

        TooltipMakerAPI hStat = colHeader.createUIElement(colStatW, 20f, false);
        hStat.addPara("Status", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        colHeader.addUIElement(hStat).inTL(cx, 3f);

        leftPane.addComponent(colHeader).inTL(10f, ly);
        ly += colBarH + 6f;

        // Lobby list (aligned columns + framed empty states so there is never a vast blank void)
        float listH = Math.max(80f, h - ly - 10f);
        TooltipMakerAPI listScroll = leftPane.createUIElement(lw + 4f, listH, true);

        List<MultiplayerHelperClient.Lobby> all = snap == null ? new ArrayList<MultiplayerHelperClient.Lobby>() : snap.lobbies;
        String q = MultiplayerMenuShared.clean(searchQuery).trim().toLowerCase(Locale.ROOT);
        MultiplayerHelperClient.Lobby selected = null;
        String curCode = MultiplayerMenuShared.clean(joinCode).trim();
        float emptyCardW = lw - 10f;

        if (!helperOnline) {
            boolean checking = (snap == null || !snap.checked);
            CustomPanelAPI emptyWrap = MultiplayerMenuShared.createForwardingCustom(emptyCardW, 118f);
            CustomPanelAPI emptyBox = MultiplayerMenuShared.createInnerPane(emptyWrap, 0f, 0f, emptyCardW, 114f, false);
            TooltipMakerAPI et = emptyBox.createUIElement(emptyCardW - 28f, 100f, false);
            et.setParaFont(Fonts.ORBITRON_16);
            et.addPara(checking ? "Checking for Open Games..." : "Multiplayer Helper Not Running",
                    checking ? MultiplayerMenuShared.COL_HEAD_TEXT : Misc.getNegativeHighlightColor(), 4f);
            et.setParaFont(Fonts.DEFAULT_SMALL);
            et.addPara(checking ? "Connecting to the local Multiplayer Helper to fetch open lobbies." : MultiplayerMenuUI.OFFLINE_NOTE,
                    checking ? MultiplayerMenuShared.SUB_TEXT : new Color(235, 175, 145), 8f);
            et.addPara("Once the helper is running, click Refresh above to list open games.", Misc.getGrayColor(), 6f);
            emptyBox.addUIElement(et).inTL(14f, 10f);
            listScroll.addCustom(emptyWrap, 4f);
        } else if (all.isEmpty()) {
            CustomPanelAPI emptyWrap = MultiplayerMenuShared.createForwardingCustom(emptyCardW, 112f);
            CustomPanelAPI emptyBox = MultiplayerMenuShared.createInnerPane(emptyWrap, 0f, 0f, emptyCardW, 108f, false);
            TooltipMakerAPI et = emptyBox.createUIElement(emptyCardW - 28f, 94f, false);
            et.setParaFont(Fonts.ORBITRON_16);
            et.addPara("No Public Games Open", MultiplayerMenuShared.COL_HEAD_TEXT, 4f);
            et.setParaFont(Fonts.DEFAULT_SMALL);
            et.addPara("No public games are open right now. Enter a friend's room code above to join their game, or switch to Host Game to start your own room.",
                    MultiplayerMenuShared.SUB_TEXT, 8f);
            emptyBox.addUIElement(et).inTL(14f, 10f);
            listScroll.addCustom(emptyWrap, 4f);
        } else {
            int shown = 0;
            float rowW = lw - 10f;
            for (int i = 0; i < all.size(); i++) {
                MultiplayerHelperClient.Lobby lb = all.get(i);
                String name = MultiplayerMenuUI.lobbyDisplayName(lb);
                String host = MultiplayerMenuShared.clean(lb.hostName).trim();
                if (!q.isEmpty() && !name.toLowerCase(Locale.ROOT).contains(q)
                        && !host.toLowerCase(Locale.ROOT).contains(q)
                        && !lb.roomCode.toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
                boolean isSel = !curCode.isEmpty() && curCode.equalsIgnoreCase(lb.roomCode);
                if (isSel) selected = lb;
                MultiplayerMenuShared.ModMatchState modState = MultiplayerMenuShared.modMatchState(lb);
                boolean modsOk = modState != MultiplayerMenuShared.ModMatchState.MISMATCH;

                float rowH = 48f;
                CustomPanelAPI row = MultiplayerMenuShared.createForwardingCustom(rowW, rowH);
                CustomPanelAPI rowBox = MultiplayerMenuShared.createInnerPane(row, 0f, 0f, rowW, rowH, isSel);
                MultiplayerMenuShared.addRowHitArea(rowBox, LOBBY_PREFIX + i, rowW, rowH, isSel);

                // Room column: portrait + room name
                MultiplayerMenuShared.addPortraitOrEmblem(rowBox, lb.hostPortrait, 8f, 8f, 32f);
                TooltipMakerAPI cRoom = rowBox.createUIElement(Math.max(80f, colRoomW - 44f), 40f, false);
                cRoom.addPara(name, isSel ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 2f);
                rowBox.addUIElement(cRoom).inTL(46f, 12f);

                // Host column
                TooltipMakerAPI cHost = rowBox.createUIElement(colHostW, 32f, false);
                cHost.addPara(host.isEmpty() ? "Host" : host, MultiplayerMenuShared.SUB_TEXT, 6f);
                rowBox.addUIElement(cHost).inTL(10f + colRoomW, 8f);

                // Players column
                TooltipMakerAPI cPl = rowBox.createUIElement(colPlW, 32f, false);
                String plText = lb.maxPlayers > 0 ? (lb.playerCount + "/" + lb.maxPlayers) : Integer.toString(lb.playerCount);
                cPl.addPara(plText, Misc.getTextColor(), 6f);
                rowBox.addUIElement(cPl).inTL(10f + colRoomW + colHostW, 8f);

                // Mods column (crisp vanilla green tick / red X)
                float modX = 10f + colRoomW + colHostW + colPlW;
                String modIcon = modState == MultiplayerMenuShared.ModMatchState.MISMATCH
                        ? MpUiPrimitives.ICON_MOD_MISMATCH
                        : (modState == MultiplayerMenuShared.ModMatchState.MATCH ? MpUiPrimitives.ICON_MOD_OK : MpUiPrimitives.ICON_INFO);
                CustomPanelAPI iconPanel = MultiplayerMenuShared.addIconPanel(rowBox, modIcon, modX + 8f, 16f, 16f);
                TooltipMakerAPI modTip = rowBox.createUIElement(1f, 1f, false);
                MultiplayerMenuShared.addHover(modTip, iconPanel, MultiplayerMenuShared.modCompatibilityTooltip(lb, modState));
                rowBox.addUIElement(modTip).inTL(modX, 0f);

                // Ping column (measured by the Multiplayer Helper; "--" until known)
                TooltipMakerAPI cPing = rowBox.createUIElement(colPingW, 32f, false);
                cPing.addPara(MultiplayerMenuUI.lobbyPingText(lb), MultiplayerMenuShared.SUB_TEXT, 6f);
                rowBox.addUIElement(cPing).inTL(modX + colModW, 8f);

                // Status column (vanilla padlock icon for password-protected games / Open / Mods)
                float statX = modX + colModW + colPingW;
                if (lb.hasPassword) {
                    CustomPanelAPI lockPanel = MultiplayerMenuShared.addIconPanel(rowBox,
                            MpUiPrimitives.ICON_PASSWORD_LOCK, statX + 4f, 14f, 20f);
                    TooltipMakerAPI lockTip = rowBox.createUIElement(1f, 1f, false);
                    MultiplayerMenuShared.addHover(lockTip, lockPanel, "Password required");
                    rowBox.addUIElement(lockTip).inTL(statX, 0f);
                } else {
                    TooltipMakerAPI cStat = rowBox.createUIElement(colStatW, 32f, false);
                    cStat.addPara(modsOk ? "Open" : "Mods",
                            modsOk ? Misc.getPositiveHighlightColor() : Misc.getNegativeHighlightColor(), 6f);
                    rowBox.addUIElement(cStat).inTL(statX, 8f);
                }

                listScroll.addCustom(row, shown == 0 ? 2f : 6f);
                shown++;
            }
            if (shown == 0) {
                CustomPanelAPI emptyWrap = MultiplayerMenuShared.createForwardingCustom(emptyCardW, 92f);
                CustomPanelAPI emptyBox = MultiplayerMenuShared.createInnerPane(emptyWrap, 0f, 0f, emptyCardW, 88f, false);
                TooltipMakerAPI et = emptyBox.createUIElement(emptyCardW - 28f, 74f, false);
                et.setParaFont(Fonts.ORBITRON_16);
                et.addPara("No Matching Games", MultiplayerMenuShared.COL_HEAD_TEXT, 4f);
                et.setParaFont(Fonts.DEFAULT_SMALL);
                et.addPara("No open games match your search. Clear the search box or enter a room code above.", Misc.getGrayColor(), 6f);
                emptyBox.addUIElement(et).inTL(14f, 10f);
                listScroll.addCustom(emptyWrap, 4f);
            }
        }
        leftPane.addUIElement(listScroll).inTL(10f, ly);

        // Right pane: Selected Game Details (or structured Quick-Start guide when none selected)
        float rw = rightW - 24f;
        TooltipMakerAPI rt = rightPane.createUIElement(rw, h - 20f, true);
        if (selected != null) {
            rt.setParaFont(Fonts.ORBITRON_16);
            rt.addPara(MultiplayerMenuUI.lobbyDisplayName(selected), MpUiPrimitives.safeBrightPlayerColor(), 2f);
            rt.setParaFont(Fonts.DEFAULT_SMALL);

            CustomPanelAPI hostCard = MultiplayerMenuShared.createForwardingCustom(rw - 4f, 64f);
            CustomPanelAPI hBox = MultiplayerMenuShared.createInnerPane(hostCard, 0f, 0f, rw - 4f, 60f, false);
            MultiplayerMenuShared.addFramedPortrait(hBox, selected.hostPortrait, 8f, 8f, 44f, MpUiPrimitives.safeBasePlayerColor());
            TooltipMakerAPI ht = hBox.createUIElement(Math.max(80f, rw - 72f), 50f, false);
            String hostLabel = MultiplayerMenuShared.clean(selected.hostName).trim();
            ht.addPara("Hosted by " + (hostLabel.isEmpty() ? "Player" : hostLabel), Misc.getTextColor(), 4f);
            String plStr = selected.maxPlayers > 0 ? (selected.playerCount + " / " + selected.maxPlayers + " players")
                    : (selected.playerCount + " players");
            ht.addPara(plStr + "  -  Code: " + selected.roomCode, MultiplayerMenuShared.SUB_TEXT, 4f);
            hBox.addUIElement(ht).inTL(60f, 6f);
            rt.addCustom(hostCard, 10f);

            rt.addPara("Rules", MultiplayerMenuShared.COL_HEAD_TEXT, 12f);
            rt.addPara(MultiplayerMenuShared.rulesSummary(selected), MultiplayerMenuShared.SUB_TEXT, 4f);

            MultiplayerMenuShared.ModMatchState modState = MultiplayerMenuShared.modMatchState(selected);
            rt.addPara("Mod Compatibility", MultiplayerMenuShared.COL_HEAD_TEXT, 12f);
            Color modColor = modState == MultiplayerMenuShared.ModMatchState.MATCH ? Misc.getPositiveHighlightColor()
                    : (modState == MultiplayerMenuShared.ModMatchState.MISMATCH ? Misc.getNegativeHighlightColor() : MultiplayerMenuShared.SUB_TEXT);
            rt.addPara(MultiplayerMenuShared.modCompatibilityMessage(selected, modState), modColor, 4f);
            MultiplayerMenuShared.vanillaBtn(rt, "Compare Mods", BTN_COMPARE_MODS, 150f, 24f, 6f, CutStyle.ALL, false, false);

            // Password field shown ONLY when the selected game requires a password
            if (selected.hasPassword) {
                out.passwordField = MultiplayerMenuShared.addLabeledField(rt, "Password", joinPassword, detailPasswordFieldWidth(rw), 14f);
            }
        } else if (!curCode.isEmpty()) {
            rt.setParaFont(Fonts.ORBITRON_16);
            rt.addPara("Join by Room Code", MpUiPrimitives.safeBrightPlayerColor(), 2f);
            rt.setParaFont(Fonts.DEFAULT_SMALL);
            rt.addPara("Room code: " + curCode, Misc.getTextColor(), 10f);
            rt.addPara("Click Join Game below to choose Ride-Along, Own Fleet, or Spectate.", MultiplayerMenuShared.SUB_TEXT, 8f);
            out.passwordField = MultiplayerMenuShared.addLabeledField(rt, "Password (if required)", joinPassword, detailPasswordFieldWidth(rw), 14f);
        } else {
            rt.setParaFont(Fonts.ORBITRON_16);
            rt.addPara("Select a Game", MpUiPrimitives.safeBrightPlayerColor(), 2f);
            rt.setParaFont(Fonts.DEFAULT_SMALL);
            rt.addPara("Pick any open game on the left to inspect its host, rules, and mod compatibility.",
                    MultiplayerMenuShared.SUB_TEXT, 8f);

            CustomPanelAPI guideWrap = MultiplayerMenuShared.createForwardingCustom(rw - 4f, 156f);
            CustomPanelAPI guideBox = MultiplayerMenuShared.createInnerPane(guideWrap, 0f, 0f, rw - 4f, 152f, false);
            TooltipMakerAPI gt = guideBox.createUIElement(rw - 28f, 140f, false);
            gt.addPara("How to Join", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
            gt.addPara("1. Select a public room from the list, or enter a friend's room code.", MultiplayerMenuShared.SUB_TEXT, 6f);
            gt.addPara("2. Check the Mods column to confirm your mod list matches.", MultiplayerMenuShared.SUB_TEXT, 5f);
            gt.addPara("3. Click Join Game below to choose Ride-Along or Own Fleet.", MultiplayerMenuShared.SUB_TEXT, 5f);
            guideBox.addUIElement(gt).inTL(12f, 8f);
            rt.addCustom(guideWrap, 14f);
        }

        if (joinNote != null && !joinNote.isEmpty()) {
            rt.addPara(joinNote, joinNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 12f);
        }
        rightPane.addUIElement(rt).inTL(12f, 10f);
        return out;
    }

    /** Pure: starting-fleet scrollable list inner row width leaving clean scrollbar gutter. */
    public static float startingFleetListRowWidth(float boxWidth) {
        return Math.max(120f, boxWidth - 34f);
    }

    /** View 2: Choose How to Play (Ride-Along vs Own Fleet cards + Own Fleet options). */
    static void buildChoosePlayMode(CustomPanelAPI body, float w, float h,
                                    String roomDisplayName,
                                    String joinFleetChoice,
                                    String joinImportSave,
                                    List<MultiplayerHelperClient.Save> saves) {
        buildChoosePlayMode(body, w, h, roomDisplayName, joinFleetChoice, joinImportSave, saves,
                "", StarterShipCatalog.discoverOrFallback());
    }

    /** View 2: Choose How to Play with explicit starter preset selection and preset list. */
    static com.fs.starfarer.api.ui.ScrollPanelAPI buildChoosePlayMode(CustomPanelAPI body, float w, float h,
                                    String roomDisplayName,
                                    String joinFleetChoice,
                                    String joinImportSave,
                                    List<MultiplayerHelperClient.Save> saves,
                                    String joinStarterPreset,
                                    List<StarterShipCatalog.StarterShip> starterPresets) {
        com.fs.starfarer.api.ui.ScrollPanelAPI startingFleetScroller = null;
        boolean isRide = com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equals(joinFleetChoice);
        boolean isSpectate = com.makethefuture.multiplayer.net.RiderProtocol.isSpectatorMode(joinFleetChoice);
        boolean isOwn = !isRide && !isSpectate;

        TooltipMakerAPI head = body.createUIElement(w, 46f, false);
        head.setParaFont(Fonts.ORBITRON_20AABOLD);
        head.addPara("Choose How to Play", MpUiPrimitives.safeBrightPlayerColor(), 0f);
        head.setParaFont(Fonts.DEFAULT_SMALL);
        head.addPara("Joining " + (roomDisplayName == null || roomDisplayName.isEmpty() ? "game" : roomDisplayName)
                + " - pick Ride-Along, Own Fleet, or Spectate (Read-Only).", MultiplayerMenuShared.SUB_TEXT, 4f);
        body.addUIElement(head).inTL(0f, 0f);

        float cardY = 56f;
        float cardGap = 14f;
        float cardW = (w - cardGap * 2f) / 3f;
        float cardH = 175f;
        float btnW = Math.min(200f, cardW - 28f);

        // Card 1: Ride-Along
        CustomPanelAPI rideCard = MultiplayerMenuShared.createInnerPane(body, 0f, cardY, cardW, cardH, isRide);
        TooltipMakerAPI rt = rideCard.createUIElement(cardW - 24f, cardH - 20f, false);
        rt.setParaFont(Fonts.ORBITRON_16);
        rt.addPara("Ride-Along", isRide ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 4f);
        rt.setParaFont(Fonts.DEFAULT_SMALL);
        rt.addPara(MultiplayerMenuUI.RIDE_FLEET_SUMMARY, MultiplayerMenuShared.SUB_TEXT, 8f);
        rt.addPara("Jump straight into battles together without managing supplies, fuel, or a separate fleet.", Misc.getGrayColor(), 6f);
        MultiplayerMenuShared.vanillaBtn(rt, isRide ? "Selected: Ride-Along" : "Choose Ride-Along",
                BTN_CHOOSE_RIDE, btnW, 28f, 12f, CutStyle.ALL, isRide, isRide);
        rideCard.addUIElement(rt).inTL(12f, 10f);

        // Card 2: Own Fleet
        CustomPanelAPI ownCard = MultiplayerMenuShared.createInnerPane(body, cardW + cardGap, cardY, cardW, cardH, isOwn);
        TooltipMakerAPI ot = ownCard.createUIElement(cardW - 24f, cardH - 20f, false);
        ot.setParaFont(Fonts.ORBITRON_16);
        ot.addPara("Own Fleet", isOwn ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 4f);
        ot.setParaFont(Fonts.DEFAULT_SMALL);
        ot.addPara(MultiplayerMenuUI.OWN_FLEET_SUMMARY, MultiplayerMenuShared.SUB_TEXT, 8f);
        ot.addPara("Fly your own ships across the sector, trade at markets, explore systems, and reinforce teammates.", Misc.getGrayColor(), 6f);
        MultiplayerMenuShared.vanillaBtn(ot, isOwn ? "Selected: Own Fleet" : "Choose Own Fleet",
                BTN_CHOOSE_OWN, btnW, 28f, 12f, CutStyle.ALL, isOwn, isOwn);
        ownCard.addUIElement(ot).inTL(12f, 10f);

        // Card 3: Spectate (Read-Only)
        CustomPanelAPI specCard = MultiplayerMenuShared.createInnerPane(body, (cardW + cardGap) * 2f, cardY, cardW, cardH, isSpectate);
        TooltipMakerAPI st = specCard.createUIElement(cardW - 24f, cardH - 20f, false);
        st.setParaFont(Fonts.ORBITRON_16);
        st.addPara(GuestFleetSetupDialogPlugin.SPECTATE_READ_ONLY, isSpectate ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 4f);
        st.setParaFont(Fonts.DEFAULT_SMALL);
        st.addPara("Watch the Host's campaign, dialogues, and live battles read-only.", MultiplayerMenuShared.SUB_TEXT, 8f);
        st.addPara("Zero ships, crew, or upkeep added to the Host's fleet. No control or voting.", Misc.getGrayColor(), 6f);
        MultiplayerMenuShared.vanillaBtn(st, isSpectate ? "Selected: Spectate" : "Choose Spectate",
                BTN_CHOOSE_SPECTATE, btnW, 28f, 12f, CutStyle.ALL, isSpectate, isSpectate);
        specCard.addUIElement(st).inTL(12f, 10f);

        // Own Fleet options cleanly revealed below
        if (isOwn) {
            float optY = cardY + cardH + 14f;
            float optH = Math.max(120f, h - optY);
            CustomPanelAPI optPane = MultiplayerMenuShared.createInnerPane(body, 0f, optY, w, optH, false);

            float topH = 66f;
            TooltipMakerAPI ft = optPane.createUIElement(w - 24f, topH, false);
            ft.setParaFont(Fonts.ORBITRON_16);
            ft.addPara("Starting Fleet", MpUiPrimitives.safeBrightPlayerColor(), 0f);
            ft.setParaFont(Fonts.DEFAULT_SMALL);

            boolean isClone = "clone".equals(joinFleetChoice);
            boolean isFresh = "fresh".equals(joinFleetChoice);
            boolean isImport = "import".equals(joinFleetChoice);

            CustomPanelAPI row = MultiplayerMenuShared.createForwardingCustom(w - 24f, 32f);
            float bw = Math.min(220f, (w - 56f) / 3f);
            TooltipMakerAPI b1 = row.createUIElement(bw, 30f, false);
            MultiplayerMenuShared.vanillaBtn(b1, "Copy host's fleet", BTN_FLEET_CLONE, bw, 28f, 0f, CutStyle.ALL, isClone, false);
            row.addUIElement(b1).inTL(0f, 0f);

            TooltipMakerAPI b2 = row.createUIElement(bw, 30f, false);
            MultiplayerMenuShared.vanillaBtn(b2, "Starter fleet", BTN_FLEET_FRESH, bw, 28f, 0f, CutStyle.ALL, isFresh, false);
            row.addUIElement(b2).inTL(bw + 10f, 0f);

            TooltipMakerAPI b3 = row.createUIElement(bw, 30f, false);
            MultiplayerMenuShared.vanillaBtn(b3, "Saved fleet", BTN_FLEET_IMPORT, bw, 28f, 0f, CutStyle.ALL, isImport, false);
            row.addUIElement(b3).inTL((bw + 10f) * 2f, 0f);
            ft.addCustom(row, 8f);
            optPane.addUIElement(ft).inTL(12f, 10f);

            float contentY = 80f;
            float contentH = Math.max(48f, optH - contentY - 10f);
            float rowW = startingFleetListRowWidth(w);

            if (isClone) {
                TooltipMakerAPI ct = optPane.createUIElement(w - 24f, contentH, false);
                ct.addPara("Start with a copy of the Host's current fleet so you match their strength immediately.", MultiplayerMenuShared.SUB_TEXT, 4f);
                optPane.addUIElement(ct).inTL(12f, contentY);
            } else if (isFresh) {
                List<StarterShipCatalog.StarterShip> presets = (starterPresets != null && !starterPresets.isEmpty())
                        ? starterPresets : StarterShipCatalog.discoverOrFallback();
                StarterShipCatalog.StarterShip resolved = StarterShipCatalog.findPreset(presets, joinStarterPreset);
                String activeId = resolved != null ? resolved.optionId : "";

                TooltipMakerAPI list = optPane.createUIElement(w - 20f, contentH, true);
                float pRowH = 52f;
                for (StarterShipCatalog.StarterShip p : presets) {
                    if (p == null) continue;
                    boolean sel = p.optionId.equalsIgnoreCase(activeId);
                    CustomPanelAPI pRow = MultiplayerMenuShared.createForwardingCustom(rowW, pRowH);
                    CustomPanelAPI pBox = MultiplayerMenuShared.createInnerPane(pRow, 0f, 0f, rowW, pRowH, sel);
                    MultiplayerMenuShared.addRowHitArea(pBox, PRESET_PREFIX + p.optionId, rowW, pRowH, sel);
                    TooltipMakerAPI pt = pBox.createUIElement(Math.max(80f, rowW - 24f), pRowH - 8f, false);
                    String titleLine = p.shortTitle() + "  -  " + p.shipSummary();
                    pt.addPara(titleLine, sel ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 3f);
                    int shipCount = p.variantIds.size();
                    String detailLine = p.creditsText() + "  -  " + shipCount + (shipCount == 1 ? " ship" : " ships");
                    pt.addPara(detailLine, MultiplayerMenuShared.SUB_TEXT, 3f);
                    pBox.addUIElement(pt).inTL(12f, 4f);
                    list.addCustom(pRow, 5f);
                }
                optPane.addUIElement(list).inTL(12f, contentY);
                startingFleetScroller = list.getExternalScroller();
            } else if (isImport) {
                TooltipMakerAPI list = optPane.createUIElement(w - 20f, contentH, true);
                float sRowH = 54f;
                if (saves != null && !saves.isEmpty()) {
                    for (MultiplayerHelperClient.Save s : saves) {
                        if (!MultiplayerMenuUI.isSelectableSave(s)) continue;
                        boolean sel = s.name.equals(joinImportSave);
                        CustomPanelAPI sRow = MultiplayerMenuShared.createForwardingCustom(rowW, sRowH);
                        CustomPanelAPI sBox = MultiplayerMenuShared.createInnerPane(sRow, 0f, 0f, rowW, sRowH, sel);
                        MultiplayerMenuShared.addRowHitArea(sBox, IMPORT_SAVE_PREFIX + s.name, rowW, sRowH, sel);
                        MultiplayerMenuShared.addPortraitOrEmblem(sBox, s.portrait, 10f, 8f, 38f);
                        TooltipMakerAPI saveText = sBox.createUIElement(Math.max(80f, rowW - 72f), sRowH - 8f, false);
                        saveText.addPara(MultiplayerMenuUI.captainOf(s), sel ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 3f);
                        String cycle = MultiplayerMenuUI.shortCycleText(s.gameDateTimestamp);
                        String when = MultiplayerMenuUI.savedAtText(s);
                        String sub = cycle + (when.isEmpty() ? "" : (" - Saved " + when)) + " - " + MultiplayerMenuUI.sizeText(s.sizeBytes);
                        saveText.addPara(sub, MultiplayerMenuShared.SUB_TEXT, 3f);
                        sBox.addUIElement(saveText).inTL(58f, 4f);
                        list.addCustom(sRow, 5f);
                    }
                } else {
                    CustomPanelAPI emptyWrap = MultiplayerMenuShared.createForwardingCustom(rowW, 64f);
                    CustomPanelAPI emptyBox = MultiplayerMenuShared.createInnerPane(emptyWrap, 0f, 0f, rowW, 60f, false);
                    TooltipMakerAPI et = emptyBox.createUIElement(Math.max(80f, rowW - 24f), 50f, false);
                    et.addPara("Saved Campaigns", MultiplayerMenuShared.COL_HEAD_TEXT, 4f);
                    et.addPara("No local saves were found yet. Save a campaign in Starsector to bring its fleet here.",
                            Misc.getGrayColor(), 4f);
                    emptyBox.addUIElement(et).inTL(12f, 4f);
                    list.addCustom(emptyWrap, 6f);
                }
                optPane.addUIElement(list).inTL(12f, contentY);
                startingFleetScroller = list.getExternalScroller();
            }
        }
        return startingFleetScroller;
    }

    static final String RIDER_APPROVAL_WAIT = "Waiting for the Host to approve your Ride-Along request...";

    static String normalizeGameVersion(String v) {
        String s = MultiplayerSession.sanitizeUntrustedLabel(v, 64, "");
        if (s.toLowerCase(Locale.ROOT).startsWith("starsector ")) s = s.substring(11).trim();
        if (s.equalsIgnoreCase("Unknown") || s.equalsIgnoreCase("null")) return "";
        return s;
    }

    /** Returns [name, yours, host, badge], aligned with the mod comparison columns. */
    static String[] gameVersionComparison(MultiplayerHelperClient.Lobby lobby,
                                          MultiplayerSession.ModMismatchReport report, String localVersion) {
        String host = "";
        if (report != null) host = normalizeGameVersion(report.hostGameVersion);
        if (host.isEmpty() && lobby != null) host = normalizeGameVersion(lobby.starsectorVersion);
        if (host.isEmpty() && lobby != null) host = normalizeGameVersion(lobby.advertisedGameVersion);
        String mine = normalizeGameVersion(localVersion);
        if (mine.isEmpty() && report != null) mine = normalizeGameVersion(report.clientGameVersion);
        String badge = host.isEmpty() || mine.isEmpty() ? "[Unknown]"
                : (host.equals(mine) ? "[Match]" : "[Mismatch]");
        return new String[] { "Game Version",
                mine.isEmpty() ? "Unknown" : "Starsector " + mine,
                host.isEmpty() ? "Unknown" : "Starsector " + host,
                badge };
    }

    /** Pure: returns {yoursColor, hostColor} for a Compare Mods row, respecting host cosmetic exemption. */
    public static Color[] compareModsCellColors(String yours, String host, boolean cosmeticExempt) {
        if (cosmeticExempt) {
            String y = yours == null ? "" : yours.trim();
            String h = host == null ? "" : host.trim();
            if (!y.isEmpty() && y.equals(h)) {
                return new Color[] { Misc.getTextColor(), Misc.getPositiveHighlightColor() };
            }
            return new Color[] { Misc.getHighlightColor(), MultiplayerMenuShared.SUB_TEXT };
        }
        return compareModsCellColors(yours, host);
    }

    /** Pure: returns {yoursColor, hostColor} for a Compare Mods row (game version or mod). */
    public static Color[] compareModsCellColors(String yours, String host) {
        String y = yours == null ? "" : yours.trim();
        String h = host == null ? "" : host.trim();
        if ("Missing".equalsIgnoreCase(y) || "Not enabled".equalsIgnoreCase(y)) {
            return new Color[] { Misc.getNegativeHighlightColor(), Misc.getTextColor() };
        }
        if ("Not used".equalsIgnoreCase(h) || "Not enabled".equalsIgnoreCase(h)) {
            return new Color[] { Misc.getNegativeHighlightColor(), Misc.getGrayColor() };
        }
        if ("Unknown".equalsIgnoreCase(y) || "Unknown".equalsIgnoreCase(h) || y.isEmpty() || h.isEmpty()) {
            return new Color[] { MultiplayerMenuShared.SUB_TEXT, MultiplayerMenuShared.SUB_TEXT };
        }
        if (y.equals(h)) {
            return new Color[] { Misc.getTextColor(), Misc.getPositiveHighlightColor() };
        }
        return new Color[] { Misc.getNegativeHighlightColor(), Misc.getNegativeHighlightColor() };
    }

    static boolean isWaitingForRiderApproval(MultiplayerHelperClient.Status status) {
        return status != null && ("awaiting_rider_approval".equals(status.state)
                || RIDER_APPROVAL_WAIT.equals(status.message));
    }

    private static void addCompareDivider(TooltipMakerAPI t, float width, float pad) {
        CustomPanelAPI line = MultiplayerMenuShared.createForwardingCustom(width, 2f);
        t.addCustom(line, pad);
        t.addSpacer(2f);
    }

    /** Sub-state: Compare Mods unified 3-column table (Item / Yours / Host) inside the 1120 x 660 frame. */
    static void buildCompareMods(CustomPanelAPI body, float w, float h,
                                 MultiplayerHelperClient.Lobby lobby,
                                 MultiplayerSession.ModMismatchReport report) {
        CustomPanelAPI pane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, w, h, false);
        float iw = w - 24f;
        TooltipMakerAPI t = pane.createUIElement(iw, h - 20f, true);
        t.setParaFont(Fonts.ORBITRON_20AABOLD);
        t.addPara("Compare Mods", MpUiPrimitives.safeBrightPlayerColor(), 0f);
        t.setParaFont(Fonts.DEFAULT_SMALL);
        t.addPara("All players need the same game version and enabled mods to join this game (except cosmetic mods allowed by the host).", MultiplayerMenuShared.SUB_TEXT, 6f);

        String[] gv = gameVersionComparison(lobby, report, MultiplayerSession.localGameVersion());
        boolean gvMismatch = "[Mismatch]".equals(gv[3]);
        String unavailable = MultiplayerMenuShared.compareModsUnavailableMessage(lobby, report);
        List<String[]> rows = unavailable == null
                ? MultiplayerMenuShared.buildModComparisonRows(lobby, report, true)
                : java.util.Collections.<String[]>emptyList();

        java.util.Set<String> hostCosmetic = MultiplayerMenuShared.hostCosmeticMods(lobby, report);
        boolean anyModMismatch = false;
        boolean anyExemptDiff = false;
        for (String[] r : rows) {
            if (r == null || r.length < 3) continue;
            boolean rowExempt = r[0] != null && r[0].endsWith(MultiplayerMenuShared.HOST_ALLOWED_SUFFIX);
            if (!r[1].equals(r[2])) {
                if (rowExempt) anyExemptDiff = true;
                else anyModMismatch = true;
            }
        }
        MultiplayerMenuShared.ModMatchState modState = (report != null && report.rows != null && !report.rows.isEmpty())
                ? (anyModMismatch ? MultiplayerMenuShared.ModMatchState.MISMATCH : MultiplayerMenuShared.ModMatchState.MATCH)
                : MultiplayerMenuShared.modMatchState(lobby);
        boolean overallMismatch = gvMismatch || modState == MultiplayerMenuShared.ModMatchState.MISMATCH;
        boolean overallMatch = !overallMismatch && !"[Unknown]".equals(gv[3]) && modState == MultiplayerMenuShared.ModMatchState.MATCH;

        if (overallMatch && anyExemptDiff) {
            t.addPara("Your game version and enabled mods are compatible (some differences allowed by host).", Misc.getPositiveHighlightColor(), 8f);
        } else if (overallMatch) {
            t.addPara("Your game version and enabled mods match the host's.", Misc.getPositiveHighlightColor(), 8f);
        } else if (overallMismatch) {
            t.addPara("Game version or enabled mods do not match the host's.", Misc.getNegativeHighlightColor(), 8f);
        } else if (unavailable != null) {
            t.addPara(unavailable, MultiplayerMenuShared.SUB_TEXT, 8f);
        } else {
            t.addPara(MultiplayerMenuShared.modCompatibilityMessage(lobby, modState), MultiplayerMenuShared.SUB_TEXT, 8f);
        }

        float tableW = iw - 12f;
        float[] cols = MultiplayerMenuShared.computeCompareModsColumns(tableW);

        // Unified 3-column header: Item | Yours | Host
        CustomPanelAPI hdr = MultiplayerMenuShared.createForwardingCustom(tableW, 24f);
        TooltipMakerAPI h0 = hdr.createUIElement(cols[0], 22f, false);
        h0.addPara("Item", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        hdr.addUIElement(h0).inTL(4f, 0f);
        TooltipMakerAPI h1 = hdr.createUIElement(cols[1], 22f, false);
        h1.addPara("Yours", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        hdr.addUIElement(h1).inTL(cols[0] + 4f, 0f);
        TooltipMakerAPI h2 = hdr.createUIElement(cols[2], 22f, false);
        h2.addPara("Host", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        hdr.addUIElement(h2).inTL(cols[0] + cols[1] + 4f, 0f);
        t.addCustom(hdr, 12f);
        addCompareDivider(t, tableW, 2f);

        // Game Version row (aligned to exact same 3 columns, no [Match]/[Mismatch] text tag)
        Color[] gvCols = compareModsCellColors(gv[1], gv[2]);
        CustomPanelAPI gvRow = MultiplayerMenuShared.createForwardingCustom(tableW, 26f);
        TooltipMakerAPI g0 = gvRow.createUIElement(cols[0], 24f, false);
        g0.addPara("Game Version", MpUiPrimitives.safeBrightPlayerColor(), 3f);
        gvRow.addUIElement(g0).inTL(4f, 0f);
        TooltipMakerAPI g1 = gvRow.createUIElement(cols[1], 24f, false);
        g1.addPara(gv[1], gvCols[0], 3f);
        gvRow.addUIElement(g1).inTL(cols[0] + 4f, 0f);
        TooltipMakerAPI g2 = gvRow.createUIElement(cols[2], 24f, false);
        g2.addPara(gv[2], gvCols[1], 3f);
        gvRow.addUIElement(g2).inTL(cols[0] + cols[1] + 4f, 0f);
        t.addCustom(gvRow, 4f);
        addCompareDivider(t, tableW, 4f);

        // Mods section header + indented rows using exact same 3 columns
        CustomPanelAPI modsHdr = MultiplayerMenuShared.createForwardingCustom(tableW, 22f);
        TooltipMakerAPI mh0 = modsHdr.createUIElement(cols[0], 20f, false);
        mh0.addPara("Mods", MpUiPrimitives.safeBrightPlayerColor(), 2f);
        modsHdr.addUIElement(mh0).inTL(4f, 0f);
        t.addCustom(modsHdr, 6f);

        if (unavailable != null) {
            t.addPara("Your mods will be checked when you join.", MultiplayerMenuShared.SUB_TEXT, 6f);
        } else {
            for (String[] r : rows) {
                boolean rowExempt = r[0] != null && r[0].endsWith(MultiplayerMenuShared.HOST_ALLOWED_SUFFIX);
                Color[] cellCols = compareModsCellColors(r[1], r[2], rowExempt);
                CustomPanelAPI row = MultiplayerMenuShared.createForwardingCustom(tableW, 24f);
                TooltipMakerAPI c0 = row.createUIElement(cols[0] - 10f, 22f, false);
                c0.addPara(r[0], Misc.getTextColor(), 2f);
                row.addUIElement(c0).inTL(14f, 0f);
                TooltipMakerAPI c1 = row.createUIElement(cols[1], 22f, false);
                c1.addPara(r[1], cellCols[0], 2f);
                row.addUIElement(c1).inTL(cols[0] + 4f, 0f);
                TooltipMakerAPI c2 = row.createUIElement(cols[2], 22f, false);
                c2.addPara(r[2], cellCols[1], 2f);
                row.addUIElement(c2).inTL(cols[0] + cols[1] + 4f, 0f);
                t.addCustom(row, 3f);
            }
        }
        if (!hostCosmetic.isEmpty()) {
            addCompareDivider(t, tableW, 8f);
            t.addPara("Allowed cosmetic mods (host): " + MultiplayerMenuShared.formatAllowedCosmeticMods(hostCosmetic),
                    MultiplayerMenuShared.SUB_TEXT, 6f);
        }
        pane.addUIElement(t).inTL(12f, 10f);
    }

    /** Sub-state: Live Save Download Progress with vanilla loading_widget.png. */
    static void buildDownloadProgress(CustomPanelAPI body, float w, float h, MultiplayerHelperClient.Status status, String note, boolean noteError) {
        CustomPanelAPI pane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, w, h, false);
        float iw = w - 40f;
        TooltipMakerAPI t = pane.createUIElement(iw, h - 40f, false);
        t.setParaFont(Fonts.ORBITRON_20AABOLD);
        t.addPara("Joining Game", MpUiPrimitives.safeBrightPlayerColor(), 20f);
        t.setParaFont(Fonts.DEFAULT_SMALL);

        String progress = MultiplayerMenuUI.copyProgress(status);
        if (progress.isEmpty()) progress = "Connecting to host and preparing campaign save...";
        t.addPara(progress, Misc.getTextColor(), 12f);

        if (isWaitingForRiderApproval(status)) {
            if (note != null && !note.isEmpty()) {
                t.addPara(note, noteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 10f);
            }
            pane.addUIElement(t).inTL(20f, 20f);
            return;
        }

        final float pct = MultiplayerMenuUI.downloadFraction(status);
        final float barW = Math.min(560f, iw - 20f);
        CustomPanelAPI bar = Global.getSettings().createCustom(barW, 24f, new BaseCustomUIPanelPlugin() {
            private PositionAPI pos;
            @Override public void positionChanged(PositionAPI position) { this.pos = position; }
            @Override public void renderBelow(float alphaMult) {
                if (pos == null) return;
                MpUiPrimitives.drawProgressBar(pos.getX(), pos.getY(), pos.getWidth(), pos.getHeight(), pct, alphaMult);
                MpUiPrimitives.drawNativeSprite(MpUiPrimitives.LOADING_WIDGET,
                        pos.getX() + Math.max(12f, pos.getWidth() * Math.max(0.02f, pct)),
                        pos.getY() + pos.getHeight() * 0.5f, 18f, 18f, alphaMult);
            }
        });
        t.addCustom(bar, 14f);
        t.addPara("Your game will load automatically as soon as the transfer finishes.", Misc.getGrayColor(), 10f);
        if (note != null && !note.isEmpty()) {
            t.addPara(note, noteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 10f);
        }
        pane.addUIElement(t).inTL(20f, 20f);
    }

    /** Sub-state: Plain-English Disconnect / Error Notice inside the same frame. */
    static void buildNotice(CustomPanelAPI body, float w, float h, String title, String message) {
        CustomPanelAPI pane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, w, h, false);
        TooltipMakerAPI t = pane.createUIElement(w - 40f, h - 40f, false);
        t.setParaFont(Fonts.ORBITRON_20AABOLD);
        t.addPara(title == null || title.isEmpty() ? "Connection Notice" : title, Misc.getNegativeHighlightColor(), 20f);
        t.setParaFont(Fonts.DEFAULT_SMALL);
        t.addPara(message == null || message.isEmpty() ? "The connection to the game ended." : message, Misc.getTextColor(), 12f);
        pane.addUIElement(t).inTL(20f, 20f);
    }
}
