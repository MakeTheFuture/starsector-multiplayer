package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.impl.campaign.ids.MemFlags;

/**
 * Shows the partner's fleet on the local map as a visible "stand-in" fleet
 * that follows the positions received over the Multiplayer connection.
 *
 * The stand-in is never meant to be saved: it is removed before every save
 * and any leftover found on load is removed.
 */
public final class PartnerFleetController {
    private static final Logger log = Global.getLogger(PartnerFleetController.class);
    public static final String PARTNER_FLAG = "$multiplayerPartnerFleet";
    public static final String PEER_ID_KEY = "$multiplayerPeerId";
    /** Placeholder ship used until the partner's ship list arrives, or if none of their ships are known here. */
    public static final String PLACEHOLDER_VARIANT = "hound_Standard";
    private static final float SNAP_DISTANCE = 3000f;

    private final String peerId;
    private CampaignFleetAPI fleet;

    public PartnerFleetController() { this(null); }
    public PartnerFleetController(String peerId) { this.peerId = peerId; }
    public String getPeerId() { return peerId; }

    public static String peerIdOf(com.fs.starfarer.api.campaign.SectorEntityToken t) {
        if (t == null || t.getMemoryWithoutUpdate() == null) return null;
        Object v = t.getMemoryWithoutUpdate().get(PEER_ID_KEY);
        return v instanceof String ? (String) v : null;
    }
    private final List<Sample> samples = new ArrayList<Sample>();
    /** Sender-timestamp timeline shared by the sample stamps and the render time. */
    private final CampaignMotionInterpolator timeline = new CampaignMotionInterpolator();
    private String shownLocationId = null;
    private String lastLabel = null;
    private boolean warnedMissingLocation = false;
    private boolean despawnedForSave = false;
    private MultiplayerMessage lastState;
    /** Latest partner FLEET_STATE decoded by the unified applier. */
    private CampaignStateApplier.FleetState lastFleetState;
    private final StandInTarget standInTarget = new StandInTarget();
    /** Latest values applied to the stand-in (exposed for HUD/intel and diagnostics). */
    private float appliedBurn = 0f;
    private float appliedMaxBurn = 0f;
    private boolean appliedFollowing = false;
    private String appliedFollowingPeerId = "";
    private boolean appliedSpeedUp = false;
    private boolean appliedPauseVoted = false;
    private boolean appliedBusy = false;
    private String appliedFleetName = "";
    private String appliedRole = "";
    private long appliedCredits = 0L;
    private int appliedShips = 0;
    private int appliedColonies = 0;
    private long appliedTimestamp = 0L;

    public float getAppliedBurn() { return appliedBurn; }
    public float getAppliedMaxBurn() { return appliedMaxBurn; }
    public boolean isPartnerSpeedUp() { return appliedSpeedUp; }
    public boolean isPartnerPauseVoted() { return appliedPauseVoted; }
    public boolean isPartnerBusy() { return appliedBusy; }
    /** Partner ship list (comma-separated base hull ids) last received; null = not received yet. */
    private String rosterHulls = null;
    /** Ship list currently built into the stand-in; null = placeholder / unknown. */
    private String appliedRoster = null;
    /** Map marker for the partner (only while "always show partner" is on); null when none. */
    private PartnerIntelPlugin intel = null;
    public static final String VISIBLE_MOD = "multiplayer_visible";
    /** Detection-range bonus used while "always show partner" is on. */
    public static final float ALWAYS_VISIBLE_RANGE = 100000f;

    private static final class Sample {
        final long at;
        final float x, y, vx, vy, facing;
        final boolean paused;
        Sample(long at, float x, float y, float vx, float vy, float facing, boolean paused) {
            this.at = at; this.x = x; this.y = y; this.vx = vx; this.vy = vy; this.facing = facing;
            this.paused = paused;
        }
    }

    /** Pure: true when the partner stand-in should hold its authoritative position without extrapolation. */
    public static boolean shouldHoldPaused(boolean snapshotPaused, boolean localSectorPaused, String status) {
        return snapshotPaused || localSectorPaused || !"Flying".equals(status);
    }

    public CampaignFleetAPI getFleet() { return fleet; }

    /** Latest partner state received, or null. */
    public MultiplayerMessage getLastState() { return lastState; }

    /** Location id the partner last reported, or null. */
    public String getPartnerLocationId() { return lastState == null ? null : lastState.get("loc", ""); }

    /** Applies newly received partner states (oldest first). */
    public void receive(List<MultiplayerMessage> updates) {
        long now = System.currentTimeMillis();
        for (MultiplayerMessage m : updates) {
            lastState = m;
            lastFleetState = CampaignStateApplier.decode(m);
            String loc = lastFleetState.loc;
            if (shownLocationId != null && !shownLocationId.equals(loc)) {
                samples.clear(); // jumped: no interpolation across locations
                timeline.reset();
            }
            shownLocationId = loc;
            // Place the sample on the sender's timeline ("t"), not at its (jittery) arrival time.
            long at = timeline.stamp(m.getLong("t", 0L), now);
            if (!samples.isEmpty() && at <= samples.get(samples.size() - 1).at) {
                if (at < samples.get(samples.size() - 1).at - 2000L) samples.clear(); // sender clock restarted
                else continue; // duplicate / out of order
            }
            boolean snapPaused = m.getBool("paused", false);
            samples.add(new Sample(at, lastFleetState.x, lastFleetState.y,
                    lastFleetState.vx, lastFleetState.vy, lastFleetState.facing, snapPaused));
        }
        while (samples.size() > 30) samples.remove(0);
    }

