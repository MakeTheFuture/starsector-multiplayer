package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.awt.Color;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.PlanetAPI;
import com.fs.starfarer.api.campaign.StoryPointActionDelegate;
import com.fs.starfarer.api.util.Misc;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.ui.ButtonAPI;

import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogOption;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogSnapshot;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.CommDirEntrySnapshot;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogueMirrorState;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.VoterEntry;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.ParagraphHighlight;

/**
 * Bytecode-verified Host-side bridge for scraping live InteractionDialogAPI state
 * (TextPanelAPI paragraphs + OptionPanelAPI options, enabled states, tooltips, and real
 * optionData objects including Enums) and writing [PlayerName] vote tags back onto the
 * Host's live OptionPanelAPI without duplicating tags or triggering self-scrape loops.
 *
 * Uses 100% public MethodHandles and Starsector API interfaces (zero java.lang.reflect).
 */
public final class HostDialogMirrorBridge {
    private static final Logger log = Logger.getLogger(HostDialogMirrorBridge.class);
    private static final MethodHandles.Lookup PUBLIC_LOOKUP = MethodHandles.publicLookup();

    public static final class ScrapedOption {
        public final String id;
        public final Object optionData;
        public final String baseLabel;
        public final String wireLabel;
        public final boolean enabled;
        public final String baseTooltip;
        public final int colorRgb;
        public final boolean storyPoint;

        public ScrapedOption(String id, Object optionData, String baseLabel, boolean enabled, String baseTooltip) {
            this(id, optionData, baseLabel, baseLabel, enabled, baseTooltip, 0, false);
        }

        public ScrapedOption(String id, Object optionData, String baseLabel, String wireLabel,
                boolean enabled, String baseTooltip, int colorRgb, boolean storyPoint) {
            this.id = id == null ? "" : id;
            this.optionData = optionData;
            this.baseLabel = baseLabel == null ? "" : baseLabel;
            this.wireLabel = (wireLabel == null || wireLabel.isEmpty()) ? this.baseLabel : wireLabel;
            this.enabled = enabled;
            this.baseTooltip = baseTooltip == null ? "" : baseTooltip;
            this.colorRgb = colorRgb;
            this.storyPoint = storyPoint;
        }

        public DialogOption toProtocolOption() {
            return new DialogOption(id, wireLabel, enabled, baseTooltip, colorRgb, storyPoint);
        }
    }

    public static final class ScrapedDialog {
        public final String entityId;
        public final String entityName;
        public final String prompt;
        public final String marketId;
        public final String activePersonId;
        public final String activePersonName;
        public final String activePersonPortrait;
        public final boolean commDirOpen;
        public final List<CommDirEntrySnapshot> commDirEntries;
        public final List<String> paragraphs;
        public final List<ScrapedOption> options;
        public final String fingerprint;
        public final String visualKind;
        public final List<Integer> paragraphColors;
        public final List<List<ParagraphHighlight>> paragraphHighlights;
        public final boolean personMinimalMode;
        public final boolean personWithRelBar;
        public final String activePersonRank;
        public final String activePersonPost;
        public final String activePersonFactionId;

        public ScrapedDialog(String entityId, String entityName, String prompt, String marketId,
                List<String> paragraphs, List<ScrapedOption> options, String fingerprint) {
            this(entityId, entityName, prompt, marketId, "", "", "", false,
                    Collections.<CommDirEntrySnapshot>emptyList(), paragraphs, options, fingerprint);
        }

        public ScrapedDialog(String entityId, String entityName, String prompt, String marketId,
                String activePersonId, String activePersonName, String activePersonPortrait,
                boolean commDirOpen, List<CommDirEntrySnapshot> commDirEntries,
                List<String> paragraphs, List<ScrapedOption> options, String fingerprint) {
            this(entityId, entityName, prompt, marketId, activePersonId, activePersonName, activePersonPortrait,
                    commDirOpen, commDirEntries, paragraphs, options, fingerprint, "", Collections.<Integer>emptyList());
        }

        public ScrapedDialog(String entityId, String entityName, String prompt, String marketId,
                String activePersonId, String activePersonName, String activePersonPortrait,
                boolean commDirOpen, List<CommDirEntrySnapshot> commDirEntries,
                List<String> paragraphs, List<ScrapedOption> options, String fingerprint,
                String visualKind, List<Integer> paragraphColors) {
            this(entityId, entityName, prompt, marketId, activePersonId, activePersonName, activePersonPortrait,
                    "", "", "", commDirOpen, commDirEntries, paragraphs, options, fingerprint, visualKind, paragraphColors,
                    Collections.<List<ParagraphHighlight>>emptyList(), false, true);
        }

