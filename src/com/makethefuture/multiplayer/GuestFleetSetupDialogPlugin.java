package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import com.fs.starfarer.api.campaign.FleetMemberPickerListener;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Lean first-join setup dialog for a Guest:
 *   Step 1: Own Fleet vs Ride in Host's Fleet (1-2 crisp lines + clean buttons)
 *   Step 2 (Own Fleet): Start fresh, Import from a local save (with native visual ship picker), or Clone Host's fleet.
 *   Step 2 (Ride in Host's Fleet): Confirm joining (always defaults ship assignment to "auto" — no preferred-class clutter).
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
    public static final String SPECTATE_READ_ONLY = "Spectate (Read-Only)";
    public static final String START_SPECTATING = "Start Spectating";
    public static final String SPECTATE_SUMMARY = "Watch the Host's campaign, dialogues, and battles read-only without taking control.";

    static final String OPT_FRESH = "mp_guest_fresh";
    static final String OPT_IMPORT = "mp_guest_import";
    static final String OPT_CLONE = "mp_guest_clone";
    static final String OPT_RIDE = "mp_guest_ride";
    static final String OPT_OWN_MODE = "mp_guest_mode_own";
    static final String OPT_RIDE_MODE = "mp_guest_mode_ride";
    static final String OPT_SPECTATE_MODE = "mp_guest_mode_spectate";
    static final String OPT_SPECTATE = "mp_guest_spectate";
    static final String OPT_BACK = "mp_guest_back";
    static final String OPT_BACK_SAVES = "mp_guest_back_saves";
    static final String OPT_PREV = "mp_guest_prev";
    static final String OPT_NEXT = "mp_guest_next";
    static final String SAVE_PREFIX = "mp_guest_save:";
    static final String PRESET_PREFIX = "mp_guest_preset:";
    static final int SAVES_PER_PAGE = 6;

    private InteractionDialogAPI dialog;
    private boolean pickingSave = false;
    private boolean pickingPreset = false;
    private int page = 0;
    private boolean decided = false;
    private List<StarterShipCatalog.StarterShip> presets = new ArrayList<StarterShipCatalog.StarterShip>();
    private final List<MultiplayerHelperClient.Save> saves = new ArrayList<MultiplayerHelperClient.Save>();

    private volatile String importSaveName = "";
    private volatile boolean importDone = false;
    private volatile boolean importOk = false;
    private volatile String importFleet = "";
    private volatile MultiplayerHelperClient.SaveReadResult importRead = null;
    private String pickerSaveName = "";
    private static final org.apache.log4j.Logger log =
            com.fs.starfarer.api.Global.getLogger(GuestFleetSetupDialogPlugin.class);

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
        } catch (RuntimeException ignored) {}
        showMain();
    }

    private TextPanelAPI text() { return dialog.getTextPanel(); }
    private OptionPanelAPI options() { return dialog.getOptionPanel(); }

    private void showMain() {
        pickingSave = false;
        pickingPreset = false;
        text().clear();
        options().clearOptions();
        text().addPara(welcomeHeading(MultiplayerSession.get().getLobbyName()), Misc.getHighlightColor());
        text().addPara("Choose how you want to join this game.");
        options().addOption(OWN_FLEET, OPT_OWN_MODE, OWN_FLEET_SUMMARY);
        options().addOption(RIDE_IN_HOST, OPT_RIDE_MODE, RIDE_FLEET_SUMMARY);
        options().addOption(SPECTATE_READ_ONLY, OPT_SPECTATE_MODE, SPECTATE_SUMMARY);
    }

    private void showOwnFleet() {
        pickingSave = false;
        text().clear();
        options().clearOptions();
        text().addPara(OWN_FLEET, Misc.getHighlightColor());
        text().addPara(OWN_FLEET_SUMMARY);
        options().addOption(START_FRESH, OPT_FRESH, "Start with a small new fleet (" + StarterShipCatalog.defaultStarterDisplayName() + ").");
        options().addOption(IMPORT, OPT_IMPORT, "Pick ships from one of your saved games on this computer.");
        options().addOption(CLONE, OPT_CLONE, "Keep a copy of the Host's fleet.");
        options().addOption(BACK, OPT_BACK);
        dialog.setOptionOnEscape(BACK, OPT_BACK);
    }

    private void showRide() {
        pickingSave = false;
        text().clear();
        options().clearOptions();
        text().addPara(RIDE_IN_HOST, Misc.getHighlightColor());
        text().addPara(RIDE_FLEET_SUMMARY + " The Host assigns your ship when you join.");
        options().addOption(JOIN_HOST_FLEET, OPT_RIDE, "Join the Host's fleet as a co-pilot.");
        options().addOption(BACK, OPT_BACK);
        dialog.setOptionOnEscape(BACK, OPT_BACK);
    }

    private void showSpectate() {
        pickingSave = false;
        text().clear();
        options().clearOptions();
        text().addPara(SPECTATE_READ_ONLY, Misc.getHighlightColor());
        text().addPara(SPECTATE_SUMMARY + " No ships, crew, or upkeep are added to the Host's fleet.");
        options().addOption(START_SPECTATING, OPT_SPECTATE, "Join in read-only Spectator mode.");
        options().addOption(BACK, OPT_BACK);
        dialog.setOptionOnEscape(BACK, OPT_BACK);
    }

    public static String welcomeHeading(String lobbyName) {
        if (lobbyName == null || lobbyName.trim().isEmpty() || "Multiplayer Game".equalsIgnoreCase(lobbyName.trim())) {
            return "Welcome to the game!";
        }
        return "Welcome to " + lobbyName.trim() + "!";
    }

    public boolean wasDecided() { return decided; }

    private void showStarterPresets() {
        pickingPreset = true;
        pickingSave = false;
        presets = StarterShipCatalog.discoverOrFallback();
        text().clear();
        options().clearOptions();
        text().addPara(START_FRESH, Misc.getHighlightColor());
        text().addPara("Pick a starting fleet preset.");
        for (int i = 0; i < presets.size(); i++) {
            StarterShipCatalog.StarterShip p = presets.get(i);
            String label = p.shortTitle() + " - " + p.shipSummary() + " (" + p.creditsText() + ")";
            options().addOption(label, PRESET_PREFIX + i, p.label);
        }
        options().addOption(BACK, OPT_BACK_SAVES);
        dialog.setOptionOnEscape(BACK, OPT_BACK_SAVES);
    }

    private void showSaves() {
        pickingSave = true;
        pickingPreset = false;
        try {
            MultiplayerHelperClient.Snapshot snap = MultiplayerHelperClient.session().snapshot();
            if (snap != null && snap.saves != null) {
                saves.clear();
                for (MultiplayerHelperClient.Save s : snap.saves) {
                    if (MultiplayerMenuUI.isSelectableSave(s)) saves.add(s);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not refresh local saves for import | reason="
                    + MultiplayerHelperClient.logValue(e.toString()));
        }
        text().clear();
        options().clearOptions();
        text().addPara(IMPORT, Misc.getHighlightColor());
        if (saves.isEmpty()) {
            text().addPara("No saved games were found on this computer.", Misc.getGrayColor());
        } else {
            text().addPara("Pick a save to choose ships from.");
            int pages = (saves.size() + SAVES_PER_PAGE - 1) / SAVES_PER_PAGE;
            if (page >= pages) page = Math.max(0, pages - 1);
            for (int i = page * SAVES_PER_PAGE; i < Math.min(saves.size(), (page + 1) * SAVES_PER_PAGE); i++) {
                MultiplayerHelperClient.Save s = saves.get(i);
                String label = s.name + (s.shipCount > 0 ? " (" + s.shipCount + (s.shipCount == 1 ? " ship)" : " ships)") : "");
                options().addOption(label, SAVE_PREFIX + i);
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

    private void startSaveRead(String saveName) {
        importSaveName = saveName == null ? "" : saveName.trim();
        importDone = false;
        importOk = false;
        importFleet = "";
        importRead = new MultiplayerHelperClient.SaveReadResult(importSaveName, "", "");
        text().clear();
        options().clearOptions();
        text().addPara("Reading ships from " + importSaveName + "...", Misc.getGrayColor());
        try {
            MultiplayerHelperClient.readSaveFleet(importSaveName, new MultiplayerHelperClient.SaveFleetCallback() {
                @Override public void details(MultiplayerHelperClient.SaveReadResult result) {
                    importRead = result;
                }
                @Override public void done(boolean ok, boolean found, String fleet) {
                    importOk = ok && found && fleet != null && !fleet.trim().isEmpty();
                    importFleet = fleet == null ? "" : fleet;
                    importDone = true;
                }
            });
        } catch (RuntimeException e) {
            importRead = new MultiplayerHelperClient.SaveReadResult(importSaveName, "", "could not start reading the save: " + e.toString());
            importOk = false;
            importDone = true;
        }
    }

    private void openImportShipPicker(final String rawFleet) {
        final List<Integer> previewIndices = new ArrayList<Integer>();
        final List<FleetMemberAPI> previews = GuestFleetController.materializePreviewShips(rawFleet, previewIndices);
        if (dialog == null || previews.isEmpty()) {
            decided = true;
            GuestFleetController.get().chooseImportFiltered(pickerSaveName, rawFleet);
            if (dialog != null) dialog.dismiss();
            return;
        }
        final Map<FleetMemberAPI, Integer> indexByMember = new IdentityHashMap<FleetMemberAPI, Integer>();
        for (int i = 0; i < previews.size() && i < previewIndices.size(); i++) {
            indexByMember.put(previews.get(i), previewIndices.get(i));
        }
        dialog.showFleetMemberPickerDialog(
                "Select the ships to bring from this save", "Import Selected", "Cancel",
                3, 7, 58f, false, true,
                previews,
                new FleetMemberPickerListener() {
                    @Override public void pickedFleetMembers(List<FleetMemberAPI> members) {
                        List<Integer> picked = new ArrayList<Integer>();
                        if (members != null) {
                            for (FleetMemberAPI m : members) {
                                Integer idx = indexByMember.get(m);
                                if (idx != null) picked.add(idx);
                            }
                        }
                        String filtered = GuestFleetController.filterSerializedFleet(rawFleet, picked);
                        if (filtered.isEmpty()) {
                            showSaves();
                            return;
                        }
                        decided = true;
                        GuestFleetController.get().chooseImportFiltered(pickerSaveName, filtered);
                        if (dialog != null) dialog.dismiss();
                    }
                    @Override public void cancelledFleetMemberPicking() {
                        showSaves();
                    }
                });
    }

    public void optionSelected(String optionText, Object optionData) {
        if (decided || optionData == null) return;
        String id = String.valueOf(optionData);
        if (OPT_OWN_MODE.equals(id)) {
            showOwnFleet();
        } else if (OPT_RIDE_MODE.equals(id)) {
            showRide();
        } else if (OPT_SPECTATE_MODE.equals(id)) {
            showSpectate();
        } else if (OPT_BACK.equals(id)) {
            showMain();
        } else if (OPT_BACK_SAVES.equals(id)) {
            showOwnFleet();
        } else if (OPT_FRESH.equals(id)) {
            List<StarterShipCatalog.StarterShip> found = StarterShipCatalog.discoverOrFallback();
            if (found.size() > 1) {
                showStarterPresets();
            } else {
                decided = true;
                GuestFleetController.get().chooseStartFresh(found.isEmpty() ? "" : found.get(0).optionId);
                dialog.dismiss();
            }
        } else if (pickingPreset && id.startsWith(PRESET_PREFIX)) {
            try {
                int i = Integer.parseInt(id.substring(PRESET_PREFIX.length()));
                if (i >= 0 && i < presets.size()) {
                    decided = true;
                    GuestFleetController.get().chooseStartFresh(presets.get(i).optionId);
                    dialog.dismiss();
                }
            } catch (NumberFormatException ignored) {}
        } else if (OPT_CLONE.equals(id)) {
            decided = true;
            GuestFleetController.get().chooseCloneHost();
            dialog.dismiss();
        } else if (OPT_IMPORT.equals(id)) {
            page = 0;
            showSaves();
        } else if (OPT_RIDE.equals(id)) {
            decided = true;
            MultiplayerConfig.pinGuestStartChoice(com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER, "", "auto");
            GuestFleetController.get().chooseRideInHostFleet();
            dialog.dismiss();
        } else if (OPT_SPECTATE.equals(id)) {
            decided = true;
            GuestFleetController.get().chooseSpectate();
            dialog.dismiss();
        } else if (pickingSave && OPT_PREV.equals(id)) {
            if (page > 0) page--;
            showSaves();
        } else if (pickingSave && OPT_NEXT.equals(id)) {
            page++;
            showSaves();
        } else if (pickingSave && id.startsWith(SAVE_PREFIX) && importSaveName.isEmpty()) {
            try {
                int i = Integer.parseInt(id.substring(SAVE_PREFIX.length()));
                if (i >= 0 && i < saves.size()) startSaveRead(saves.get(i).name);
            } catch (NumberFormatException ignored) {}
        }
    }

    public void optionMousedOver(String optionText, Object optionData) {}
    public void advance(float amount) {
        if (decided || importSaveName.isEmpty() || !importDone) return;
        String fleet = importFleet;
        pickerSaveName = importSaveName;
        importSaveName = "";
        importDone = false;
        if (importOk && GuestFleetController.hasShips(fleet)) {
            openImportShipPicker(fleet);
        } else {
            MultiplayerHelperClient.SaveReadResult read = importRead;
            if (read == null) read = new MultiplayerHelperClient.SaveReadResult(pickerSaveName, "", "");
            String reason = read.reason;
            if (reason.isEmpty()) reason = importOk || !fleet.trim().isEmpty()
                    ? "saved fleet contains no ships" : "Multiplayer Helper did not return the saved fleet";
            log.warn("Multiplayer: saved-fleet import failed in fleet setup | " + read.logFields(reason));
            text().clear();
            text().addPara("Could not read the fleet from that save.", Misc.getNegativeHighlightColor());
            showSaves();
        }
    }
    public void backFromEngagement(EngagementResultAPI battleResult) {}
    public Object getContext() { return null; }
    public Map<String, MemoryAPI> getMemoryMap() { return null; }
}