    /** Called every frame on the game thread. */
    public void advance() {
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        if (!session.isLinked() || lastState == null) {
            remove();
            return;
        }
        if (despawnedForSave) return;
        if (shouldSkipAdvanceForBattle(hiddenForBattle, hiddenBattlePeerIds, peerId)) return;

        // Single-ship rider mode: never spawn a separate map stand-in fleet for a peer riding in Host's fleet.
        String stateRiderOf = lastState.get(com.makethefuture.multiplayer.net.RiderProtocol.KEY_RIDER_OF, "");
        String rosterRiderOf = peerId == null ? "" : session.getPeerRiderOf(peerId);
        if (com.makethefuture.multiplayer.net.RiderProtocol.shouldSkipStandInFleet(stateRiderOf)
                || com.makethefuture.multiplayer.net.RiderProtocol.shouldSkipStandInFleet(rosterRiderOf)) {
            remove();
            return;
        }

        LocationAPI target = resolveLocation(sector, lastState.get("loc", ""));
        if (target == null) {
            if (!warnedMissingLocation) {
                warnedMissingLocation = true;
                log.info("Multiplayer: partner is in a location this game doesn't have: " + lastState.get("loc", ""));
            }
            remove();
            return;
        }
        warnedMissingLocation = false;

        if (fleet != null && (!fleet.isAlive() || fleet.isDespawning())) fleet = null;

        if (fleet == null) {
            fleet = findExisting(sector);
        }
        if (fleet == null) {
            fleet = spawn(sector, target);
            if (fleet == null) {
                applyVisibility();
                return;
            }
        } else if (fleet.getContainingLocation() != target) {
            moveToLocation(target);
        }

        // One place applies every field the partner packed into FLEET_STATE (plus their hull roster).
        CampaignStateApplier.FleetState fs = lastFleetState;
        if (fs != null) {
            fs.hulls = rosterHulls;
            CampaignStateApplier.apply(fs, standInTarget);
        }
        interpolate();
        applyVisibility();
        advanceMirroredAbilities();
        // Mirrored abilities (the transponder ability) can switch the stand-in's transponder off again,
        // so the identification rule is re-applied last, every frame.
        applyStandInTransponder();
    }

    /** Ability ids we switched on for the stand-in fleet, so we only switch off what we switched on. */
    private final Set<String> mirroredAbilities = new HashSet<String>();
    private final Set<String> unknownAbilities = new HashSet<String>();
    private long lastAbilityAdvanceMs = 0L;

    /**
     * 0.3.0: shows the partner's active fleet abilities on the stand-in fleet (generic: any ability id
     * the partner reports). Unknown or unavailable abilities are skipped quietly.
     */
    private void syncAbilities(List<String> wanted) {
        if (fleet == null || wanted == null) return;
        try {
            Set<String> activeNow = new HashSet<String>();
            java.util.Map<String, com.fs.starfarer.api.characters.AbilityPlugin> all = fleet.getAbilities();
            if (all != null) {
                for (com.fs.starfarer.api.characters.AbilityPlugin a : all.values()) {
                    if (a == null) continue;
                    try {
                        if (a.isActive() || a.isActiveOrInProgress()) activeNow.add(a.getId());
                    } catch (RuntimeException ex) { /* ignore */ }
                }
            }
            com.makethefuture.multiplayer.net.Phase2Protocol.AbilityPlan plan =
                    com.makethefuture.multiplayer.net.Phase2Protocol.planAbilities(wanted, mirroredAbilities, activeNow);
            for (String id : plan.activate) {
                if (unknownAbilities.contains(id)) continue;
                try {
                    com.fs.starfarer.api.characters.AbilityPlugin a = fleet.getAbility(id);
                    if (a == null) {
                        if (Global.getSettings().getAbilitySpec(id) == null) { unknownAbilities.add(id); continue; }
                        fleet.addAbility(id);
                        a = fleet.getAbility(id);
                    }
                    if (a == null) { unknownAbilities.add(id); continue; }
                    if (a.isOnCooldown()) a.setCooldownLeft(0f);
                    a.activate();
                    mirroredAbilities.add(id);
                } catch (RuntimeException ex) {
                    unknownAbilities.add(id);
                    log.info("Multiplayer: partner ability " + id + " cannot be shown here");
                }
            }
            for (String id : plan.deactivate) {
                try {
                    com.fs.starfarer.api.characters.AbilityPlugin a = fleet.getAbility(id);
                    if (a != null) a.deactivate();
                } catch (RuntimeException ex) { /* ignore */ }
                mirroredAbilities.remove(id);
            }
        } catch (RuntimeException ex) {
            // never let ability mirroring break the partner fleet
        }
    }

    /**
     * Partner visibility (0.1.4). Always show: big detection-range bonus plus a map marker on the
     * system and sector maps. Otherwise: normal Starsector sensor range and no map marker.
     */
    private Boolean lastAlwaysShowApplied = null;

    /** The partner's own transponder state as last received (FLEET_STATE "tp"). */
    private boolean partnerTransponderOn = true;
    private Boolean lastIdentifiedApplied = null;
    private boolean standInTransponderWarned = false;

    /**
     * Teammate identification. Vanilla labels a fleet "Unknown" (COMPOSITION_DETAILS) when it is
     * visible but not identified: with its transponder off that happens beyond 10% of the detection
     * range (about 200 units in hyperspace). While Always Show Partner or Shared Radar is on, the
     * stand-in's transponder is kept on so vanilla identifies it anywhere it is visible, whatever the
     * partner's own transponder is doing. Only the transponder flag changes: detection ranges, sensor
     * profile and extended detected range are untouched, so what NPC fleets can detect is unchanged.
     * With both settings off the partner's own transponder state is mirrored as before.
     */
    public static boolean standInTransponderWanted(boolean partnerOn, boolean alwaysShowPartner, boolean sharedRadar) {
        return partnerOn || alwaysShowPartner || sharedRadar;
    }

