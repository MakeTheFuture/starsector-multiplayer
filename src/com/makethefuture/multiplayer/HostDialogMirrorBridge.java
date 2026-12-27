package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.ui.ButtonAPI;

import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogOption;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogSnapshot;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.DialogueMirrorState;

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
        public final boolean enabled;
        public final String baseTooltip;

        public ScrapedOption(String id, Object optionData, String baseLabel, boolean enabled, String baseTooltip) {
            this.id = id == null ? "" : id;
            this.optionData = optionData;
            this.baseLabel = baseLabel == null ? "" : baseLabel;
            this.enabled = enabled;
            this.baseTooltip = baseTooltip == null ? "" : baseTooltip;
        }

        public DialogOption toProtocolOption() {
            return new DialogOption(id, baseLabel, enabled, baseTooltip);
        }
    }

    public static final class ScrapedDialog {
        public final String entityId;
        public final String entityName;
        public final String prompt;
        public final String marketId;
        public final List<String> paragraphs;
        public final List<ScrapedOption> options;
        public final String fingerprint;

        public ScrapedDialog(String entityId, String entityName, String prompt, String marketId,
                List<String> paragraphs, List<ScrapedOption> options, String fingerprint) {
            this.entityId = entityId == null ? "" : entityId;
            this.entityName = entityName == null ? "" : entityName;
            this.prompt = prompt == null ? "" : prompt;
            this.marketId = marketId == null ? "" : marketId;
            this.paragraphs = paragraphs == null ? Collections.<String>emptyList()
                    : Collections.unmodifiableList(new ArrayList<String>(paragraphs));
            this.options = options == null ? Collections.<ScrapedOption>emptyList()
                    : Collections.unmodifiableList(new ArrayList<ScrapedOption>(options));
            this.fingerprint = fingerprint == null ? "" : fingerprint;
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

    public synchronized void reset() {
        optionDataById.clear();
        baseLabelByOptionData.clear();
        lastAppliedTaggedLabel.clear();
        originalTooltipById.clear();
        lastFingerprint = null;
    }

    public synchronized String getLastFingerprint() {
        return lastFingerprint;
    }

    public synchronized Object resolveOptionData(String wireOptionId) {
        if (wireOptionId == null) return null;
        Object data = optionDataById.get(wireOptionId);
        return data != null ? data : wireOptionId;
    }

    /**
     * Scrapes the Host's active InteractionDialogAPI into a clean ScrapedDialog.
     * Automatically recovers clean baseLabels when our own [PlayerName] vote tags are
     * currently rendered on the Host's OptionPanelAPI.
     */
    public synchronized ScrapedDialog scrape(InteractionDialogAPI dialog) {
        if (dialog == null) return null;

        SectorEntityToken target = dialog.getInteractionTarget();
        String entityId = target != null && target.getId() != null ? target.getId() : "";
        String entityName = target != null && target.getName() != null ? target.getName() : "Station";
        String marketId = (target != null && target.getMarket() != null && target.getMarket().getId() != null)
                ? target.getMarket().getId() : "";
        String prompt = dialog.getPromptText() != null ? dialog.getPromptText() : "";

        List<String> paragraphs = VanillaScreenRefreshBridge.scrapeTextPanelParagraphs(
                dialog.getTextPanel(), SharedScreenSyncProtocol.MAX_PARAGRAPHS);
        if (paragraphs.isEmpty()) {
            paragraphs = Collections.singletonList("Host is speaking with " + entityName + ".");
        }

        List<ScrapedOption> scrapedOptions = scrapeOptions(dialog.getOptionPanel());
        String fingerprint = computeFingerprint(entityId, entityName, prompt, marketId, paragraphs, scrapedOptions);
        return new ScrapedDialog(entityId, entityName, prompt, marketId, paragraphs, scrapedOptions, fingerprint);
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
        if (dialog == null || state == null || !state.isActive()) return 0;
        DialogSnapshot snap = state.getSnapshot();
        if (snap == null) return 0;

        int updated = 0;
        for (DialogOption opt : snap.options) {
            if (opt == null || opt.id.isEmpty()) continue;
            Object realData = resolveOptionData(opt.id);
            String formatted = state.formatAnnotatedOptionLabel(opt.id);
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

            if (VanillaScreenRefreshBridge.annotateNativeDialogOption(dialog, realData, formatted, combinedTip)) {
                lastAppliedTaggedLabel.put(realData, formatted);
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

                String rawLabel = null;
                boolean enabled = true;
                if (btnObj instanceof ButtonAPI) {
                    ButtonAPI btn = (ButtonAPI) btnObj;
                    rawLabel = btn.getText();
                    enabled = btn.isEnabled();
                }

                Object optionData = extractOptionData(itemObj);
                if (rawLabel == null || rawLabel.isEmpty()) {
                    rawLabel = extractOptionText(itemObj);
                }
                String tooltip = extractOptionTooltip(itemObj);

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
                result.add(new ScrapedOption(wireId, optionData, baseLabel, enabled, tooltip));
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
                String baseLabel = recoverBaseLabel(optionData, rawLabel);
                String wireId = deriveUniqueWireId(optionData, idx, usedWireIds);
                result.add(new ScrapedOption(wireId, optionData, baseLabel, enabled, tooltip));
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
    private static Object extractOptionData(Object item) {
        if (item == null) return null;
        if (item instanceof DialogOption) return ((DialogOption) item).id;
        Class<?> cls = item.getClass();
        try {
            MethodHandle gh = PUBLIC_LOOKUP.findGetter(cls, "Ö00000", Object.class);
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
            MethodHandle gh = PUBLIC_LOOKUP.findGetter(cls, "Ø00000", String.class);
            Object v = gh.invoke(item);
            return v instanceof String ? (String) v : "";
        } catch (Throwable t) { // THROWABLE-EXEMPT: MethodHandle.invoke throws Throwable for optional vanilla O$Oo tooltip probe
            log.debug("Multiplayer: O$Oo.Ø00000 probe skipped: " + t.getMessage());
            return "";
        }
    }

    public static String computeFingerprint(String entityId, String entityName, String prompt,
            String marketId, List<String> paragraphs, List<ScrapedOption> options) {
        StringBuilder sb = new StringBuilder(256);
        sb.append(entityId).append('|').append(entityName).append('|')
          .append(prompt).append('|').append(marketId).append("||P:");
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
}