        public ScrapedDialog(String entityId, String entityName, String prompt, String marketId,
                String activePersonId, String activePersonName, String activePersonPortrait,
                String activePersonRank, String activePersonPost, String activePersonFactionId,
                boolean commDirOpen, List<CommDirEntrySnapshot> commDirEntries,
                List<String> paragraphs, List<ScrapedOption> options, String fingerprint,
                String visualKind, List<Integer> paragraphColors,
                List<List<ParagraphHighlight>> paragraphHighlights,
                boolean personMinimalMode, boolean personWithRelBar) {
            this.entityId = entityId == null ? "" : entityId;
            this.entityName = entityName == null ? "" : entityName;
            this.prompt = prompt == null ? "" : prompt;
            this.marketId = marketId == null ? "" : marketId;
            this.activePersonId = activePersonId == null ? "" : activePersonId;
            this.activePersonName = activePersonName == null ? "" : activePersonName;
            this.activePersonPortrait = activePersonPortrait == null ? "" : activePersonPortrait;
            this.activePersonRank = activePersonRank == null ? "" : activePersonRank;
            this.activePersonPost = activePersonPost == null ? "" : activePersonPost;
            this.activePersonFactionId = activePersonFactionId == null ? "" : activePersonFactionId;
            this.commDirOpen = commDirOpen;
            this.commDirEntries = commDirEntries == null ? Collections.<CommDirEntrySnapshot>emptyList()
                    : Collections.unmodifiableList(new ArrayList<CommDirEntrySnapshot>(commDirEntries));
            this.paragraphs = paragraphs == null ? Collections.<String>emptyList()
                    : Collections.unmodifiableList(new ArrayList<String>(paragraphs));
            this.options = options == null ? Collections.<ScrapedOption>emptyList()
                    : Collections.unmodifiableList(new ArrayList<ScrapedOption>(options));
            this.fingerprint = fingerprint == null ? "" : fingerprint;
            this.visualKind = visualKind == null ? "" : visualKind;
            this.paragraphColors = paragraphColors == null ? Collections.<Integer>emptyList()
                    : Collections.unmodifiableList(new ArrayList<Integer>(paragraphColors));
            this.paragraphHighlights = paragraphHighlights == null
                    ? Collections.<List<ParagraphHighlight>>emptyList()
                    : Collections.unmodifiableList(new ArrayList<List<ParagraphHighlight>>(paragraphHighlights));
            this.personMinimalMode = personMinimalMode;
            this.personWithRelBar = personWithRelBar;
        }

        public List<DialogOption> toProtocolOptions() {
            List<DialogOption> out = new ArrayList<DialogOption>(options.size());
            for (ScrapedOption o : options) {
                out.add(o.toProtocolOption());
            }
            return out;
        }
    }

    // Maps wire optionId -> real vanilla optionData object (Enum, String, etc.)
    private final Map<String, Object> optionDataById = new LinkedHashMap<String, Object>();
    // Maps real optionData -> clean original baseLabel before any [PlayerName] vote tag
    private final Map<Object, String> baseLabelByOptionData = new LinkedHashMap<Object, String>();
    // Maps real optionData -> exact last tagged label written by applyVoteTagsToHostDialog
    private final Map<Object, String> lastAppliedTaggedLabel = new LinkedHashMap<Object, String>();
    // Maps wire optionId -> original vanilla tooltip before "Suggested by: ..." suffix
    private final Map<String, String> originalTooltipById = new LinkedHashMap<String, String>();
    private String lastFingerprint = null;
    private Object trackedCommDirPopup = null;
    private final Map<String, CommDirectoryPortraitBadgePlugin> hostCommDirBadges =
            new LinkedHashMap<String, CommDirectoryPortraitBadgePlugin>();

    public synchronized void reset() {
        optionDataById.clear();
        baseLabelByOptionData.clear();
        lastAppliedTaggedLabel.clear();
        originalTooltipById.clear();
        lastFingerprint = null;
        trackedCommDirPopup = null;
        hostCommDirBadges.clear();
    }

    public synchronized String getLastFingerprint() {
        return lastFingerprint;
    }

    public synchronized Object resolveOptionData(String wireOptionId) {
        if (wireOptionId == null) return null;
        Object data = optionDataById.get(wireOptionId);
        return data != null ? data : wireOptionId;
    }

