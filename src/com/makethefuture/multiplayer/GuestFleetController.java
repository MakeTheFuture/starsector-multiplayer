package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.TradeProtocol.Bundle;
import com.makethefuture.multiplayer.net.TradeProtocol.Entry;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoAPI.CargoItemType;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.combat.ViewportAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;

/**
 * 0.5.0: the Guest's own fleet.
 *
 * When the Guest joins a friend's game they start with the Host's fleet (the shared save).
 * On the first join to a game, the Guest chooses how to start:
 *   Start fresh              - a small new fleet (one Wolf frigate, supplies, fuel and credits)
 *   Import from a local save - the fleet, cargo and credits from one of the Guest's own saves
 *   Clone Host's fleet       - keep the Host's fleet as it is
 * Afterwards the Guest's fleet is kept by Multiplayer Helper for that game, and brought back
 * when the Guest joins the same game again (or after the game closed unexpectedly).
 *
 * The kept fleet uses Multiplayer Helper's plain line format:
 *   credits=<n>
 *   ship|<hull>|<variant>|<stock>|<name>|<slot=weapon;...>|<hullmods>|<wings>
 *   item|<type>|<id or id:data>|<count>
 */
public final class GuestFleetController {
    private static final Logger log = Global.getLogger(GuestFleetController.class);
    private static final GuestFleetController INSTANCE = new GuestFleetController();

    public static GuestFleetController get() { return INSTANCE; }

    /** Sector memory: set once the Guest chose how to start in this game. */
    public static final String MEM_SETUP_DONE = "$multiplayerGuestFleetSetupDone";
    /** How often the Guest's fleet is kept while linked. */
    public static final long SAVE_INTERVAL_MS = 20000L;
    /** How long to wait for Multiplayer Helper to answer before going ahead without it. */
    public static final long LOOKUP_TIMEOUT_MS = 8000L;

    public static final long FRESH_CREDITS = 10000L;
    public static final float FRESH_SUPPLIES = 40f;
    public static final float FRESH_FUEL = 40f;
    public static final int FRESH_CREW = 30;

    enum Stage { IDLE, LOOKING_UP, CHOOSING, IMPORTING, READY }

    /** A kept fleet, parsed from the plain line format. */
    public static final class FleetRecord {
        public long credits = 0;
        public boolean hasCredits = false;
        public final List<ShipRecord> ships = new ArrayList<ShipRecord>();
        public final List<Entry> items = new ArrayList<Entry>();
    }

    public static final class ShipRecord {
        public String hull = "";
        public String variant = "";
        public boolean stock = false;
        public String name = "";
        public String slots = "";
        public String hullmods = "";
        public String wings = "";
        public int vents = 0;
        public int caps = 0;
    }

    private Stage stage = Stage.IDLE;
    private String key = "";
    private long lookupStartedMs = 0;
    private volatile int lookupSerial = 0;
    private volatile boolean lookupDone = false;
    private volatile boolean lookupFound = false;
    private volatile String lookupFleet = "";
    private volatile boolean importDone = false;
    private volatile boolean importOk = false;
    private volatile String importFleet = "";
    private volatile String importName = "";
    private long lastSaveMs = 0;
    private String lastSaved = null;
    private boolean wasLinked = false;
    private boolean setupDialogWanted = false;
    private volatile int importSerial = 0;
    private int importRetries = 0;
    private volatile MultiplayerHelperClient.SaveReadResult importRead = null;
    private long importStartedMs = 0L;
    private String lookupChoice = "";
    private String lookupImportSave = "";
    private String lookupStarterPreset = "";
    private static final long IMPORT_TIMEOUT_MS = 30000L;
    private final List<String> notes = new ArrayList<String>();
    /** Set when a fresh/clone/import start should place the Guest at a reputation-based spawn location. */
    private boolean spawnPlacementPending = false;
    private long spawnRequestedMs = 0L;
    /** Wait up to this long for FactionRepSyncController to align standings with the Host before spawning. */
    private static final long SPAWN_REP_WAIT_TIMEOUT_MS = 5000L;
    /** Give up waiting for a valid sector/fleet to place the Guest after this long. */
    private static final long SPAWN_TIMEOUT_MS = 15000L;

    private GuestFleetController() {}

    // ------------------------------------------------------------------ plain line format

