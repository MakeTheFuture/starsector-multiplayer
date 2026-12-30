package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;
import java.util.IdentityHashMap;
import java.util.Map;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.RiderProtocol.RememberedShipStatus;
import com.fs.starfarer.api.campaign.FleetMemberPickerListener;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.TextPanelAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;

/**
 * Shown to a returning rider in Ride in Host's Fleet mode once the Host has answered with the
 * status of the ship they piloted last time. Offers four ways to enter the Host's fleet:
 *   - Rejoin your previous ship (grayed out unless that ship is still available)
 *   - Bring ships from one of your saves (opens a list of the rider's own saved games)
 *   - Let the Host assign a ship
 *   - Start with a fresh ship
 * The choice is recorded on the rider's session and sent to the Host as RIDER_REJOIN_CHOICE.
 */
public final class RiderRejoinChoiceDialogPlugin implements InteractionDialogPlugin {
    private static final Logger log = Logger.getLogger(RiderRejoinChoiceDialogPlugin.class);

    public static final String OPT_REJOIN = "mp_rider_rejoin_previous";
    public static final String OPT_IMPORT = "mp_rider_rejoin_import";
    public static final String OPT_HOST_ASSIGN = "mp_rider_rejoin_host_assign";
    public static final String OPT_FRESH = "mp_rider_rejoin_fresh";
    public static final String OPT_BACK = "mp_rider_rejoin_back";
    public static final String OPT_PREV = "mp_rider_rejoin_prev";
    public static final String OPT_NEXT = "mp_rider_rejoin_next";
    public static final String SAVE_PREFIX = "mp_rider_rejoin_save:";
    static final int SAVES_PER_PAGE = 6;

    public static final String LABEL_REJOIN = "Rejoin your previous ship";
    public static final String LABEL_IMPORT = "Bring ships from one of your saves";
    public static final String LABEL_HOST_ASSIGN = "Let the Host assign a ship";
    public static final String LABEL_FRESH = "Start with a fresh ship";
    public static final String LABEL_BACK = "Back";

    public static final String CHOICE_REJOIN = "rejoin";
    public static final String CHOICE_IMPORT = "import";
    public static final String CHOICE_HOST_ASSIGN = "host_assign";
    public static final String CHOICE_FRESH = "fresh";

    private final RememberedShipStatus remembered;
    private final List<MultiplayerHelperClient.Save> saves = new ArrayList<MultiplayerHelperClient.Save>();
    private InteractionDialogAPI dialog;
    private boolean decided = false;
    private String choice = "";
    private int page = 0;
    private boolean showingSaves = false;

    /** Save chosen for import; the fleet text is read in the background by the Multiplayer Helper. */
    private volatile String importSaveName = "";
    private volatile boolean importDone = false;
    private volatile boolean importOk = false;
    private volatile String importFleet = "";
    private volatile MultiplayerHelperClient.SaveReadResult importRead = null;

    private final boolean afterDecline;

    public RiderRejoinChoiceDialogPlugin(RememberedShipStatus remembered) {
        this(remembered, false);
    }

    /** afterDecline: shown again because the Host declined the rider's previous request. */
    public RiderRejoinChoiceDialogPlugin(RememberedShipStatus remembered, boolean afterDecline) {
        this.remembered = remembered == null ? new RememberedShipStatus() : remembered;
        this.afterDecline = afterDecline;
    }

    public RememberedShipStatus getRemembered() { return remembered; }
    public boolean wasDecided() { return decided; }
    public String getChoice() { return choice; }
    public boolean isShowingSaves() { return showingSaves; }
    public boolean isReadingSave() { return !importSaveName.isEmpty() && !decided; }

    /** True when the returning rider has a remembered ship at all (anything other than NONE). */
    public static boolean shouldOffer(RememberedShipStatus s) {
        return s != null && !s.isNone();
    }

    /** The Rejoin option is selectable only while the remembered ship is still available. */
    public static boolean rejoinEnabled(RememberedShipStatus s) {
        return s != null && s.isAlive();
    }

    /** Label of the Rejoin option, naming the remembered ship when its name is known. */
    public static String rejoinLabel(RememberedShipStatus s) {
        String name = s == null || s.shipName == null ? "" : s.shipName.trim();
        return name.isEmpty() ? LABEL_REJOIN : LABEL_REJOIN + ": " + name;
    }