    private synchronized Object resolveOptionData(OptionPanelAPI opts, String wireOptionId) {
        if (wireOptionId == null) return null;
        Object o = optionDataById.get(wireOptionId);
        if (o != null && (opts == null || opts.hasOption(o))) return o;
        if (opts != null) {
            Map<?, ?> buttonMap = VanillaScreenRefreshBridge.getOptionButtonMap(opts);
            if (buttonMap != null) {
                for (Object item : buttonMap.values()) {
                    Object data = extractOptionData(item);
                    if (data != null && wireOptionId.equals(String.valueOf(data)) && opts.hasOption(data)) {
                        optionDataById.put(wireOptionId, data);
                        return data;
                    }
                }
            }
            List<?> saved = VanillaScreenRefreshBridge.getSavedOptions(null);
            try { saved = opts.getSavedOptionList(); } catch (RuntimeException e) { log.debug("Multiplayer: getSavedOptionList skipped: " + e.getMessage()); }
            if (saved != null) {
                for (Object item : saved) {
                    Object data = extractOptionData(item);
                    if (data != null && wireOptionId.equals(String.valueOf(data)) && opts.hasOption(data)) {
                        optionDataById.put(wireOptionId, data);
                        return data;
                    }
                }
            }
        }
        return o != null ? o : wireOptionId;
    }

    /** Multiplayer's own dialogues, including nested and anonymous plugins, remain local to each player. */
    public static boolean isModInternalDialog(InteractionDialogAPI dialog) {
        if (dialog == null) return false;
        com.fs.starfarer.api.campaign.InteractionDialogPlugin plugin = dialog.getPlugin();
        return plugin != null && plugin.getClass().getName().startsWith("com.makethefuture.multiplayer.");
    }

    /**
     * Scrapes the Host's active InteractionDialogAPI into a clean ScrapedDialog.
     * Automatically recovers clean baseLabels when our own [PlayerName] vote tags are
     * currently rendered on the Host's OptionPanelAPI.
     */
    public synchronized ScrapedDialog scrape(InteractionDialogAPI dialog) {
        if (dialog == null || isModInternalDialog(dialog)) return null;

        SectorEntityToken target = dialog.getInteractionTarget();
        String entityId = target != null && target.getId() != null ? target.getId() : "";
        String entityName = target != null && target.getName() != null ? target.getName() : "Station";
        String marketId = (target != null && target.getMarket() != null && target.getMarket().getId() != null)
                ? target.getMarket().getId() : "";
        String prompt = dialog.getPromptText() != null ? dialog.getPromptText() : "";

        List<Integer> paragraphColors = new ArrayList<Integer>();
        List<List<ParagraphHighlight>> paragraphHighlights = new ArrayList<List<ParagraphHighlight>>();
        List<String> paragraphs = VanillaScreenRefreshBridge.scrapeTextPanelParagraphs(
                dialog.getTextPanel(), SharedScreenSyncProtocol.MAX_PARAGRAPHS, paragraphColors, paragraphHighlights);
        if (paragraphs.isEmpty()) {
            paragraphs = Collections.singletonList("Host is speaking with " + entityName + ".");
            paragraphColors.clear();
        }

        VanillaScreenRefreshBridge.DisplayedPerson displayed =
                VanillaScreenRefreshBridge.scrapeDisplayedPerson(dialog);
        PersonAPI activePerson = displayed != null ? displayed.person
                : (target != null ? target.getActivePerson() : null);
        String activePersonId = (activePerson != null && activePerson.getId() != null) ? activePerson.getId() : "";
        String activePersonName = (activePerson != null && activePerson.getNameString() != null) ? activePerson.getNameString() : "";
        String activePersonPortrait = (activePerson != null && activePerson.getPortraitSprite() != null)
                ? HumanPortraitBadgeController.unwrapOriginalPath(activePerson.getPortraitSprite()) : "";
        if (activePersonPortrait == null) activePersonPortrait = "";
        if (!SharedScreenSyncProtocol.isSafeDialogPortrait(activePersonPortrait)) {
            log.debug("Multiplayer: omitted unsupported dialogue portrait path");
            activePersonPortrait = "";
        }
        String activePersonRank = (activePerson != null && activePerson.getRankId() != null) ? activePerson.getRankId() : "";
        String activePersonPost = (activePerson != null && activePerson.getPostId() != null) ? activePerson.getPostId() : "";
        String activePersonFactionId = (activePerson != null && activePerson.getFaction() != null && activePerson.getFaction().getId() != null)
                ? activePerson.getFaction().getId() : "";

        boolean showingPerson = displayed != null;
        if (!showingPerson && activePerson != null && dialog.getVisualPanel() != null) {
            try {
                showingPerson = dialog.getVisualPanel().isShowingPersonInfo(activePerson);
            } catch (RuntimeException e) {
                log.debug("Multiplayer: isShowingPersonInfo probe skipped: " + e.getMessage());
            }
        }
        String visualKind = "";
        if (showingPerson) visualKind = "person";
        else if (target instanceof CampaignFleetAPI) visualKind = "fleet";
        else if (target instanceof PlanetAPI) visualKind = "planet";
        else if (target != null) visualKind = "entity";

        Object commPopup = VanillaScreenRefreshBridge.findActiveCommDirectoryPopup(dialog);
        boolean commDirOpen = commPopup != null;
        List<CommDirEntrySnapshot> commDirEntries = new ArrayList<CommDirEntrySnapshot>();
        if (commDirOpen) {
            for (VanillaScreenRefreshBridge.ScrapedCommDirButton b : VanillaScreenRefreshBridge.scrapeCommDirectoryButtons(commPopup)) {
                commDirEntries.add(b.entry);
            }
        }

        List<ScrapedOption> scrapedOptions = scrapeOptions(dialog.getOptionPanel());
        VanillaScreenRefreshBridge.PersonVisualFlags pvFlags = displayed != null
                ? new VanillaScreenRefreshBridge.PersonVisualFlags(true, displayed.minimalMode, displayed.withRelBar)
                : VanillaScreenRefreshBridge.scrapePersonVisualFlags(dialog);
        String personFingerprint = activePersonId + "|" + visualKind + "|" + activePersonName + "|"
                + activePersonPortrait + "|" + activePersonRank + "|" + activePersonPost + "|"
                + activePersonFactionId + "|" + pvFlags.minimalMode + "|" + pvFlags.withRelBar;
        String fingerprint = computeFingerprint(entityId, entityName, prompt, marketId,
                personFingerprint, paragraphs, scrapedOptions);
        return new ScrapedDialog(entityId, entityName, prompt, marketId,
                activePersonId, activePersonName, activePersonPortrait,
                activePersonRank, activePersonPost, activePersonFactionId,
                commDirOpen, commDirEntries, paragraphs, scrapedOptions, fingerprint,
                visualKind, paragraphColors, paragraphHighlights,
                pvFlags.minimalMode, pvFlags.withRelBar);
    }