    /** Parses the plain line format. Unknown or broken lines are skipped. */
    public static FleetRecord parse(String text) {
        FleetRecord r = new FleetRecord();
        if (text == null) return r;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            try {
                if (line.startsWith("credits=")) {
                    double c = com.makethefuture.multiplayer.net.WireCodec.parseFiniteDouble(line.substring("credits=".length()).trim());
                    if (!Double.isNaN(c) && c >= 0) {
                        r.credits = (long) Math.floor(c);
                        r.hasCredits = true;
                    }
                } else if (line.startsWith("ship|")) {
                    List<String> p = com.makethefuture.multiplayer.net.TradeProtocol.splitGuestFleetLine(line);
                    if (p.size() < 3 || p.get(1).trim().isEmpty()) continue;
                    ShipRecord s = new ShipRecord();
                    s.hull = p.get(1).trim();
                    s.variant = p.get(2).trim();
                    s.stock = p.size() > 3 && "1".equals(p.get(3).trim());
                    if (s.stock && s.hull.equals(s.variant)) {
                        // Stock ships in vanilla saves carry only their variant ID.
                        try {
                            com.fs.starfarer.api.SettingsAPI st = Global.getSettings();
                            if (st != null && st.doesVariantExist(s.variant)) {
                                ShipVariantAPI v = st.getVariant(s.variant);
                                if (v != null && v.getHullSpec() != null && v.getHullSpec().getHullId() != null) {
                                    s.hull = v.getHullSpec().getHullId();
                                }
                            }
                        } catch (RuntimeException ignored) {
                            // Keep the variant ID; applying the fleet reports ships that cannot be built.
                        }
                    }
                    s.name = p.size() > 4 ? p.get(4).trim() : "";
                    s.slots = p.size() > 5 ? p.get(5).trim() : "";
                    s.hullmods = p.size() > 6 ? p.get(6).trim() : "";
                    s.wings = p.size() > 7 ? p.get(7).trim() : "";
                    s.vents = p.size() > 8 ? PlayerGoods.parseIntSafe(p.get(8)) : 0;
                    s.caps = p.size() > 9 ? PlayerGoods.parseIntSafe(p.get(9)) : 0;
                    r.ships.add(s);
                } else if (line.startsWith("item|")) {
                    List<String> p = com.makethefuture.multiplayer.net.TradeProtocol.splitGuestFleetLine(line);
                    if (p.size() < 4) continue;
                    String type = p.get(1).trim();
                    String id = p.get(2).trim();
                    double count = com.makethefuture.multiplayer.net.WireCodec.parseFiniteDouble(p.get(3).trim());
                    if (type.isEmpty() || id.isEmpty() || !(count > 0) || Double.isInfinite(count)) continue;
                    String data = "";
                    if ("SPECIAL".equals(type)) {
                        int colon = id.indexOf(':');
                        if (colon >= 0) {
                            data = id.substring(colon + 1).trim();
                            id = id.substring(0, colon).trim();
                        }
                        if (id.isEmpty()) continue;
                    }
                    r.items.add(Entry.item(type, id, data, count));
                }
            } catch (RuntimeException e) {
                // skip broken line
            }
        }
        return r;
    }

    /** True if the text describes at least one ship. */
    public static boolean hasShips(String text) {
        return !parse(text).ships.isEmpty();
    }

    static String clean(String s) {
        return s == null ? "" : s.replace('|', ' ').replace(';', ' ').replace('\n', ' ').replace('\r', ' ').trim();
    }

    /** Key under which Multiplayer Helper keeps the Guest fleet for this game. */
    public static String keyFor(String seed) {
        StringBuilder sb = new StringBuilder("guest_");
        String s = seed == null ? "" : seed;
        for (int i = 0; i < s.length() && sb.length() < 80; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') sb.append(c);
        }
        return sb.length() > "guest_".length() ? sb.toString() : "guest_unknown";
    }

    // ------------------------------------------------------------------ game fleet <-> text

    private static CampaignFleetAPI player() {
        try {
            return Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The player's current fleet, cargo and credits in the plain line format. */
    public static String capture() {
        CampaignFleetAPI f = player();
        if (f == null) return "";
        StringBuilder sb = new StringBuilder();
        CargoAPI c = f.getCargo();
        long credits = c == null ? 0L : (long) Math.floor(c.getCredits().get());
        sb.append("credits=").append(Math.max(0L, credits)).append('\n');
        for (FleetMemberAPI m : f.getFleetData().getMembersListCopy()) {
            try {
                if (m.isFighterWing()) continue;
                String hull = clean(m.getHullId());
                ShipVariantAPI v = m.getVariant();
                String variant = "";
                boolean stock = false;
                String slots = "", mods = "", wings = "";
                int vents = 0, caps = 0;
                if (v != null) {
                    stock = v.isStockVariant() && Global.getSettings().doesVariantExist(v.getHullVariantId());
                    variant = clean(v.getHullVariantId());
                    String design = PlayerGoods.encodeDesign(v);
                    List<String> parts = com.makethefuture.multiplayer.net.TradeProtocol.decodeLegacyDesignParts(design.substring(PlayerGoods.DESIGN_PREFIX.length()));
                    slots = parts.size() > 0 ? parts.get(0) : "";
                    mods = parts.size() > 1 ? parts.get(1) : "";
                    wings = parts.size() > 2 ? parts.get(2) : "";
                    vents = parts.size() > 3 ? PlayerGoods.parseIntSafe(parts.get(3)) : 0;
                    caps = parts.size() > 4 ? PlayerGoods.parseIntSafe(parts.get(4)) : 0;
                }
                sb.append("ship|").append(hull).append('|').append(variant).append('|').append(stock ? 1 : 0).append('|')
                        .append(clean(m.getShipName())).append('|').append(slots).append('|').append(mods).append('|')
                        .append(wings).append('|').append(vents).append('|').append(caps).append('\n');
            } catch (RuntimeException e) {
                // skip
            }
        }
        Bundle cargo = PlayerGoods.snapshotCargo();
        for (Entry e : cargo.entries) {
            String id = e.id == null ? "" : e.id;
            if ("SPECIAL".equals(e.type) && e.data != null && !e.data.isEmpty()) id = id + ":" + e.data;
            sb.append("item|").append(clean(e.type)).append('|').append(clean(id)).append('|')
                    .append(com.makethefuture.multiplayer.net.WireCodec.quantity(e.count)).append('\n');
        }
        return sb.toString();
    }

    /**
     * Replaces the player's ships, cargo and credits with the kept fleet.
     * Returns false (and changes nothing) if the text has no ship that can be built.
     */
    public static boolean apply(String text) {
        return apply(text, new String[1]);
    }

    static boolean apply(String text, String[] error) {
        CampaignFleetAPI f = player();
        if (f == null) {
            error[0] = "player fleet is not available";
            return false;
        }
        FleetRecord r = parse(text);
        List<FleetMemberAPI> built = new ArrayList<FleetMemberAPI>();
        for (ShipRecord s : r.ships) {
            boolean stock = s.stock || (s.slots.isEmpty() && s.hullmods.isEmpty() && s.wings.isEmpty() && s.vents <= 0 && s.caps <= 0);
            FleetMemberAPI m = PlayerGoods.createShipWithDesign(s.hull, s.variant, stock, s.name, s.slots, s.hullmods, s.wings, s.vents, s.caps);
            if (m != null) built.add(m);
        }
        if (built.isEmpty()) {
            StringBuilder ships = new StringBuilder();
            for (ShipRecord s : r.ships) {
                if (ships.length() > 0) ships.append(", ");
                ships.append(s.hull).append('/').append(s.variant);
                if (ships.length() > 300) break;
            }
            error[0] = "none of the saved ships could be created in this game: " + ships;
            return false;
        }
        try {
            for (FleetMemberAPI m : f.getFleetData().getMembersListCopy()) {
                f.getFleetData().removeFleetMember(m);
            }
            for (FleetMemberAPI m : built) f.getFleetData().addFleetMember(m);
            f.getFleetData().setFlagship(built.get(0));
            f.getFleetData().ensureHasFlagship();
            CargoAPI c = f.getCargo();
            if (c != null) {
                c.clear();
                if (r.hasCredits) c.getCredits().set((float) r.credits);
                for (Entry e : r.items) {
                    try {
                        Object d = PlayerGoods.dataFor(e);
                        if (d != null) c.addItems(CargoItemType.valueOf(e.type), d, (float) e.count);
                    } catch (RuntimeException ex) {
                        // unknown item on this game
                    }
                }
            }
            return true;
        } catch (RuntimeException e) {
            error[0] = "could not apply the fleet: " + e.toString();
            log.warn("Multiplayer: could not use the kept Guest fleet", e);
            return false;
        }
    }

    /** Dynamically sized starting cargo for a fresh starter preset fleet. */
    public static final class FreshCargo {
        public final float fuel;
        public final float supplies;
        public final int crew;
        public FreshCargo(float fuel, float supplies, int crew) {
            this.fuel = fuel;
            this.supplies = supplies;
            this.crew = crew;
        }
    }

    /**
     * Pure: computes starting fuel, supplies, and crew proportional to the spawned starter fleet's
     * actual fuel/cargo/crew capacities and minimum crew requirement.
     */
    public static FreshCargo computeFreshCargo(float maxFuel, float maxCargo, float minCrew, float maxCrew, int shipCount) {
        int ships = Math.max(1, shipCount);
        float fuel;
        if (maxFuel > 0f) {
            float targetFuel = Math.round(maxFuel * 0.70f);
            float floorFuel = Math.min(maxFuel, 20f);
            fuel = Math.max(floorFuel, Math.min(maxFuel, targetFuel));
        } else {
            fuel = FRESH_FUEL;
        }

        float supplies;
        if (maxCargo > 0f) {
            float desiredSup = Math.max(30f, ships * 25f);
            float capSup = Math.max(Math.min(maxCargo, 20f), maxCargo * 0.45f);
            float targetSup = Math.round(Math.min(desiredSup, capSup));
            float floorSup = Math.min(maxCargo, 20f);
            supplies = Math.max(floorSup, Math.min(maxCargo, targetSup));
        } else {
            supplies = FRESH_SUPPLIES;
        }

        int crew;
        if (minCrew > 0f || maxCrew > 0f) {
            int minReq = (int) Math.ceil(Math.max(0f, minCrew));
            int desiredCrew = Math.max(minReq, Math.round(minCrew * 1.15f + 5f));
            if (maxCrew > 0f) {
                int maxCap = (int) Math.floor(maxCrew);
                if (maxCap < minReq) {
                    crew = Math.max(0, maxCap);
                } else {
                    crew = Math.max(minReq, Math.min(maxCap, desiredCrew));
                }
            } else {
                crew = Math.max(15, desiredCrew);
            }
        } else {
            crew = FRESH_CREW;
        }
        return new FreshCargo(fuel, supplies, crew);
    }

    /** Start fresh using the default starter preset from rules.csv. */
    public static boolean startFresh() {
        return startFresh("");
    }

    /**
     * Start fresh using the selected starter preset (full ship list, exact starting credits from rules.csv,
     * and fuel/supplies/crew dynamically sized to the preset fleet's capacities).
     */
    public static boolean startFresh(String presetOptionId) {
        CampaignFleetAPI f = player();
        if (f == null) return false;
        try {
            StarterShipCatalog.StarterShip preset = StarterShipCatalog.findPreset(
                    StarterShipCatalog.discoverOrFallback(), presetOptionId);
            List<FleetMemberAPI> built = new ArrayList<FleetMemberAPI>();
            if (preset != null) {
                for (String v : preset.variantIds) {
                    FleetMemberAPI m = PlayerGoods.createShip(v, "", "");
                    if (m != null) built.add(m);
                }
            }
            if (built.isEmpty()) {
                String starter = StarterShipCatalog.defaultStarterVariant();
                FleetMemberAPI m = PlayerGoods.createShip(starter, "", "");
                if (m == null && !StarterShipCatalog.FALLBACK_VARIANT.equals(starter)) {
                    m = PlayerGoods.createShip(StarterShipCatalog.FALLBACK_VARIANT, "wolf", "");
                }
                if (m == null) m = PlayerGoods.createShip("wolf_Assault", "wolf", "");
                if (m == null) return false;
                built.add(m);
            }
            for (FleetMemberAPI old : f.getFleetData().getMembersListCopy()) f.getFleetData().removeFleetMember(old);
            for (FleetMemberAPI m : built) f.getFleetData().addFleetMember(m);
            f.getFleetData().setFlagship(built.get(0));
            f.getFleetData().ensureHasFlagship();
            try { f.forceSync(); } catch (RuntimeException ignored) {}
            CargoAPI c = f.getCargo();
            long credits = preset != null ? preset.startingCredits : StarterShipCatalog.DEFAULT_BASE_CREDITS;
            FreshCargo fc = computeFreshCargo(
                    c == null ? 0f : c.getMaxFuel(),
                    c == null ? 0f : c.getMaxCapacity(),
                    f.getFleetData().getMinCrew(),
                    c == null ? 0f : c.getMaxPersonnel(),
                    built.size());
            if (c != null) {
                c.clear();
                c.getCredits().set((float) credits);
                c.addSupplies(fc.supplies);
                c.addFuel(fc.fuel);
                c.addCrew(fc.crew);
            }
            log.info("Multiplayer: started fresh fleet | preset=" + (preset == null ? "fallback" : preset.optionId)
                    + " ships=" + built.size() + " credits=" + credits
                    + " fuel=" + Math.round(fc.fuel) + " supplies=" + Math.round(fc.supplies) + " crew=" + fc.crew);
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not start a fresh Guest fleet", e);
            return false;
        }
    }

    // ------------------------------------------------------------------ setup choices (from the setup dialog)

    private static boolean setupDoneInSave() {
        try {
            SectorAPI s = Global.getSector();
            return s != null && s.getMemoryWithoutUpdate().contains(MEM_SETUP_DONE);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void markSetupDone() {
        try {
            SectorAPI s = Global.getSector();
            if (s != null) s.getMemoryWithoutUpdate().set(MEM_SETUP_DONE, Boolean.TRUE);
        } catch (RuntimeException e) {
            // ignore
        }
    }

    public synchronized boolean isChoosing() { return stage == Stage.CHOOSING || stage == Stage.IMPORTING; }

    /** True once when the setup choices should be shown. */
    public synchronized boolean takeSetupDialogRequest() {
        boolean r = setupDialogWanted;
        setupDialogWanted = false;
        return r;
    }

    public synchronized void chooseStartFresh() {
        chooseStartFresh("");
    }

    public synchronized void chooseStartFresh(String presetOptionId) {
        if (stage != Stage.CHOOSING) return;
        boolean ok = startFresh(presetOptionId);
        notes.add(ok ? "You started fresh with your chosen starter fleet." : "Could not start a fresh fleet, so you keep the current fleet.");
        finishSetup();
    }

    /** Called by RiderFleetController once the Host's single-ship rider assignment has been applied. */
    public synchronized void markReadyExternal() {
        stage = Stage.READY;
        setupDialogWanted = false;
    }

    /** Switches to single-ship rider mode ("Ride in Host's Fleet") from the post-join setup dialog. */
    public synchronized void chooseRideInHostFleet() {
        MultiplayerConfig.pinGuestStartChoice(com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER, "");
        stage = Stage.READY;
        setupDialogWanted = false;
    }

    /** 1.1.0: Switches to Live Read-Only Spectator Mode from the post-join setup dialog. */
    public synchronized void chooseSpectate() {
        MultiplayerSession.get().enterLocalSpectatorMode();
        stage = Stage.READY;
        setupDialogWanted = false;
    }

    /** Pure: whether a saved helper fleet should be restored instead of running an explicit lobby start choice. */
    public static boolean shouldRestoreSavedGuestFleet(boolean lookupFound, String explicitLobbyChoice) {
        if (!lookupFound) return false;
        if (explicitLobbyChoice == null) return true;
        String c = explicitLobbyChoice.trim().toLowerCase(Locale.ROOT);
        return c.isEmpty() || "resume".equals(c) || "ask".equals(c);
    }

    public synchronized void chooseCloneHost() {
        if (stage != Stage.CHOOSING) return;
        try {
            CampaignFleetAPI f = player();
            int ships = (f != null && f.getFleetData() != null) ? f.getFleetData().getNumMembers() : 0;
            float sup = (f != null && f.getCargo() != null) ? f.getCargo().getSupplies() : -1f;
            log.info("Multiplayer: guest chose Clone Host's fleet | ships=" + ships + " supplies=" + Math.round(sup));
        } catch (RuntimeException ignored) {}
        notes.add("You kept the Host's fleet.");
        finishSetup();
    }

    /** Reads the fleet from one of the Guest's own saves. */
    /**
     * Pure: filters a serialized fleet string to keep credits, cargo items, and ONLY the ship lines
     * at the given 0-based ship indices. Returns "" if no valid ship indices are selected.
     */
    public static String filterSerializedFleet(String rawFleet, List<Integer> selectedIndices) {
        if (rawFleet == null || rawFleet.trim().isEmpty() || selectedIndices == null || selectedIndices.isEmpty()) {
            return "";
        }
        java.util.Set<Integer> keep = new java.util.LinkedHashSet<Integer>(selectedIndices);
        StringBuilder out = new StringBuilder();
        int shipIdx = 0;
        int keptShips = 0;
        String[] lines = rawFleet.split("\r?\n");
        for (String raw : lines) {
            if (raw == null) continue;
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("ship|")) {
                if (keep.contains(Integer.valueOf(shipIdx))) {
                    out.append(line).append('\n');
                    keptShips++;
                }
                shipIdx++;
            } else {
                out.append(line).append('\n');
            }
        }
        return keptShips > 0 ? out.toString() : "";
    }

    /**
     * Materializes temporary preview FleetMemberAPI cards from a serialized save fleet so Starsector's
     * native showFleetMemberPickerDialog can display them visually. Records each preview's 0-based
     * ship index into outIndices (parallel to the returned list).
     */
    public static List<FleetMemberAPI> materializePreviewShips(String rawFleet, List<Integer> outIndices) {
        List<FleetMemberAPI> previews = new ArrayList<FleetMemberAPI>();
        if (outIndices != null) outIndices.clear();
        if (rawFleet == null || rawFleet.trim().isEmpty()) return previews;
        FleetRecord r = parse(rawFleet);
        for (int i = 0; i < r.ships.size(); i++) {
            ShipRecord s = r.ships.get(i);
            if (s == null) continue;
            boolean stock = s.stock || (s.slots.isEmpty() && s.hullmods.isEmpty() && s.wings.isEmpty() && s.vents <= 0 && s.caps <= 0);
            try {
                FleetMemberAPI m = PlayerGoods.createShipWithDesign(
                        s.hull, s.variant, stock, s.name, s.slots, s.hullmods, s.wings, s.vents, s.caps);
                if (m != null) {
                    previews.add(m);
                    if (outIndices != null) outIndices.add(Integer.valueOf(i));
                }
            } catch (RuntimeException ignored) {}
        }
        return previews;
    }

    /** Applies an already-read and visually filtered fleet payload from a local save. */
    public synchronized void chooseImportFiltered(String filteredFleet) {
        chooseImportFiltered(importName, filteredFleet);
    }

    public synchronized void chooseImportFiltered(String saveName, String filteredFleet) {
        if (stage != Stage.CHOOSING) return;
        String[] error = new String[1];
        if (filteredFleet != null && hasShips(filteredFleet) && apply(filteredFleet, error)) {
            notes.add("Your selected ships were brought into this game.");
            finishSetup();
        } else {
            MultiplayerHelperClient.SaveReadResult read = importRead;
            if (read == null || saveName == null || !read.saveName.equals(saveName)) {
                read = new MultiplayerHelperClient.SaveReadResult(saveName, "", "");
            }
            String reason = error[0] != null ? error[0] : "selected fleet contains no ships";
            log.warn("Multiplayer: saved-fleet import failed; asking Guest to choose a fleet | " + read.logFields(reason));
            notes.add("Could not bring the selected ships into this game. Please choose again.");
            stage = Stage.CHOOSING;
            setupDialogWanted = true;
        }
    }

    public synchronized void chooseImport(String saveName) {
        if (stage != Stage.CHOOSING || saveName == null || saveName.isEmpty()) return;
        stage = Stage.IMPORTING;
        setupDialogWanted = false;
        importDone = false;
        importOk = false;
        importFleet = "";
        importName = saveName;
        importRead = new MultiplayerHelperClient.SaveReadResult(saveName, "", "");
        importStartedMs = System.currentTimeMillis();
        final int serial = ++importSerial;
        try {
            MultiplayerHelperClient.readSaveFleet(saveName, new MultiplayerHelperClient.SaveFleetCallback() {
                public void details(MultiplayerHelperClient.SaveReadResult result) {
                    synchronized (GuestFleetController.this) {
                        if (serial == importSerial) importRead = result;
                    }
                }
                public void done(boolean ok, boolean found, String fleet) {
                    synchronized (GuestFleetController.this) {
                        if (serial != importSerial) return;
                        importOk = ok && found;
                        importFleet = fleet == null ? "" : fleet;
                        importDone = true;
                    }
                }
            });
        } catch (RuntimeException e) {
            importRead = new MultiplayerHelperClient.SaveReadResult(saveName, "", "could not start reading the save: " + e.toString());
            importOk = false;
            importDone = true;
        }
    }

    private MultiplayerHelperClient.SaveReadResult currentImportRead() {
        MultiplayerHelperClient.SaveReadResult read = importRead;
        return read != null ? read : new MultiplayerHelperClient.SaveReadResult(importName, "", "");
    }

    /** The Guest closed the setup without choosing: keep the current fleet (same as Clone Host's fleet). */
    /** Asks for the setup choices again (for example when another window was open). */
    public synchronized void requestSetupDialogAgain() {
        if (stage == Stage.CHOOSING) setupDialogWanted = true;
    }

    public synchronized void chooseLaterAsClone() {
        if (stage != Stage.CHOOSING) return;
        notes.add("You kept the current fleet.");
        finishSetup();
    }

    private void finishSetup() {
        spawnPlacementPending = true;
        spawnRequestedMs = System.currentTimeMillis();
        applyConfiguredPlayerName(Global.getSector());
        markSetupDone();
        MultiplayerConfig.consumeGuestStartChoice();
        setupDialogWanted = false;
        stage = Stage.READY;
        lastSaveMs = 0;
        lastSaved = null;
        saveNow();
    }

    /**
     * Applies the configured Player Name (from the Multiplayer window) to the local captain and fleet.
     * For joiners on Clone Host or Start Fresh who left Player Name blank, replaces the inherited host
     * captain name with a neutral default ("Guest") so joiners never inherit the host's captain name.
     */
    public static boolean applyConfiguredPlayerName(SectorAPI sector) {
        MultiplayerConfig cfg = MultiplayerConfig.get();
        boolean isGuest = MultiplayerConfig.ROLE_OFFICER.equals(cfg.effectiveRoleSetting());
        boolean avoidHostName = isGuest && !"import".equalsIgnoreCase(cfg.guestStartChoice);
        return applyPlayerName(sector, cfg.callsign, isGuest, avoidHostName);
    }

    /** Pure/testable captain & fleet rename helper. */
    public static boolean applyPlayerName(SectorAPI sector, String customName, boolean isGuest, boolean avoidHostName) {
        if (sector == null) return false;
        PersonAPI player = null;
        try { player = sector.getPlayerPerson(); } catch (RuntimeException ignored) {}
        if (player == null) return false;

        String clean = MultiplayerConfig.sanitizePlayerName(customName);
        String targetName = clean;
        if (targetName.isEmpty() && isGuest && avoidHostName) {
            targetName = "Guest";
        }
        if (targetName.isEmpty()) return false;

        String oldName = "";
        FullName.Gender gender = FullName.Gender.ANY;
        try {
            if (player.getNameString() != null) oldName = player.getNameString().trim();
            if (player.getName() != null && player.getName().getGender() != null) {
                gender = player.getName().getGender();
            }
        } catch (RuntimeException ignored) {}

        String first = targetName;
        String last = "";
        int sp = targetName.indexOf(' ');
        if (sp > 0 && sp < targetName.length() - 1) {
            first = targetName.substring(0, sp).trim();
            last = targetName.substring(sp + 1).trim();
        }
        try {
            player.setName(new FullName(first, last, gender));
        } catch (RuntimeException ignored) {
            return false;
        }

        try {
            CampaignFleetAPI fleet = sector.getPlayerFleet();
            if (fleet != null) {
                String fn = fleet.getName() == null ? "" : fleet.getName().trim();
                boolean shouldRenameFleet = isGuest || fn.isEmpty()
                        || (!oldName.isEmpty() && fn.toLowerCase(Locale.ROOT).contains(oldName.toLowerCase(Locale.ROOT)))
                        || "fleet".equalsIgnoreCase(fn) || "player's fleet".equalsIgnoreCase(fn);
                if (shouldRenameFleet) {
                    fleet.setName(targetName + "'s Fleet");
                }
            }
        } catch (RuntimeException ignored) {}
        return true;
    }

    private void saveNow() {
        if (key.isEmpty()) return;
        String text = capture();
        if (text.isEmpty() || !hasShips(text)) return;
        if (text.equals(lastSaved)) return;
        lastSaved = text;
        MultiplayerHelperClient.saveGuestFleet(key, text);
    }

    public synchronized List<String> drainNotes() {
        List<String> out = new ArrayList<String>(notes);
        notes.clear();
        return out;
    }

    /** Called when a campaign is loaded, so a new game starts the check again. */
    public synchronized void onLoad() {
        lookupSerial++;
        importSerial++;
        lookupChoice = "";
        lookupImportSave = "";
        lookupStarterPreset = "";
        stage = Stage.IDLE;
        key = "";
        wasLinked = false;
        setupDialogWanted = false;
        spawnPlacementPending = false;
        lastSaved = null;
    }

    /** Keeps the Guest fleet right away (before saving the game). */
    public synchronized void beforeSave() {
        if (stage == Stage.READY && MultiplayerSession.get().isLinked() && !MultiplayerSession.get().isHostSide()) saveNow();
    }

    // ------------------------------------------------------------------ campaign loop

    public synchronized void advance() {
        MultiplayerSession session = MultiplayerSession.get();
        boolean linked = session.isLinked();
        boolean guest = linked && !session.isHostSide();
        long now = System.currentTimeMillis();

        if (spawnPlacementPending && guest) tryPlaceNewGuest(session);
        if (!guest) {
            spawnPlacementPending = false;
            if (wasLinked && stage == Stage.READY) saveNow();
            if (!linked) {
                wasLinked = false;
                if (stage == Stage.LOOKING_UP || stage == Stage.CHOOSING || stage == Stage.IMPORTING) stage = Stage.IDLE;
            }
            return;
        }
        if (com.makethefuture.multiplayer.net.RiderProtocol.CHOICE_RIDER.equalsIgnoreCase(MultiplayerConfig.get().guestStartChoice)
                || RiderFleetController.get().isLocalRider()
                || com.makethefuture.multiplayer.net.RiderProtocol.isSpectatorMode(MultiplayerConfig.get().guestStartChoice)
                || session.isLocalSpectator()) {
            stage = Stage.READY;
            setupDialogWanted = false;
            return;
        }
        wasLinked = true;

        switch (stage) {
            case IDLE: {
                String seed = "";
                try { seed = Global.getSector().getSeedString(); } catch (RuntimeException e) { seed = ""; }
                key = keyFor(seed);
                MultiplayerConfig.restoreGuestStartChoice();
                MultiplayerConfig startCfg = MultiplayerConfig.get();
                lookupChoice = startCfg.guestStartChoice == null ? "" : startCfg.guestStartChoice.trim().toLowerCase(Locale.ROOT);
                lookupImportSave = startCfg.guestImportSave == null ? "" : startCfg.guestImportSave.trim();
                lookupStarterPreset = startCfg.guestStarterPreset == null ? "" : startCfg.guestStarterPreset.trim();
                stage = Stage.LOOKING_UP;
                lookupStartedMs = now;
                lookupDone = false;
                lookupFound = false;
                lookupFleet = "";
                final int serial = ++lookupSerial;
                MultiplayerHelperClient.loadGuestFleet(key, new MultiplayerHelperClient.FleetCallback() {
                    public void done(boolean ok, boolean found, String fleet) {
                        if (serial != lookupSerial) return;
                        lookupFound = ok && found && fleet != null && !fleet.trim().isEmpty();
                        lookupFleet = fleet == null ? "" : fleet;
                        lookupDone = true;
                    }
                });
                break;
            }
            case LOOKING_UP: {
                if (!lookupDone && now - lookupStartedMs < LOOKUP_TIMEOUT_MS) break;
                MultiplayerConfig.restoreGuestStartChoice();
                MultiplayerConfig cfg = MultiplayerConfig.get();
                String preChoice = cfg.guestStartChoice == null ? "" : cfg.guestStartChoice.trim().toLowerCase(Locale.ROOT);
                if (preChoice.isEmpty() && !lookupChoice.isEmpty()) preChoice = lookupChoice;
                if (lookupDone && shouldRestoreSavedGuestFleet(lookupFound, preChoice)) {
                    if (apply(lookupFleet)) notes.add("Your fleet from the last time you joined this game was brought back.");
                    markSetupDone();
                    stage = Stage.READY;
                    lastSaved = null;
                } else if (setupDoneInSave() && shouldRestoreSavedGuestFleet(true, preChoice)) {
                    stage = Stage.READY;
                } else {
                    stage = Stage.CHOOSING;
                    String pre = preChoice;
                    String preSave = cfg.guestImportSave == null ? "" : cfg.guestImportSave.trim();
                    if (preSave.isEmpty() && "import".equals(lookupChoice)) preSave = lookupImportSave;
                    String preset = cfg.guestStarterPreset == null ? "" : cfg.guestStarterPreset.trim();
                    if (preset.isEmpty() && "fresh".equals(lookupChoice)) preset = lookupStarterPreset;
                    if ("fresh".equals(pre)) {
                        log.info("Multiplayer: applying pre-join fleet choice | choice=fresh");
                        chooseStartFresh(preset);
                    } else if ("clone".equals(pre)) {
                        log.info("Multiplayer: applying pre-join fleet choice | choice=clone");
                        chooseCloneHost();
                    } else if ("import".equals(pre)) {
                        if (!preSave.isEmpty()) {
                            log.info("Multiplayer: applying pre-join fleet choice | choice=import save="
                                    + MultiplayerHelperClient.logValue(preSave));
                            importRetries = 0;
                            chooseImport(preSave);
                        } else {
                            log.warn("Multiplayer: pre-join fleet import has no selected save | save=\"\" path=\"\" reason=\"no save was selected\"");
                            notes.add("No save was selected for importing your fleet. Please choose again.");
                            setupDialogWanted = true;
                        }
                    } else {
                        setupDialogWanted = true;
                    }
                }
                break;
            }
            case IMPORTING: {
                boolean timedOut = !importDone && now - importStartedMs >= IMPORT_TIMEOUT_MS;
                if (!importDone && !timedOut) break;
                String failure = timedOut
                        ? "timed out after " + IMPORT_TIMEOUT_MS + " ms waiting for Multiplayer Helper"
                        : currentImportRead().reason;
                if ((!importOk || timedOut) && importRetries < 1) {
                    importRetries++;
                    if (failure.isEmpty()) failure = "Multiplayer Helper did not return the saved fleet";
                    log.info("Multiplayer: retrying saved-fleet import after helper read failure | "
                            + currentImportRead().logFields(failure));
                    stage = Stage.CHOOSING;
                    chooseImport(importName);
                    break;
                }
                String[] applyError = new String[1];
                if (!timedOut && importOk && hasShips(importFleet)) {
                    if (player() == null && now - importStartedMs < IMPORT_TIMEOUT_MS) break;
                    if (apply(importFleet, applyError)) {
                        log.info("Multiplayer: saved fleet imported | save=" + MultiplayerHelperClient.logValue(importName));
                        notes.add("Your fleet from your save was brought into this game.");
                        finishSetup();
                        break;
                    }
                }
                if (applyError[0] != null) failure = applyError[0];
                else if (!timedOut && importOk && !hasShips(importFleet)) failure = "saved fleet contains no ships";
                if (failure.isEmpty()) failure = "Multiplayer Helper did not return the saved fleet";
                String diagnostic = currentImportRead().logFields(failure);
                importSerial++;
                log.warn("Multiplayer: saved-fleet import failed; asking Guest to choose a fleet | " + diagnostic);
                notes.add("Could not read the fleet from that save. Please choose again.");
                stage = Stage.CHOOSING;
                setupDialogWanted = true;
                MultiplayerConfig.consumeGuestStartChoice();
                break;
            }
            case CHOOSING:
                break;
            case READY: {
                if (now - lastSaveMs >= SAVE_INTERVAL_MS) {
                    lastSaveMs = now;
                    saveNow();
                }
                break;
            }
            default:
                break;
        }
    }

    /**
     * Places a newly joined Own Fleet Guest (Start Fresh, Clone Host's Fleet, Import from Save)
     * in Corvus (unless Jangala's owner is hostile to the player) or, when it is hostile, at the
     * home/capital market of the friendliest non-hostile faction (least unfriendly core market if
     * every faction is hostile), once shared faction standings have aligned with the Host.
     * Restored saved fleets, riders, and spectators are never relocated by this method.
     */
    private void tryPlaceNewGuest(MultiplayerSession session) {
        long elapsed = System.currentTimeMillis() - spawnRequestedMs;
        if (elapsed > SPAWN_TIMEOUT_MS) {
            spawnPlacementPending = false;
            log.warn("Multiplayer: guest spawn placement timed out after " + elapsed + "ms");
            return;
        }
        boolean repAligned = FactionRepSyncController.get().isAlignedWithHost();
        if (!repAligned && elapsed < SPAWN_REP_WAIT_TIMEOUT_MS) {
            return;
        }
        try {
            SectorAPI sector = Global.getSector();
            CampaignFleetAPI me = sector == null ? null : sector.getPlayerFleet();
            if (me == null) return;
            GuestSpawnSelector.SpawnDecision decision = GuestSpawnSelector.selectFromSector(sector, session.localPeerId());
            if (decision == null) {
                spawnPlacementPending = false;
                log.warn("Multiplayer: guest spawn placement found no eligible location; keeping current position");
                return;
            }
            LocationAPI target = decision.liveLocation != null
                    ? decision.liveLocation
                    : PartnerFleetController.resolveLocation(sector, decision.locationId);
            if (target == null) {
                spawnPlacementPending = false;
                log.warn("Multiplayer: guest spawn location could not be resolved | loc=" + decision.locationId);
                return;
            }
            float x = decision.x;
            float y = decision.y;
            LocationAPI prevView = sector.getCurrentLocation();
            relocateLocalPlayerFleet(sector, me, target, x, y, 0f, 0f, true, true);
            spawnPlacementPending = false;
            String fromId = prevView == null ? "none" : prevView.getId();
            log.info("Multiplayer: guest join view switched | from=" + fromId
                    + " to=" + target.getId()
                    + " pos=(" + Math.round(x) + "," + Math.round(y) + ")"
                    + " sameLoc=" + (prevView == target));
            log.info("Multiplayer: guest spawn placed | " + decision.logSummary(fromId, repAligned));
        } catch (RuntimeException e) {
            spawnPlacementPending = false;
            log.warn("Multiplayer: could not place the newly joined Guest", e);
        }
    }

    /**
     * Relocates the local player fleet to {@code target} at {@code (x, y)}, switches the active
     * campaign view when needed, clears leftover orbit/interaction/course state, and recenters the
     * camera on the fleet using Starsector's native API.
     *
     * @return true when the displayed sector location or fleet containing location changed
     */
    static boolean relocateLocalPlayerFleet(SectorAPI sector, CampaignFleetAPI fleet, LocationAPI target,
                                            float x, float y, float vx, float vy,
                                            boolean clearCourse, boolean recenterCamera) {
        if (sector == null || fleet == null || target == null) return false;
        LocationAPI prevLoc = fleet.getContainingLocation();
        LocationAPI prevView = sector.getCurrentLocation();
        boolean movedLocation = prevLoc != target || prevView != target;
        if (prevLoc != target) {
            if (prevLoc != null) prevLoc.removeEntity(fleet);
            target.addEntity(fleet);
            fleet.setContainingLocation(target);
        }
        fleet.setOrbit(null);
        fleet.setInteractionTarget(null);
        fleet.clearAssignments();
        fleet.setLocation(x, y);
        fleet.setVelocity(vx, vy);
        fleet.setMoveDestination(x, y);
        fleet.setMoveDestinationOverride(x, y);
        if (prevView != target) {
            sector.setCurrentLocation(target);
        }
        if (clearCourse || recenterCamera) {
            try {
                CampaignUIAPI ui = sector.getCampaignUI();
                if (ui != null) {
                    if (clearCourse) ui.clearLaidInCourse();
                    if (recenterCamera) ui.resetViewOffset();
                }
            } catch (RuntimeException ignored) {}
        }
        if (recenterCamera) {
            try {
                ViewportAPI vp = sector.getViewport();
                if (vp != null) {
                    if (vp.isExternalControl()) vp.setExternalControl(false);
                    if (fleet.getLocation() != null) vp.setCenter(fleet.getLocation());
                }
            } catch (RuntimeException ignored) {}
        }
        return movedLocation;
    }

    static String lower(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT); }
}
