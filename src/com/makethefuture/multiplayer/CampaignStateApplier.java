package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.makethefuture.multiplayer.net.Phase2Protocol;

/**
 * Unified campaign fleet-state applier (the campaign counterpart of {@link MirrorShipFactory}).
 *
 * Every field packed by {@link LocalFleetState#capture} into a FLEET_STATE message is decoded here
 * into one {@link FleetState} and pushed onto the receiver's stand-in fleet through one
 * {@link FleetTarget}. {@link PartnerFleetController} is the live target; tests use a stub.
 * Because applying is driven by {@link #FLEET_STATE_FIELDS}, a newly packed field that nobody
 * applies shows up as "unhandled" instead of being silently dropped.
 *
 * Pure decoding (no game calls), so it runs headless in LoopbackProtocolTest.
 */
public final class CampaignStateApplier {
    private CampaignStateApplier() {}

    /** Every key LocalFleetState.capture writes into FLEET_STATE. Keep in sync with LocalFleetState. */
    public static final String[] FLEET_STATE_FIELDS = {
            "loc", "x", "y", "vx", "vy", "facing", "tp", "burn", "mburn",
            "fol", "folTo", "ff", "pv", "busy", "name", "callsign", "role", "status",
            "ab", "cr", "sh", "col", "t", "sens", "fuel", "sup", "sos", "supn", "supd"
    };

    /** Memory keys on the stand-in fleet exposing the partner's live burn level and own top burn. */
    public static final String BURN_KEY = "$mpPartnerBurn";
    public static final String MAX_BURN_KEY = "$mpPartnerMaxBurn";
    /** Flat max-burn modifier id used to bring the stand-in's top burn in line with the partner's. */
    public static final String MAX_BURN_MOD = "mp_partner_mburn";

    /** Decoded FLEET_STATE (plus the separately sent hull roster). */
    public static final class FleetState {
        public String loc = "";
        public float x, y, vx, vy, facing;
        public boolean transponder = true;
        public float burn = 0f;
        public float maxBurn = 0f;
        public boolean following = false;
        public String followingPeerId = "";
        public boolean speedUp = false;
        public boolean pauseVoted = false;
        public boolean busy = false;
        public String name = "";
        public String callsign = "";
        public String role = "";
        public String status = LocalFleetState.FLYING;
        public List<String> abilities = new ArrayList<String>();
        public long credits = 0L;
        public int ships = 0;
        public int colonies = 0;
        public long timestamp = 0L;
        /** Sensor strength of the remote player's fleet; NaN = not reported. */
        public float sensorStrength = Float.NaN;
        /** Fuel ratio [0..1] or -1 if not reported. */
        public float fuelRatio = -1f;
        /** Supply ratio [0..1] or -1 if not reported. */
        public float supplyRatio = -1f;
        /** True when the remote player has an active distress signal or is ambushed in battle. */
        public boolean distress = false;
        /** Comma-separated base hull ids from the roster message; null = not received. */
        public String hulls = null;
        /** Keys present in the received message that this applier does not know (should be empty). */
        public final Set<String> unknownFields = new LinkedHashSet<String>();
    }

    public static FleetState decode(MultiplayerMessage m) {
        FleetState s = new FleetState();
        if (m == null) return s;
        s.loc = m.get("loc", "");
        s.x = m.getFloat("x", 0f);
        s.y = m.getFloat("y", 0f);
        s.vx = m.getFloat("vx", 0f);
        s.vy = m.getFloat("vy", 0f);
        s.facing = m.getFloat("facing", 0f);
        s.transponder = m.getBool("tp", true);
        s.burn = m.getFloat("burn", 0f);
        s.maxBurn = m.getFloat("mburn", 0f);
        s.following = m.getBool("fol", false);
        s.followingPeerId = m.get("folTo", "");
        s.speedUp = m.getBool("ff", false);
        s.pauseVoted = m.getBool("pv", false);
        s.busy = m.getBool("busy", false);
        s.name = m.get("name", "");
        s.callsign = m.get("callsign", "");
        s.role = m.get("role", "");
        s.status = m.get("status", LocalFleetState.FLYING);
        s.abilities = Phase2Protocol.decodeAbilities(m.get("ab", ""));
        s.credits = m.getLong("cr", 0L);
        s.ships = m.getInt("sh", 0);
        s.colonies = m.getInt("col", 0);
        s.timestamp = m.getLong("t", 0L);
        s.sensorStrength = m.getFloat("sens", Float.NaN);
        s.fuelRatio = m.getFloat("fuel", -1f);
        s.supplyRatio = m.getFloat("sup", -1f);
        s.distress = m.getBool("sos", false);
        Set<String> known = new LinkedHashSet<String>();
        Collections.addAll(known, FLEET_STATE_FIELDS);
        for (String k : m.keys()) {
            // "peer" is the routing tag added by the transport, not a fleet field.
            if (!known.contains(k) && !"peer".equals(k)) s.unknownFields.add(k);
        }
        return s;
    }