    /**
     * Commits a newly changed ScrapedDialog as the active Host dialogue page,
     * refreshing optionData/tooltip mappings and clearing stale vote-tag tracking.
     */
    public synchronized void commitScrapedDialog(ScrapedDialog scraped) {
        optionDataById.clear();
        baseLabelByOptionData.clear();
        lastAppliedTaggedLabel.clear();
        originalTooltipById.clear();
        if (scraped == null) {
            lastFingerprint = null;
            return;
        }
        lastFingerprint = scraped.fingerprint;
        for (ScrapedOption o : scraped.options) {
            optionDataById.put(o.id, o.optionData);
            baseLabelByOptionData.put(o.optionData, o.baseLabel);
            originalTooltipById.put(o.id, o.baseTooltip);
        }
    }

    /**
     * Writes all current [PlayerName] vote tags from DialogueMirrorState onto the Host's live
     * OptionPanelAPI. Refreshes EVERY option in the snapshot so switching or clearing a vote
     * immediately removes the tag from the previous option and never stacks duplicate tags.
     */
    public synchronized int applyVoteTagsToHostDialog(InteractionDialogAPI dialog, DialogueMirrorState state) {
        if (dialog == null || isModInternalDialog(dialog) || state == null || !state.isActive()) return 0;
        DialogSnapshot snap = state.getSnapshot();
        if (snap == null) return 0;

        int updated = 0;
        for (DialogOption opt : snap.options) {
            if (opt == null || opt.id.isEmpty()) continue;
            Object realData = resolveOptionData(dialog.getOptionPanel(), opt.id);
            String formatted = state.formatAnnotatedOptionLabel(opt.id);
            if (realData != null && baseLabelByOptionData.containsKey(realData)) {
                String hostBase = baseLabelByOptionData.get(realData);
                List<String> sug = state.getSuggestersForOption(opt.id);
                if (hostBase != null && !hostBase.isEmpty()) {
                    formatted = sug.isEmpty() ? hostBase : (hostBase + " [" + String.join(", ", sug) + "]");
                }
            }
            if (formatted == null || formatted.isEmpty()) formatted = opt.baseLabel;

            List<String> suggesters = state.getSuggestersForOption(opt.id);
            String origTip = originalTooltipById.get(opt.id);
            if (origTip == null) origTip = opt.tooltip != null ? opt.tooltip : "";
            String combinedTip;
            if (suggesters.isEmpty()) {
                combinedTip = origTip;
            } else {
                String voteLine = "Suggested by: " + String.join(", ", suggesters);
                combinedTip = origTip.isEmpty() ? voteLine : (origTip + "\n" + voteLine);
            }

            List<VoterEntry> voters = state.getVoterEntriesForOption(opt.id);
            if (VanillaScreenRefreshBridge.annotateNativeDialogOption(dialog, realData, formatted, combinedTip)) {
                VanillaScreenRefreshBridge.applyOptionVoteHighlights(dialog, realData, voters);
                lastAppliedTaggedLabel.put(realData, formatted);
                updated++;
            } else if (!suggesters.isEmpty()) {
                log.warn("Multiplayer: could not annotate Host dialog option | wireId=" + opt.id
                        + " realData=" + realData + " label=" + formatted);
            }
        }
        updated += applyCommDirBadgesToHostDialog(dialog, state);
        return updated;
    }

