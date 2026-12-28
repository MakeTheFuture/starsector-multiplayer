package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.CoreInteractionListener;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.ui.PositionAPI;
import com.fs.starfarer.api.ui.ScrollPanelAPI;
import com.fs.starfarer.api.ui.UIComponentAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;

import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;

import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogOption;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogSnapshot;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.VoterEntry;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.ParagraphHighlight;

/**
 * 100% vanilla InteractionDialogPlugin rendered on Ride-Along peers whenever the Host opens
 * a station, planet, or NPC dialogue.
 *
 * Uses only Starsector's native TextPanelAPI, VisualPanelAPI, and OptionPanelAPI — zero custom
 * dialogue windows, zero GL draw calls. Clicking a native option sends DIALOG_SUGGEST
 * (authenticated peer + dialogEpoch) to the Host; Host renders inline [PlayerName] tags on the
 * live vanilla option and broadcasts DIALOG_SUGGEST_SYNC to every ride-along peer.
 *
 * When docked at a station/planet with a market, supports automatic entry into the live shared
 * Market trading screen via VisualPanelAPI.showCore(CoreUITabId.CARGO, ...) so every ride-along
 * player can view and participate in trading live.
 */
public final class RiderMirroredDialogPlugin implements InteractionDialogPlugin {
    public static final String OPTION_CLOSE_TEMPORARILY = "__mp_mirror_close_temp__";
    public static final String OPTION_OPEN_SHARED_MARKET = "__mp_mirror_open_shared_market__";

    private InteractionDialogAPI dialog;
    private DialogSnapshot currentSnapshot;
    private final Map<String, String> baseOptionLabels = new LinkedHashMap<String, String>();
    private final Map<String, String> activeSuggestionTags = new LinkedHashMap<String, String>();
    private final Map<String, List<VoterEntry>> activeSuggestionVoters = new LinkedHashMap<String, List<VoterEntry>>();
    private String localSelectedOptionId = null;
    private String localSelectedCommDirPersonId = null;
    private RiderCommDirectoryDelegate activeCommDirDelegate = null;
    private boolean sharedMarketCoreOpen = false;
    /** Tracks the last Host market-entry key auto-opened so switching to Fleet/Refit never yanks the Rider back. */
    private String autoEnteredMarketKey = "";
    private boolean layoutCaptured = false;
    private float originalTextHeight;
    private float originalYOffset;
    private float originalOptionsHeight;
    private final boolean readOnlySpectator;

    public RiderMirroredDialogPlugin(DialogSnapshot initialSnapshot) {
        this(initialSnapshot, false);
    }

    public RiderMirroredDialogPlugin(DialogSnapshot initialSnapshot, boolean readOnlySpectator) {
        this.currentSnapshot = initialSnapshot;
        this.readOnlySpectator = readOnlySpectator;
    }

    public boolean isReadOnlySpectator() {
        return readOnlySpectator;
    }

    public DialogSnapshot getCurrentSnapshot() {
        return currentSnapshot;
    }

    public boolean isSharedMarketCoreOpen() {
        return sharedMarketCoreOpen;
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        renderSnapshot(currentSnapshot);
        maybeAutoEnterHostMarket(currentSnapshot);
        syncCommDirectoryPopup(currentSnapshot);
    }

    /** Keeps a stepped-out rider's stored dialogue current without opening any screen. */
    void storeHiddenSnapshot(DialogSnapshot snapshot) {
        if (currentSnapshot == null || snapshot == null || currentSnapshot.epoch != snapshot.epoch) {
            localSelectedOptionId = null;
            localSelectedCommDirPersonId = null;
            activeSuggestionTags.clear();
            activeSuggestionVoters.clear();
        }
        currentSnapshot = snapshot;
    }

    void transferSuggestionTagsTo(RiderMirroredDialogPlugin target) {
        if (currentSnapshot == null || target.currentSnapshot == null
                || currentSnapshot.epoch != target.currentSnapshot.epoch) return;
        target.localSelectedOptionId = localSelectedOptionId;
        target.localSelectedCommDirPersonId = localSelectedCommDirPersonId;
        target.activeSuggestionTags.putAll(activeSuggestionTags);
        target.activeSuggestionVoters.putAll(activeSuggestionVoters);
    }

