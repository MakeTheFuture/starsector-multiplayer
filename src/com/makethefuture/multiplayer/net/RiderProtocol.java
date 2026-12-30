package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java protocol and state rules for "Ride in Host's Fleet" (single-ship co-pilot mode).
 *
 * A joining player riding in the Host's fleet gives up having a separate map fleet and pilots one
 * real FleetMemberAPI tagged inside the Host's fleet and save.
 *
 * Zero Starsector API dependencies so every rule is tested directly in LoopbackProtocolTest.
 */
public final class RiderProtocol {
    /** Join fleet mode value saved in MultiplayerConfig.guestStartChoice. */
    public static final String CHOICE_RIDER = "rider";
    /** 1.1.0: Read-only Spectator join mode value saved in MultiplayerConfig.guestStartChoice. */
    public static final String CHOICE_SPECTATOR = "spectator";
    /** 1.1.0: Canonical mode identifier for Live Read-Only Spectator Mode. */
    public static final String MODE_SPECTATOR = CHOICE_SPECTATOR;
    /** 1.1.0: Peer field in HELLO and ROSTER marking a read-only Spectator peer ("1" when true). */
    public static final String KEY_SPECTATOR = "spectator";
    /** 1.1.0: One-way Guest -> Host notification when switching to read-only Spectator mode from setup dialog. */
    public static final String SPECTATOR_JOIN = "SPECTATOR_JOIN";

    /** Peer field in HELLO, ROSTER, and FLEET_STATE naming the Host peer id this peer rides with. */
    public static final String KEY_RIDER_OF = "riderOf";
    /** Peer field in HELLO, ROSTER, and FLEET_STATE naming the assigned ship id (or preferred ship size). */
    public static final String KEY_RIDER_SHIP_ID = "riderShipId";

    /** Variant tag prefix persisted on the Host's real FleetMemberAPI: "$mp_riderOwner=<peerId>". */
    public static final String TAG_RIDER_OWNER_PREFIX = "$mp_riderOwner=";
    /** Backup memory key prefix on the Host's CampaignFleetAPI: "$mp_riderOwner_<shipId>". */
    public static final String MEM_RIDER_OWNER_PREFIX = "$mp_riderOwner_";

    /** Host -> Guest: assigns the guest's single rider ship from the Host's fleet. */
    public static final String RIDER_ASSIGN = "RIDER_ASSIGN";
    /** Guest -> Host (or Host -> Guest): syncs refit changes for the guest's rider ship. */
    public static final String RIDER_REFIT = "RIDER_REFIT";
    /** Guest -> Host: reports post-battle hull, CR, destruction/disabled state, and refit for the rider ship. */
    public static final String RIDER_COMBAT_RESULT = "RIDER_COMBAT_RESULT";
    /** Guest -> Host: rider character (C) personal combat skills, portrait, name, personality, and level. */
    public static final String RIDER_OFFICER_SYNC = "RIDER_OFFICER_SYNC";

    /** Memory flag on a Host-side PersonAPI marking it as a rider's officer captain (value: owner nodeId/peerId). */
    public static final String MEM_RIDER_OFFICER_NODE = "$mp_rider_officer_node";
    /** Person id prefix for Host-side rider officer captains. */
    public static final String RIDER_OFFICER_ID_PREFIX = "mp_rider_officer_";

    /** Optional hull-size preferences in the Join Game menu (zero hardcoded vanilla hull IDs). */
    public static final String PREF_AUTO = "";
    public static final String PREF_FRIGATE = "size:FRIGATE";
    public static final String PREF_DESTROYER = "size:DESTROYER";
    public static final String PREF_CRUISER = "size:CRUISER";

    public static final String[] SHIP_PREFERENCES = {
        PREF_AUTO, PREF_FRIGATE, PREF_DESTROYER, PREF_CRUISER
    };

    private RiderProtocol() {}

    /** One fleet warning pop-up broadcast from the Host to its riders. */
    public static final class FleetWarningPopup {
        public String kind = "";
        public String title = "";
        public String body = "";
        public String action = WARN_ACTION_NONE;

        public FleetWarningPopup() {}

        public FleetWarningPopup(String kind, String title, String body, String action) {
            this.kind = kind == null ? "" : kind;
            this.title = title == null ? "" : title;
            this.body = body == null ? "" : body;
            this.action = normalizeWarningAction(action);
        }

        public MultiplayerMessage toMessage() {
            return new MultiplayerMessage(FLEET_WARNING_POPUP)
                    .put(KEY_WARN_KIND, kind)
                    .put(KEY_WARN_TITLE, title)
                    .put(KEY_WARN_BODY, body)
                    .put(KEY_WARN_ACTION, normalizeWarningAction(action));
        }

        /** Returns null when the message is not a usable FLEET_WARNING_POPUP. */
        public static FleetWarningPopup fromMessage(MultiplayerMessage m) {
            if (m == null || !FLEET_WARNING_POPUP.equals(m.type)) return null;
            FleetWarningPopup w = new FleetWarningPopup();
            w.kind = m.get(KEY_WARN_KIND, "").trim();
            w.title = m.get(KEY_WARN_TITLE, "");
            w.body = m.get(KEY_WARN_BODY, "");
            w.action = normalizeWarningAction(m.get(KEY_WARN_ACTION, WARN_ACTION_NONE));
            if (w.kind.isEmpty() || (w.title.trim().isEmpty() && w.body.trim().isEmpty())) return null;
            return w;
        }
    }

    public static String normalizeWarningAction(String action) {
        if (action == null) return WARN_ACTION_NONE;
        String a = action.trim().toLowerCase(Locale.ROOT);
        if (WARN_ACTION_FLEET.equals(a)) return WARN_ACTION_FLEET;
        if (WARN_ACTION_CARGO.equals(a)) return WARN_ACTION_CARGO;
        return WARN_ACTION_NONE;
    }