    /** Hover text for the Rejoin option, explaining why it is grayed out when it is. */
    public static String rejoinTooltip(RememberedShipStatus s) {
        if (rejoinEnabled(s)) return "Return to the ship you piloted the last time you rode in the Host's fleet.";
        if (s != null && s.isRemoved()) {
            return "Your previous ship was removed from the Host's fleet, so you cannot rejoin it. Choose another way to join.";
        }
        if (s != null && s.isUnavailable()) {
            return "Your previous ship is still in the Host's fleet, but it is the Host's flagship or another player is piloting it. Choose another way to join.";
        }
        return "Your previous ship was destroyed, so you cannot rejoin it. Choose another way to join.";
    }

    /** Line in the dialog text describing the remembered ship. */
    public static String statusLine(RememberedShipStatus s) {
        String name = s == null || s.shipName == null ? "" : s.shipName.trim();
        String ship = name.isEmpty() ? "Your previous ship" : "Your previous ship, " + name + ",";
        if (rejoinEnabled(s)) return ship + " is still in the Host's fleet and ready for you.";
        if (s != null && s.isRemoved()) return ship + " was removed from the Host's fleet.";
        if (s != null && s.isUnavailable()) return ship + " is still in the Host's fleet, but you cannot pilot it right now.";
        return ship + " was destroyed.";
    }

    /** Maps an option id to the recorded choice, or "" for unknown ids. */
    public static String choiceForOption(String optionId) {
        if (OPT_REJOIN.equals(optionId)) return CHOICE_REJOIN;
        if (OPT_IMPORT.equals(optionId)) return CHOICE_IMPORT;
        if (OPT_HOST_ASSIGN.equals(optionId)) return CHOICE_HOST_ASSIGN;
        if (OPT_FRESH.equals(optionId)) return CHOICE_FRESH;
        return "";
    }