    /** Receiver-side sink for one remote player's stand-in fleet. */
    public interface FleetTarget {
        /** Location id (star system id or "hyperspace"). */
        void applyLocation(String locationId);
        /** Latest reported position, velocity and facing (the live stand-in smooths between samples). */
        void applyMotion(float x, float y, float vx, float vy, float facing);
        void applyTransponder(boolean on);
        void applyBurn(float burn, float maxBurn);
        void applyFollow(boolean following, String followingPeerId);
        void applySpeedAndPause(boolean speedUp, boolean pauseVoted, boolean busy);
        void applyIdentity(String fleetName, String callsign, String role);
        void applyStatus(String status);
        void applyAbilities(List<String> activeAbilityIds);
        void applySummary(long credits, int ships, int colonies);
        void applyTimestamp(long timestampMs);
        void applyHulls(String hullsCsv);
        /**
         * Sensor strength reported by the remote player (NaN = not reported). Applied to the stand-in
         * only while Shared Radar is active locally; otherwise the stand-in's own strength is restored.
         */
        void applySensorStrength(float sensorStrength);
        /** Fuel ratio [0..1] (-1 = unknown), supply ratio [0..1] (-1 = unknown), and distress flag. */
        void applyLogisticsAlerts(float fuelRatio, float supplyRatio, boolean distress);
    }

    /**
     * Applies EVERY decoded field exactly once, in one place.
     * Returns the field names that were applied (for parity tests).
     */
    public static Set<String> apply(FleetState s, FleetTarget t) {
        Set<String> applied = new LinkedHashSet<String>();
        if (s == null || t == null) return applied;
        t.applyLocation(s.loc); applied.add("loc");
        t.applyMotion(s.x, s.y, s.vx, s.vy, s.facing);
        applied.add("x"); applied.add("y"); applied.add("vx"); applied.add("vy"); applied.add("facing");
        t.applyTransponder(s.transponder); applied.add("tp");
        t.applyBurn(s.burn, s.maxBurn); applied.add("burn"); applied.add("mburn");
        t.applyFollow(s.following, s.followingPeerId); applied.add("fol"); applied.add("folTo");
        t.applySpeedAndPause(s.speedUp, s.pauseVoted, s.busy);
        applied.add("ff"); applied.add("pv"); applied.add("busy");
        t.applyIdentity(s.name, s.callsign, s.role);
        applied.add("name"); applied.add("callsign"); applied.add("role");
        t.applyStatus(s.status); applied.add("status");
        t.applyAbilities(s.abilities); applied.add("ab");
        t.applySummary(s.credits, s.ships, s.colonies);
        applied.add("cr"); applied.add("sh"); applied.add("col");
        t.applyTimestamp(s.timestamp); applied.add("t");
        t.applySensorStrength(s.sensorStrength); applied.add("sens");
        t.applyLogisticsAlerts(s.fuelRatio, s.supplyRatio, s.distress);
        applied.add("fuel"); applied.add("sup"); applied.add("sos");
        // Milestone H: supply count and days of supplies feed the Players HUD Supplies column (HUD-only fields).
        applied.add("supn"); applied.add("supd");
        if (s.hulls != null) {
            t.applyHulls(s.hulls);
            applied.add("hulls");
        }
        return applied;
    }

    /** Hull list a roster string decodes to (helper for targets). */
    public static List<String> decodeHulls(String csv) {
        return MultiplayerProtocol.decodeHulls(csv == null ? "" : csv);
    }
}