    /** Player-facing label of the extra button, or "" when there is none. */
    public static String warningActionLabel(String action) {
        String a = normalizeWarningAction(action);
        if (WARN_ACTION_FLEET.equals(a)) return "Open the fleet screen";
        if (WARN_ACTION_CARGO.equals(a)) return "Open the crew/cargo screen";
        return "";
    }

    public static boolean isRiderMessage(String type) {
        return RIDER_ASSIGN.equals(type)
                || RIDER_REFIT.equals(type)
                || RIDER_COMBAT_RESULT.equals(type)
                || RIDER_REJOIN_CHECK.equals(type)
                || RIDER_REJOIN_STATUS.equals(type)
                || RIDER_REJOIN_CHOICE.equals(type)
                || RIDER_OFFICER_SYNC.equals(type)
                || RIDER_JOIN_DECISION.equals(type)
                || SharedFleetProtocol.isSharedFleetMessage(type)
                || FLEET_WARNING_POPUP.equals(type);
    }

    /** True when the peer is riding inside another player's fleet. */
    public static boolean isRiderPeer(String riderOf) {
        return riderOf != null && !riderOf.trim().isEmpty();
    }

    /** 1.1.0: True when the given choice/mode string selects read-only Spectator mode. */
    public static boolean isSpectatorMode(String choiceOrMode) {
        return choiceOrMode != null && MODE_SPECTATOR.equalsIgnoreCase(choiceOrMode.trim());
    }

    /** 1.1.0: True only for an active co-pilot Rider (Spectators are never Riders and get zero ship assignment). */
    public static boolean isActiveRiderPeer(String riderOf, boolean spectator) {
        return !spectator && isRiderPeer(riderOf);
    }

    /** Rider peers never spawn a separate map stand-in fleet next to the Host. */
    public static boolean shouldSkipStandInFleet(String riderOf) {
        return isRiderPeer(riderOf);
    }

    /** Rider and Spectator peers never spawn a separate map stand-in fleet next to the Host. */
    public static boolean shouldSkipStandInFleet(String riderOf, boolean spectator) {
        return spectator || isRiderPeer(riderOf);
    }

    /**
     * Market & refit ship-ownership isolation: while riding in the Host's fleet, a guest may only
     * customize/refit their own assigned rider ship and never modify or sell any other ship.
     */
    public static boolean canGuestModifyShip(boolean isRiderGuest, String localRiderShipId, String targetShipId) {
        if (!isRiderGuest) return true;
        if (localRiderShipId == null || localRiderShipId.trim().isEmpty()) return false;
        if (targetShipId == null || targetShipId.trim().isEmpty()) return false;
        return localRiderShipId.trim().equals(targetShipId.trim());
    }

    /**
     * Combat duplicate-spawn suppression: returns true on the Host when a local FleetMemberAPI
     * belongs to a rider peer who is participating in the live battle, so the Host suppresses its
     * own copy and only the rider guest's piloted ship appears on the battlefield.
     */
    public static boolean shouldSuppressHostCombatSpawn(String memberId,
                                                        Map<String, String> riderShipToPeer,
                                                        Set<String> activeBattlePeers) {
        if (memberId == null || memberId.isEmpty() || riderShipToPeer == null || riderShipToPeer.isEmpty()) {
            return false;
        }
        String ownerPeer = riderShipToPeer.get(memberId);
        if (ownerPeer == null || ownerPeer.isEmpty()) return false;
        if (activeBattlePeers == null) return true;
        return activeBattlePeers.contains(ownerPeer);
    }

    /**
     * Resolves which peer a HUD click-to-navigate action should target when clicking a player row.
     * Returns "" when the clicked peer is riding in the local player's own fleet (already aboard).
     */
    public static String effectiveNavigateTargetPeer(String clickedPeerId, String clickedRiderOf, String localPeerId) {
        String pid = clickedPeerId == null ? "" : clickedPeerId.trim();
        if (pid.isEmpty()) return "";
        if (isRiderPeer(clickedRiderOf)) {
            String hostId = clickedRiderOf.trim();
            if (localPeerId != null && hostId.equals(localPeerId.trim())) {
                return "";
            }
            return hostId;
        }
        return pid;
    }

    /**
     * Stable owner key for persisted rider ownership tags: the player's cryptographic nodeId
     * (exchanged in HELLO, unchanged across reconnects) when known, otherwise the session peerId
     * (e.g. local loopback tests without a Helper nodeId).
     */
    public static String ownerKeyFor(String nodeId, String fallbackPeerId) {
        String n = nodeId == null ? "" : nodeId.trim();
        if (!n.isEmpty()) return n;
        return fallbackPeerId == null ? "" : fallbackPeerId.trim();
    }

    /** Builds the persisted variant tag for a rider-owned ship. */
    public static String ownerTagFor(String peerId) {
        String p = peerId == null ? "" : peerId.trim();
        return p.isEmpty() ? "" : (TAG_RIDER_OWNER_PREFIX + p);
    }

    /** Extracts the owner peer id from a variant tag, or "" if not a rider owner tag. */
    public static String parseOwnerFromTag(String tag) {
        if (tag == null || !tag.startsWith(TAG_RIDER_OWNER_PREFIX)) return "";
        return tag.substring(TAG_RIDER_OWNER_PREFIX.length()).trim();
    }

    /** Plain player-friendly label for a ship-size preference. */
    public static String shipPreferenceLabel(String pref) {
        if (PREF_FRIGATE.equals(pref)) return "Frigate";
        if (PREF_DESTROYER.equals(pref)) return "Destroyer";
        if (PREF_CRUISER.equals(pref)) return "Cruiser";
        return "Auto (Smallest Ship)";
    }

