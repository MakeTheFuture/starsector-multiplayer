package com.makethefuture.multiplayer;

import java.awt.Color;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CustomDialogDelegate;
import com.fs.starfarer.api.campaign.CustomUIPanelPlugin;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.ui.Alignment;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.LabelAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.util.Misc;

import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.CommDirEntrySnapshot;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.VoterEntry;

/**
 * Ride-Along mirrored Comm Directory popup (opened via InteractionDialogAPI.showCustomDialog
 * whenever the Host opens the vanilla Comm Directory).
 *
 * Displays a 2-column contact card grid matching vanilla proportions (315x68 cards, 64x64
 * portraits), renders compact colored '*' vote marks on each contact's portrait, shows voter
 * names in player colors on hover, and sends DIALOG_SUGGEST when the rider clicks a contact.
 * Automatically dismisses via CustomDialogCallback when the Host closes it or picks a contact.
 */
public final class RiderCommDirectoryDelegate implements CustomDialogDelegate {
    private static final Logger log = Logger.getLogger(RiderCommDirectoryDelegate.class);

    public static final float DIALOG_WIDTH = 680f;
    public static final float DIALOG_HEIGHT = 480f;
    private static final float CARD_WIDTH = 310f;
    private static final float CARD_HEIGHT = 68f;
    private static final float CARD_GAP = 10f;
    private static final String FALLBACK_PORTRAIT = "graphics/portraits/portrait_generic.png";

    public interface ContactClickListener {
        void onContactClicked(String personId);
    }

    public interface DismissListener {
        void onDismissed(boolean byHost);
    }

    private final String title;
    private final List<CommDirEntrySnapshot> entries;
    private final ContactClickListener clickListener;
    private final DismissListener dismissListener;

    private final Map<String, CommDirectoryPortraitBadgePlugin> badgesByPersonId =
            new LinkedHashMap<String, CommDirectoryPortraitBadgePlugin>();
    private final Map<String, ButtonAPI> buttonsByPersonId = new LinkedHashMap<String, ButtonAPI>();
    private final Map<String, Boolean> lastButtonChecked = new LinkedHashMap<String, Boolean>();

    private volatile CustomDialogCallback callback;
    private volatile boolean dismissed = false;
    private volatile boolean dismissedByHost = false;
    private volatile String localSelectedPersonId = null;
    private volatile Map<String, List<VoterEntry>> latestVoters = Collections.emptyMap();

    public RiderCommDirectoryDelegate(String marketName, List<CommDirEntrySnapshot> entries,
            Map<String, List<VoterEntry>> initialVoters, String localSelectedPersonId,
            ContactClickListener clickListener, DismissListener dismissListener) {
        String cleanName = (marketName == null || marketName.trim().isEmpty()) ? "Station" : marketName.trim();
        this.title = "Comm Directory - " + cleanName;
        this.entries = entries == null ? Collections.<CommDirEntrySnapshot>emptyList()
                : Collections.unmodifiableList(new ArrayList<CommDirEntrySnapshot>(entries));
        this.clickListener = clickListener;
        this.dismissListener = dismissListener;
        this.localSelectedPersonId = localSelectedPersonId;
        if (initialVoters != null) {
            this.latestVoters = new LinkedHashMap<String, List<VoterEntry>>(initialVoters);
        }
    }

    public boolean isDismissed() {
        return dismissed;
    }

    public void dismissFromHost() {
        if (dismissed) return;
        dismissedByHost = true;
        dismissed = true;
        CustomDialogCallback cb = this.callback;
        if (cb != null) {
            cb.dismissCustomDialog(0);
        }
    }

    public void updateVotes(Map<String, List<VoterEntry>> votersByOptionId, String mySelectedPersonId) {
        this.localSelectedPersonId = mySelectedPersonId;
        this.latestVoters = votersByOptionId == null
                ? Collections.<String, List<VoterEntry>>emptyMap()
                : new LinkedHashMap<String, List<VoterEntry>>(votersByOptionId);

        for (Map.Entry<String, CommDirectoryPortraitBadgePlugin> e : badgesByPersonId.entrySet()) {
            String pid = e.getKey();
            List<VoterEntry> voters = this.latestVoters.get(
                    com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.COMM_DIR_OPTION_PREFIX + pid);
            e.getValue().setVoters(voters);
        }
        syncButtonCheckedStates();
    }

    private void syncButtonCheckedStates() {
        String sel = this.localSelectedPersonId;
        for (Map.Entry<String, ButtonAPI> e : buttonsByPersonId.entrySet()) {
            boolean shouldBeChecked = e.getKey().equals(sel);
            e.getValue().setChecked(shouldBeChecked);
            lastButtonChecked.put(e.getKey(), shouldBeChecked);
        }
    }

