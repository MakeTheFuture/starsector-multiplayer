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
 * Shown to the Guest the first time they join a friend's game, as a two-step choice.
 *   Step 1, Join Mode:
 *     Own Fleet              - command your own fleet alongside the Host
 *     Ride in Host's Fleet   - pilot a ship inside the Host's fleet
 *   Step 2, under Own Fleet:
 *     Start fresh              - a small new fleet
 *     Import from a local save - the fleet from one of your own saves
 *     Clone Host's fleet       - keep the Host's fleet
 *   Step 2, under Ride in Host's Fleet:
 *     Rider Ship               - preferred ship class to pilot
 *     Join the Host's fleet    - confirm riding in the Host's fleet
 */
public final class GuestFleetSetupDialogPlugin implements InteractionDialogPlugin {
    public static final String START_FRESH = "Start fresh";
    public static final String IMPORT = "Import from a local save";
    public static final String CLONE = "Clone Host's fleet";
    public static final String RIDE_IN_HOST = "Ride in Host's Fleet";
    public static final String OWN_FLEET = "Own Fleet";
    public static final String JOIN_HOST_FLEET = "Join the Host's fleet";
    public static final String BACK = "Back";
    public static final String OWN_FLEET_SUMMARY = "Command your own fleet alongside the Host.";
    public static final String RIDE_FLEET_SUMMARY = "Pilot a ship inside the Host's fleet.";

    static final String OPT_FRESH = "mp_guest_fresh";
    static final String OPT_IMPORT = "mp_guest_import";
    static final String OPT_CLONE = "mp_guest_clone";
    static final String OPT_RIDE = "mp_guest_ride";
    static final String OPT_OWN_MODE = "mp_guest_mode_own";
    static final String OPT_RIDE_MODE = "mp_guest_mode_ride";
    static final String OPT_RIDER_SHIP = "mp_guest_rider_ship";
    static final String OPT_BACK = "mp_guest_back";
    static final String OPT_BACK_SAVES = "mp_guest_back_saves";
    static final String OPT_PREV = "mp_guest_prev";
    static final String OPT_NEXT = "mp_guest_next";
    static final String SAVE_PREFIX = "mp_guest_save:";
    static final int SAVES_PER_PAGE = 6;

    private InteractionDialogAPI dialog;
    private boolean pickingSave = false;
    private int page = 0;
    private boolean decided = false;
    /** Preferred rider ship class, kept locally until the rider confirms joining the Host's fleet. */
    private String riderShipPref = "";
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
        try {
            String pref = MultiplayerConfig.get().guestRiderShip;
            riderShipPref = pref == null ? "" : pref.trim();
        } catch (RuntimeException e) {
            riderShipPref = "";
        }
        showMain();
    }

    private TextPanelAPI text() { return dialog.getTextPanel(); }
    private OptionPanelAPI options() { return dialog.getOptionPanel(); }

    /** Step 1: pick the Join Mode. Sub-options stay hidden until a mode is chosen. */
    private void showMain() {
        pickingSave = false;
        text().clear();
        options().clearOptions();
        text().addPara(welcomeHeading(MultiplayerSession.get().getLobbyName()));
        text().addPara("Right now your fleet is the same as the Host's fleet. How would you like to join?");
        text().addPara(OWN_FLEET + ": " + OWN_FLEET_SUMMARY);
        text().addPara(RIDE_IN_HOST + ": " + RIDE_FLEET_SUMMARY);
        options().addOption(OWN_FLEET, OPT_OWN_MODE, OWN_FLEET_SUMMARY + " Start fresh, bring a fleet from one of your saves, or keep a copy of the Host's fleet.");
        options().addOption(RIDE_IN_HOST, OPT_RIDE_MODE, RIDE_FLEET_SUMMARY + " The Host flies on the campaign map, and you join every battle aboard your ship.");
    }

    /** Step 2 under Own Fleet: the three existing starting fleet choices. */
    private void showOwnFleet() {
        pickingSave = false;
        text().clear();
        options().clearOptions();
        text().addPara(OWN_FLEET);
        text().addPara(OWN_FLEET_SUMMARY + " How would you like to start?");
        options().addOption(START_FRESH, OPT_FRESH, "Start with a small new fleet: one " + StarterShipCatalog.defaultStarterDisplayName() + ", some supplies, fuel, crew and credits.");
        options().addOption(IMPORT, OPT_IMPORT, "Use the fleet, cargo and credits from one of your own saved games on this computer.");
        options().addOption(CLONE, OPT_CLONE, "Keep the Host's fleet as it is.");
        options().addOption(BACK, OPT_BACK, "Return to the Join Mode choice.");
        dialog.setOptionOnEscape(BACK, OPT_BACK);
    }

    /** Step 2 under Ride in Host's Fleet: preferred ship class, then confirm. */
    private void showRide() {
        pickingSave = false;
        text().clear();
        options().clearOptions();
        text().addPara(RIDE_IN_HOST);
        text().addPara(RIDE_FLEET_SUMMARY + " You share the Host's fleet and have no separate fleet upkeep.");
        String label = riderShipLabel(riderShipPref);
        options().addOption(label, OPT_RIDER_SHIP, "Choose which ship class you prefer to pilot inside the Host's fleet. Auto picks the smallest available ship that is not the Host's flagship.");
        options().addOption(JOIN_HOST_FLEET, OPT_RIDE, "Join the Host's fleet and pilot your assigned ship.");
        options().addOption(BACK, OPT_BACK, "Return to the Join Mode choice.");
        dialog.setOptionOnEscape(BACK, OPT_BACK);
    }

    /** Label for the rider ship preference option. */
    public static String riderShipLabel(String pref) {
        return "Rider Ship: " + com.makethefuture.multiplayer.net.RiderProtocol.shipPreferenceLabel(pref);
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
        options().addOption(BACK, OPT_BACK_SAVES);
        dialog.setOptionOnEscape(BACK, OPT_BACK_SAVES);
    }

    public void optionSelected(String optionText, Object optionData) {
        if (dialog == null || optionData == null) return;
        String id = String.valueOf(optionData);
        GuestFleetController g = GuestFleetController.get();
        if (OPT_OWN_MODE.equals(id)) {
            showOwnFleet();
        } else if (OPT_RIDE_MODE.equals(id)) {
            showRide();
        } else if (OPT_RIDER_SHIP.equals(id)) {
            riderShipPref = com.makethefuture.multiplayer.net.RiderProtocol.nextShipPreference(riderShipPref);
            showRide();
        } else if (OPT_FRESH.equals(id)) {
            decided = true;
            g.chooseStartFresh();
            dialog.dismiss();
        } else if (OPT_CLONE.equals(id)) {
            decided = true;
            g.chooseCloneHost();
            dialog.dismiss();
        } else if (OPT_RIDE.equals(id)) {
            decided = true;
            // Remember the preferred ship class first; choosing to ride keeps any preference already pinned.
            MultiplayerConfig.pinGuestStartChoice(com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER, "", riderShipPref);
            g.chooseRideInHostFleet();
            dialog.dismiss();
        } else if (OPT_IMPORT.equals(id)) {
            page = 0;
            showSaves();
        } else if (OPT_BACK.equals(id)) {
            showMain();
        } else if (OPT_BACK_SAVES.equals(id)) {
            showOwnFleet();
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