    /** Cycles to the next ship-size preference in the Join Game menu. */
    public static String nextShipPreference(String current) {
        for (int i = 0; i < SHIP_PREFERENCES.length; i++) {
            if (SHIP_PREFERENCES[i].equals(current)) {
                return SHIP_PREFERENCES[(i + 1) % SHIP_PREFERENCES.length];
            }
        }
        return PREF_FRIGATE;
    }

    /** Host disconnect prompt choices when a rider guest leaves the session. */
    public enum DisconnectChoice {
        KEEP("Keep (Host-controlled)"),
        KEEP_MOTHBALL("Keep & Mothball"),
        REMOVE("Remove Ship");

        public final String label;
        DisconnectChoice(String label) { this.label = label; }
    }

    /** Candidate ship in the Host's fleet when assigning a rider ship. */
    public static final class ShipCandidate {
        public final String id;
        public final String hullId;
        public final String shipName;
        /** Hull size name: "FRIGATE", "DESTROYER", "CRUISER", "CAPITAL_SHIP", or "". */
        public final String hullSize;
        public final int hullSizeRank;
        public final boolean flagship;
        public final boolean mothballed;

        public ShipCandidate(String id, String hullId, String shipName, String hullSize,
                             int hullSizeRank, boolean flagship, boolean mothballed) {
            this.id = id == null ? "" : id;
            this.hullId = hullId == null ? "" : hullId;
            this.shipName = shipName == null ? "" : shipName;
            this.hullSize = hullSize == null ? "" : hullSize;
            this.hullSizeRank = hullSizeRank;
            this.flagship = flagship;
            this.mothballed = mothballed;
        }
    }

    /**
     * Picks the best rider ship from the Host's fleet.
     *
     * Priority:
     *  1. Exact ship id or hull id match (if not flagship and not already assigned)
     *  2. Preferred hull size (e.g. "size:FRIGATE") among non-flagship, non-mothballed, unassigned ships
     *  3. Smallest non-flagship, non-mothballed, unassigned ship (escort/frigate first)
     *  4. Any non-flagship unassigned ship
     *  5. null if Host has no unassigned non-flagship ship (caller keeps rider shipless until a spare ship exists)
     */
    public static ShipCandidate pickRiderShip(List<ShipCandidate> hostShips,
                                              Set<String> alreadyAssignedIds,
                                              String preference) {
        if (hostShips == null || hostShips.isEmpty()) return null;
        String pref = preference == null ? "" : preference.trim();
        String wantedSize = pref.startsWith("size:") ? pref.substring("size:".length()).trim() : "";

        List<ShipCandidate> pool = new ArrayList<ShipCandidate>();
        for (ShipCandidate c : hostShips) {
            if (c == null || c.id.isEmpty() || c.flagship) continue;
            if (alreadyAssignedIds != null && alreadyAssignedIds.contains(c.id)) continue;
            pool.add(c);
        }
        if (pool.isEmpty()) return null;

        // 1. Exact ship id or hull id preference
        if (!pref.isEmpty() && wantedSize.isEmpty()) {
            for (ShipCandidate c : pool) {
                if (pref.equals(c.id) || pref.equalsIgnoreCase(c.hullId)) return c;
            }
        }
        // 2. Preferred hull size (prefer active non-mothballed first)
        if (!wantedSize.isEmpty()) {
            for (ShipCandidate c : pool) {
                if (!c.mothballed && wantedSize.equalsIgnoreCase(c.hullSize)) return c;
            }
            for (ShipCandidate c : pool) {
                if (wantedSize.equalsIgnoreCase(c.hullSize)) return c;
            }
        }
        // 3. Smallest active non-flagship escort
        ShipCandidate bestActive = null;
        for (ShipCandidate c : pool) {
            if (c.mothballed) continue;
            if (bestActive == null || c.hullSizeRank < bestActive.hullSizeRank) {
                bestActive = c;
            }
        }
        if (bestActive != null) return bestActive;
        // 4. Fallback to smallest remaining non-flagship ship
        ShipCandidate bestAny = pool.get(0);
        for (ShipCandidate c : pool) {
            if (c.hullSizeRank < bestAny.hullSizeRank) bestAny = c;
        }
        return bestAny;
    }

    /** Resource breakdown displayed to the Host when a rider guest disconnects. */
    public static final class ResourceBreakdown {
        public final String shipId;
        public final String shipName;
        public final String hullName;
        public final String ownerPeerId;
        public final String ownerName;
        public final int fuelCapacity;
        public final int fuelCarried;
        public final float monthlySupplyUse;
        public final int suppliesCarried;
        public final int skeletonCrew;

        public ResourceBreakdown(String shipId, String shipName, String hullName,
                                 String ownerPeerId, String ownerName,
                                 int fuelCapacity, int fuelCarried,
                                 float monthlySupplyUse, int suppliesCarried,
                                 int skeletonCrew) {
            this.shipId = shipId == null ? "" : shipId;
            this.shipName = (shipName == null || shipName.trim().isEmpty()) ? "Rider Ship" : shipName.trim();
            this.hullName = hullName == null ? "" : hullName.trim();
            this.ownerPeerId = ownerPeerId == null ? "" : ownerPeerId;
            this.ownerName = (ownerName == null || ownerName.trim().isEmpty()) ? "Co-Pilot" : ownerName.trim();
            this.fuelCapacity = Math.max(0, fuelCapacity);
            this.fuelCarried = Math.max(0, fuelCarried);
            this.monthlySupplyUse = Math.max(0f, monthlySupplyUse);
            this.suppliesCarried = Math.max(0, suppliesCarried);
            this.skeletonCrew = Math.max(0, skeletonCrew);
        }
    }