    @Override
    public void createCustomDialog(CustomPanelAPI panel, CustomDialogCallback callback) {
        this.callback = callback;
        badgesByPersonId.clear();
        buttonsByPersonId.clear();
        lastButtonChecked.clear();

        float w = panel.getPosition().getWidth();
        float h = panel.getPosition().getHeight();

        // Header bar
        TooltipMakerAPI header = panel.createUIElement(w - 20f, 56f, false);
        Color base = safeBaseColor();
        Color dark = safeDarkColor();
        header.addSectionHeading(title, base, dark, Alignment.MID, 0f);
        header.addPara("Click a contact to suggest them to the Host. The Host makes the final choice.",
                safeGrayColor(), 6f);
        panel.addUIElement(header).inTL(10f, 8f);

        // Scrollable 2-column contact grid
        float scrollW = w - 20f;
        float scrollH = Math.max(120f, h - 76f);
        TooltipMakerAPI list = panel.createUIElement(scrollW, scrollH, true);

        if (entries.isEmpty()) {
            list.addPara("No contacts are currently listed in this comm directory.", safeGrayColor(), 10f);
        } else {
            int rowCount = (entries.size() + 1) / 2;
            for (int r = 0; r < rowCount; r++) {
                CustomPanelAPI rowPanel = Global.getSettings().createCustom(scrollW - 12f, CARD_HEIGHT, contactButtonPlugin());
                for (int col = 0; col < 2; col++) {
                    int idx = r * 2 + col;
                    if (idx >= entries.size()) break;
                    CommDirEntrySnapshot entry = entries.get(idx);
                    CustomPanelAPI card = buildContactCard(panel, entry);
                    float xOff = col * (CARD_WIDTH + CARD_GAP);
                    rowPanel.addComponent(card).inTL(xOff, 0f);
                }
                list.addCustom(rowPanel, r == 0 ? 4f : CARD_GAP);
            }
        }
        panel.addUIElement(list).inTL(10f, 68f);
        syncButtonCheckedStates();
    }

    private CustomPanelAPI buildContactCard(CustomPanelAPI parent, final CommDirEntrySnapshot entry) {
        FactionAPI faction = (Global.getSector() != null && !entry.factionId.isEmpty())
                ? Global.getSector().getFaction(entry.factionId) : null;
        Color fBase = faction != null ? faction.getBaseUIColor() : safeBaseColor();
        Color fDark = faction != null ? faction.getDarkUIColor() : safeDarkColor();
        Color fBright = faction != null ? faction.getBrightUIColor() : safeHighlightColor();

        CustomPanelAPI card = Global.getSettings().createCustom(CARD_WIDTH, CARD_HEIGHT, contactButtonPlugin());

        // Full-card clickable area button
        TooltipMakerAPI btnHolder = card.createUIElement(CARD_WIDTH, CARD_HEIGHT, false);
        ButtonAPI btn = btnHolder.addAreaCheckbox("", entry.personId, fBase, fDark, fBright,
                CARD_WIDTH, CARD_HEIGHT, 0f);
        boolean checked = entry.personId.equals(localSelectedPersonId);
        btn.setChecked(checked);
        buttonsByPersonId.put(entry.personId, btn);
        lastButtonChecked.put(entry.personId, checked);

        // Portrait badge plugin
        List<VoterEntry> initial = latestVoters.get(entry.voteOptionId());
        final CommDirectoryPortraitBadgePlugin badgePlugin = new CommDirectoryPortraitBadgePlugin(initial);
        badgesByPersonId.put(entry.personId, badgePlugin);

        // Hover tooltip on the contact card (shows contact details + colored voter names)
        btnHolder.addTooltipTo(new TooltipMakerAPI.TooltipCreator() {
            @Override
            public boolean isTooltipExpandable(Object tooltipParam) {
                return false;
            }

            @Override
            public float getTooltipWidth(Object tooltipParam) {
                return 260f;
            }

            @Override
            public void createTooltip(TooltipMakerAPI tooltip, boolean expanded, Object tooltipParam) {
                tooltip.addPara(entry.name.isEmpty() ? "Contact" : entry.name, fBright, 0f);
                if (!entry.rankAndPost.isEmpty()) {
                    tooltip.addPara(entry.rankAndPost, safeBaseColor(), 3f);
                }
                if (!entry.factionName.isEmpty()) {
                    tooltip.addPara(entry.factionName, safeGrayColor(), 2f);
                }
                List<VoterEntry> voters = badgePlugin.getVoters();
                if (!voters.isEmpty()) {
                    CommDirectoryPortraitBadgePlugin.appendColoredVoterLine(tooltip, voters, 6f);
                } else {
                    tooltip.addPara("Click to suggest this contact to the Host.", safeGrayColor(), 6f);
                }
            }
        }, btn, TooltipMakerAPI.TooltipLocation.RIGHT);
        card.addUIElement(btnHolder).inTL(0f, 0f);

        // 64x64 Contact portrait on the left
        TooltipMakerAPI portEl = card.createUIElement(64f, 64f, false);
        String sprite = resolvePortraitSprite(entry.portraitSprite);
        try {
            portEl.addImage(sprite, 64f, 64f, 0f);
        } catch (RuntimeException ex) {
            log.debug("Multiplayer: fallback portrait for " + entry.personId + ": " + ex.getMessage());
            try {
                portEl.addImage(FALLBACK_PORTRAIT, 64f, 64f, 0f);
            } catch (RuntimeException ignored) {
                // safe no-op in headless/minimal environments
            }
        }
        card.addUIElement(portEl).inTL(2f, 2f);

        // Colored '*' vote badge overlay directly on top of the 64x64 portrait
        CustomPanelAPI badgeOverlay = Global.getSettings().createCustom(64f, 64f, badgePlugin);
        card.addComponent(badgeOverlay).inTL(2f, 2f);

        // Contact name, rank/post, and faction text to the right of the portrait
        TooltipMakerAPI info = card.createUIElement(CARD_WIDTH - 76f, CARD_HEIGHT - 6f, false);
        LabelAPI nameLbl = info.addPara(entry.name.isEmpty() ? "Contact" : entry.name, fBright, 0f);
        if (nameLbl != null && entry.important) {
            nameLbl.setColor(safeHighlightColor());
        }
        if (!entry.rankAndPost.isEmpty()) {
            info.addPara(entry.rankAndPost, fBase, 2f);
        }
        if (!entry.factionName.isEmpty()) {
            info.addPara(entry.factionName, safeGrayColor(), 1f);
        }
        card.addUIElement(info).inTL(72f, 4f);

        return card;
    }