    /**
     * Attaches and updates compact colored '*' vote marks (and colored hover tooltips) on
     * each contact portrait inside the Host's native Comm Directory popup (V).
     */
    public synchronized int applyCommDirBadgesToHostDialog(InteractionDialogAPI dialog, DialogueMirrorState state) {
        if (dialog == null || isModInternalDialog(dialog) || state == null || !state.isActive()) return 0;
        Object commPopup = VanillaScreenRefreshBridge.findActiveCommDirectoryPopup(dialog);
        if (commPopup == null) {
            trackedCommDirPopup = null;
            hostCommDirBadges.clear();
            return 0;
        }
        if (commPopup != trackedCommDirPopup) {
            trackedCommDirPopup = commPopup;
            hostCommDirBadges.clear();
        }
        List<VanillaScreenRefreshBridge.ScrapedCommDirButton> buttons =
                VanillaScreenRefreshBridge.scrapeCommDirectoryButtons(commPopup);
        int updated = 0;
        for (VanillaScreenRefreshBridge.ScrapedCommDirButton sb : buttons) {
            String pid = sb.entry.personId;
            List<VoterEntry> voters = state.getVoterEntriesForOption(sb.entry.voteOptionId());
            CommDirectoryPortraitBadgePlugin badge = hostCommDirBadges.get(pid);
            if (badge == null) {
                UIPanelAPI cardPanel = VanillaScreenRefreshBridge.getButtonPanel(sb.button);
                if (cardPanel != null) {
                    badge = new CommDirectoryPortraitBadgePlugin(voters);
                    CustomPanelAPI overlay = CommDirectoryPortraitBadgePlugin.createHostPortraitOverlay(badge);
                    if (overlay != null) {
                        cardPanel.addComponent(overlay).inTL(2f, 2f);
                        hostCommDirBadges.put(pid, badge);
                        updated++;
                    }
                }
            } else {
                badge.setVoters(voters);
                updated++;
            }
        }
        return updated;
    }