    /**
     * Computes a rider ship's share of carried fuel & supplies plus its monthly supply upkeep.
     * Uses proportional share of the fleet's current fuel/supplies (capped by ship fuel capacity
     * for fuel and capped by total fleet supplies).
     */
    public static ResourceBreakdown computeResourceBreakdown(
            String shipId, String shipName, String hullName,
            String ownerPeerId, String ownerName,
            float shipFuelCapacity, float fleetTotalFuelCapacity, float fleetCurrentFuel,
            float shipMonthlySupplyUse, float fleetTotalMonthlySupplyUse, float fleetCurrentSupplies,
            float shipSkeletonCrew) {
        float fuelCap = Math.max(0f, shipFuelCapacity);
        float totFuelCap = Math.max(0f, fleetTotalFuelCapacity);
        float curFuel = Math.max(0f, fleetCurrentFuel);
        int fuelCarried;
        if (totFuelCap > 0f && fuelCap > 0f) {
            float share = curFuel * (fuelCap / totFuelCap);
            fuelCarried = Math.round(Math.min(fuelCap, Math.min(curFuel, share)));
        } else {
            fuelCarried = 0;
        }

        float supUse = Math.max(0f, shipMonthlySupplyUse);
        float totSupUse = Math.max(0f, fleetTotalMonthlySupplyUse);
        float curSup = Math.max(0f, fleetCurrentSupplies);
        int suppliesCarried;
        if (totSupUse > 0f && supUse > 0f) {
            float share = curSup * (supUse / totSupUse);
            suppliesCarried = Math.round(Math.min(curSup, share));
        } else {
            suppliesCarried = 0;
        }

        return new ResourceBreakdown(
                shipId, shipName, hullName, ownerPeerId, ownerName,
                Math.round(fuelCap), fuelCarried,
                supUse, suppliesCarried, Math.round(Math.max(0f, shipSkeletonCrew)));
    }

    /** Formats a plain player-friendly summary of the rider ship's fuel and supply usage. */
    public static String formatDisconnectSummary(ResourceBreakdown b) {
        if (b == null) return "";
        String shipLabel = b.hullName.isEmpty() ? b.shipName : (b.shipName + " (" + b.hullName + ")");
        String supPerMonth = String.format(Locale.US, "%.1f", b.monthlySupplyUse);
        return b.ownerName + " left the session. Their ship " + shipLabel + " is still in your fleet.\n"
                + "Fuel: " + b.fuelCarried + " / " + b.fuelCapacity + " carried"
                + "  |  Supplies: " + b.suppliesCarried + " carried (" + supPerMonth + "/month upkeep)"
                + (b.skeletonCrew > 0 ? ("  |  Crew: " + b.skeletonCrew) : "");
    }

    /** Host -> Guest ship assignment payload. */
    public static final class RiderAssignment {
        public String riderPeerId = "";
        public String hostPeerId = "host";
        public String shipId = "";
        public String shipName = "";
        public String hullId = "";
        public String fit = "";
        public float hullFrac = 1f;
        public float cr = 0.7f;

        public MultiplayerMessage toMessage() {
            MultiplayerMessage m = new MultiplayerMessage(RIDER_ASSIGN);
            if (!riderPeerId.isEmpty()) m.put("to", riderPeerId);
            m.put("peer", riderPeerId);
            m.put(KEY_RIDER_OF, hostPeerId == null || hostPeerId.isEmpty() ? "host" : hostPeerId);
            m.put(KEY_RIDER_SHIP_ID, shipId == null ? "" : shipId);
            m.put("name", shipName == null ? "" : shipName);
            m.put("hull", hullId == null ? "" : hullId);
            m.put("fit", fit == null ? "" : fit);
            m.put("hf", Math.max(0f, Math.min(1f, hullFrac)));
            m.put("cr", Math.max(0f, Math.min(1f, cr)));
            return m;
        }

        public static RiderAssignment fromMessage(MultiplayerMessage m) {
            RiderAssignment a = new RiderAssignment();
            if (m == null) return a;
            a.riderPeerId = m.get("peer", m.get("to", ""));
            a.hostPeerId = m.get(KEY_RIDER_OF, "host");
            a.shipId = m.get(KEY_RIDER_SHIP_ID, "");
            a.shipName = m.get("name", "");
            a.hullId = m.get("hull", "");
            a.fit = m.get("fit", "");
            a.hullFrac = Math.max(0f, Math.min(1f, m.getFloat("hf", 1f)));
            a.cr = Math.max(0f, Math.min(1f, m.getFloat("cr", 0.7f)));
            return a;
        }
    }

    /** Guest -> Host refit sync payload for a rider ship. */
    public static final class RiderRefit {
        public String riderPeerId = "";
        public String shipId = "";
        public String shipName = "";
        public String fit = "";

        public MultiplayerMessage toMessage(String toPeerId) {
            MultiplayerMessage m = new MultiplayerMessage(RIDER_REFIT);
            if (toPeerId != null && !toPeerId.isEmpty()) m.put("to", toPeerId);
            m.put("peer", riderPeerId == null ? "" : riderPeerId);
            m.put(KEY_RIDER_SHIP_ID, shipId == null ? "" : shipId);
            m.put("name", shipName == null ? "" : shipName);
            m.put("fit", fit == null ? "" : fit);
            return m;
        }

        public static RiderRefit fromMessage(MultiplayerMessage m) {
            RiderRefit r = new RiderRefit();
            if (m == null) return r;
            r.riderPeerId = m.get("peer", m.get("from", ""));
            r.shipId = m.get(KEY_RIDER_SHIP_ID, "");
            r.shipName = m.get("name", "");
            r.fit = m.get("fit", "");
            return r;
        }
    }

    /** Guest -> Host post-battle state writeback payload for a rider ship. */
    public static final class RiderCombatResult {
        public String battleId = "";
        public String riderPeerId = "";
        public String shipId = "";
        public float hullFrac = 1f;
        public float cr = 0.7f;
        public boolean destroyed = false;
        public boolean disabled = false;
        public String fit = "";