    public void applySnapshot(DialogSnapshot snapshot) {
        boolean sameEpoch = (this.currentSnapshot != null && snapshot != null
                && this.currentSnapshot.epoch == snapshot.epoch);
        this.currentSnapshot = snapshot;
        if (snapshot == null || !snapshot.active) {
            sharedMarketCoreOpen = false;
            autoEnteredMarketKey = "";
            if (activeCommDirDelegate != null) {
                RiderCommDirectoryDelegate toClose = activeCommDirDelegate;
                activeCommDirDelegate = null;
                localSelectedCommDirPersonId = null;
                toClose.dismissFromHost();
            }
            if (dialog != null) {
                dialog.dismiss();
            }
            return;
        }
        if (!sameEpoch) {
            this.localSelectedOptionId = null;
            this.localSelectedCommDirPersonId = null;
            this.activeSuggestionTags.clear();
            this.activeSuggestionVoters.clear();
            renderSnapshot(snapshot);
        }
        maybeAutoEnterHostMarket(snapshot);
        syncCommDirectoryPopup(snapshot);
    }

    /**
     * Edge-triggered auto-entry into the Host's station market: opens CoreUITabId.CARGO once when
     * the Host enters a market, and resets only when the Host leaves the market. Switching to
     * Fleet, Refit, Character, etc. while the Host remains in the market never yanks the Rider back.
     */
    boolean maybeAutoEnterHostMarket(DialogSnapshot snapshot) {
        if (readOnlySpectator) return false;
        if (snapshot == null || !snapshot.active || !snapshot.isMarketScreenOpen()) {
            autoEnteredMarketKey = "";
            return false;
        }
        if (LiveCombatGame.isLaunchOrCombatJoinActive()) return false;
        String key = snapshot.getDialogSessionId() + ":" + snapshot.marketId;
        if (key.equals(autoEnteredMarketKey)) return false;
        autoEnteredMarketKey = key;
        if (sharedMarketCoreOpen) return false;
        return openSharedMarketScreen(Global.getSector(), snapshot.marketId, snapshot.activeSubmarketId);
    }

    public void applySuggestionTags(int epoch, Map<String, String> tagsByOptionId) {
        applySuggestionVoters(epoch, tagsByOptionId, null);
    }

    /** Updates inline [PlayerName] tags with per-player colors and Comm Directory portrait marks. */
    public void applySuggestionVoters(int epoch, Map<String, String> tagsByOptionId,
            Map<String, List<VoterEntry>> votersByOptionId) {
        if (currentSnapshot == null || epoch != currentSnapshot.epoch) return;
        activeSuggestionTags.clear();
        if (tagsByOptionId != null) {
            activeSuggestionTags.putAll(tagsByOptionId);
        }
        activeSuggestionVoters.clear();
        if (votersByOptionId != null) {
            activeSuggestionVoters.putAll(votersByOptionId);
        }
        if (dialog != null && dialog.getOptionPanel() != null) {
            OptionPanelAPI opts = dialog.getOptionPanel();
            for (Map.Entry<String, String> e : baseOptionLabels.entrySet()) {
                String optId = e.getKey();
                String base = e.getValue();
                if (!opts.hasOption(optId)) continue;
                String tag = activeSuggestionTags.get(optId);
                String label = (tag == null || tag.isEmpty()) ? base : (base + " [" + tag + "]");
                opts.setOptionText(label, optId);
                VanillaScreenRefreshBridge.applyOptionVoteHighlights(
                        dialog, optId, activeSuggestionVoters.get(optId));
            }
        }
        if (activeCommDirDelegate != null && !activeCommDirDelegate.isDismissed()) {
            activeCommDirDelegate.updateVotes(activeSuggestionVoters, localSelectedCommDirPersonId);
        }
    }