    private List<ScrapedOption> scrapeOptions(OptionPanelAPI opts) {
        List<ScrapedOption> result = new ArrayList<ScrapedOption>();
        if (opts == null) return result;

        Set<String> usedWireIds = new LinkedHashSet<String>();
        Map<?, ?> buttonMap = VanillaScreenRefreshBridge.getOptionButtonMap(opts);
        if (buttonMap != null && !buttonMap.isEmpty()) {
            int idx = 0;
            for (Map.Entry<?, ?> entry : buttonMap.entrySet()) {
                if (result.size() >= SharedScreenSyncProtocol.MAX_OPTIONS) break;
                Object btnObj = entry.getKey();
                Object itemObj = entry.getValue();

                // O$Oo.oO0000 stores the original text. ButtonAPI.getText() includes
                // vanilla's rendered shortcut prefix ("1. "), which each client adds itself.
                String rawLabel = extractOptionText(itemObj);
                boolean enabled = true;
                if (btnObj instanceof ButtonAPI) {
                    enabled = ((ButtonAPI) btnObj).isEnabled();
                }

                Object optionData = extractOptionData(itemObj);
                String tooltip = extractOptionTooltip(itemObj);
                String confirmNote = extractOptionConfirmPrompt(itemObj);
                if (!confirmNote.isEmpty() && !tooltip.contains(confirmNote)) {
                    tooltip = tooltip.isEmpty() ? confirmNote : (tooltip + "\n" + confirmNote);
                }

                if (optionData == null) {
                    if (itemObj instanceof DialogOption) {
                        DialogOption d = (DialogOption) itemObj;
                        optionData = d.id;
                        if (rawLabel == null || rawLabel.isEmpty()) rawLabel = d.baseLabel;
                        enabled = d.enabled;
                        if (tooltip.isEmpty()) tooltip = d.tooltip;
                    } else if (itemObj != null) {
                        optionData = itemObj;
                    } else {
                        optionData = "opt_" + idx;
                    }
                }
                if (rawLabel == null || rawLabel.isEmpty()) {
                    idx++;
                    continue;
                }

                String baseLabel = recoverBaseLabel(optionData, rawLabel);
                String wireId = deriveUniqueWireId(optionData, idx, usedWireIds);
                int colorRgb = extractOptionColorRgb(itemObj);
                StoryPointActionDelegate spDel = extractStoryPointDelegate(itemObj);
                boolean isSp = spDel != null;
                String wireLabel = baseLabel;
                if (isSp) {
                    if (colorRgb == 0) {
                        try {
                            Color spCol = (com.fs.starfarer.api.Global.getSettings() != null)
                                    ? Misc.getStoryOptionColor() : new Color(130, 255, 160);
                            if (spCol != null) colorRgb = spCol.getRGB() & 0xFFFFFF;
                        } catch (Throwable e) { // THROWABLE-EXEMPT: Misc.<clinit> requires Global.getSettings()
                            log.debug("Multiplayer: story option color unavailable: " + e.getMessage());
                        }
                    }
                    wireLabel = formatStoryPointWireLabel(baseLabel, spDel);
                }
                result.add(new ScrapedOption(wireId, optionData, baseLabel, wireLabel, enabled, tooltip, colorRgb, isSp));
                idx++;
            }
            return result;
        }

        // Fallback: OptionPanelAPI.getSavedOptionList() (public API)
        List<?> saved = null;
        try {
            saved = opts.getSavedOptionList();
        } catch (Throwable e) {
            log.debug("Multiplayer: getSavedOptionList skipped: " + e.getMessage());
        }
        if (saved != null) {
            int idx = 0;
            for (Object itemObj : saved) {
                if (result.size() >= SharedScreenSyncProtocol.MAX_OPTIONS) break;
                if (itemObj == null) continue;
                Object optionData;
                String rawLabel;
                boolean enabled = true;
                String tooltip = "";
                if (itemObj instanceof DialogOption) {
                    DialogOption d = (DialogOption) itemObj;
                    optionData = d.id;
                    rawLabel = d.baseLabel;
                    enabled = d.enabled;
                    tooltip = d.tooltip;
                } else {
                    optionData = extractOptionData(itemObj);
                    rawLabel = extractOptionText(itemObj);
                    tooltip = extractOptionTooltip(itemObj);
                    if (optionData == null) optionData = "opt_" + idx;
                }
                if (rawLabel == null || rawLabel.isEmpty()) {
                    idx++;
                    continue;
                }
                String confirmNote = extractOptionConfirmPrompt(itemObj);
                if (!confirmNote.isEmpty() && !tooltip.contains(confirmNote)) {
                    tooltip = tooltip.isEmpty() ? confirmNote : (tooltip + "\n" + confirmNote);
                }
                String baseLabel = recoverBaseLabel(optionData, rawLabel);
                String wireId = deriveUniqueWireId(optionData, idx, usedWireIds);
                int colorRgb = (itemObj instanceof DialogOption) ? ((DialogOption) itemObj).colorRgb : extractOptionColorRgb(itemObj);
                StoryPointActionDelegate spDel = extractStoryPointDelegate(itemObj);
                boolean isSp = (itemObj instanceof DialogOption) ? ((DialogOption) itemObj).storyPoint : (spDel != null);
                String wireLabel = baseLabel;
                if (isSp) {
                    if (colorRgb == 0) {
                        try {
                            Color spCol = (com.fs.starfarer.api.Global.getSettings() != null)
                                    ? Misc.getStoryOptionColor() : new Color(130, 255, 160);
                            if (spCol != null) colorRgb = spCol.getRGB() & 0xFFFFFF;
                        } catch (Throwable e) { // THROWABLE-EXEMPT: Misc.<clinit> requires Global.getSettings()
                            log.debug("Multiplayer: story option color unavailable: " + e.getMessage());
                        }
                    }
                    wireLabel = formatStoryPointWireLabel(baseLabel, spDel);
                }
                result.add(new ScrapedOption(wireId, optionData, baseLabel, wireLabel, enabled, tooltip, colorRgb, isSp));
                idx++;
            }
        }
        return result;
    }