        public MultiplayerMessage toMessage(String toPeerId) {
            MultiplayerMessage m = new MultiplayerMessage(RIDER_COMBAT_RESULT);
            if (toPeerId != null && !toPeerId.isEmpty()) m.put("to", toPeerId);
            m.put("bid", battleId == null ? "" : battleId);
            m.put("peer", riderPeerId == null ? "" : riderPeerId);
            m.put(KEY_RIDER_SHIP_ID, shipId == null ? "" : shipId);
            m.put("hf", Math.max(0f, Math.min(1f, hullFrac)));
            m.put("cr", Math.max(0f, Math.min(1f, cr)));
            m.put("dead", destroyed);
            m.put("dis", disabled);
            if (fit != null && !fit.isEmpty()) m.put("fit", fit);
            return m;
        }

        public static RiderCombatResult fromMessage(MultiplayerMessage m) {
            RiderCombatResult r = new RiderCombatResult();
            if (m == null) return r;
            r.battleId = m.get("bid", "");
            r.riderPeerId = m.get("peer", m.get("from", ""));
            r.shipId = m.get(KEY_RIDER_SHIP_ID, "");
            r.hullFrac = Math.max(0f, Math.min(1f, m.getFloat("hf", 1f)));
            r.cr = Math.max(0f, Math.min(1f, m.getFloat("cr", 0.7f)));
            r.destroyed = m.getBool("dead", false);
            r.disabled = m.getBool("dis", false);
            r.fit = m.get("fit", "");
            return r;
        }
    }

    /** Host fleet memory key holding the nodeId-to-ship rider history (LinkedHashMap<String, String>). */
    public static final String MEM_RIDER_HISTORY = "$mp_riderHistory";

    public static final String REMEMBERED_ALIVE = "ALIVE";
    public static final String REMEMBERED_DESTROYED = "DESTROYED";
    public static final String REMEMBERED_REMOVED = "REMOVED";
    public static final String REMEMBERED_NONE = "NONE";
    /** Remembered ship is still in the Host fleet but is the Host flagship or piloted by another connected rider. */
    public static final String REMEMBERED_UNAVAILABLE = "UNAVAILABLE";

    /** Guest -> Host, sent right after HELLO_ACK by a rider guest: asks for the status of its remembered ship. */
    public static final String RIDER_REJOIN_CHECK = "RIDER_REJOIN_CHECK";
    /** Host -> Guest: status of the guest's remembered ship (ALIVE, DESTROYED, REMOVED, UNAVAILABLE, NONE). */
    public static final String RIDER_REJOIN_STATUS = "RIDER_REJOIN_STATUS";
    /** Guest -> Host: the returning rider's pick in the rejoin choice dialog. */
    public static final String RIDER_REJOIN_CHOICE = "RIDER_REJOIN_CHOICE";

    /**
     * Host -> rider: a fleet warning pop-up (low supplies, low fuel, over capacity, accident risk,
     * accident report, ...) that the Host's fleet triggered. Fields: kind, title, body, action.
     */
    public static final String FLEET_WARNING_POPUP = "FLEET_WARNING_POPUP";
    public static final String KEY_WARN_KIND = "kind";
    public static final String KEY_WARN_TITLE = "title";
    public static final String KEY_WARN_BODY = "body";
    public static final String KEY_WARN_ACTION = "action";

    /** Suggested extra button on a warning pop-up, matching vanilla's action button. */
    public static final String WARN_ACTION_NONE = "none";
    public static final String WARN_ACTION_FLEET = "fleet";
    public static final String WARN_ACTION_CARGO = "cargo";

    public static final String REJOIN_CHOICE_REJOIN = "rejoin";
    public static final String REJOIN_CHOICE_IMPORT = "import";
    public static final String REJOIN_CHOICE_HOST_ASSIGN = "host_assign";
    public static final String REJOIN_CHOICE_FRESH = "fresh";

    /** Starsector's hard fleet limit: no rider ship is ever added past this many ships. */
    public static final int FLEET_SHIP_CAP = 30;

    /** Normalizes a rejoin choice; unknown or empty values become host_assign (the safe default). */
    public static String normalizeRejoinChoice(String choice) {
        String c = choice == null ? "" : choice.trim().toLowerCase(Locale.ROOT);
        if (REJOIN_CHOICE_REJOIN.equals(c) || REJOIN_CHOICE_IMPORT.equals(c) || REJOIN_CHOICE_FRESH.equals(c)) return c;
        return REJOIN_CHOICE_HOST_ASSIGN;
    }

    /**
     * How many of count incoming ships fit under the 30-ship fleet cap.
     * currentShips: non-fighter ships already in the Host fleet.
     */
    public static int shipsFittingUnderCap(int currentShips, int count) {
        int room = FLEET_SHIP_CAP - Math.max(0, currentShips);
        if (room <= 0 || count <= 0) return 0;
        return Math.min(room, count);
    }

    /** Guest -> Host rejoin choice payload. ships carries the imported save fleet text for "import". */
    public static final class RiderRejoinChoice {
        public String riderPeerId = "";
        public String choice = REJOIN_CHOICE_HOST_ASSIGN;
        public String ships = "";

        public MultiplayerMessage toMessage() {
            MultiplayerMessage m = new MultiplayerMessage(RIDER_REJOIN_CHOICE);
            if (riderPeerId != null && !riderPeerId.isEmpty()) m.put("peer", riderPeerId);
            m.put("choice", normalizeRejoinChoice(choice));
            if (ships != null && !ships.isEmpty()) m.put("ships", ships);
            return m;
        }

        public static RiderRejoinChoice fromMessage(MultiplayerMessage m) {
            RiderRejoinChoice c = new RiderRejoinChoice();
            if (m == null) return c;
            c.riderPeerId = m.get("peer", m.get("from", ""));
            c.choice = normalizeRejoinChoice(m.get("choice", ""));
            c.ships = m.get("ships", "");
            return c;
        }
    }