    private void updateDialogVisual(DialogSnapshot snap) {
        if (dialog == null || dialog.getVisualPanel() == null || snap == null) return;
        try {
            if ("person".equals(snap.getVisualKind())) {
                updateActivePersonVisual(snap);
                return;
            }
            if ("fleet".equals(snap.getVisualKind()) && Global.getSector() != null) {
                SectorAPI sector = Global.getSector();
                CampaignFleetAPI pf = sector.getPlayerFleet();
                CampaignFleetAPI enemy = null;
                if (!snap.entityId.isEmpty()) {
                    enemy = NpcMirrorController.get().findMirror(snap.entityId);
                    if (enemy == null) {
                        SectorEntityToken raw = sector.getEntityById(snap.entityId);
                        if (raw instanceof CampaignFleetAPI && raw.isAlive() && !raw.isExpired()
                                && raw.getContainingLocation() == sector.getCurrentLocation()
                                && !((CampaignFleetAPI) raw).isHidden()) {
                            enemy = (CampaignFleetAPI) raw;
                        }
                    }
                }
                if (pf != null && enemy != null) {
                    String enemyTitle = !snap.entityName.isEmpty() ? snap.entityName : enemy.getNameWithFaction();
                    dialog.getVisualPanel().showFleetInfo("Your forces", pf, enemyTitle, enemy, null);
                    return;
                }
            } else if ("large_planet".equals(snap.getVisualKind()) && Global.getSector() != null && !snap.entityId.isEmpty()) {
                SectorEntityToken ent = Global.getSector().getEntityById(snap.entityId);
                if (ent != null) {
                    dialog.getVisualPanel().showLargePlanet(ent);
                    return;
                }
            } else if ("planet".equals(snap.getVisualKind()) && Global.getSector() != null && !snap.entityId.isEmpty()) {
                SectorEntityToken ent = Global.getSector().getEntityById(snap.entityId);
                if (ent instanceof PlanetAPI) {
                    dialog.getVisualPanel().showPlanetInfo((PlanetAPI) ent);
                    if (!snap.activePersonId.isEmpty() || !snap.activePersonPortrait.isEmpty()) {
                        updateActivePersonVisual(snap);
                    }
                    return;
                }
            } else if ("entity".equals(snap.getVisualKind()) && Global.getSector() != null && !snap.entityId.isEmpty()) {
                SectorEntityToken ent = Global.getSector().getEntityById(snap.entityId);
                if (ent != null) {
                    if (ent.getCustomInteractionDialogImageVisual() != null) {
                        dialog.getVisualPanel().showImageVisual(ent.getCustomInteractionDialogImageVisual());
                    } else if (ent.getMarket() != null && ent.getMarket().getPlanetEntity() != null) {
                        dialog.getVisualPanel().showPlanetInfo(ent.getMarket().getPlanetEntity());
                    }
                    if (!snap.activePersonId.isEmpty() || !snap.activePersonPortrait.isEmpty()) {
                        updateActivePersonVisual(snap);
                    }
                    return;
                }
            }
        } catch (RuntimeException e) {
            MpTestMode.onCaughtError("rider-dialog-visual", e);
        }
        updateActivePersonVisual(snap);
    }