    private String recoverBaseLabel(Object optionData, String rawLabel) {
        if (optionData != null && rawLabel != null) {
            String lastApplied = lastAppliedTaggedLabel.get(optionData);
            if (lastApplied != null && lastApplied.equals(rawLabel)) {
                String clean = baseLabelByOptionData.get(optionData);
                if (clean != null && !clean.isEmpty()) return clean;
            }
        }
        return rawLabel;
    }

    private static String deriveUniqueWireId(Object optionData, int index, Set<String> used) {
        String base = optionData != null ? String.valueOf(optionData).trim() : "";
        if (base.isEmpty()) base = "opt_" + index;
        StringBuilder sb = new StringBuilder(base.length());
        for (int i = 0; i < base.length() && sb.length() < 96; i++) {
            char c = base.charAt(i);
            if (c >= 0x20 && c != 0x7F) sb.append(c);
        }
        String candidate = sb.toString().trim();
        if (candidate.isEmpty()) candidate = "opt_" + index;
        if (!used.contains(candidate)) {
            used.add(candidate);
            return candidate;
        }
        String disambiguated = candidate + "#" + index;
        int salt = 1;
        while (used.contains(disambiguated)) {
            disambiguated = candidate + "#" + index + "_" + (salt++);
        }
        used.add(disambiguated);
        return disambiguated;
    }

    /** Extracts optionData from vanilla com.fs.starfarer.ui.newui.O$Oo (field Ö00000 / getter new()). */
    static Object extractOptionData(Object item) {
        if (item == null) return null;
        if (item instanceof DialogOption) return ((DialogOption) item).id;
        Class<?> cls = item.getClass();
        try {
            MethodHandle gh = PUBLIC_LOOKUP.findGetter(cls, "\u00D600000", Object.class);
            return gh.invoke(item);
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandle.invoke throws Throwable for optional vanilla O$Oo field probe
            log.debug("Multiplayer: O$Oo.Ö00000 probe skipped: " + t.getMessage());
        }
        try {
            MethodHandle mh = PUBLIC_LOOKUP.findVirtual(cls, "new", MethodType.methodType(Object.class));
            return mh.invoke(item);
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandle.invoke throws Throwable for optional vanilla O$Oo getter probe
            log.debug("Multiplayer: O$Oo.new() probe skipped: " + t.getMessage());
            return null;
        }
    }

    /** Extracts option text from vanilla com.fs.starfarer.ui.newui.O$Oo (field oO0000 / getter o00000()). */
    private static String extractOptionText(Object item) {
        if (item == null) return null;
        if (item instanceof DialogOption) return ((DialogOption) item).baseLabel;
        Class<?> cls = item.getClass();
        try {
            MethodHandle gh = PUBLIC_LOOKUP.findGetter(cls, "oO0000", String.class);
            Object v = gh.invoke(item);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandle.invoke throws Throwable for optional vanilla O$Oo field probe
            log.debug("Multiplayer: O$Oo.oO0000 probe skipped: " + t.getMessage());
        }
        try {
            MethodHandle mh = PUBLIC_LOOKUP.findVirtual(cls, "o00000", MethodType.methodType(String.class));
            Object v = mh.invoke(item);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandle.invoke throws Throwable for optional vanilla O$Oo getter probe
            log.debug("Multiplayer: O$Oo.o00000() probe skipped: " + t.getMessage());
            return null;
        }
    }

    /** Extracts option tooltip from vanilla com.fs.starfarer.ui.newui.O$Oo (field Ø00000). */
    private static String extractOptionTooltip(Object item) {
        if (item == null) return "";
        if (item instanceof DialogOption) return ((DialogOption) item).tooltip;
        Class<?> cls = item.getClass();
        try {
            MethodHandle gh = PUBLIC_LOOKUP.findGetter(cls, "\u00D800000", String.class);
            Object v = gh.invoke(item);
            return v instanceof String ? (String) v : "";
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandle.invoke throws Throwable for optional vanilla O$Oo tooltip probe
            log.debug("Multiplayer: O$Oo.Ø00000 probe skipped: " + t.getMessage());
            return "";
        }
    }