    @Override
    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        showChoices();
    }

    private void showChoices() {
        showingSaves = false;
        if (dialog == null) return;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();

        if (afterDecline) {
            text.addParagraph("The Host declined your request", com.fs.starfarer.api.util.Misc.getNegativeHighlightColor());
            text.addParagraph(com.makethefuture.multiplayer.net.RiderProtocol.declinedNotice());
        } else {
            text.addParagraph("Welcome back to the Host's fleet");
            text.addParagraph(statusLine(remembered));
        }
        text.addParagraph("How would you like to join the Host's fleet?");

        opts.addOption(rejoinLabel(remembered), OPT_REJOIN, rejoinTooltip(remembered));
        if (!rejoinEnabled(remembered)) {
            opts.setEnabled(OPT_REJOIN, false);
            opts.setTooltip(OPT_REJOIN, rejoinTooltip(remembered));
        }
        opts.addOption(LABEL_IMPORT, OPT_IMPORT, "Choose ships from one of your own saved games on this computer.");
        opts.addOption(LABEL_HOST_ASSIGN, OPT_HOST_ASSIGN, "Let the Host pick a ship from the fleet for you to pilot.");
        opts.addOption(LABEL_FRESH, OPT_FRESH, "Start with a new starter ship in the Host's fleet.");
    }

    private void loadSaves() {
        saves.clear();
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
    }

    private void showSaves() {
        showingSaves = true;
        if (dialog == null) return;
        TextPanelAPI text = dialog.getTextPanel();
        OptionPanelAPI opts = dialog.getOptionPanel();
        text.clear();
        opts.clearOptions();
        text.addParagraph("Bring ships from one of your saves");
        if (saves.isEmpty()) {
            text.addParagraph("No saved games were found on this computer. Start Multiplayer Helper to see your saves.");
        } else {
            text.addParagraph("Pick a save to choose ships from.");
            int pages = (saves.size() + SAVES_PER_PAGE - 1) / SAVES_PER_PAGE;
            if (page >= pages) page = Math.max(0, pages - 1);
            for (int i = page * SAVES_PER_PAGE; i < Math.min(saves.size(), (page + 1) * SAVES_PER_PAGE); i++) {
                String label = saves.get(i).name;
                if (saves.get(i).shipCount > 0) label += " (" + saves.get(i).shipCount + (saves.get(i).shipCount == 1 ? " ship)" : " ships)");
                opts.addOption(label, SAVE_PREFIX + i);
            }
            if (pages > 1) {
                opts.addOption("Previous saves", OPT_PREV);
                opts.addOption("Next saves", OPT_NEXT);
                if (page == 0) opts.setEnabled(OPT_PREV, false);
                if (page >= pages - 1) opts.setEnabled(OPT_NEXT, false);
            }
        }
        opts.addOption(LABEL_BACK, OPT_BACK);
    }

    private void decide(String picked, String ships) {
        decided = true;
        choice = picked;
        MultiplayerSession.get().sendRiderRejoinChoice(picked, ships);
        if (dialog != null) dialog.dismiss();
    }

    @Override
    public void optionSelected(String optionText, Object optionData) {
        if (decided || optionData == null) return;
        String id = String.valueOf(optionData);
        if (showingSaves) {
            if (OPT_BACK.equals(id)) {
                showChoices();
            } else if (OPT_PREV.equals(id)) {
                if (page > 0) page--;
                showSaves();
            } else if (OPT_NEXT.equals(id)) {
                page++;
                showSaves();
            } else if (id.startsWith(SAVE_PREFIX) && importSaveName.isEmpty()) {
                try {
                    int i = Integer.parseInt(id.substring(SAVE_PREFIX.length()));
                    if (i >= 0 && i < saves.size()) startImport(saves.get(i).name);
                } catch (NumberFormatException e) {
                    // ignore
                }
            }
            return;
        }
        String picked = choiceForOption(id);
        if (picked.isEmpty()) return;
        if (CHOICE_REJOIN.equals(picked) && !rejoinEnabled(remembered)) {
            // Grayed out: ignore, the rider must pick another way to join.
            return;
        }
        if (CHOICE_IMPORT.equals(picked)) {
            page = 0;
            loadSaves();
            showSaves();
            return;
        }
        decide(picked, "");
    }

    private void startImport(String saveName) {
        importSaveName = saveName == null ? "" : saveName;
        importDone = false;
        importOk = false;
        importFleet = "";
        importRead = new MultiplayerHelperClient.SaveReadResult(importSaveName, "", "");
        if (dialog != null) {
            dialog.getTextPanel().addParagraph("Reading " + importSaveName + "...");
        }
        log.info("Multiplayer: rider rejoin import reading save '" + importSaveName + "'");
        try {
            MultiplayerHelperClient.readSaveFleet(importSaveName, new MultiplayerHelperClient.SaveFleetCallback() {
                public void details(MultiplayerHelperClient.SaveReadResult result) {
                    importRead = result;
                }
                public void done(boolean ok, boolean found, String fleet) {
                    importOk = ok && found;
                    importFleet = fleet == null ? "" : fleet;
                    importDone = true;
                }
            });
        } catch (RuntimeException e) {
            importRead = new MultiplayerHelperClient.SaveReadResult(importSaveName, "", "could not start reading the save: " + e.toString());
            importDone = true;
        }
    }

    @Override public void optionMousedOver(String optionText, Object optionData) {}

    @Override
    public void advance(float amount) {
        if (decided || importSaveName.isEmpty() || !importDone) return;
        String fleet = importFleet;
        if (importOk && GuestFleetController.hasShips(fleet)) {
            importSaveName = "";
            importDone = false;
            openImportShipPicker(fleet);
            return;
        }
        MultiplayerHelperClient.SaveReadResult read = importRead;
        if (read == null) read = new MultiplayerHelperClient.SaveReadResult(importSaveName, "", "");
        String reason = read.reason;
        if (reason.isEmpty()) reason = importOk ? "saved fleet contains no ships"
                : "Multiplayer Helper did not return the saved fleet";
        log.warn("Multiplayer: rider rejoin import could not read ships | " + read.logFields(reason));
        importSaveName = "";
        importDone = false;
        if (dialog != null) {
            dialog.getTextPanel().addParagraph("No ships could be read from that saved game. Choose another save or go back.");
        }
    }

    @Override public void backFromEngagement(EngagementResultAPI battleResult) {
        if (dialog != null) dialog.dismiss();
    }
    @Override public Object getContext() { return null; }
    @Override public Map<String, MemoryAPI> getMemoryMap() { return null; }

    private void openImportShipPicker(final String rawFleet) {
        final List<Integer> previewIndices = new ArrayList<Integer>();
        final List<FleetMemberAPI> previews = GuestFleetController.materializePreviewShips(rawFleet, previewIndices);
        if (dialog == null || previews.isEmpty()) {
            decide(CHOICE_IMPORT, rawFleet);
            return;
        }
        final Map<FleetMemberAPI, Integer> indexByMember = new IdentityHashMap<FleetMemberAPI, Integer>();
        for (int i = 0; i < previews.size() && i < previewIndices.size(); i++) {
            indexByMember.put(previews.get(i), previewIndices.get(i));
        }
        dialog.showFleetMemberPickerDialog(
                "Select the ships to bring into the Host's fleet", "Bring Selected", "Cancel",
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
                        decide(CHOICE_IMPORT, filtered);
                    }
                    @Override public void cancelledFleetMemberPicking() {
                        showSaves();
                    }
                });
    }
}