    private void updateActivePersonVisual(DialogSnapshot snap) {
        if (dialog == null || dialog.getVisualPanel() == null || snap == null) return;
        if (snap.activePersonId.isEmpty() && snap.activePersonPortrait.isEmpty()) return;
        PersonAPI person = null;
        if (Global.getSector() != null && !snap.activePersonId.isEmpty()) {
            person = Global.getSector().getImportantPeople().getPerson(snap.activePersonId);
            if (person == null && !snap.marketId.isEmpty()
                    && Global.getSector().getEconomy() != null
                    && Global.getSector().getEconomy().getMarket(snap.marketId) != null
                    && Global.getSector().getEconomy().getMarket(snap.marketId).getCommDirectory() != null) {
                com.fs.starfarer.api.campaign.CommDirectoryEntryAPI entry =
                        Global.getSector().getEconomy().getMarket(snap.marketId)
                                .getCommDirectory().getEntryForPerson(snap.activePersonId);
                if (entry != null && entry.getEntryData() instanceof PersonAPI) {
                    person = (PersonAPI) entry.getEntryData();
                }
            }
        }
        if (person == null && Global.getFactory() != null && !snap.activePersonPortrait.isEmpty()) {
            person = Global.getFactory().createPerson();
            if (!snap.activePersonName.isEmpty()) {
                person.getName().setFirst(snap.activePersonName);
                person.getName().setLast("");
            }
            person.setPortraitSprite(snap.activePersonPortrait);
            if (!snap.getActivePersonRank().isEmpty()) {
                person.setRankId(snap.getActivePersonRank());
            }
            if (!snap.getActivePersonPost().isEmpty()) {
                person.setPostId(snap.getActivePersonPost());
            }
            if (!snap.getActivePersonFactionId().isEmpty()) {
                person.setFaction(snap.getActivePersonFactionId());
            }
        }
        if (person != null) {
            dialog.getVisualPanel().showPersonInfo(person, snap.isPersonMinimalMode(), snap.isPersonWithRelBar());
        }
    }

    /** Replays scraped inline highlight spans and colors onto a mirrored Rider TextPanelAPI LabelAPI. */
    static void applyParagraphHighlights(com.fs.starfarer.api.ui.LabelAPI lbl, String para,
            List<ParagraphHighlight> spans) {
        if (lbl == null || para == null || spans == null || spans.isEmpty()) return;
        try {
            if (spans.size() == 1) {
                ParagraphHighlight h = spans.get(0);
                if (h != null && h.start >= 0 && h.end > h.start && h.end <= para.length()) {
                    lbl.setHighlight(h.start, h.end);
                    lbl.setHighlightColor(h.colorRgb != 0 ? new Color(h.colorRgb) : safeHighlightColor());
                }
                return;
            }
            List<String> subs = new java.util.ArrayList<String>(spans.size());
            List<Color> cols = new java.util.ArrayList<Color>(spans.size());
            for (ParagraphHighlight h : spans) {
                if (h == null || h.start < 0 || h.end <= h.start || h.end > para.length()) continue;
                String sub = para.substring(h.start, h.end);
                if (sub.trim().isEmpty()) continue;
                subs.add(sub);
                cols.add(h.colorRgb != 0 ? new Color(h.colorRgb) : safeHighlightColor());
            }
            if (!subs.isEmpty()) {
                lbl.setHighlight(subs.toArray(new String[subs.size()]));
                lbl.setHighlightColors(cols.toArray(new Color[cols.size()]));
            }
        } catch (RuntimeException ex) {
            Global.getLogger(RiderMirroredDialogPlugin.class).debug("Multiplayer: applyParagraphHighlights failed: " + ex);
        }
    }

    private void syncCommDirectoryPopup(final DialogSnapshot snap) {
        if (dialog == null || snap == null) return;
        if (snap.commDirOpen) {
            if (activeCommDirDelegate == null || activeCommDirDelegate.isDismissed()) {
                String titleMarket = !snap.entityName.isEmpty() ? snap.entityName : "Station";
                activeCommDirDelegate = new RiderCommDirectoryDelegate(
                        titleMarket,
                        snap.commDirEntries,
                        activeSuggestionVoters,
                        localSelectedCommDirPersonId,
                        new RiderCommDirectoryDelegate.ContactClickListener() {
                            @Override
                            public void onContactClicked(String personId) {
                                handleCommDirContactClick(personId);
                            }
                        },
                        new RiderCommDirectoryDelegate.DismissListener() {
                            @Override
                            public void onDismissed(boolean byHost) {
                                activeCommDirDelegate = null;
                            }
                        });
                dialog.showCustomDialog(
                        RiderCommDirectoryDelegate.DIALOG_WIDTH,
                        RiderCommDirectoryDelegate.DIALOG_HEIGHT,
                        activeCommDirDelegate);
            } else {
                activeCommDirDelegate.updateVotes(activeSuggestionVoters, localSelectedCommDirPersonId);
            }
        } else if (activeCommDirDelegate != null) {
            RiderCommDirectoryDelegate toClose = activeCommDirDelegate;
            activeCommDirDelegate = null;
            localSelectedCommDirPersonId = null;
            toClose.dismissFromHost();
        }
    }