    public static String computeFingerprint(String entityId, String entityName, String prompt,
            String marketId, List<String> paragraphs, List<ScrapedOption> options) {
        return computeFingerprint(entityId, entityName, prompt, marketId, "", paragraphs, options);
    }

    public static String computeFingerprint(String entityId, String entityName, String prompt,
            String marketId, String activePersonId, List<String> paragraphs, List<ScrapedOption> options) {
        StringBuilder sb = new StringBuilder(256);
        sb.append(entityId).append('|').append(entityName).append('|')
          .append(prompt).append('|').append(marketId).append('|')
          .append(activePersonId == null ? "" : activePersonId).append("||P:");
        if (paragraphs != null) {
            for (String p : paragraphs) {
                sb.append(p == null ? "" : p).append('\u001F');
            }
        }
        sb.append("||O:");
        if (options != null) {
            for (ScrapedOption o : options) {
                sb.append(o.id).append('=').append(o.baseLabel)
                  .append(':').append(o.enabled ? '1' : '0')
                  .append(':').append(o.baseTooltip).append('\u001F');
            }
        }
        return sb.toString();
    }

    private static int extractOptionColorRgb(Object item) {
        if (item == null || item instanceof DialogOption) return 0;
        try {
            MethodHandle gh = PUBLIC_LOOKUP.findGetter(item.getClass(), "\u00D400000", Color.class);
            Color c = (Color) gh.invoke(item);
            return c != null ? (c.getRGB() & 0xFFFFFF) : 0;
        } catch (Throwable t) { // THROWABLE-EXEMPT: optional O$Oo.Ô00000 probe
            return 0;
        }
    }

    private static String extractOptionConfirmPrompt(Object item) {
        if (item == null || item instanceof DialogOption) return "";
        try {
            MethodHandle gh = PUBLIC_LOOKUP.findGetter(item.getClass(), "float", String.class);
            String s = (String) gh.invoke(item);
            return s != null ? s.trim() : "";
        } catch (Throwable t) { // THROWABLE-EXEMPT: optional O$Oo.float confirmation prompt probe
            return "";
        }
    }

    private static StoryPointActionDelegate extractStoryPointDelegate(Object item) {
        if (item == null || item instanceof DialogOption) return null;
        try {
            MethodHandle gh = PUBLIC_LOOKUP.findGetter(item.getClass(), "new", StoryPointActionDelegate.class);
            StoryPointActionDelegate del = (StoryPointActionDelegate) gh.invoke(item);
            if (del != null) return del;
        } catch (Throwable t) { // THROWABLE-EXEMPT: optional O$Oo.new probe
            log.debug("Multiplayer: O$Oo.new probe skipped: " + t.getMessage());
        }
        // Fallback: SetStoryOption / setStoryOptionParams populates O$Oo.\u00D300000 (O$o) whose field 'super' holds the delegate.
        try {
            Class<?> oWrapCls = Class.forName("com.fs.starfarer.ui.newui.O$o", false, item.getClass().getClassLoader());
            Object wrap = PUBLIC_LOOKUP.findGetter(item.getClass(), "\u00D300000", oWrapCls).invoke(item);
            if (wrap != null) {
                return (StoryPointActionDelegate) PUBLIC_LOOKUP.findGetter(
                        oWrapCls, "super", StoryPointActionDelegate.class).invoke(wrap);
            }
        } catch (Throwable t) { // THROWABLE-EXEMPT: optional O$Oo.Ó00000 (SetStoryOption) probe
            log.debug("Multiplayer: O$Oo.Ó00000 probe skipped: " + t.getMessage());
        }
        return null;
    }

    private static String formatStoryPointWireLabel(String baseLabel, StoryPointActionDelegate del) {
        if (baseLabel == null) return "";
        if (del == null || baseLabel.contains(" SP")) return baseLabel;
        try {
            int sp = Math.max(1, del.getRequiredStoryPoints());
            int xpPct = (int) Math.floor(del.getBonusXPFraction() * 100.0 + 0.5);
            if (xpPct > 0) {
                return baseLabel + " (" + sp + " SP, " + xpPct + "% XP)";
            }
            return baseLabel + " (" + sp + " SP)";
        } catch (RuntimeException e) {
            return baseLabel;
        }
    }
}
