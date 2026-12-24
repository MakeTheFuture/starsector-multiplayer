package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.5.0: shown to the Guest the first time they join a friend's game.
 *   Start fresh              - a small new fleet
 *   Import from a local save - the fleet from one of your own saves
 *   Clone Host's fleet       - keep the Host's fleet
 */
public final class GuestFleetSetupDialogPlugin implements InteractionDialogPlugin {
    public static final String START_FRESH = "Start fresh";
    public static final String IMPORT = "Import from a local save";
    public static final String CLONE = "Clone Host's fleet";
    public static final String RIDE_IN_HOST = "Ride in Host's Fleet";

    static final String OPT_FRESH = "mp_guest_fresh";
    static final String OPT_IMPORT = "mp_guest_import";
    static final String OPT_CLONE = "mp_guest_clone";
    static final String OPT_RIDE = "mp_guest_ride";
    static final String OPT_BACK = "mp_guest_back";
    static final String OPT_PREV = "mp_guest_prev";
    static final String OPT_NEXT = "mp_guest_next";
    static final String SAVE_PREFIX = "mp_guest_save:";
    static final int SAVES_PER_PAGE = 6;

    private InteractionDialogAPI dialog;
    private boolean pickingSave = false;
    private int page = 0;
    private boolean decided = false;
    private final List<MultiplayerHelperClient.Save> saves = new ArrayList<MultiplayerHelperClient.Save>();

    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        try {
            MultiplayerHelperClient.Snapshot snap = MultiplayerHelperClient.session().snapshot();
            if (snap != null && snap.saves != null) {
                for (MultiplayerHelperClient.Save s : snap.saves) {
                    if (MultiplayerMenuUI.isSelectableSave(s)) saves.add(s);
                }
            }
            MultiplayerHelperClient.session().refresh();
        } catch (RuntimeException e) {
            // no saves listed
        }
        showMain();
    }

    private TextPanelAPI text() { return dialog.getTextPanel(); }
    private OptionPanelAPI options() { return dialog.getOptionPanel(); }

    private void showMain() {
        pickingSave = false;
        text().clear();
        options().clearOptions();
        text().addPara(welcomeHeading(MultiplayerSession.get().getLobbyName()));
        text().addPara("Right now your fleet is the same as the Host's fleet. How would you like to start?");
        options().addOption(START_FRESH, OPT_FRESH, "Start with a small new fleet: one Wolf frigate, some supplies, fuel, crew and credits.");
        options().addOption(IMPORT, OPT_IMPORT, "Use the fleet, cargo and credits from one of your own saved games on this computer.");
        options().addOption(CLONE, OPT_CLONE, "Keep the Host's fleet as it is.");
        options().addOption(RIDE_IN_HOST, OPT_RIDE, "Pilot one ship inside the Host's fleet with no separate fleet upkeep.");
        dialog.setOptionOnEscape(CLONE, OPT_CLONE);
    }

    private void showSaves() {
        pickingSave = true;
        text().clear();
        options().clearOptions();
        if (saves.isEmpty()) {
            try {
                MultiplayerHelperClient.Snapshot snap = MultiplayerHelperClient.session().snapshot();
                if (snap != null && snap.saves != null) {
                    for (MultiplayerHelperClient.Save s : snap.saves) {
                        if (MultiplayerMenuUI.isSelectableSave(s)) saves.add(s);
                    }
                }
            } catch (RuntimeException e) {
                // none
            }
        }
        if (saves.isEmpty()) {
            text().addPara("No saved games were found on this computer. Start Multiplayer Helper to see your saves.",
                    Misc.getNegativeHighlightColor());
        } else {
            text().addPara("Choose the saved game whose fleet you want to use.");
            int pages = (saves.size() + SAVES_PER_PAGE - 1) / SAVES_PER_PAGE;
            if (page >= pages) page = pages - 1;
            if (page < 0) page = 0;
            for (int i = page * SAVES_PER_PAGE; i < Math.min(saves.size(), (page + 1) * SAVES_PER_PAGE); i++) {
                options().addOption(saves.get(i).name, SAVE_PREFIX + i);
            }
            if (pages > 1) {
                options().addOption("Previous saves", OPT_PREV);
                options().addOption("Next saves", OPT_NEXT);
                if (page == 0) options().setEnabled(OPT_PREV, false);
                if (page >= pages - 1) options().setEnabled(OPT_NEXT, false);
            }
        }
        options().addOption("Back", OPT_BACK);
        dialog.setOptionOnEscape("Back", OPT_BACK);
    }

    public void optionSelected(String optionText, Object optionData) {
        if (dialog == null || optionData == null) return;
        String id = String.valueOf(optionData);
        GuestFleetController g = GuestFleetController.get();
        if (OPT_FRESH.equals(id)) {
            decided = true;
            g.chooseStartFresh();
            dialog.dismiss();
        } else if (OPT_CLONE.equals(id)) {
            decided = true;
            g.chooseCloneHost();
            dialog.dismiss();
        } else if (OPT_RIDE.equals(id)) {
            decided = true;
            g.chooseRideInHostFleet();
            dialog.dismiss();
        } else if (OPT_IMPORT.equals(id)) {
            page = 0;
            showSaves();
        } else if (OPT_BACK.equals(id)) {
            showMain();
        } else if (OPT_PREV.equals(id)) {
            page--;
            showSaves();
        } else if (OPT_NEXT.equals(id)) {
            page++;
            showSaves();
        } else if (id.startsWith(SAVE_PREFIX)) {
            try {
                int i = Integer.parseInt(id.substring(SAVE_PREFIX.length()));
                if (i >= 0 && i < saves.size()) {
                    decided = true;
                    g.chooseImport(saves.get(i).name);
                    dialog.dismiss();
                }
            } catch (NumberFormatException e) {
                // ignore
            }
        }
    }

    public void optionMousedOver(String optionText, Object optionData) {}
    public void advance(float amount) {}
    public void backFromEngagement(EngagementResultAPI battleResult) {
        if (dialog != null) dialog.dismiss();
    }
    public Object getContext() { return null; }
    public Map<String, MemoryAPI> getMemoryMap() { return null; }

    /** Player-facing welcome line using the lobby name when known. */
    public static String welcomeHeading(String lobbyName) {
        if (lobbyName == null || lobbyName.trim().isEmpty() || "Multiplayer Game".equalsIgnoreCase(lobbyName.trim())) {
            return "Welcome to the game!";
        }
        return "Welcome to " + lobbyName.trim() + "!";
    }

    /** If the dialog closes without a choice, keep the current fleet. */
    public boolean wasDecided() { return decided; }
}
