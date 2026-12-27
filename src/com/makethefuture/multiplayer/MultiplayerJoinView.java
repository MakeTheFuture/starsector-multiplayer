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
final class MultiplayerJoinView {
    static final String BTN_REJOIN_LAST = "join_rejoin_last";
    static final String BTN_FORGET_LAST = "join_forget_last";
    static final String BTN_REFRESH_LIST = "refresh_list";
    static final String BTN_FIND_CODE = "join_find_code";
    static final String BTN_COMPARE_MODS = "join_compare_mods";
    static final String BTN_BACK_TO_JOIN = "join_back_to_list";
    static final String BTN_CHOOSE_RIDE = "join_mode_ride";
    static final String BTN_CHOOSE_OWN = "join_mode_own";
    static final String BTN_FLEET_CLONE = "fleet_clone";
    static final String BTN_FLEET_FRESH = "fleet_fresh";
    static final String BTN_FLEET_IMPORT = "fleet_import";
    static final String BTN_FLEET_IMPORT_CYCLE = "fleet_import_cycle";
    static final String BTN_CANCEL_JOIN = "cancel_join";
    static final String LOBBY_PREFIX = "lobby:";

    static final class JoinFields {
        TextFieldAPI searchField;
        TextFieldAPI codeField;
        TextFieldAPI passwordField;
    }

    private MultiplayerJoinView() {}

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

        // Search bar + single Refresh button
        float refreshW = 92f;
        float searchW = Math.max(120f, lw - refreshW - 16f);
        TooltipMakerAPI searchWrap = leftPane.createUIElement(searchW + 8f, 26f, false);
        out.searchField = MultiplayerMenuShared.addTextField(searchWrap, searchQuery, searchW - 4f, 0f);
        leftPane.addUIElement(searchWrap).inTL(10f, ly);

        TooltipMakerAPI refWrap = leftPane.createUIElement(refreshW + 10f, 26f, false);
        MultiplayerMenuShared.vanillaBtn(refWrap, "Refresh", BTN_REFRESH_LIST, refreshW - 4f, 24f, 0f, CutStyle.ALL, false, false);
        leftPane.addUIElement(refWrap).inTL(10f + searchW + 8f, ly);
        ly += 32f;

        // Room code quick-find
        TooltipMakerAPI codeLbl = leftPane.createUIElement(82f, 24f, false);
        codeLbl.addPara("Room code", MultiplayerMenuShared.SUB_TEXT, 4f);
        leftPane.addUIElement(codeLbl).inTL(10f, ly);

        float findW = 68f;
        float codeW = Math.max(90f, Math.min(180f, lw - 82f - findW - 22f));
        TooltipMakerAPI codeWrap = leftPane.createUIElement(codeW + 8f, 26f, false);
        out.codeField = MultiplayerMenuShared.addTextField(codeWrap, joinCode, codeW - 4f, 0f);
        leftPane.addUIElement(codeWrap).inTL(94f, ly);

        TooltipMakerAPI findWrap = leftPane.createUIElement(findW + 10f, 26f, false);
        MultiplayerMenuShared.vanillaBtn(findWrap, "Find", BTN_FIND_CODE, findW - 4f, 24f, 0f, CutStyle.ALL, false, false);
        leftPane.addUIElement(findWrap).inTL(94f + codeW + 6f, ly);
        ly += 34f;

        // Lobby list (roomy 2-line rows with vanilla green tick / red cross)
        float listH = Math.max(80f, h - ly - 10f);
        TooltipMakerAPI listScroll = leftPane.createUIElement(lw + 4f, listH, true);

        List<MultiplayerHelperClient.Lobby> all = snap == null ? new ArrayList<MultiplayerHelperClient.Lobby>() : snap.lobbies;
        String q = MultiplayerMenuShared.clean(searchQuery).trim().toLowerCase(Locale.ROOT);
        MultiplayerHelperClient.Lobby selected = null;
        String curCode = MultiplayerMenuShared.clean(joinCode).trim();