    private void handleCommDirContactClick(String personId) {
        if (currentSnapshot == null || personId == null || personId.isEmpty()) return;
        boolean clearing = personId.equals(localSelectedCommDirPersonId);
        localSelectedCommDirPersonId = clearing ? null : personId;
        String optId = SharedScreenSyncProtocol.COMM_DIR_OPTION_PREFIX + personId;

        MultiplayerSession session = MultiplayerSession.get();
        String myName = MultiplayerSession.localPlayerDisplayName();
        if (myName == null || myName.isEmpty()) myName = "Player";
        session.send(SharedScreenSyncProtocol.buildDialogSuggest(
                currentSnapshot.epoch, optId, myName, clearing));
        if (activeCommDirDelegate != null && !activeCommDirDelegate.isDismissed()) {
            activeCommDirDelegate.updateVotes(activeSuggestionVoters, localSelectedCommDirPersonId);
        }
    }

    /**
     * Opens Starsector's native Market / Cargo trading screen inside this mirrored station dialogue
     * and selects the Host's active submarket when available.
     */
    public boolean openSharedMarketScreen(SectorAPI sector, String marketId, String submarketId) {
        if (dialog == null || dialog.getVisualPanel() == null || sector == null) return false;
        if (LiveCombatGame.isLaunchOrCombatJoinActive()) return false;
        if (readOnlySpectator || currentSnapshot == null || !currentSnapshot.offersMarketInteraction()
                || marketId == null || !marketId.equals(currentSnapshot.marketId)) {
            org.apache.log4j.Logger.getLogger(RiderMirroredDialogPlugin.class).warn(
                    "Multiplayer [SECURITY]: rejected market open outside an available Host market dialogue");
            return false;
        }

        SectorEntityToken marketEntity = resolveMarketEntity(sector, marketId);
        if (marketEntity == null) return false;

        sharedMarketCoreOpen = true;
        dialog.getVisualPanel().showCore(CoreUITabId.CARGO, marketEntity,
                CampaignUIAPI.CoreUITradeMode.OPEN, new CoreInteractionListener() {
                    @Override
                    public void coreUIDismissed() {
                        sharedMarketCoreOpen = false;
                    }
                });

        if (submarketId != null && !submarketId.isEmpty() && marketEntity.getMarket() != null) {
            SubmarketAPI sub = marketEntity.getMarket().getSubmarket(submarketId);
            if (sub != null && sector.getCampaignUI() != null) {
                VanillaScreenRefreshBridge.selectSubmarket(sector.getCampaignUI(), sub);
            }
        }
        return true;
    }

    private SectorEntityToken resolveMarketEntity(SectorAPI sector, String marketId) {
        if (sector == null) return null;
        if (marketId != null && !marketId.isEmpty() && sector.getEconomy() != null) {
            MarketAPI m = sector.getEconomy().getMarket(marketId);
            if (m != null && m.getPrimaryEntity() != null) {
                return m.getPrimaryEntity();
            }
        }
        if (currentSnapshot != null && !currentSnapshot.entityId.isEmpty()) {
            SectorEntityToken ent = sector.getEntityById(currentSnapshot.entityId);
            if (ent != null) return ent;
        }
        return dialog != null ? dialog.getInteractionTarget() : null;
    }