    private void applyStandInTransponder() {
        if (fleet == null) return;
        boolean always = MultiplayerConfig.get().isAlwaysShowPartner();
        boolean radar = MultiplayerSession.get().isSessionSharedRadar();
        boolean identify = always || radar;
        boolean want = standInTransponderWanted(partnerTransponderOn, always, radar);
        try {
            if (fleet.isTransponderOn() != want) fleet.setTransponderOn(want);
        } catch (RuntimeException e) {
            if (!standInTransponderWarned) {
                standInTransponderWarned = true;
                log.warn("Multiplayer: could not set the teammate stand-in's transponder for identification", e);
            }
        }
        if (lastIdentifiedApplied == null || lastIdentifiedApplied.booleanValue() != identify) {
            lastIdentifiedApplied = Boolean.valueOf(identify);
            log.info("Multiplayer: teammate stand-in " + (identify
                    ? "kept identified (Always Show Partner or Shared Radar on)"
                    : "mirrors the partner's transponder"));
        }
    }

    private void applyVisibility() {
        boolean always = MultiplayerConfig.get().isAlwaysShowPartner();
        if (fleet != null) {
            if (always) {
                fleet.getStats().getDetectedRangeMod().modifyFlat(VISIBLE_MOD, ALWAYS_VISIBLE_RANGE);
                try {
                    fleet.setSensorProfile(Float.valueOf(ALWAYS_VISIBLE_RANGE));
                    fleet.forceSensorFaderBrightness(1f);
                } catch (RuntimeException ignored) {}
            } else {
                fleet.getStats().getDetectedRangeMod().unmodify(VISIBLE_MOD);
            }
            if (lastAlwaysShowApplied == null || lastAlwaysShowApplied.booleanValue() != always) {
                lastAlwaysShowApplied = Boolean.valueOf(always);
                try { fleet.forceSync(); } catch (RuntimeException ignored) {}
            }
        }
        if (always && lastState != null && MultiplayerSession.get().isLinked()) {
            ensureIntel();
        } else {
            removeIntel();
        }
    }