        if (!helperOnline) {
            String msg = (snap == null || !snap.checked) ? "Looking for open games..." : MultiplayerMenuUI.OFFLINE_NOTE;
            listScroll.addPara(msg, (snap == null || !snap.checked) ? Misc.getGrayColor() : Misc.getNegativeHighlightColor(), 8f);
        } else if (all.isEmpty()) {
            listScroll.addPara("No public games are open right now. Enter a room code above to join a private game.", Misc.getGrayColor(), 8f);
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
                CustomPanelAPI row = Global.getSettings().createCustom(rowW, rowH, null);
                CustomPanelAPI rowBox = MultiplayerMenuShared.createInnerPane(row, 0f, 0f, rowW, rowH, isSel);
                MultiplayerMenuShared.addRowHitArea(rowBox, LOBBY_PREFIX + i, rowW, rowH, isSel);

                // Vanilla mod compatibility tick / cross with hover tooltip
                MultiplayerMenuShared.addIconPanelWithTooltip(rowBox,
                        modsOk ? MpUiPrimitives.ICON_MOD_OK : MpUiPrimitives.ICON_MOD_MISMATCH,
                        8f, 14f, 18f, MultiplayerMenuShared.modCompatibilityTooltip(modState));

                // Line 1: Game name + lock tag, players, ping
                String line1 = name + (lb.hasPassword ? "  [Password]" : "");
                TooltipMakerAPI t1 = rowBox.createUIElement(Math.max(100f, rowW - 150f), 22f, false);
                t1.addPara(line1, isSel ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 0f);
                rowBox.addUIElement(t1).inTL(32f, 5f);

                String metaRight = lb.playerCount + "/" + Math.max(lb.maxPlayers, lb.playerCount)
                        + "   " + MultiplayerMenuUI.lobbyPingText(lb);
                TooltipMakerAPI tr = rowBox.createUIElement(110f, 22f, false);
                tr.addPara(metaRight, MultiplayerMenuShared.COL_HEAD_TEXT, 0f);
                rowBox.addUIElement(tr).inTR(8f, 5f);

                // Line 2: Hosted by <Name> - Co-op & duels / Co-op
                String line2 = (host.isEmpty() ? "Hosted game" : ("Hosted by " + host))
                        + " - " + MultiplayerMenuShared.rulesTag(lb);
                TooltipMakerAPI t2 = rowBox.createUIElement(rowW - 40f, 20f, false);
                t2.addPara(line2, MultiplayerMenuShared.SUB_TEXT, 0f);
                rowBox.addUIElement(t2).inTL(32f, 25f);



                listScroll.addCustom(row, shown == 0 ? 2f : 5f);
                shown++;
            }
            if (shown == 0) {
                listScroll.addPara("No games match '" + searchQuery.trim() + "'.", Misc.getGrayColor(), 8f);
            }
        }
        leftPane.addUIElement(listScroll).inTL(10f, ly);

        // Right pane: Selected game briefing
        float rw = rightW - 24f;
        TooltipMakerAPI rt = rightPane.createUIElement(rw, h - 20f, true);
        if (selected != null) {
            rt.setParaFont(Fonts.ORBITRON_16);
            rt.addPara(MultiplayerMenuUI.lobbyDisplayName(selected), MpUiPrimitives.safeBrightPlayerColor(), 0f);
            rt.setParaFont(Fonts.DEFAULT_SMALL);

            // Host's real portrait (validated, fallback multiplayer_emblem.png) + Host name & players/ping
            CustomPanelAPI hostCard = Global.getSettings().createCustom(rw - 4f, 58f, null);
            MultiplayerMenuShared.addPortraitOrEmblem(hostCard, selected.hostPortrait, 0f, 4f, 48f);
            TooltipMakerAPI ht = hostCard.createUIElement(Math.max(80f, rw - 62f), 54f, false);
            String hostName = MultiplayerMenuShared.clean(selected.hostName).trim();
            ht.addPara("Hosted by " + (hostName.isEmpty() ? "Player" : hostName), Misc.getTextColor(), 4f);
            ht.addPara(selected.playerCount + " of " + Math.max(selected.maxPlayers, selected.playerCount)
                    + " players   -   " + MultiplayerMenuUI.lobbyPingText(selected), MultiplayerMenuShared.COL_HEAD_TEXT, 4f);
            hostCard.addUIElement(ht).inTL(58f, 2f);
            rt.addCustom(hostCard, 8f);

            rt.addPara(MultiplayerMenuShared.rulesSummary(selected), MultiplayerMenuShared.SUB_TEXT, 8f);

            // Mods section
            boolean modsOk = MultiplayerMenuShared.modListMatchesHost(selected);
            rt.addPara("Mods", MultiplayerMenuShared.COL_HEAD_TEXT, 14f);
            CustomPanelAPI modRow = Global.getSettings().createCustom(rw - 4f, 24f, null);
            MultiplayerMenuShared.addIconPanel(modRow,
                    modsOk ? MpUiPrimitives.ICON_MOD_OK : MpUiPrimitives.ICON_MOD_MISMATCH, 0f, 2f, 18f);
            TooltipMakerAPI mt = modRow.createUIElement(Math.max(80f, rw - 28f), 22f, false);
            mt.addPara(modsOk ? "Your mods match the host's." : "Your enabled mods differ from the host's.",
                    modsOk ? Misc.getPositiveHighlightColor() : Misc.getNegativeHighlightColor(), 2f);
            modRow.addUIElement(mt).inTL(24f, 0f);
            rt.addCustom(modRow, 4f);

            if (!modsOk || (selected.enabledMods != null && !selected.enabledMods.isEmpty())) {
                MultiplayerMenuShared.vanillaBtn(rt, "Compare Mods", BTN_COMPARE_MODS, 148f, 24f, 6f, CutStyle.ALL, false, false);
            }

            // Password field shown ONLY when the selected game requires a password
            if (selected.hasPassword) {
                out.passwordField = MultiplayerMenuShared.addLabeledField(rt, "Password", joinPassword, rw - 4f, 14f);
            }
        } else if (!curCode.isEmpty()) {
            rt.setParaFont(Fonts.ORBITRON_16);
            rt.addPara("Join by Room Code", MpUiPrimitives.safeBrightPlayerColor(), 0f);
            rt.setParaFont(Fonts.DEFAULT_SMALL);
            rt.addPara("Room code: " + curCode, Misc.getTextColor(), 10f);
            rt.addPara("Click Join Game below to choose Ride-Along or Own Fleet and connect.", MultiplayerMenuShared.SUB_TEXT, 8f);
            out.passwordField = MultiplayerMenuShared.addLabeledField(rt, "Password (if required)", joinPassword, rw - 4f, 14f);
        } else {
            rt.setParaFont(Fonts.ORBITRON_16);
            rt.addPara("Select a Game", MpUiPrimitives.safeBrightPlayerColor(), 0f);
            rt.setParaFont(Fonts.DEFAULT_SMALL);
            rt.addPara("Pick any open game on the left to see its host, rules, and mod compatibility - or enter a room code to join a friend's private game.",
                    MultiplayerMenuShared.SUB_TEXT, 10f);
        }

        if (joinNote != null && !joinNote.isEmpty()) {
            rt.addPara(joinNote, joinNoteError ? Misc.getNegativeHighlightColor() : Misc.getPositiveHighlightColor(), 12f);
        }
        rightPane.addUIElement(rt).inTL(12f, 10f);
        return out;
    }

    /** View 2: Choose How to Play (Ride-Along vs Own Fleet cards + Own Fleet options). */
    static void buildChoosePlayMode(CustomPanelAPI body, float w, float h,
                                    String roomDisplayName,
                                    String joinFleetChoice,
                                    String joinImportSave,
                                    List<MultiplayerHelperClient.Save> saves) {
        boolean isRide = com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equals(joinFleetChoice);

        TooltipMakerAPI head = body.createUIElement(w, 46f, false);
        head.setParaFont(Fonts.ORBITRON_20AABOLD);
        head.addPara("Choose How to Play", MpUiPrimitives.safeBrightPlayerColor(), 0f);
        head.setParaFont(Fonts.DEFAULT_SMALL);
        head.addPara("Joining " + (roomDisplayName == null || roomDisplayName.isEmpty() ? "game" : roomDisplayName)
                + " - pick whether to ride aboard the Host's fleet or command your own.", MultiplayerMenuShared.SUB_TEXT, 4f);
        body.addUIElement(head).inTL(0f, 0f);

        float cardY = 56f;
        float cardGap = 16f;
        float cardW = (w - cardGap) * 0.5f;
        float cardH = 165f;

        // Card 1: Ride-Along
        CustomPanelAPI rideCard = MultiplayerMenuShared.createInnerPane(body, 0f, cardY, cardW, cardH, isRide);
        TooltipMakerAPI rt = rideCard.createUIElement(cardW - 24f, cardH - 20f, false);
        rt.setParaFont(Fonts.ORBITRON_16);
        rt.addPara("Ride-Along", isRide ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 4f);
        rt.setParaFont(Fonts.DEFAULT_SMALL);
        rt.addPara(MultiplayerMenuUI.RIDE_FLEET_SUMMARY, MultiplayerMenuShared.SUB_TEXT, 8f);
        rt.addPara("Best for jumping straight into battles together without managing supplies, fuel, or a separate fleet.", Misc.getGrayColor(), 6f);
        MultiplayerMenuShared.vanillaBtn(rt, isRide ? "Selected: Ride-Along" : "Choose Ride-Along",
                BTN_CHOOSE_RIDE, 190f, 28f, 14f, CutStyle.ALL, isRide, isRide);
        rideCard.addUIElement(rt).inTL(12f, 10f);

        // Card 2: Own Fleet
        CustomPanelAPI ownCard = MultiplayerMenuShared.createInnerPane(body, cardW + cardGap, cardY, cardW, cardH, !isRide);
        TooltipMakerAPI ot = ownCard.createUIElement(cardW - 24f, cardH - 20f, false);
        ot.setParaFont(Fonts.ORBITRON_16);
        ot.addPara("Own Fleet", !isRide ? MpUiPrimitives.safeBrightPlayerColor() : Misc.getTextColor(), 4f);
        ot.setParaFont(Fonts.DEFAULT_SMALL);
        ot.addPara(MultiplayerMenuUI.OWN_FLEET_SUMMARY, MultiplayerMenuShared.SUB_TEXT, 8f);
        ot.addPara("Fly your own ships across the sector, trade at markets, explore systems, and reinforce teammates in battle.", Misc.getGrayColor(), 6f);
        MultiplayerMenuShared.vanillaBtn(ot, !isRide ? "Selected: Own Fleet" : "Choose Own Fleet",
                BTN_CHOOSE_OWN, 190f, 28f, 14f, CutStyle.ALL, !isRide, !isRide);
        ownCard.addUIElement(ot).inTL(12f, 10f);

        // Own Fleet options cleanly revealed below
        if (!isRide) {
            float optY = cardY + cardH + 14f;
            float optH = Math.max(120f, h - optY);
            CustomPanelAPI optPane = MultiplayerMenuShared.createInnerPane(body, 0f, optY, w, optH, false);
            TooltipMakerAPI ft = optPane.createUIElement(w - 24f, optH - 20f, false);
            ft.setParaFont(Fonts.ORBITRON_16);
            ft.addPara("Starting Fleet", MpUiPrimitives.safeBrightPlayerColor(), 0f);
            ft.setParaFont(Fonts.DEFAULT_SMALL);

            boolean isClone = "clone".equals(joinFleetChoice);
            boolean isFresh = "fresh".equals(joinFleetChoice);
            boolean isImport = "import".equals(joinFleetChoice);

            CustomPanelAPI row = Global.getSettings().createCustom(w - 24f, 32f, null);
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
            ft.addCustom(row, 10f);

            if (isClone) {
                ft.addPara("Start with a copy of the Host's current fleet so you match their strength immediately.", MultiplayerMenuShared.SUB_TEXT, 8f);
            } else if (isFresh) {
                ft.addPara("Start with a fresh starter ship and build your fleet from scratch.", MultiplayerMenuShared.SUB_TEXT, 8f);
            } else if (isImport) {
                String saveLabel = (joinImportSave == null || joinImportSave.isEmpty())
                        ? "No local save selected" : MultiplayerMenuUI.saveDisplayName(joinImportSave);
                ft.addPara("Bring your fleet from local save: " + saveLabel, MultiplayerMenuShared.SUB_TEXT, 8f);
                if (saves != null && !saves.isEmpty()) {
                    MultiplayerMenuShared.vanillaBtn(ft, "Choose Different Save", BTN_FLEET_IMPORT_CYCLE, 200f, 26f, 6f, CutStyle.ALL, false, false);
                }
            }
            optPane.addUIElement(ft).inTL(12f, 10f);
        }
    }

    /** Sub-state: Compare Mods side-by-side table inside the 1120 x 660 frame. */
    static void buildCompareMods(CustomPanelAPI body, float w, float h,
                                 MultiplayerHelperClient.Lobby lobby,
                                 MultiplayerSession.ModMismatchReport report) {
        CustomPanelAPI pane = MultiplayerMenuShared.createInnerPane(body, 0f, 0f, w, h, false);
        float iw = w - 24f;
        TooltipMakerAPI t = pane.createUIElement(iw, h - 20f, true);
        t.setParaFont(Fonts.ORBITRON_20AABOLD);
        t.addPara("Compare Mods", MpUiPrimitives.safeBrightPlayerColor(), 0f);
        t.setParaFont(Fonts.DEFAULT_SMALL);
        t.addPara("All players need the same enabled mods to join this game.", MultiplayerMenuShared.SUB_TEXT, 6f);

        float[] cols = MultiplayerMenuShared.computeCompareModsColumns(iw - 12f);
        CustomPanelAPI hdr = Global.getSettings().createCustom(iw - 12f, 24f, null);
        TooltipMakerAPI h0 = hdr.createUIElement(cols[0], 22f, false);
        h0.addPara("Mod", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        hdr.addUIElement(h0).inTL(4f, 0f);
        TooltipMakerAPI h1 = hdr.createUIElement(cols[1], 22f, false);
        h1.addPara("Yours", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        hdr.addUIElement(h1).inTL(cols[0] + 4f, 0f);
        TooltipMakerAPI h2 = hdr.createUIElement(cols[2], 22f, false);
        h2.addPara("Host", MultiplayerMenuShared.COL_HEAD_TEXT, 2f);
        hdr.addUIElement(h2).inTL(cols[0] + cols[1] + 4f, 0f);
        t.addCustom(hdr, 12f);

        List<String[]> rows = MultiplayerMenuShared.buildModDiffRows(lobby, report);
        if (rows.isEmpty()) {
            t.addPara("Your enabled mods match the host's.", Misc.getPositiveHighlightColor(), 10f);
        } else {
            for (String[] r : rows) {
                CustomPanelAPI row = Global.getSettings().createCustom(iw - 12f, 24f, null);
                TooltipMakerAPI c0 = row.createUIElement(cols[0], 22f, false);
                c0.addPara(r[0], Misc.getTextColor(), 2f);
                row.addUIElement(c0).inTL(4f, 0f);
                TooltipMakerAPI c1 = row.createUIElement(cols[1], 22f, false);
                c1.addPara(r[1], "Missing".equals(r[1]) || "Not enabled".equals(r[1]) ? Misc.getNegativeHighlightColor() : Misc.getTextColor(), 2f);
                row.addUIElement(c1).inTL(cols[0] + 4f, 0f);
                TooltipMakerAPI c2 = row.createUIElement(cols[2], 22f, false);
                c2.addPara(r[2], "Not used".equals(r[2]) || "Not enabled".equals(r[2]) ? Misc.getGrayColor() : Misc.getPositiveHighlightColor(), 2f);
                row.addUIElement(c2).inTL(cols[0] + cols[1] + 4f, 0f);
                t.addCustom(row, 3f);
            }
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