    private void renderSnapshot(DialogSnapshot snap) {
        if (dialog == null || snap == null) return;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();
        baseOptionLabels.clear();

        updateDialogVisual(snap);
        if (!snap.activePersonName.isEmpty()) {
            text.addPara(snap.activePersonName, safeHighlightColor());
        } else if (!snap.entityName.isEmpty()) {
            text.addPara(snap.entityName, safeHighlightColor());
        }
        List<Integer> pColors = snap.getParagraphColors();
        List<List<ParagraphHighlight>> pHighlights = snap.getParagraphHighlights();
        for (int i = 0; i < snap.paragraphs.size(); i++) {
            String para = snap.paragraphs.get(i);
            if (para == null || para.isEmpty()) continue;
            int rgb = (pColors != null && i < pColors.size() && pColors.get(i) != null)
                    ? pColors.get(i).intValue() : 0;
            com.fs.starfarer.api.ui.LabelAPI lbl = (rgb != 0)
                    ? text.addPara(para, new Color(rgb))
                    : text.addPara(para);
            if (lbl != null && pHighlights != null && i < pHighlights.size()) {
                applyParagraphHighlights(lbl, para, pHighlights.get(i));
            }
        }
        if (readOnlySpectator) {
            text.addPara("Spectating (Read-Only) - watching the Host's conversation. Press Esc to step out.",
                    safeGrayColor());
        } else {
            text.addPara("Click an option below to suggest it to the Host. The Host makes the final choice.",
                    safeGrayColor());
        }

        String prompt = readOnlySpectator
                ? "Spectating (Read-Only)"
                : (snap.prompt.isEmpty() ? "Suggest a response to the Host" : snap.prompt);
        dialog.setPromptText(prompt);

        for (DialogOption opt : snap.options) {
            if (opt.id.isEmpty()) continue;
            baseOptionLabels.put(opt.id, opt.baseLabel);
            String tag = activeSuggestionTags.get(opt.id);
            String label = (tag == null || tag.isEmpty()) ? opt.baseLabel : (opt.baseLabel + " [" + tag + "]");
            Color optColor = null;
            if (opt.colorRgb != 0) {
                optColor = new Color(opt.colorRgb);
            } else if (opt.storyPoint) {
                try { optColor = Misc.getStoryOptionColor(); } catch (RuntimeException e) { optColor = safeHighlightColor(); }
            }
            String tip = (opt.tooltip != null && !opt.tooltip.isEmpty()) ? opt.tooltip : null;
            if (readOnlySpectator) {
                tip = (tip == null) ? "Spectating (Read-Only)" : (tip + " (Spectating - Read-Only)");
            }
            if (optColor != null) {
                opts.addOption(label, opt.id, optColor, tip);
            } else if (tip != null) {
                opts.addOption(label, opt.id, tip);
            } else {
                opts.addOption(label, opt.id);
            }
            if (readOnlySpectator || !opt.enabled) {
                opts.setEnabled(opt.id, false);
            }
            List<VoterEntry> voters = activeSuggestionVoters.get(opt.id);
            if (voters != null && !voters.isEmpty()) {
                VanillaScreenRefreshBridge.applyOptionVoteHighlights(dialog, opt.id, voters);
            }
        }
        int rendered = baseOptionLabels.size();
        // Keep the mod-added station market entry option clearly tagged at the bottom so Riders
        // can enter the station market before the Host enters it or finishes the dialogue.
        if (!readOnlySpectator && snap.offersMarketInteraction()) {
            opts.addOption("[Multiplayer] Open Station Market", OPTION_OPEN_SHARED_MARKET,
                    safeHighlightColor(),
                    "Opens this station's live shared market screen alongside the Host and other riders.");
            rendered++;
        }
        // Vanilla stores the Escape callback without rendering an option row.
        dialog.setOptionOnEscape("", OPTION_CLOSE_TEMPORARILY);
        fitOptionsAboveBottomBar(opts, rendered);
    }