    /**
     * Remembered rider ship for one stable owner key (nodeId when known, else peerId), persisted in
     * the Host fleet memory so a returning rider can be offered their previous ship.
     * Serialized as "STATUS|shipId|hullId|shipName" with backslash escaping, so only plain Strings
     * are stored in the save.
     */
    public static final class RememberedShipStatus {
        public String status = REMEMBERED_NONE;
        public String shipId = "";
        public String shipName = "";
        public String hullId = "";

        public RememberedShipStatus() {}

        public RememberedShipStatus(String status, String shipId, String shipName, String hullId) {
            this.status = normalizeStatus(status);
            this.shipId = shipId == null ? "" : shipId;
            this.shipName = shipName == null ? "" : shipName;
            this.hullId = hullId == null ? "" : hullId;
        }

        public boolean isAlive() { return REMEMBERED_ALIVE.equals(status); }
        public boolean isDestroyed() { return REMEMBERED_DESTROYED.equals(status); }
        public boolean isRemoved() { return REMEMBERED_REMOVED.equals(status); }
        public boolean isNone() { return REMEMBERED_NONE.equals(status); }
        public boolean isUnavailable() { return REMEMBERED_UNAVAILABLE.equals(status); }

        /** Returns a copy with the given status, keeping shipId, shipName, and hullId. */
        public RememberedShipStatus withStatus(String newStatus) {
            return new RememberedShipStatus(newStatus, shipId, shipName, hullId);
        }

        public String serialize() {
            return escape(status) + "|" + escape(shipId) + "|" + escape(hullId) + "|" + escape(shipName);
        }

        public static RememberedShipStatus deserialize(String s) {
            if (s == null || s.isEmpty()) return new RememberedShipStatus();
            List<String> parts = new ArrayList<String>();
            StringBuilder cur = new StringBuilder();
            boolean esc = false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (esc) { cur.append(c); esc = false; }
                else if (c == '\\') { esc = true; }
                else if (c == '|') { parts.add(cur.toString()); cur.setLength(0); }
                else { cur.append(c); }
            }
            parts.add(cur.toString());
            RememberedShipStatus r = new RememberedShipStatus();
            r.status = normalizeStatus(parts.get(0));
            if (parts.size() > 1) r.shipId = parts.get(1);
            if (parts.size() > 2) r.hullId = parts.get(2);
            if (parts.size() > 3) r.shipName = parts.get(3);
            return r;
        }