    private void ensureIntel() {
        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getIntelManager() == null) return;
        if (intel != null && sector.getIntelManager().hasIntel(intel)) return;
        if (intel != null) PartnerIntelPlugin.removeInstance(intel);
        intel = new PartnerIntelPlugin(this);
        sector.getIntelManager().addIntel(intel, true);
    }

    private void removeIntel() {
        if (intel == null) return;
        PartnerIntelPlugin old = intel;
        intel = null;
        PartnerIntelPlugin.removeInstance(old);
    }

    public PartnerIntelPlugin getIntelPlugin() { return intel; }

    /**
     * Live stand-in implementation of the unified campaign fleet-state applier.
     * Each method applies exactly one group of received fields to this peer's stand-in fleet.
     */
    private final class StandInTarget implements CampaignStateApplier.FleetTarget {
        @Override public void applyLocation(String locationId) {
            // Location changes are handled by advance() (spawn / move between locations) before this runs.
            // shownLocationId is tracked in receive() so jumps clear the interpolation buffer.
        }

        @Override public void applyMotion(float x, float y, float vx, float vy, float facing) {
            // Samples are buffered on receive(); interpolate() places the stand-in smoothly between them.
        }

        @Override public void applyTransponder(boolean on) {
            partnerTransponderOn = on;
            applyStandInTransponder();
        }

        @Override public void applyBurn(float burn, float maxBurn) {
            appliedBurn = burn;
            appliedMaxBurn = maxBurn;
            if (fleet == null) return;
            try {
                fleet.getMemoryWithoutUpdate().set(CampaignStateApplier.BURN_KEY, Float.valueOf(burn));
                fleet.getMemoryWithoutUpdate().set(CampaignStateApplier.MAX_BURN_KEY, Float.valueOf(maxBurn));
                // Bring the stand-in's top burn in line with the partner's own top burn so its live burn
                // level (and anything the game derives from it) matches what the partner sees.
                com.fs.starfarer.api.combat.StatBonus mod = fleet.getStats().getFleetwideMaxBurnMod();
                if (maxBurn > 0f && fleet.getFleetData() != null) {
                    float base = fleet.getFleetData().getMaxBurnLevel();
                    com.fs.starfarer.api.combat.MutableStat.StatMod cur = mod.getFlatBonus(CampaignStateApplier.MAX_BURN_MOD);
                    if (cur != null) base -= cur.getValue();
                    float delta = maxBurn - base;
                    if (Math.abs(delta) > 0.01f) mod.modifyFlat(CampaignStateApplier.MAX_BURN_MOD, delta);
                    else mod.unmodifyFlat(CampaignStateApplier.MAX_BURN_MOD);
                } else {
                    mod.unmodifyFlat(CampaignStateApplier.MAX_BURN_MOD);
                }
            } catch (RuntimeException ignored) {
                // stats unavailable
            }
        }

        @Override public void applyFollow(boolean following, String followingPeerId) {
            appliedFollowing = following;
            appliedFollowingPeerId = followingPeerId == null ? "" : followingPeerId;
        }

        @Override public void applySpeedAndPause(boolean speedUp, boolean pauseVoted, boolean busy) {
            appliedSpeedUp = speedUp;
            appliedPauseVoted = pauseVoted;
            appliedBusy = busy;
        }

        @Override public void applyIdentity(String fleetName, String callsign, String role) {
            appliedFleetName = fleetName == null ? "" : fleetName;
            appliedRole = role == null ? "" : role;
            updateLabel();
        }

        @Override public void applyStatus(String status) {
            updateLabel();
        }

        @Override public void applyAbilities(List<String> activeAbilityIds) {
            syncAbilities(activeAbilityIds);
        }

        @Override public void applySummary(long credits, int ships, int colonies) {
            appliedCredits = credits;
            appliedShips = ships;
            appliedColonies = colonies;
        }

        @Override public void applyTimestamp(long timestampMs) {
            appliedTimestamp = timestampMs;
        }

        @Override public void applyHulls(String hullsCsv) {
            updateRoster();
        }

        @Override public void applySensorStrength(float sensorStrength) {
            applyPartnerSensorStrength(sensorStrength);
        }

        @Override public void applyLogisticsAlerts(float fuelRatio, float supplyRatio, boolean distress) {
            partnerFuelRatio = fuelRatio;
            partnerSupplyRatio = supplyRatio;
            partnerDistress = distress;
        }
    }

    private float partnerFuelRatio = -1f;
    private float partnerSupplyRatio = -1f;
    private boolean partnerDistress = false;

    public float getPartnerFuelRatio() { return partnerFuelRatio; }
    public float getPartnerSupplyRatio() { return partnerSupplyRatio; }
    public boolean isPartnerDistress() { return partnerDistress; }

    private boolean sensorStrengthMirrored = false;

    /** Partner sensor strength applied to the stand-in (for tests / diagnostics); NaN when not mirrored. */
    public float getMirroredSensorStrength() {
        if (fleet == null || !sensorStrengthMirrored) return Float.NaN;
        try { return fleet.getSensorStrength(); } catch (RuntimeException e) { return Float.NaN; }
    }

    private float lastReportedSensorStrength = Float.NaN;

    /** Called every frame: the game recomputes a fleet's sensor strength from its ships, so keep the partner's value. */
    public void reapplySensorStrength() {
        applyPartnerSensorStrength(lastReportedSensorStrength);
    }

    public static final String SENSOR_MOD = "mp_shared_radar_sensor";

    private void applyPartnerSensorStrength(float sensorStrength) {
        if (!Float.isNaN(sensorStrength)) lastReportedSensorStrength = sensorStrength;
        if (fleet == null) return;
        try {
            boolean on = SharedRadarController.isEffective(MultiplayerSession.get()) && !Float.isNaN(lastReportedSensorStrength);
            com.fs.starfarer.api.combat.StatBonus mod = fleet.getStats().getSensorStrengthMod();
            if (on) {
                float target = lastReportedSensorStrength;
                com.fs.starfarer.api.combat.MutableStat.StatMod cur = mod.getFlatBonus(SENSOR_MOD);
                float curFlat = cur == null ? 0f : cur.getValue();
                float own = fleet.getSensorStrength() - curFlat;
                float want = target - own;
                if (Math.abs(want) < 0.01f) {
                    mod.unmodifyFlat(SENSOR_MOD);
                } else if (Math.abs(want - curFlat) > 0.01f) {
                    mod.modifyFlat(SENSOR_MOD, want);
                }
                // Also set it directly so the value is right until the game recomputes it.
                if (Math.abs(fleet.getSensorStrength() - target) > 0.01f) fleet.setSensorStrength(Float.valueOf(target));
                sensorStrengthMirrored = true;
            } else if (sensorStrengthMirrored) {
                mod.unmodifyFlat(SENSOR_MOD);
                fleet.setSensorStrength(null);
                sensorStrengthMirrored = false;
            }
        } catch (RuntimeException ignored) {
            // sensors unavailable
        }
    }

    /**
     * Lets the stand-in's own (generic, vanilla or modded) ability plugins run their native effects
     * and visuals. The stand-in has its fleet AI paused, so we advance the abilities we mirrored.
     */
    private void advanceMirroredAbilities() {
        if (fleet == null || mirroredAbilities.isEmpty()) return;
        long now = System.currentTimeMillis();
        float dt = lastAbilityAdvanceMs == 0L ? 0f : Math.min(0.25f, Math.max(0f, (now - lastAbilityAdvanceMs) / 1000f));
        lastAbilityAdvanceMs = now;
        if (dt <= 0f) return;
        for (String id : new ArrayList<String>(mirroredAbilities)) {
            try {
                com.fs.starfarer.api.characters.AbilityPlugin a = fleet.getAbility(id);
                if (a instanceof com.fs.starfarer.api.EveryFrameScript) {
                    ((com.fs.starfarer.api.EveryFrameScript) a).advance(dt);
                }
            } catch (RuntimeException ignored) {
                // ability cannot advance here
            }
        }
    }

    private void interpolate() {
        if (LiveCombatGame.isVisualSkirmishPartner(fleet)) {
            return; // LiveCombatGame keeps the fighting partner stand-in anchored beside their enemy/station.
        }
        Sample last = samples.get(samples.size() - 1);
        float x, y, facing, vx, vy;

        // Partner isn't flying or either broadcaster/local sector is paused: hold still with zero extrapolation.
        SectorAPI curSector = Global.getSector();
        boolean localPaused = curSector != null && curSector.isPaused();
        boolean moving = !shouldHoldPaused(last.paused, localPaused, lastState.get("status", "Flying"));
        double renderAt = timeline.renderTime(System.currentTimeMillis());

        Sample a = null, b = null;
        for (int i = 0; i < samples.size(); i++) {
            if (samples.get(i).at <= renderAt) {
                a = samples.get(i);
                b = (i + 1 < samples.size()) ? samples.get(i + 1) : null;
            }
        }

        if (!moving) {
            x = last.x; y = last.y; facing = last.facing; vx = 0f; vy = 0f;
        } else if (a != null && b != null && b.at > a.at) {
            // Between two received positions: blend.
            float f = (float) Math.min(1.0, (renderAt - a.at) / (double) (b.at - a.at));
            if (dist(a, b) > SNAP_DISTANCE) f = 1f;
            x = a.x + (b.x - a.x) * f;
            y = a.y + (b.y - a.y) * f;
            facing = lerpAngle(a.facing, b.facing, f);
            vx = a.vx + (b.vx - a.vx) * f;
            vy = a.vy + (b.vy - a.vy) * f;
        } else if (a == null && samples.size() >= 2) {
            // Render time is older than every sample (just spawned or just jumped): show the oldest.
            Sample first = samples.get(0);
            x = first.x; y = first.y; facing = first.facing; vx = first.vx; vy = first.vy;
        } else {
            // Newer position not received yet: glide on briefly using the last velocity, at most 250 ms.
            float ahead = CampaignMotionInterpolator.extrapolationSeconds(renderAt, last.at);
            x = last.x + last.vx * ahead;
            y = last.y + last.vy * ahead;
            facing = last.facing;
            vx = last.vx;
            vy = last.vy;
        }
        fleet.setLocation(x, y);
        fleet.setFacing(facing);
        fleet.setVelocity(vx, vy);
        if (moving && (vx * vx + vy * vy) > 25f) {
            fleet.setMoveDestination(x + vx * 2f, y + vy * 2f);
        }
    }

    private static float dist(Sample a, Sample b) {
        return Math.abs(b.x - a.x) + Math.abs(b.y - a.y);
    }

    static float lerpAngle(float a, float b, float f) {
        float d = ((b - a + 540f) % 360f) - 180f;
        float r = a + d * f;
        r %= 360f;
        if (r < 0) r += 360f;
        return r;
    }

    private void updateLabel() {
        String status = lastState.get("status", "");
        boolean showStatus = !status.isEmpty() && !LocalFleetState.FLYING.equalsIgnoreCase(status);
        String label = baseName() + (showStatus ? " (" + status + ")" : "");
        if (!label.equals(lastLabel) || !label.equals(fleet.getName())) {
            fleet.setName(label);
            lastLabel = label;
        }
    }

    private String baseName() {
        String callsign = lastState.get("callsign", "");
        if (!callsign.isEmpty()) return callsign + "'s Fleet";
        String partner = peerId == null || peerId.isEmpty()
                ? MultiplayerSession.get().partnerDisplayName()
                : MultiplayerSession.get().displayNameForPeer(peerId);
        if (partner != null && !partner.isEmpty() && !"Your partner".equalsIgnoreCase(partner) && !"Partner".equalsIgnoreCase(partner)) {
            return partner + "'s Fleet";
        }
        return "Player Fleet";
    }

    private CampaignFleetAPI spawn(SectorAPI sector, LocationAPI target) {
        try {
            CampaignFleetAPI f = Global.getFactory().createEmptyFleet(Factions.PLAYER, baseName(), true);
            f.setNoFactionInName(true);
            try {
                FleetMemberAPI ph = f.getFleetData().addFleetMember(PLACEHOLDER_VARIANT); trackPartnerMirrorMember(ph);
                f.getFleetData().setSyncNeeded();
                f.getFleetData().syncIfNeeded();
                f.forceSync();
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not add placeholder ship", e);
            }
            SectorEntityToken anchor = pickAnchor(sector, target);
            if (anchor != null) {
                target.spawnFleet(anchor, 0f, 0f, f);
            } else {
                target.addEntity(f);
            }
            Sample s = samples.isEmpty() ? null : samples.get(samples.size() - 1);
            float x = s != null ? s.x : lastState.getFloat("x", 0f);
            float y = s != null ? s.y : lastState.getFloat("y", 0f);
            f.setLocation(x, y);
            configure(f);
            lastLabel = null;
            appliedRoster = null;
            updateRoster();
            log.info("Multiplayer: partner fleet shown in " + target.getId() + " at (" + (int) x + ", " + (int) y + ") ships=" + f.getFleetData().getNumMembers());
            return f;
        } catch (RuntimeException e) {
            log.error("Multiplayer: could not show partner fleet", e);
            return null;
        }
    }

    private void configure(CampaignFleetAPI f) {
        f.setAI(null);
        f.setDoNotAdvanceAI(Boolean.TRUE);
        f.setNoAutoDespawn(Boolean.TRUE);
        f.clearAssignments();
        f.getMemoryWithoutUpdate().set(MemFlags.FLEET_IGNORES_OTHER_FLEETS, true);
        f.getMemoryWithoutUpdate().set(MemFlags.FLEET_IGNORED_BY_OTHER_FLEETS, true);
        f.getMemoryWithoutUpdate().set(MemFlags.FLEET_BUSY, true);
        f.getMemoryWithoutUpdate().set(MemFlags.MEMORY_KEY_MAKE_NON_HOSTILE, true);
        f.getMemoryWithoutUpdate().set(MemFlags.MEMORY_KEY_NO_REP_IMPACT, true);
        f.getMemoryWithoutUpdate().set(PARTNER_FLAG, true);
        if (peerId != null && !peerId.isEmpty()) f.getMemoryWithoutUpdate().set(PEER_ID_KEY, peerId);
        if (MultiplayerConfig.get().isAlwaysShowPartner()) {
            f.getStats().getDetectedRangeMod().modifyFlat(VISIBLE_MOD, ALWAYS_VISIBLE_RANGE);
            try {
                f.setSensorProfile(Float.valueOf(ALWAYS_VISIBLE_RANGE));
                f.forceSensorFaderBrightness(1f);
            } catch (RuntimeException ignored) {}
        } else {
            f.getStats().getDetectedRangeMod().unmodify(VISIBLE_MOD);
        }
        lastAlwaysShowApplied = null;
        f.setDiscoverable(Boolean.FALSE);
    }

    private void moveToLocation(LocationAPI target) {
        LocationAPI old = fleet.getContainingLocation();
        if (old != null) old.removeEntity(fleet);
        target.addEntity(fleet);
        fleet.setContainingLocation(target);
        // Drop any pre-jump samples from the old location so interpolation never blends old-system coords into hyperspace.
        Sample latest = samples.isEmpty() ? null : samples.get(samples.size() - 1);
        samples.clear();
        timeline.reset();
        float nx = lastFleetState != null ? lastFleetState.x : (latest != null ? latest.x : 0f);
        float ny = lastFleetState != null ? lastFleetState.y : (latest != null ? latest.y : 0f);
        float nfacing = lastFleetState != null ? lastFleetState.facing : (latest != null ? latest.facing : 0f);
        fleet.setLocation(nx, ny);
        fleet.setFacing(nfacing);
        fleet.setVelocity(0f, 0f);
        samples.add(new Sample(System.currentTimeMillis(), nx, ny, 0f, 0f, nfacing, false));
        configure(fleet);
    }

    private static SectorEntityToken pickAnchor(SectorAPI sector, LocationAPI target) {
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf != null && pf.getContainingLocation() == target) return pf;
        List<CampaignFleetAPI> fleets = target.getFleets();
        if (fleets != null && !fleets.isEmpty()) return fleets.get(0);
        List<?> planets = target.getPlanets();
        if (planets != null && !planets.isEmpty() && planets.get(0) instanceof SectorEntityToken) {
            return (SectorEntityToken) planets.get(0);
        }
        return null;
    }

    public static LocationAPI resolveLocation(SectorAPI sector, String id) {
        if (id == null || id.isEmpty()) return null;
        LocationAPI hyper = sector.getHyperspace();
        if (LocalFleetState.HYPERSPACE.equals(id) || (hyper != null && id.equals(hyper.getId()))) return hyper;
        for (StarSystemAPI sys : sector.getStarSystems()) {
            if (id.equals(sys.getId())) return sys;
        }
        return null;
    }

    /** Finds a stand-in fleet left over from an earlier session or save. */
    private CampaignFleetAPI findExisting(SectorAPI sector) {
        List<LocationAPI> locs = new ArrayList<LocationAPI>();
        locs.add(sector.getHyperspace());
        locs.addAll(sector.getStarSystems());
        CampaignFleetAPI found = null;
        for (LocationAPI loc : locs) {
            if (loc == null) continue;
            for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                if (f.isPlayerFleet()) continue;
                if (!f.getMemoryWithoutUpdate().contains(PARTNER_FLAG)) continue;
                // Only this peer's own stand-in: never take over or delete another player's fleet.
                if (!belongsToThisPeer(f)) continue;
                if (found == null) found = f;
                else loc.removeEntity(f);
            }
        }
        if (found != null) configure(found);
        return found;
    }

    /** True if a stand-in fleet is stamped with this controller's peer id (untagged leftovers count only for the untagged fallback). */
    private boolean belongsToThisPeer(CampaignFleetAPI f) {
        String owner = peerIdOf(f);
        if (peerId == null || peerId.isEmpty()) return owner == null || owner.isEmpty();
        return peerId.equals(owner);
    }

    /** Removes this peer's stand-in fleet from the sector (other players' stand-ins are left alone). */
    public void remove() {
        SectorAPI sector = Global.getSector();
        boolean had = fleet != null;
        if (fleet != null) {
            if (sensorStrengthMirrored) {
                try {
                    fleet.getStats().getSensorStrengthMod().unmodifyFlat(SENSOR_MOD);
                    fleet.setSensorStrength(null);
                } catch (RuntimeException ignored) {}
                sensorStrengthMirrored = false;
            }
            LocationAPI loc = fleet.getContainingLocation();
            if (loc != null) loc.removeEntity(fleet);
            fleet = null;
        }
        // Sweep only this peer's leftovers, and only when we actually had a stand-in, not every idle frame.
        if (had && sector != null) removeLeftoversForPeer(sector, peerId);
        lastLabel = null;
        removeIntel();
    }

    /** Removes every stand-in leftover that belongs to one peer id (used when that peer disconnects or hides). */
    public static void removeLeftoversForPeer(SectorAPI sector, String peerId) {
        if (sector == null) return;
        List<LocationAPI> locs = new ArrayList<LocationAPI>();
        locs.add(sector.getHyperspace());
        locs.addAll(sector.getStarSystems());
        for (LocationAPI loc : locs) {
            if (loc == null) continue;
            for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                if (f.isPlayerFleet()) continue;
                if (!f.getMemoryWithoutUpdate().contains(PARTNER_FLAG)) continue;
                String owner = peerIdOf(f);
                boolean match = (peerId == null || peerId.isEmpty())
                        ? (owner == null || owner.isEmpty())
                        : peerId.equals(owner);
                if (match) loc.removeEntity(f);
            }
        }
    }

    public static void removeLeftovers(SectorAPI sector) {
        List<LocationAPI> locs = new ArrayList<LocationAPI>();
        locs.add(sector.getHyperspace());
        locs.addAll(sector.getStarSystems());
        for (LocationAPI loc : locs) {
            if (loc == null) continue;
            for (CampaignFleetAPI f : new ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                if (f.isPlayerFleet()) continue;
                if (f.getMemoryWithoutUpdate().contains(PARTNER_FLAG)) loc.removeEntity(f);
            }
        }
    }

    public void beforeSave() {
        despawnedForSave = true;
        remove();
        removeIntel();
    }

    public void afterSave() {
        despawnedForSave = false;
    }

    /** Forget the partner entirely (disconnect). */
    public void reset() {
        dropHiddenBattlePeer(peerId);
        remove();
        removeIntel();
        partnerFuelRatio = -1f;
        partnerSupplyRatio = -1f;
        partnerDistress = false;
        samples.clear();
        timeline.reset();
        lastState = null;
        lastFleetState = null;
        shownLocationId = null;
        rosterHulls = null;
        appliedRoster = null;
        despawnedForSave = false;
    }

    /** Stores the partner's latest ship list (comma-separated base hull ids). */
    public void setRoster(String hulls) {
        rosterHulls = hulls == null ? "" : hulls;
    }

    /** Rebuilds the stand-in's ships if the partner's ship list changed since it was last built. */
    private void updateRoster() {
        if (fleet == null || rosterHulls == null) return;
        if (rosterHulls.equals(appliedRoster)) return;
        appliedRoster = rosterHulls;
        rebuildMembers(fleet, MultiplayerProtocol.decodeHulls(rosterHulls));
    }

    private void rebuildMembers(CampaignFleetAPI f, List<String> requested) {
        try {
            SettingsAPI settings = Global.getSettings();
            // Work out which of the partner's hulls this game knows.
            Set<String> known = new HashSet<String>();
            for (String h : requested) {
                if (hullSpecOrNull(settings, h) != null) known.add(h);
            }
            List<String> display = MultiplayerProtocol.chooseDisplayHulls(requested, known);

            FleetDataAPI fd = f.getFleetData();
            List<FleetMemberAPI> created = new ArrayList<FleetMemberAPI>();
            for (String h : display) {
                FleetMemberAPI m = createMember(settings, h);
                if (m != null) created.add(m);
            }
            if (created.isEmpty()) {
                // Nothing could be built (should not happen): keep whatever is there, or add the placeholder.
                if (fd.getNumMembers() == 0) fd.addFleetMember(PLACEHOLDER_VARIANT);
            } else {
                for (FleetMemberAPI old : new ArrayList<FleetMemberAPI>(fd.getMembersListCopy())) {
                    fd.removeFleetMember(old);
                }
                for (FleetMemberAPI m : created) { trackPartnerMirrorMember(m); fd.addFleetMember(m); }
            }
            fd.setSyncNeeded();
            fd.syncIfNeeded();
            f.forceSync();
            List<FleetMemberAPI> now = fd.getMembersListCopy();
            if (now != null && !now.isEmpty()) {
                for (FleetMemberAPI fm : now) {
                    if (fm == null) continue;
                    try {
                        fm.getRepairTracker().setMothballed(false);
                        fm.getRepairTracker().setCR(0.7f);
                    } catch (RuntimeException ignored) {}
                }
                fd.setFlagship(now.get(0));
                now.get(0).setFlagship(true);
            }
            fd.setSyncNeeded();
            fd.syncIfNeeded();
            f.forceSync();
            String first = (now == null || now.isEmpty() || now.get(0) == null) ? "none" : now.get(0).getHullId();
            int skipped = requested.size() - countKnown(requested, known);
            log.info("Multiplayer: partner fleet ships updated: ships=" + fd.getNumMembers() + ", first hull=" + first
                    + ", partner sent " + requested.size() + " ships"
                    + (skipped > 0 ? " (" + skipped + " not known to this game, skipped)" : ""));
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not update partner fleet ships", e);
        }
    }

    private static int countKnown(List<String> requested, Set<String> known) {
        int n = 0;
        for (String h : requested) if (known.contains(h)) n++;
        return n;
    }

    private static ShipHullSpecAPI hullSpecOrNull(SettingsAPI settings, String hullId) {
        if (hullId == null || hullId.isEmpty()) return null;
        try {
            return settings.getHullSpec(hullId);
        } catch (RuntimeException e) {
            return null; // not installed in this game
        }
    }

    /** Builds a plain, unfitted copy of a hull (no dependence on variant ids). */
    private static FleetMemberAPI createMember(SettingsAPI settings, String hullId) {
        try {
            ShipHullSpecAPI spec = hullSpecOrNull(settings, hullId);
            if (spec == null) {
                if (MultiplayerProtocol.PLACEHOLDER_HULL.equals(hullId)) {
                    return Global.getFactory().createFleetMember(FleetMemberType.SHIP, PLACEHOLDER_VARIANT);
                }
                return null;
            }
            ShipVariantAPI v = settings.createEmptyVariant(hullId + "_Hull", spec);
            if (v == null) return null;
            return Global.getFactory().createFleetMember(FleetMemberType.SHIP, v);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not build partner ship " + hullId, e);
            return null;
        }
    }

    // ------------------------------------------------------------------ 0.10.0: Battle isolation (deployment picker guard)

    private static volatile boolean hiddenForBattle = false;
    private static final java.util.List<CampaignFleetAPI> hiddenBattleFleets = new java.util.ArrayList<CampaignFleetAPI>();
    private static final java.util.Map<CampaignFleetAPI, LocationAPI> hiddenBattleLocs = new java.util.IdentityHashMap<CampaignFleetAPI, LocationAPI>();
    private static final java.util.Set<String> hiddenBattlePeerIds = new java.util.HashSet<String>();
    private static final java.util.Set<String> partnerMirrorMemberIds = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** Pure guard: true when PartnerFleetController.advance() must not spawn or re-add a peer's stand-in fleet. */
    public static boolean shouldSkipAdvanceForBattle(boolean battleHidden, java.util.Set<String> hiddenPeers, String peerId) {
        if (battleHidden) return true;
        return hiddenPeers != null && peerId != null && !peerId.isEmpty() && hiddenPeers.contains(peerId);
    }

    /** True while partner stand-in fleets are hidden for a live battle transition or combat. */
    public static boolean isHiddenForBattle() {
        return hiddenForBattle || !hiddenBattleFleets.isEmpty() || !hiddenBattlePeerIds.isEmpty();
    }

    /** True if the given peer's stand-in fleet is currently stashed/hidden for battle. */
    public static boolean isPeerHiddenForBattle(String peerId) {
        return shouldSkipAdvanceForBattle(hiddenForBattle, hiddenBattlePeerIds, peerId);
    }

    /** Drops any stashed battle-hidden fleet belonging to one peer (e.g. when that peer disconnects). */
    public static void dropHiddenBattlePeer(String peerId) {
        if (peerId == null || peerId.isEmpty()) return;
        hiddenBattlePeerIds.remove(peerId);
        java.util.Iterator<CampaignFleetAPI> it = hiddenBattleFleets.iterator();
        while (it.hasNext()) {
            CampaignFleetAPI f = it.next();
            String owner = f == null ? "" : peerIdOf(f);
            if (peerId.equals(owner)) {
                it.remove();
                hiddenBattleLocs.remove(f);
            }
        }
    }

    /** Clears all battle-hidden tracking (used on full disconnect/session reset and in tests). */
    public static void clearBattleHiddenState() {
        hiddenForBattle = false;
        hiddenBattleFleets.clear();
        hiddenBattleLocs.clear();
        hiddenBattlePeerIds.clear();
    }

    /** Pure N-player battle stash/restore/deduplication state helper (unit-testable outside Starsector). */
    public static final class BattleHideTracker {
        private boolean hidden = false;
        private final java.util.LinkedHashMap<String, String> stashedFleetByPeer = new java.util.LinkedHashMap<String, String>();

        public boolean isHidden() { return hidden; }

        public boolean shouldBlockAdvance(String peerId) {
            return shouldSkipAdvanceForBattle(hidden, stashedFleetByPeer.keySet(), peerId);
        }

        /** Hides all present partner fleets (peerId -> fleetInstanceId) from the active sector map. */
        public void hideAll(java.util.Map<String, java.util.List<String>> sectorFleetsByPeer) {
            hidden = true;
            if (sectorFleetsByPeer == null) return;
            for (java.util.Map.Entry<String, java.util.List<String>> e : sectorFleetsByPeer.entrySet()) {
                String pid = e.getKey();
                java.util.List<String> list = e.getValue();
                if (pid == null || pid.isEmpty() || list == null || list.isEmpty()) continue;
                if (!stashedFleetByPeer.containsKey(pid)) {
                    stashedFleetByPeer.put(pid, list.get(0));
                }
                list.clear();
            }
        }

        /** Restores stashed fleets back to sectorFleetsByPeer, deduplicating any stale copy for each peerId. */
        public void restoreAll(java.util.Map<String, java.util.List<String>> sectorFleetsByPeer) {
            try {
                if (sectorFleetsByPeer != null) {
                    for (java.util.Map.Entry<String, String> e : stashedFleetByPeer.entrySet()) {
                        String pid = e.getKey();
                        String stashedId = e.getValue();
                        java.util.List<String> list = sectorFleetsByPeer.get(pid);
                        if (list == null) {
                            list = new java.util.ArrayList<String>();
                            sectorFleetsByPeer.put(pid, list);
                        } else {
                            // Remove any stale duplicates before restoring the stashed fleet.
                            list.clear();
                        }
                        list.add(stashedId);
                    }
                }
            } finally {
                hidden = false;
                stashedFleetByPeer.clear();
            }
        }
    }

    /** Records a FleetMemberAPI created for a partner stand-in fleet so combat can never include it in the deployment picker. */
    static void trackPartnerMirrorMember(FleetMemberAPI m) {
        if (m != null && m.getId() != null && !m.getId().isEmpty()) {
            partnerMirrorMemberIds.add(m.getId());
        }
    }

    /** True if the given FleetMemberAPI belongs to any partner stand-in mirror fleet. */
    public static boolean isPartnerMirrorMember(FleetMemberAPI m) {
        if (m == null) return false;
        try {
            if (m.getId() != null && partnerMirrorMemberIds.contains(m.getId())) return true;
            if (m.getFleetData() != null && m.getFleetData().getFleet() != null) {
                return PartnerInteractionDialogPlugin.isPartnerFleet(m.getFleetData().getFleet());
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    /**
     * Temporarily removes all partner stand-in fleets from the campaign map right before startBattle(ctx)
     * so Starsector's FleetEncounterContext never pulls them into the player's BattleAPI or deployment picker.
     */
    public static void hidePartnerFleetsForBattle(SectorAPI sector) {
        hiddenForBattle = true;
        if (sector == null) return;
        try {
            java.util.List<LocationAPI> locs = new java.util.ArrayList<LocationAPI>();
            if (sector.getCurrentLocation() != null) locs.add(sector.getCurrentLocation());
            for (LocationAPI loc : locs) {
                for (CampaignFleetAPI f : new java.util.ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                    if (f == null || f.isPlayerFleet()) continue;
                    if (PartnerInteractionDialogPlugin.isPartnerFleet(f)) {
                        try {
                            if (f.getBattle() != null) f.getBattle().leave(f, false);
                        } catch (RuntimeException ignored) {}
                        loc.removeEntity(f);
                        String ownerPeer = peerIdOf(f);
                        if (!ownerPeer.isEmpty()) hiddenBattlePeerIds.add(ownerPeer);
                        if (!hiddenBattleLocs.containsKey(f)) {
                            hiddenBattleFleets.add(f);
                            hiddenBattleLocs.put(f, loc);
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** Removes any partner stand-in fleet for ownerPeer across the sector other than keepFleet. */
    private static void removeDuplicatePartnerFleetsForPeer(SectorAPI sector, String ownerPeer, CampaignFleetAPI keepFleet) {
        if (sector == null || ownerPeer == null || ownerPeer.isEmpty()) return;
        java.util.List<LocationAPI> locs = new java.util.ArrayList<LocationAPI>();
        if (sector.getHyperspace() != null) locs.add(sector.getHyperspace());
        locs.addAll(sector.getStarSystems());
        for (LocationAPI loc : locs) {
            if (loc == null) continue;
            for (CampaignFleetAPI existing : new java.util.ArrayList<CampaignFleetAPI>(loc.getFleets())) {
                if (existing == null || existing == keepFleet || existing.isPlayerFleet()) continue;
                if (!existing.getMemoryWithoutUpdate().contains(PARTNER_FLAG)) continue;
                if (ownerPeer.equals(peerIdOf(existing))) {
                    loc.removeEntity(existing);
                }
            }
        }
    }

    /** Restores any partner stand-in fleets hidden for combat once back on the campaign map, deduplicating by peerId. */
    public static void restorePartnerFleetsAfterBattle() {
        try {
            if (hiddenBattleFleets.isEmpty()) return;
            SectorAPI sector = Global.getSector();
            java.util.Set<String> restoredPeers = new java.util.HashSet<String>();
            for (CampaignFleetAPI f : new java.util.ArrayList<CampaignFleetAPI>(hiddenBattleFleets)) {
                if (f == null) continue;
                LocationAPI loc = hiddenBattleLocs.get(f);
                String ownerPeer = peerIdOf(f);
                if (!ownerPeer.isEmpty() && !restoredPeers.add(ownerPeer)) {
                    // Already restored a fleet for this peer in this pass; skip duplicate stashed copy.
                    continue;
                }
                if (sector != null && !ownerPeer.isEmpty()) {
                    removeDuplicatePartnerFleetsForPeer(sector, ownerPeer, f);
                }
                if (loc != null && f.getContainingLocation() == null) {
                    loc.addEntity(f);
                    f.setContainingLocation(loc);
                }
            }
        } catch (RuntimeException ignored) {
        } finally {
            hiddenForBattle = false;
            hiddenBattleFleets.clear();
            hiddenBattleLocs.clear();
            hiddenBattlePeerIds.clear();
        }
    }
}