    private static String resolvePortraitSprite(String raw) {
        if (raw == null || raw.trim().isEmpty()) return FALLBACK_PORTRAIT;
        return raw.trim();
    }

    private static Color safeBaseColor() {
        return Global.getSettings() != null ? Misc.getBasePlayerColor() : new Color(170, 222, 255);
    }

    private static Color safeDarkColor() {
        return Global.getSettings() != null ? Misc.getDarkPlayerColor() : new Color(31, 68, 92);
    }

    private static Color safeHighlightColor() {
        return Global.getSettings() != null ? Misc.getHighlightColor() : new Color(255, 210, 100);
    }

    private static Color safeGrayColor() {
        return Global.getSettings() != null ? Misc.getGrayColor() : new Color(170, 175, 185);
    }

    @Override
    public boolean hasCancelButton() {
        return false;
    }

    @Override
    public String getConfirmText() {
        return "Close";
    }

    @Override
    public String getCancelText() {
        return "Close";
    }

    @Override
    public void customDialogConfirm() {
        dismissed = true;
        if (dismissListener != null) dismissListener.onDismissed(dismissedByHost);
    }

    @Override
    public void customDialogCancel() {
        dismissed = true;
        if (dismissListener != null) dismissListener.onDismissed(dismissedByHost);
    }

    private void dispatchContactChanges() {
        if (dismissed) return;
        for (Map.Entry<String, ButtonAPI> e : buttonsByPersonId.entrySet()) {
            String pid = e.getKey();
            boolean nowChecked = e.getValue().isChecked();
            Boolean prev = lastButtonChecked.get(pid);
            if (prev != null && nowChecked != prev.booleanValue()) {
                lastButtonChecked.put(pid, nowChecked);
                if (clickListener != null) {
                    clickListener.onContactClicked(pid);
                }
                break;
            }
        }
    }

    private CustomUIPanelPlugin contactButtonPlugin() {
        return new com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin() {
            @Override
            public void buttonPressed(Object buttonId) {
                dispatchContactChanges();
            }
        };
    }

    @Override
    public CustomUIPanelPlugin getCustomPanelPlugin() {
        return new com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin() {
            @Override
            public void advance(float amount) {
                dispatchContactChanges();
            }

            @Override
            public void buttonPressed(Object buttonId) {
                dispatchContactChanges();
            }
        };
    }
}