        @Override
        public String toString() {
            return status + " " + shipId + " '" + shipName + "' (" + hullId + ")";
        }
    }

    public static String normalizeStatus(String status) {
        if (status == null) return REMEMBERED_NONE;
        String s = status.trim().toUpperCase(Locale.ROOT);
        if (REMEMBERED_ALIVE.equals(s) || REMEMBERED_DESTROYED.equals(s) || REMEMBERED_REMOVED.equals(s)
                || REMEMBERED_UNAVAILABLE.equals(s)) return s;
        return REMEMBERED_NONE;
    }

    private static String escape(String s) {
        return WireCodec.escapeBackslash(s, "|");
    }

    /** True when a Host disconnect choice keeps the rider's ownership tag on the ship (Keep, Keep & Mothball). */
    public static boolean disconnectChoicePreservesOwnerTag(DisconnectChoice choice) {
        return choice == DisconnectChoice.KEEP || choice == DisconnectChoice.KEEP_MOTHBALL;
    }

    /**
     * Pure decision for a returning rider's remembered ship.
     * saved: the stored history entry (null or NONE means no history).
     * foundInFleet: the remembered ship still exists in the Host fleet.
     * available: it is not the Host flagship and not piloted by another active rider.
     */
    public static RememberedShipStatus evaluateRememberedShip(RememberedShipStatus saved, boolean foundInFleet,
                                                              boolean available, String liveShipId,
                                                              String liveShipName, String liveHullId) {
        if (saved == null || saved.isNone()) return new RememberedShipStatus();
        if (saved.isDestroyed() || saved.isRemoved()) {
            return saved.withStatus(saved.status);
        }
        if (foundInFleet) {
            RememberedShipStatus live = new RememberedShipStatus(available ? REMEMBERED_ALIVE : REMEMBERED_UNAVAILABLE,
                    liveShipId == null || liveShipId.isEmpty() ? saved.shipId : liveShipId,
                    liveShipName == null ? saved.shipName : liveShipName,
                    liveHullId == null || liveHullId.isEmpty() ? saved.hullId : liveHullId);
            return live;
        }
        // Recorded alive but gone from the fleet (destroyed, sold, or scrapped while away): not rejoinable.
        return saved.withStatus(REMEMBERED_DESTROYED);
    }

    /** Guest -> Host rejoin check payload. ownerKey is informational; the Host uses the nodeId from HELLO. */
    public static final class RiderRejoinCheck {
        public String riderPeerId = "";
        public String ownerKey = "";

        public MultiplayerMessage toMessage() {
            MultiplayerMessage m = new MultiplayerMessage(RIDER_REJOIN_CHECK);
            if (riderPeerId != null && !riderPeerId.isEmpty()) m.put("peer", riderPeerId);
            m.put("owner", ownerKey == null ? "" : ownerKey);
            return m;
        }

        public static RiderRejoinCheck fromMessage(MultiplayerMessage m) {
            RiderRejoinCheck c = new RiderRejoinCheck();
            if (m == null) return c;
            c.riderPeerId = m.get("peer", m.get("from", ""));
            c.ownerKey = m.get("owner", "");
            return c;
        }
    }

    /** Host -> Guest rejoin status payload. */
    public static final class RiderRejoinStatus {
        public String riderPeerId = "";
        public String ownerKey = "";
        public RememberedShipStatus ship = new RememberedShipStatus();

        public MultiplayerMessage toMessage(String toPeerId) {
            MultiplayerMessage m = new MultiplayerMessage(RIDER_REJOIN_STATUS);
            if (toPeerId != null && !toPeerId.isEmpty()) m.put("to", toPeerId);
            m.put("peer", riderPeerId == null ? "" : riderPeerId);
            m.put("owner", ownerKey == null ? "" : ownerKey);
            RememberedShipStatus s = ship == null ? new RememberedShipStatus() : ship;
            m.put("status", normalizeStatus(s.status));
            m.put(KEY_RIDER_SHIP_ID, s.shipId == null ? "" : s.shipId);
            m.put("name", s.shipName == null ? "" : s.shipName);
            m.put("hull", s.hullId == null ? "" : s.hullId);
            return m;
        }

        public static RiderRejoinStatus fromMessage(MultiplayerMessage m) {
            RiderRejoinStatus r = new RiderRejoinStatus();
            if (m == null) return r;
            r.riderPeerId = m.get("peer", "");
            r.ownerKey = m.get("owner", "");
            r.ship = new RememberedShipStatus(m.get("status", ""), m.get(KEY_RIDER_SHIP_ID, ""),
                    m.get("name", ""), m.get("hull", ""));
            return r;
        }
    }

    /**
     * Personal combat skills are exactly the skills vanilla marks as combat-officer skills
     * (SkillSpecAPI.isCombatOfficerSkill(), the "combat officer" column of skill_data.csv).
     * Fleet-wide admiral/campaign skills are never combat-officer skills, so they never reach a rider officer.
     * Unknown skills (no spec) are excluded.
     */
    public static boolean isPersonalCombatSkill(boolean specKnown, boolean combatOfficerSkill, float level) {
        return specKnown && combatOfficerSkill && level > 0f;
    }

    /** Encodes skillId=level pairs separated by '~'. */
    public static String encodeSkillLevels(Map<String, Float> skills) {
        if (skills == null || skills.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Float> e : skills.entrySet()) {
            if (e.getKey() == null || e.getKey().trim().isEmpty() || e.getValue() == null) continue;
            if (sb.length() > 0) sb.append('~');
            sb.append(e.getKey().trim().replace('~', '_').replace('=', '_'));
            sb.append('=').append(e.getValue().floatValue());
        }
        return sb.toString();
    }

    public static Map<String, Float> decodeSkillLevels(String encoded) {
        Map<String, Float> out = new LinkedHashMap<String, Float>();
        if (encoded == null || encoded.trim().isEmpty()) return out;
        for (String part : encoded.split("~")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String id = part.substring(0, eq).trim();
            if (id.isEmpty()) continue;
            try {
                float lvl = WireCodec.parseFiniteFloat(part.substring(eq + 1).trim());
                if (lvl > 0f) out.put(id, Float.valueOf(Math.min(2f, lvl)));
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    /** Stable PersonAPI id for a rider officer captain. */
    public static String riderOfficerPersonId(String ownerKey) {
        String k = ownerKey == null ? "" : ownerKey.trim();
        return RIDER_OFFICER_ID_PREFIX + k.replaceAll("[^A-Za-z0-9_\\-]", "_");
    }

    /** True when a person id or memory flag identifies a rider officer captain. */
    public static boolean isRiderOfficerIdentity(String personId, String memoryNode) {
        if (memoryNode != null && !memoryNode.trim().isEmpty()) return true;
        return personId != null && personId.startsWith(RIDER_OFFICER_ID_PREFIX);
    }

    /**
     * Cap and salary invariant: vanilla counts officers and charges officer payroll only from
     * FleetDataAPI.getOfficersCopy(). A rider officer assigned with setCaptain only is absent from that list.
     */
    public static boolean riderOfficerExemptFromCapAndSalary(boolean assignedWithSetCaptainOnly, boolean presentInOfficerPool) {
        return assignedWithSetCaptainOnly && !presentInOfficerPool;
    }

    /** Pool-leak sweep: officer-pool entries that are tagged rider officers and must be removed. */
    public static List<String> riderOfficersLeakedIntoPool(List<String> poolPersonIds, Set<String> taggedRiderOfficerIds) {
        List<String> out = new ArrayList<String>();
        if (poolPersonIds == null || taggedRiderOfficerIds == null) return out;
        for (String id : poolPersonIds) {
            if (id != null && (taggedRiderOfficerIds.contains(id) || id.startsWith(RIDER_OFFICER_ID_PREFIX))) out.add(id);
        }
        return out;
    }

    /** Disconnect cleanup applies to every Host choice: Keep, Keep & Mothball, and Remove. */
    public static boolean shouldUnassignRiderOfficerOnDisconnect(String disconnectChoice) {
        return true;
    }

    /** Guest -> Host rider officer character payload. */
    public static final class RiderOfficerSync {
        public String riderPeerId = "";
        public String nodeId = "";
        public String displayName = "";
        public String portraitId = "";
        public String personality = "";
        public int level = 1;
        public Map<String, Float> combatSkills = new LinkedHashMap<String, Float>();

        public String fingerprint() {
            return displayName + "|" + portraitId + "|" + personality + "|" + level + "|" + encodeSkillLevels(combatSkills);
        }

        public MultiplayerMessage toMessage(String toPeerId) {
            MultiplayerMessage m = new MultiplayerMessage(RIDER_OFFICER_SYNC);
            if (toPeerId != null && !toPeerId.isEmpty()) m.put("to", toPeerId);
            m.put("peer", riderPeerId == null ? "" : riderPeerId);
            m.put("node", nodeId == null ? "" : nodeId);
            m.put("name", displayName == null ? "" : displayName);
            m.put("portrait", portraitId == null ? "" : portraitId);
            m.put("pers", personality == null ? "" : personality);
            m.put("lvl", Math.max(0, level));
            m.put("skills", encodeSkillLevels(combatSkills));
            return m;
        }

        public static RiderOfficerSync fromMessage(MultiplayerMessage m) {
            RiderOfficerSync r = new RiderOfficerSync();
            if (m == null) return r;
            r.riderPeerId = m.get("peer", m.get("from", ""));
            r.nodeId = m.get("node", "");
            r.displayName = m.get("name", "");
            r.portraitId = m.get("portrait", "");
            r.personality = m.get("pers", "");
            r.level = Math.max(0, m.getInt("lvl", 1));
            r.combatSkills = decodeSkillLevels(m.get("skills", ""));
            return r;
        }
    }

    // ------------------------------------------------------------------ Host join approval

    /** Host -> Guest: the Host approved or declined this rider's request to ride in the Host's fleet. */
    public static final String RIDER_JOIN_DECISION = "RIDER_JOIN_DECISION";

    public static final String JOIN_REQUEST_FIRST = "first_join";

    /** Fleet memory key holding the ids of Host ships shelved to stay within the fleet ship cap. */
    public static final String MEM_SHELVED_SHIPS = "$mp_riderShelvedShips";

    public static final String JOIN_STATUS_APPROVED = "approved";
    public static final String JOIN_STATUS_DECLINED = "declined";
    public static final String JOIN_STATUS_WAITING = "waiting";

    /** Host -> Guest approval decision payload. The explicit status field is approved, declined, or waiting. */
    public static final class RiderJoinDecision {
        public String riderPeerId = "";
        public String status = JOIN_STATUS_WAITING;
        public String reason = "";

        public boolean isApproved() { return JOIN_STATUS_APPROVED.equals(status); }
        public boolean isDeclined() { return JOIN_STATUS_DECLINED.equals(status); }
        public boolean isWaiting() { return !isApproved() && !isDeclined(); }

        public static String normalizeStatus(String s) {
            String v = s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
            if (JOIN_STATUS_APPROVED.equals(v) || JOIN_STATUS_DECLINED.equals(v)) return v;
            return JOIN_STATUS_WAITING;
        }

        public MultiplayerMessage toMessage() {
            MultiplayerMessage m = new MultiplayerMessage(RIDER_JOIN_DECISION);
            if (riderPeerId != null && !riderPeerId.isEmpty()) m.put("to", riderPeerId);
            m.put("peer", riderPeerId == null ? "" : riderPeerId);
            m.put("status", normalizeStatus(status));
            if (reason != null && !reason.isEmpty()) m.put("reason", reason);
            return m;
        }

        public static RiderJoinDecision fromMessage(MultiplayerMessage m) {
            RiderJoinDecision d = new RiderJoinDecision();
            if (m == null) return d;
            d.riderPeerId = m.get("peer", "");
            d.status = normalizeStatus(m.get("status", ""));
            d.reason = m.get("reason", "");
            return d;
        }
    }

    /** Plain player name for dialogs and notices. */
    public static String riderDisplayName(String name) {
        return name == null || name.trim().isEmpty() ? "A player" : name.trim();
    }

    /** Locked shared-rights notice shown on the Host's join-approval dialog (design Sections 2 and 13). */
    public static String approvalSharedRightsNotice(String riderName) {
        return "If you approve, " + riderDisplayName(riderName)
                + " will share your fleet's credits, cargo, and fleet management.";
    }

    /** Heading of the Host's join-approval dialog. */
    public static String approvalHeading(String riderName) {
        return riderDisplayName(riderName) + " wants to ride in your fleet";
    }

    /**
     * Plain description of the ship a rider asked for.
     * request: first_join, rejoin, import, host_assign, or fresh.
     */
    public static String describeRequestedShip(String request, String shipName, List<String> importedNames,
                                               String preference) {
        String r = request == null ? "" : request.trim().toLowerCase(Locale.ROOT);
        String ship = shipName == null ? "" : shipName.trim();
        if (REJOIN_CHOICE_IMPORT.equals(r)) {
            List<String> names = new ArrayList<String>();
            if (importedNames != null) {
                for (String n : importedNames) {
                    if (n != null && !n.trim().isEmpty()) names.add(n.trim());
                }
            }
            if (names.isEmpty()) return "Ships brought from one of their saved games";
            StringBuilder sb = new StringBuilder("Bringing ");
            sb.append(names.size()).append(names.size() == 1 ? " ship from their saved game: " : " ships from their saved game: ");
            for (int i = 0; i < names.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(names.get(i));
            }
            return sb.toString();
        }
        if (REJOIN_CHOICE_FRESH.equals(r)) return "A fresh starter ship added to your fleet";
        if (REJOIN_CHOICE_REJOIN.equals(r)) {
            return ship.isEmpty() ? "Their previous ship" : "Their previous ship, " + ship;
        }
        String pref = preference == null ? "" : preference.trim();
        String base = ship.isEmpty() ? "A ship from your fleet, assigned by you" : ship + " from your fleet";
        if (!pref.isEmpty() && ship.isEmpty()) {
            base += " (preferred: " + shipPreferenceLabel(pref) + ")";
        }
        return base;
    }

    /** True when this request adds ships to the Host's fleet (import or fresh). */
    public static boolean requestAddsShips(String request) {
        String r = request == null ? "" : request.trim().toLowerCase(Locale.ROOT);
        return REJOIN_CHOICE_IMPORT.equals(r) || REJOIN_CHOICE_FRESH.equals(r);
    }

    /**
     * How many Host ships must be shelved so that incoming rider ships fit under the fleet cap.
     * Never returns more than incomingShips.
     */
    public static int shipsToShelve(int currentShips, int incomingShips, int cap) {
        if (incomingShips <= 0) return 0;
        int over = Math.max(0, currentShips) + incomingShips - Math.max(0, cap);
        if (over <= 0) return 0;
        return Math.min(over, incomingShips);
    }

    /** Guest-facing text when the Host declines a rider's request. */
    public static String declinedNotice() {
        return "The Host declined your request to ride in their fleet. "
                + "Choose another ship option, or leave and rejoin with your own fleet.";
    }
}