    /**
     * Vanilla fixes the option scroller's height when the dialogue is created.
     * Shorten the centered text panel while keeping its top edge fixed, and give
     * the freed space to the option scroller so every option stays above the bottom bar.
     */
    private void fitOptionsAboveBottomBar(OptionPanelAPI opts, int rendered) {
        if (!(opts instanceof UIComponentAPI)) return;
        UIComponentAPI options = (UIComponentAPI) opts;
        UIPanelAPI parent = options.getParent();
        for (int depth = 0; parent != null && depth < 4; depth++) {
            if (parent instanceof ScrollPanelAPI) break;
            parent = parent.getParent();
        }
        if (!(parent instanceof ScrollPanelAPI)) return;
        PositionAPI scroller = parent.getPosition();
        if (scroller == null) return;
        if (!layoutCaptured) {
            originalTextHeight = dialog.getTextHeight();
            originalYOffset = dialog.getYOffset();
            originalOptionsHeight = scroller.getHeight();
            layoutCaptured = true;
        }
        float rowHeight = 29f;
        float needed = rendered * rowHeight;
        for (Object child : options instanceof UIPanelAPI
                ? ((UIPanelAPI) options).getChildrenCopy2() : java.util.Collections.<UIComponentAPI>emptyList()) {
            if (child instanceof com.fs.starfarer.api.ui.ButtonAPI) {
                float h = ((UIComponentAPI) child).getHeight();
                if (h > rowHeight) rowHeight = h;
            }
        }
        needed = Math.max(needed, rendered * rowHeight);
        if (options.getHeight() > needed) needed = options.getHeight();

        float extra = Math.max(0f, needed - originalOptionsHeight);
        float screenHeight = Global.getSettings() != null ? Global.getSettings().getScreenHeight() : 0f;
        float minTextHeight = screenHeight > 0f ? Math.min(originalTextHeight, Math.max(100f, screenHeight * 0.15f))
                : Math.min(originalTextHeight, 100f);
        extra = Math.min(extra, Math.max(0f, originalTextHeight - minTextHeight));

        dialog.setTextHeight(originalTextHeight - extra);
        dialog.setYOffset(originalYOffset + extra / 2f);
        scroller.setHeight(originalOptionsHeight + extra);
        scroller.recompute();
    }

    private static Color safeHighlightColor() {
        return Global.getSettings() != null ? Misc.getHighlightColor() : new Color(255, 210, 100);
    }

    private static Color safeGrayColor() {
        return Global.getSettings() != null ? Misc.getGrayColor() : new Color(170, 175, 185);
    }

    public boolean isCommDirectoryOpen() {
        return activeCommDirDelegate != null && !activeCommDirDelegate.isDismissed();
    }

    /** Hides this mirrored dialogue locally without sending a vote to the Host. */
    public void stepOutTemporarily() {
        sharedMarketCoreOpen = false;
        SharedScreenSyncController.get().onRiderStepOut(this);
        if (activeCommDirDelegate != null) {
            RiderCommDirectoryDelegate toClose = activeCommDirDelegate;
            activeCommDirDelegate = null;
            toClose.dismissFromHost();
        }
        if (dialog != null) dialog.dismiss();
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (optionData == null || currentSnapshot == null) return;
        String optId = String.valueOf(optionData);
        if (OPTION_CLOSE_TEMPORARILY.equals(optId)) {
            stepOutTemporarily();
            return;
        }
        if (readOnlySpectator) {
            return;
        }
        if (OPTION_OPEN_SHARED_MARKET.equals(optId)) {
            if (!currentSnapshot.offersMarketInteraction()) return;
            openSharedMarketScreen(Global.getSector(), currentSnapshot.marketId, currentSnapshot.activeSubmarketId);
            return;
        }
        if (!baseOptionLabels.containsKey(optId)) return;

        boolean clearing = optId.equals(localSelectedOptionId);
        localSelectedOptionId = clearing ? null : optId;

        MultiplayerSession session = MultiplayerSession.get();
        String myName = MultiplayerSession.localPlayerDisplayName();
        if (myName == null || myName.isEmpty()) myName = "Player";
        session.send(SharedScreenSyncProtocol.buildDialogSuggest(
                currentSnapshot.epoch, optId, myName, clearing));
        if (activeCommDirDelegate != null && !activeCommDirDelegate.isDismissed()) {
            activeCommDirDelegate.updateVotes(activeSuggestionVoters, localSelectedCommDirPersonId);
        }
    }

    @Override
    public void optionMousedOver(String optionText, Object optionData) {}

    @Override
    public void advance(float amount) {}

    @Override
    public void backFromEngagement(EngagementResultAPI battleResult) {}

    @Override
    public Object getContext() {
        return null;
    }

    @Override
    public Map<String, MemoryAPI> getMemoryMap() {
        return null;
    }
}
