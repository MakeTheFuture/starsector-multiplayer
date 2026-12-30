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
    private RiderNativeCommDirectory nativeCommDir = null;
    private boolean sharedMarketCoreOpen = false;
    /** Tracks the last Host market-entry key auto-opened so switching to Fleet/Refit never yanks the Rider back. */
    private String autoEnteredMarketKey = "";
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
            if (nativeCommDir != null) localSelectedCommDirPersonId = null;
            closeNativeCommDir();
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
        if (nativeCommDir != null) {
            nativeCommDir.updateVotes(activeSuggestionVoters);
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
                com.makethefuture.multiplayer.net.CombatProtocol.Aftermath aftermath =
                        LiveCombatController.get().getLastBattleAftermathForEnemy(snap.entityId);
                if (pf != null && enemy == null && aftermath != null && aftermath.enemyDefeated
                        && Global.getFactory() != null) {
                    try {
                        String fallbackTitle = !snap.entityName.isEmpty() ? snap.entityName : "Enemy Fleet";
                        enemy = Global.getFactory().createEmptyFleet("neutral", fallbackTitle, true);
                    } catch (RuntimeException ex) { DiagnosticLog.warn(RiderMirroredDialogPlugin.class, "creating defeated fleet visual", ex); }
                }
                if (pf != null && enemy != null) {
                    String enemyTitle = !snap.entityName.isEmpty() ? snap.entityName : enemy.getNameWithFaction();
                    com.fs.starfarer.api.campaign.FleetEncounterContextPlugin mirroredCtx =
                            BattleSummaryReconciler.buildMirroredEncounterContext(aftermath, pf, enemy);
                    dialog.getVisualPanel().showFleetInfo("Your forces", pf, enemyTitle, enemy, mirroredCtx);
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
                    updateActivePersonVisual(snap);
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
                    updateActivePersonVisual(snap);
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
        if (snap.activePersonId.isEmpty() && snap.activePersonPortrait.isEmpty()
                && snap.activePersonName.isEmpty()) return;
        if (!SharedScreenSyncProtocol.isSafeDialogPortrait(snap.activePersonPortrait)) {
            Global.getLogger(RiderMirroredDialogPlugin.class).warn(
                    "Multiplayer: rejected invalid mirrored dialogue portrait");
            return;
        }
        SectorAPI sector = Global.getSector();
        PersonAPI local = null;
        if (sector != null && !snap.activePersonId.isEmpty()) {
            if (sector.getImportantPeople() != null) {
                local = sector.getImportantPeople().getPerson(snap.activePersonId);
            }
            if (local == null && !snap.marketId.isEmpty() && sector.getEconomy() != null) {
                MarketAPI market = sector.getEconomy().getMarket(snap.marketId);
                if (market != null && market.getCommDirectory() != null) {
                    com.fs.starfarer.api.campaign.CommDirectoryEntryAPI entry =
                            market.getCommDirectory().getEntryForPerson(snap.activePersonId);
                    if (entry != null && entry.getEntryData() instanceof PersonAPI) {
                        local = (PersonAPI) entry.getEntryData();
                    }
                }
            }
        }

        String factionId = snap.getActivePersonFactionId();
        if (!factionId.isEmpty() && sector != null && sector.getFaction(factionId) == null) {
            Global.getLogger(RiderMirroredDialogPlugin.class).warn(
                    "Multiplayer: mirrored dialogue references an unknown faction");
            factionId = "";
        }

        if (snap.hasActivePersonRel() && local != null && local.getRelToPlayer() != null) {
            local.getRelToPlayer().setRel(snap.getActivePersonRel());
        }

        PersonAPI person = null;
        if (local != null && matchesHostPerson(local, snap, factionId)) {
            person = local;
        } else if (Global.getFactory() != null) {
            // Use a detached display person: the Host controls the mirrored visual,
            // and a remote snapshot must never rewrite the Rider's campaign characters.
            person = Global.getFactory().createPerson();
            if (person != null) {
                com.fs.starfarer.api.characters.FullName.Gender gender =
                        local != null && local.getGender() != null ? local.getGender()
                                : com.fs.starfarer.api.characters.FullName.Gender.ANY;
                person.setName(new com.fs.starfarer.api.characters.FullName(snap.activePersonName, "", gender));
                person.setPortraitSprite(snap.activePersonPortrait);
                person.setRankId(snap.getActivePersonRank().isEmpty() ? null : snap.getActivePersonRank());
                person.setPostId(snap.getActivePersonPost().isEmpty() ? null : snap.getActivePersonPost());
                if (!factionId.isEmpty()) {
                    person.setFaction(factionId);
                } else if (local != null && local.getFaction() != null && local.getFaction().getId() != null) {
                    person.setFaction(local.getFaction().getId());
                }
                if (person.getRelToPlayer() != null) {
                    if (snap.hasActivePersonRel()) {
                        person.getRelToPlayer().setRel(snap.getActivePersonRel());
                    } else if (local != null && local.getRelToPlayer() != null) {
                        person.getRelToPlayer().setRel(local.getRelToPlayer().getRel());
                    }
                }
            }
        }
        if (person != null) {
            if (snap.hasActivePersonRel() && person.getRelToPlayer() != null) {
                person.getRelToPlayer().setRel(snap.getActivePersonRel());
            }
            dialog.getVisualPanel().showPersonInfo(person, snap.isPersonMinimalMode(), snap.isPersonWithRelBar());
        }
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    private static boolean matchesHostPerson(PersonAPI local, DialogSnapshot snap, String factionId) {
        String localFaction = local.getFaction() != null ? nz(local.getFaction().getId()) : "";
        return nz(local.getNameString()).equals(snap.activePersonName)
                && nz(HumanPortraitBadgeController.unwrapOriginalPath(local.getPortraitSprite()))
                        .equals(snap.activePersonPortrait)
                && nz(local.getRankId()).equals(snap.getActivePersonRank())
                && nz(local.getPostId()).equals(snap.getActivePersonPost())
                && (factionId.isEmpty() || localFaction.equals(factionId));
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

    private void syncCommDirPersonReputations(DialogSnapshot snap) {
        if (snap == null || snap.commDirEntries == null || snap.commDirEntries.isEmpty()) return;
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        MarketAPI market = (!snap.marketId.isEmpty() && sector.getEconomy() != null)
                ? sector.getEconomy().getMarket(snap.marketId) : null;
        for (SharedScreenSyncProtocol.CommDirEntrySnapshot entry : snap.commDirEntries) {
            if (entry == null || entry.personId.isEmpty() || !entry.hasRelToPlayer) continue;
            PersonAPI local = null;
            if (sector.getImportantPeople() != null) {
                local = sector.getImportantPeople().getPerson(entry.personId);
            }
            if (local == null && market != null && market.getCommDirectory() != null) {
                com.fs.starfarer.api.campaign.CommDirectoryEntryAPI cdEntry =
                        market.getCommDirectory().getEntryForPerson(entry.personId);
                if (cdEntry != null && cdEntry.getEntryData() instanceof PersonAPI) {
                    local = (PersonAPI) cdEntry.getEntryData();
                }
            }
            if (local != null && local.getRelToPlayer() != null) {
                local.getRelToPlayer().setRel(entry.relToPlayer);
            }
        }
    }

    private void closeNativeCommDir() {
        if (nativeCommDir == null) return;
        RiderNativeCommDirectory closing = nativeCommDir;
        nativeCommDir = null;
        closing.dismissFromHost();
    }

    private void syncCommDirectoryPopup(final DialogSnapshot snap) {
        if (dialog == null || snap == null) return;
        syncCommDirPersonReputations(snap);
        if (snap.commDirOpen) {
            if (nativeCommDir != null && !nativeCommDir.matchesMarket(snap)) {
                closeNativeCommDir();
                localSelectedCommDirPersonId = null;
            }
            if (nativeCommDir == null) {
                nativeCommDir = new RiderNativeCommDirectory(new RiderNativeCommDirectory.ClickHandler() {
                    @Override
                    public void onContactClicked(String personId) {
                        handleCommDirContactClick(personId);
                    }
                });
                nativeCommDir.begin(dialog, snap, activeSuggestionVoters);
            } else {
                nativeCommDir.update(snap, activeSuggestionVoters);
            }
        } else {
            if (nativeCommDir != null) localSelectedCommDirPersonId = null;
            closeNativeCommDir();
        }
    }

    private void handleCommDirContactClick(String personId) {
        if (readOnlySpectator || MultiplayerSession.get().isLocalSpectator()) return;
        if (nativeCommDir == null || !nativeCommDir.isVotingEnabled()) return;
        if (currentSnapshot == null || personId == null || personId.isEmpty()) return;
        boolean clearing = personId.equals(localSelectedCommDirPersonId);
        localSelectedCommDirPersonId = clearing ? null : personId;
        String optId = SharedScreenSyncProtocol.COMM_DIR_OPTION_PREFIX + personId;

        MultiplayerSession session = MultiplayerSession.get();
        String myName = MultiplayerSession.localPlayerDisplayName();
        if (myName == null || myName.isEmpty()) myName = "Player";
        session.send(SharedScreenSyncProtocol.buildDialogSuggest(
                currentSnapshot.epoch, optId, myName, clearing));
        if (nativeCommDir != null) {
            nativeCommDir.updateVotes(activeSuggestionVoters);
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
        dialog.setPromptText(snap.prompt);

        int optionIndex = 0;
        for (DialogOption opt : snap.options) {
            if (optionIndex++ >= SharedScreenSyncProtocol.MAX_OPTIONS) break;
            if (opt == null || opt.id.isEmpty()
                    || OPTION_CLOSE_TEMPORARILY.equals(opt.id)
                    || OPTION_OPEN_SHARED_MARKET.equals(opt.id)) continue;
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
        // Every dialogue that offers market interaction gets the same tagged entry option, regardless of
        // entity type, so Riders can enter before the Host enters it or finishes the dialogue.
        if (!readOnlySpectator && snap.offersMarketInteraction()) {
            opts.addOption("[Multiplayer] Open Market", OPTION_OPEN_SHARED_MARKET,
                    safeHighlightColor(),
                    "Opens this location's live shared market screen alongside the Host and other riders.");
            rendered++;
        }
        // Vanilla stores the Escape callback without rendering an option row.
        dialog.setOptionOnEscape("", OPTION_CLOSE_TEMPORARILY);
        syncNativeOptionScrolling(opts, rendered);
    }

    /**
     * Vanilla creates a fixed-height option scroller below the text and prompt.
     * Keep that layout and let the native scroller handle lists longer than its viewport.
     */
    private void syncNativeOptionScrolling(OptionPanelAPI opts, int rendered) {
        if (!(opts instanceof UIComponentAPI)) return;
        UIComponentAPI options = (UIComponentAPI) opts;
        UIPanelAPI parent = options.getParent();
        for (int depth = 0; parent != null && depth < 4; depth++) {
            if (parent instanceof ScrollPanelAPI) break;
            parent = parent.getParent();
        }
        if (!(parent instanceof ScrollPanelAPI)) return;
        ScrollPanelAPI scroller = (ScrollPanelAPI) parent;
        float contentHeight = options.getHeight();
        if (!(contentHeight > 0f) || Float.isInfinite(contentHeight)) {
            contentHeight = rendered * 29f;
        }
        float contentWidth = options.getWidth();
        if (!(contentWidth > 0f) || Float.isInfinite(contentWidth)) {
            contentWidth = 800f;
        }
        scroller.setContentSize(contentWidth, contentHeight);
        scroller.resetOffset();
    }

    private static Color safeHighlightColor() {
        return Global.getSettings() != null ? Misc.getHighlightColor() : new Color(255, 210, 100);
    }

    public boolean isCommDirectoryOpen() {
        return nativeCommDir != null && nativeCommDir.stillShowing();
    }

    /** Cleanly tears down any open mirrored Comm Directory popup first, then this mirrored dialog, on disconnect. */
    public void dismissForDisconnect() {
        boolean hadMarketCore = sharedMarketCoreOpen;
        sharedMarketCoreOpen = false;
        localSelectedCommDirPersonId = null;
        closeNativeCommDir();
        InteractionDialogAPI dlg = dialog;
        dialog = null;
        currentSnapshot = null;
        if (dlg != null) {
            if (hadMarketCore && dlg.getVisualPanel() != null) {
                try { dlg.getVisualPanel().closeCoreUI(); } catch (RuntimeException e) { Global.getLogger(RiderMirroredDialogPlugin.class).debug("Multiplayer: ignored error closing mirrored market core UI", e); }
            }
            try { dlg.dismiss(); } catch (RuntimeException e) { Global.getLogger(RiderMirroredDialogPlugin.class).debug("Multiplayer: ignored error dismissing mirrored dialog", e); }
        }
    }

    /** Hides this mirrored dialogue locally without sending a vote to the Host. */
    public void stepOutTemporarily() {
        sharedMarketCoreOpen = false;
        SharedScreenSyncController.get().onRiderStepOut(this);
        closeNativeCommDir();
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
        if (readOnlySpectator || MultiplayerSession.get().isLocalSpectator()) {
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
        if (nativeCommDir != null) {
            nativeCommDir.updateVotes(activeSuggestionVoters);
        }
    }

    @Override
    public void optionMousedOver(String optionText, Object optionData) {}

    @Override
    public void advance(float amount) {
        if (nativeCommDir != null) nativeCommDir.advance(currentSnapshot, activeSuggestionVoters);
    }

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
