package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.CargoDelta;
import com.makethefuture.multiplayer.net.SpaceEntitiesProtocol;
import com.makethefuture.multiplayer.net.SpaceEntitiesProtocol.ContainerSnapshot;
import com.makethefuture.multiplayer.net.SpaceEntitiesProtocol.MegaFlag;
import com.makethefuture.multiplayer.net.SpaceEntitiesProtocol.WormholePair;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.CustomCampaignEntityAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.impl.campaign.ids.Entities;
import com.fs.starfarer.api.impl.campaign.ids.Submarkets;
import com.fs.starfarer.api.impl.campaign.ids.Tags;

/**
 * 0.9.0: Synchronizes dropped cargo pods, abandoned station storage (strictly separate from
 * personal colonized station storage!), unique megastructure memory flags (Gates, Cryosleepers,
 * Coronal Hypershunts), and 0.98 Wormhole anchors.
 */
public final class SpaceEntitiesSyncController {
    private static final Logger log = Global.getLogger(SpaceEntitiesSyncController.class);
    private static final SpaceEntitiesSyncController INSTANCE = new SpaceEntitiesSyncController();
    public static SpaceEntitiesSyncController get() { return INSTANCE; }

    private static final float POLL_INTERVAL_S = 1.5f;

    private boolean wasLinked = false;
    private boolean saving = false;
    private float pollTimer = 0f;
    private long seq = 0L;
    private final Map<String, String> lastContainerSig = new LinkedHashMap<String, String>();
    private final Map<String, String> lastContainerLoc = new LinkedHashMap<String, String>();
    private final Map<String, String> lastContainerCargoSig = new LinkedHashMap<String, String>();
    private final Map<String, String> lastMegaSig = new LinkedHashMap<String, String>();
    private String lastWormholeSig = "";
    private boolean hostileListenerRegistered = false;
    private final Map<String, Long> remoteEntityLocksUntilMs = new LinkedHashMap<String, Long>();
    private String localLockedEntityId = "";
    // 0.10.1: entity we already refused because a teammate is inspecting it, so the notice shows once per attempt.
    private String lastDeniedEntityId = "";
    private long lastLockHeartbeatMs = 0L;
    private int appliedBombardVfxCount = 0;

    public int getAppliedBombardVfxCount() { return appliedBombardVfxCount; }

    private SpaceEntitiesSyncController() {}

    public void beforeSave() { saving = true; }
    public void afterSave() { saving = false; }

    public void resetAll() {
        wasLinked = false;
        saving = false;
        pollTimer = 0f;
        lastContainerSig.clear();
        lastContainerLoc.clear();
        lastContainerCargoSig.clear();
        lastMegaSig.clear();
        lastWormholeSig = "";
        knownWormholeIds.clear();
        remoteEntityLocksUntilMs.clear();
        localLockedEntityId = "";
        lastLockHeartbeatMs = 0L;
        hostileListenerRegistered = false;
        GroundRaidVfxSync.reset();
    }

    public void triggerSnapshotForNewPeer() {
        lastContainerSig.clear();
        lastContainerLoc.clear();
        lastContainerCargoSig.clear();
        lastMegaSig.clear();
        lastWormholeSig = "";
        pollTimer = POLL_INTERVAL_S;
    }

    /**
     * Flushes local container changes (e.g. cargo pods just dropped by a Rider in Inventory)
     * immediately instead of waiting for the 1.5s poll timer.
     */
    public void pollContainersNow(SectorAPI sector, MultiplayerSession session) {
        if (saving || sector == null || session == null || !session.isLinked()) return;
        pollContainers(sector, session, session.getLocalPeerId());
        pollTimer = 0f;
    }

    public void advance(float amount, MultiplayerSession session) {
        if (saving || session == null) return;
        SectorAPI sector = Global.getSector();
        if (sector == null) return;

        boolean linked = session.isLinked();
        if (!linked) {
            session.drainSpaceEntityUpdates();
            if (wasLinked) resetAll();
            return;
        }
        if (!wasLinked) {
            wasLinked = true;
            pollTimer = POLL_INTERVAL_S;
        }

        String localId = session.getLocalPeerId();
        ensureHostileActListener(sector, session);
        GroundRaidVfxSync.ensureListener(sector, session);
        SpaceEntityTarget target = new LiveSpaceEntityTarget(sector, this);
        for (MultiplayerMessage msg : session.drainSpaceEntityUpdates()) {
            if (msg == null) continue;
            if (GroundRaidVfxSync.isRaid(msg)) {
                GroundRaidVfxSync.receive(sector, session, msg);
                continue;
            }
            if (SpaceEntitiesProtocol.ENT_MEGA.equals(msg.type)) {
                msg = MissionFlagFilter.filter(sector, session, msg);
                if (msg == null) continue;
            }
            if (localId.equals(msg.get("origin", ""))) continue;
            if (SpaceEntitiesProtocol.ENT_VFX.equals(msg.type)) {
                applyIncomingVfx(sector, msg);
            } else if (SpaceEntitiesProtocol.ENT_LOCK.equals(msg.type)) {
                applyIncomingLock(msg);
            } else {
                applyIncoming(msg, target);
            }
        }
        pollSalvageEntityLock(sector, session, localId);

        float dt = amount > 0f ? Math.min(amount, 0.5f) : 0.05f;
        pollTimer += dt;
        if (pollTimer < POLL_INTERVAL_S) return;
        pollTimer = 0f;

        if (SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator())) {
            pollContainers(sector, session, localId);
        }
        pollMegastructures(sector, session, localId);
        if (session.isHostSide()) {
            pollWormholes(sector, session, localId);
        }
    }

    private void ensureHostileActListener(final SectorAPI sector, final MultiplayerSession session) {
        if (hostileListenerRegistered || sector == null || sector.getListenerManager() == null) return;
        hostileListenerRegistered = true;
        try {
            sector.getListenerManager().addListener(new com.fs.starfarer.api.campaign.listeners.ColonyPlayerHostileActListener() {
                @Override
                public void reportRaidForValuablesFinishedBeforeCargoShown(
                        com.fs.starfarer.api.campaign.InteractionDialogAPI dialog, MarketAPI market,
                        com.fs.starfarer.api.impl.campaign.rulecmd.salvage.MarketCMD.TempData actionData, CargoAPI cargo) {}
                @Override
                public void reportRaidToDisruptFinished(
                        com.fs.starfarer.api.campaign.InteractionDialogAPI dialog, MarketAPI market,
                        com.fs.starfarer.api.impl.campaign.rulecmd.salvage.MarketCMD.TempData actionData,
                        com.fs.starfarer.api.campaign.econ.Industry industry) {}
                @Override
                public void reportTacticalBombardmentFinished(
                        com.fs.starfarer.api.campaign.InteractionDialogAPI dialog, MarketAPI market,
                        com.fs.starfarer.api.impl.campaign.rulecmd.salvage.MarketCMD.TempData actionData) {
                    broadcastBombardVfx(market, 15, session);
                }
                @Override
                public void reportSaturationBombardmentFinished(
                        com.fs.starfarer.api.campaign.InteractionDialogAPI dialog, MarketAPI market,
                        com.fs.starfarer.api.impl.campaign.rulecmd.salvage.MarketCMD.TempData actionData) {
                    broadcastBombardVfx(market, 35, session);
                }
            }, true);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not register bombardment VFX listener", e);
        }
    }

    public void broadcastBombardVfx(MarketAPI market, int count, MultiplayerSession session) {
        if (market == null || market.getId() == null || session == null || !session.isLinked()) return;
        session.send(SpaceEntitiesProtocol.vfxMessage(session.getLocalPeerId(),
                SpaceEntitiesProtocol.VFX_BOMBARD, market.getId(), count));
    }

    private void applyIncomingVfx(SectorAPI sector, MultiplayerMessage msg) {
        if (sector == null || msg == null) return;
        if (!SpaceEntitiesProtocol.VFX_BOMBARD.equals(msg.get("kind", ""))) return;
        String marketId = msg.get("tid", "");
        int count = msg.getInt("n", 15);
        if (marketId.isEmpty()) return;
        try {
            MarketAPI m = sector.getEconomy() == null ? null : sector.getEconomy().getMarket(marketId);
            SectorEntityToken target = m == null ? null : m.getPrimaryEntity();
            if (target != null && target.getContainingLocation() != null) {
                target.getContainingLocation().addScript(
                        new com.fs.starfarer.api.impl.campaign.rulecmd.salvage.MarketCMD.BombardmentAnimation(count, target));
                appliedBombardVfxCount++;
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not replay bombardment VFX for " + marketId, e);
        }
    }

    private void applyIncomingLock(MultiplayerMessage msg) {
        String eid = msg.get("eid", "");
        if (eid.isEmpty()) return;
        if (msg.getBool("lk", false)) {
            remoteEntityLocksUntilMs.put(eid, System.currentTimeMillis() + 6000L);
        } else {
            remoteEntityLocksUntilMs.remove(eid);
        }
    }

    /** True when an open dialog is a read-only mirrored Rider/Spectator dialog that must never be dismissed by or claim salvage entity locks. */
    public static boolean isMirroredDialog(com.fs.starfarer.api.campaign.InteractionDialogAPI dlg) {
        if (dlg == null) return false;
        try {
            return dlg.getPlugin() instanceof RiderMirroredDialogPlugin;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Single-authority lock preventing two players from double-looting or double-spawning defenders on the same salvage entity. */
    private void pollSalvageEntityLock(SectorAPI sector, MultiplayerSession session, String localId) {
        long now = System.currentTimeMillis();
        java.util.Iterator<Map.Entry<String, Long>> it = remoteEntityLocksUntilMs.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().longValue() < now) it.remove();
        }
        if (session != null && session.isLocalSpectator()) {
            localLockedEntityId = "";
            lastDeniedEntityId = "";
            return;
        }
        String curId = "";
        try {
            com.fs.starfarer.api.campaign.CampaignUIAPI ui = sector.getCampaignUI();
            com.fs.starfarer.api.campaign.InteractionDialogAPI dlg = ui == null ? null : ui.getCurrentInteractionDialog();
            if (dlg != null && !isMirroredDialog(dlg) && dlg.getInteractionTarget() != null) {
                SectorEntityToken t = dlg.getInteractionTarget();
                boolean isFleet = t instanceof com.fs.starfarer.api.campaign.CampaignFleetAPI;
                MarketAPI mk = t.getMarket();
                boolean isColony = mk != null && !mk.isPlanetConditionMarketOnly();
                if (!isFleet && !isColony && t.getId() != null && !t.getId().isEmpty()) {
                    String tid = t.getId();
                    Long remoteUntil = remoteEntityLocksUntilMs.get(tid);
                    if (remoteUntil != null && remoteUntil.longValue() > now && !tid.equals(localLockedEntityId)) {
                        dlg.dismiss();
                        if (ui != null && !tid.equals(lastDeniedEntityId)) {
                            lastDeniedEntityId = tid;
                            MultiplayerChatUI.recordSystemNotice("Another player is currently inspecting this.");
                            ui.addMessage("Multiplayer: Another player is currently inspecting this.",
                                    com.fs.starfarer.api.util.Misc.getHighlightColor());
                        }
                        return;
                    }
                    curId = tid;
                }
            }
        } catch (RuntimeException ignored) {}
        if (!curId.equals(lastDeniedEntityId)) lastDeniedEntityId = "";
        if (!curId.equals(localLockedEntityId)) {
            if (!localLockedEntityId.isEmpty()) {
                session.send(SpaceEntitiesProtocol.entityLockMessage(localId, localLockedEntityId, false));
            }
            localLockedEntityId = curId;
            if (!localLockedEntityId.isEmpty()) {
                session.send(SpaceEntitiesProtocol.entityLockMessage(localId, localLockedEntityId, true));
                lastLockHeartbeatMs = now;
            }
        } else if (!localLockedEntityId.isEmpty() && now - lastLockHeartbeatMs >= 2000L) {
            session.send(SpaceEntitiesProtocol.entityLockMessage(localId, localLockedEntityId, true));
            lastLockHeartbeatMs = now;
        }
    }

    /** Pure: true when an entity's current circular orbit matches the synced orbit track (allowing native OrbitAPI to advance smoothly). */
    public static boolean sameOrbitTrack(String curFocusId, float curRadius, float curDays,
                                         String targetFocusId, float targetRadius, float targetDays) {
        if (curFocusId == null || curFocusId.isEmpty() || targetFocusId == null || targetFocusId.isEmpty()) return false;
        return curFocusId.equals(targetFocusId)
                && Math.abs(curRadius - targetRadius) <= 2f
                && Math.abs(curDays - targetDays) <= 0.05f;
    }

    /**
     * Pure: single-authority broadcast decision for containers.
     * Host broadcasts on any signature change (orbit track, stationary location, or cargo).
     * Guests broadcast a brand-new local pod once so Host adopts it, and thereafter ONLY when cargo changes — never fighting Host over pod position/orbit.
     */
    public static boolean shouldBroadcastContainer(boolean isHost, boolean alreadyKnown,
                                                   String prevSig, String newSig,
                                                   String prevCargoSig, String newCargoSig) {
        if (isHost) {
            return newSig != null && !newSig.equals(prevSig);
        }
        if (!alreadyKnown) return true;
        return newCargoSig != null && !newCargoSig.equals(prevCargoSig);
    }

    /** Pure: only newly created pods or Host-authoritative updates may set a pod's orbit or location. */
    public static boolean shouldApplyContainerMotion(boolean created, boolean fromHost) {
        return created || fromHost;
    }

    /**
     * Pure: true when the local player is allowed to broadcast container (cargo pod / abandoned station)
     * mutations. Spectators never mutate; Ride-Along guests may only broadcast while they hold the
     * shared-fleet edit lock or are actively in the Host's shared market view (otherwise their local
     * fleet cargo is pinned to the Host snapshot and broadcasting a local pod would duplicate items).
     */
    public static boolean canLocalPlayerBroadcastContainers(boolean isHost, boolean isSpectator,
                                                            boolean isRider, boolean riderCanEditCargo) {
        if (!SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, isSpectator)) return false;
        if (isHost) return true;
        if (isRider) return riderCanEditCargo;
        return true;
    }

    private void pollContainers(SectorAPI sector, MultiplayerSession session, String localId) {
        try {
            SharedFleetMirrorController.get().purgeBeforeContainerSync(sector, session);
            boolean isHost = session.isHostSide();
            boolean isRider = !isHost && RiderFleetController.get().isLocalRider();
            boolean riderCanEdit = isRider && SharedFleetMirrorController.get().canLocalRiderSyncContainers(sector);
            if (!canLocalPlayerBroadcastContainers(isHost, session.isLocalSpectator(), isRider, riderCanEdit)) {
                return;
            }
            List<LocationAPI> locs = new ArrayList<LocationAPI>();
            if (sector.getPlayerFleet() != null && sector.getPlayerFleet().getContainingLocation() != null) {
                locs.add(sector.getPlayerFleet().getContainingLocation());
            }
            for (LocationAPI loc : locs) {
                String locId = LocalFleetState.locationId(loc);
                Set<String> presentPodIds = new LinkedHashSet<String>();
                for (CustomCampaignEntityAPI e : loc.getCustomEntities()) {
                    if (e == null || e.getId() == null) continue;
                    boolean isPods = isCargoPods(e);
                    boolean isAbandoned = isAbandonedStation(e);
                    if (!isPods && !isAbandoned) continue;
                    if (isPods) { presentPodIds.add(e.getId()); lastContainerLoc.put(e.getId(), locId); }
                    CargoAPI cargo = isPods ? e.getCargo() : getAbandonedStationCargo(e);
                    ContainerSnapshot snap = new ContainerSnapshot();
                    snap.entityId = e.getId();
                    snap.locationId = locId;
                    snap.kind = isPods ? "pods" : "abandoned_station";
                    snap.x = e.getLocation() != null ? e.getLocation().x : 0f;
                    snap.y = e.getLocation() != null ? e.getLocation().y : 0f;
                    if (isPods && e.getOrbit() != null && e.getOrbitFocus() != null) {
                        String focusId = e.getOrbitFocus().getId();
                        float period = e.getCircularOrbitPeriod();
                        if (focusId != null && !focusId.isEmpty() && period > 0f) {
                            snap.orbitFocusId = focusId;
                            snap.orbitRadius = e.getCircularOrbitRadius();
                            snap.orbitAngle = e.getCircularOrbitAngle();
                            snap.orbitDays = period;
                        }
                    }
                    snap.removed = false;
                    snap.cargoEncoded = encodeCargo(cargo);
                    snap.fromHost = isHost;
                    String sig = snap.signature();
                    String cargoSig = snap.cargoSignature();
                    boolean alreadyKnown = lastContainerSig.containsKey(e.getId());
                    if (shouldBroadcastContainer(isHost, alreadyKnown,
                            lastContainerSig.get(e.getId()), sig,
                            lastContainerCargoSig.get(e.getId()), cargoSig)) {
                        lastContainerSig.put(e.getId(), sig);
                        lastContainerCargoSig.put(e.getId(), cargoSig);
                        session.send(SpaceEntitiesProtocol.buildContainerMsg(localId, ++seq, snap));
                    }
                }
                List<String> removedPods = new ArrayList<String>();
                for (Map.Entry<String, String> entry : lastContainerLoc.entrySet()) {
                    if (locId.equals(entry.getValue()) && !presentPodIds.contains(entry.getKey())) {
                        removedPods.add(entry.getKey());
                    }
                }
                for (String rid : removedPods) {
                    lastContainerLoc.remove(rid);
                    lastContainerSig.remove(rid);
                    lastContainerCargoSig.remove(rid);
                    ContainerSnapshot rem = new ContainerSnapshot();
                    rem.entityId = rid;
                    rem.locationId = locId;
                    rem.kind = "pods";
                    rem.removed = true;
                    rem.fromHost = isHost;
                    session.send(SpaceEntitiesProtocol.buildContainerMsg(localId, ++seq, rem));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling world containers", e);
        }
    }

    // ------------------------------------------------------------------ unified space-entity applier

    /**
     * Receiver-side sink for space-entity updates. Every parsed SpaceEntitiesProtocol field is handed
     * to exactly one method here, so the live game and the parity tests share one apply path.
     */
    public interface SpaceEntityTarget {
        void applyContainer(ContainerSnapshot snap);
        void applyMegaFlag(MegaFlag flag);
        /** One wormhole record: endpoint A (idA, locA, xA, yA), endpoint B (idB, locB, xB, yB) and stability. */
        void applyWormholePair(WormholePair pair);
        /** Full wormhole snapshot finished: ids of every terminus present in it. */
        void finishWormholeSnapshot(Set<String> presentIds);
    }

    /**
     * Single entry point for every incoming space-entity message. Returns the field names applied.
     */
    public static Set<String> applyIncoming(MultiplayerMessage msg, SpaceEntityTarget target) {
        Set<String> applied = new LinkedHashSet<String>();
        if (msg == null || target == null) return applied;
        if (SpaceEntitiesProtocol.ENT_CARGO.equals(msg.type)) {
            ContainerSnapshot snap = SpaceEntitiesProtocol.decodeContainerMsg(msg);
            target.applyContainer(snap);
            applied.add("id"); applied.add("loc"); applied.add("k"); applied.add("x");
            applied.add("y"); applied.add("rm"); applied.add("c");
            if (snap.hasOrbit()) {
                applied.add("of"); applied.add("or"); applied.add("oa"); applied.add("od");
            }
        } else if (SpaceEntitiesProtocol.ENT_MEGA.equals(msg.type)) {
            for (MegaFlag f : SpaceEntitiesProtocol.decodeMegaMsg(msg)) {
                target.applyMegaFlag(f);
            }
            applied.add("f.entityId"); applied.add("f.locationId"); applied.add("f.key"); applied.add("f.value");
        } else if (SpaceEntitiesProtocol.ENT_WORMHOLE.equals(msg.type)) {
            List<WormholePair> pairs = SpaceEntitiesProtocol.decodeWormholeMsg(msg);
            Set<String> present = new LinkedHashSet<String>();
            for (WormholePair w : pairs) {
                target.applyWormholePair(w);
                if (!w.idA.isEmpty()) present.add(w.idA);
                if (!w.idB.isEmpty()) present.add(w.idB);
            }
            target.finishWormholeSnapshot(present);
            applied.add("idA"); applied.add("locA"); applied.add("xA"); applied.add("yA");
            applied.add("idB"); applied.add("locB"); applied.add("xB"); applied.add("yB");
            applied.add("stable");
        }
        return applied;
    }

    /** Live sector implementation of the space-entity applier. */
    static final class LiveSpaceEntityTarget implements SpaceEntityTarget {
        private final SectorAPI sector;
        private final SpaceEntitiesSyncController owner;

        LiveSpaceEntityTarget(SectorAPI sector, SpaceEntitiesSyncController owner) {
            this.sector = sector;
            this.owner = owner;
        }

        @Override public void applyContainer(ContainerSnapshot snap) {
            owner.applyContainer(sector, snap);
        }

        @Override public void applyMegaFlag(MegaFlag flag) {
            owner.applyMegaFlags(sector, java.util.Collections.singletonList(flag));
        }

        @Override public void applyWormholePair(WormholePair w) {
            if (w == null) return;
            try {
                SectorEntityToken a = applyEndpoint(w.idA, w.locA, w.xA, w.yA);
                SectorEntityToken b = w.idB.isEmpty() ? null : applyEndpoint(w.idB, w.locB, w.xB, w.yB);
                if (a != null) setStable(a, w.stable);
                if (b != null) setStable(b, w.stable);
                if (a != null && b != null) {
                    linkWormholes(a, b);
                    linkWormholes(b, a);
                }
            } catch (RuntimeException e) {
                log.warn("Multiplayer: could not apply wormhole " + w.idA, e);
            }
        }

        private SectorEntityToken applyEndpoint(String id, String locId, float x, float y) {
            if (id == null || id.isEmpty()) return null;
            LocationAPI loc = PartnerFleetController.resolveLocation(sector, locId);
            SectorEntityToken e = sector.getEntityById(id);
            if (e == null && loc != null) {
                for (SectorEntityToken c : loc.getAllEntities()) {
                    if (c != null && id.equals(c.getId())) { e = c; break; }
                }
            }
            if (e == null) {
                if (loc == null) return null;
                // Mirror a wormhole terminus the host deployed that this game does not have yet.
                com.fs.starfarer.api.campaign.JumpPointAPI jp =
                        Global.getFactory().createJumpPoint(id, "Wormhole Terminus");
                if (jp == null) return null;
                jp.setId(id);
                jp.setRadius(75f);
                jp.getMemoryWithoutUpdate().set(WORMHOLE_MEM_KEY, Boolean.TRUE);
                jp.getMemoryWithoutUpdate().set(MIRRORED_WORMHOLE_KEY, Boolean.TRUE);
                loc.addEntity(jp);
                try { jp.setStandardWormholeToStarfieldVisual(); } catch (RuntimeException ignored) {}
                e = jp;
            } else if (loc != null && e.getContainingLocation() != loc) {
                if (e.getContainingLocation() != null) e.getContainingLocation().removeEntity(e);
                loc.addEntity(e);
                e.setContainingLocation(loc);
            }
            e.setLocation(x, y);
            owner.knownWormholeIds.add(id);
            return e;
        }

        private static void setStable(SectorEntityToken e, boolean stable) {
            MemoryAPI mem = e.getMemoryWithoutUpdate();
            if (mem == null) return;
            if (stable) {
                if (mem.contains(WORMHOLE_UNSTABLE_KEY)) mem.unset(WORMHOLE_UNSTABLE_KEY);
            } else if (!mem.contains(WORMHOLE_UNSTABLE_KEY)) {
                mem.set(WORMHOLE_UNSTABLE_KEY, Boolean.TRUE);
            }
        }

        private static void linkWormholes(SectorEntityToken from, SectorEntityToken to) {
            if (!(from instanceof com.fs.starfarer.api.campaign.JumpPointAPI)) return;
            com.fs.starfarer.api.campaign.JumpPointAPI jp = (com.fs.starfarer.api.campaign.JumpPointAPI) from;
            List<com.fs.starfarer.api.campaign.JumpPointAPI.JumpDestination> ds = jp.getDestinations();
            if (ds != null) {
                for (com.fs.starfarer.api.campaign.JumpPointAPI.JumpDestination d : ds) {
                    if (d != null && d.getDestination() == to) return;
                }
            }
            jp.addDestination(new com.fs.starfarer.api.campaign.JumpPointAPI.JumpDestination(to, "Wormhole"));
        }

        @Override public void finishWormholeSnapshot(Set<String> presentIds) {
            // Remove mirrored termini the host no longer reports (never touch this game's own wormholes).
            for (String id : new ArrayList<String>(owner.knownWormholeIds)) {
                if (presentIds.contains(id)) continue;
                try {
                    SectorEntityToken e = sector.getEntityById(id);
                    if (e != null && e.getMemoryWithoutUpdate() != null
                            && e.getMemoryWithoutUpdate().getBoolean(MIRRORED_WORMHOLE_KEY)
                            && e.getContainingLocation() != null) {
                        e.getContainingLocation().removeEntity(e);
                    }
                } catch (RuntimeException ignored) {}
                owner.knownWormholeIds.remove(id);
            }
            for (String id : presentIds) owner.knownWormholeIds.add(id);
        }
    }

    private static SectorEntityToken resolveOrbitFocus(SectorAPI sector, LocationAPI loc, String focusId) {
        if (focusId == null || focusId.isEmpty()) return null;
        SectorEntityToken focus = sector == null ? null : sector.getEntityById(focusId);
        if (focus == null && loc != null) {
            for (SectorEntityToken c : loc.getAllEntities()) {
                if (c != null && focusId.equals(c.getId())) { focus = c; break; }
            }
        }
        return focus;
    }

    private void applyContainer(SectorAPI sector, ContainerSnapshot snap) {
        if (snap == null || snap.entityId.isEmpty()) return;
        try {
            LocationAPI loc = PartnerFleetController.resolveLocation(sector, snap.locationId);
            if (loc == null) return;
            SectorEntityToken existing = sector.getEntityById(snap.entityId);
            if (snap.removed) {
                if (existing != null && existing.getContainingLocation() != null) {
                    existing.getContainingLocation().removeEntity(existing);
                }
                lastContainerSig.remove(snap.entityId);
                lastContainerLoc.remove(snap.entityId);
                lastContainerCargoSig.remove(snap.entityId);
                return;
            }
            if ("pods".equals(snap.kind)) {
                boolean created = false;
                if (existing == null) {
                    CustomCampaignEntityAPI pods = loc.addCustomEntity(snap.entityId, "Cargo Pods", Entities.CARGO_PODS, null);
                    existing = pods;
                    created = true;
                }
                SharedFleetMirrorController.get().noteSyncedCargoPod(snap.entityId);
                if (shouldApplyContainerMotion(created, snap.fromHost)) {
                    if (snap.hasOrbit()) {
                        SectorEntityToken focus = resolveOrbitFocus(sector, loc, snap.orbitFocusId);
                        if (focus != null) {
                            boolean curOrbit = existing.getOrbit() != null && existing.getOrbitFocus() != null
                                    && existing.getOrbitFocus().getId() != null;
                            boolean sameTrack = !created && curOrbit && sameOrbitTrack(
                                    existing.getOrbitFocus().getId(), existing.getCircularOrbitRadius(),
                                    existing.getCircularOrbitPeriod(),
                                    snap.orbitFocusId, snap.orbitRadius, snap.orbitDays);
                            if (!sameTrack) {
                                existing.setCircularOrbit(focus, snap.orbitAngle, snap.orbitRadius, snap.orbitDays);
                                if (existing.getOrbit() != null) existing.getOrbit().updateLocation();
                            }
                        } else {
                            existing.setLocation(snap.x, snap.y);
                        }
                    } else {
                        if (existing.getOrbit() != null) {
                            existing.setOrbit(null);
                        }
                        existing.setLocation(snap.x, snap.y);
                    }
                }
                CargoAPI cargo = existing.getCargo();
                if (cargo != null) applyCargo(cargo, snap.cargoEncoded);
                if (created) {
                    log.info("Multiplayer: cargo pods synced | id=" + snap.entityId + " loc=" + snap.locationId
                            + (snap.hasOrbit()
                                    ? (" orbit=" + snap.orbitFocusId + "@" + Math.round(snap.orbitRadius) + "/" + Math.round(snap.orbitDays) + "d")
                                    : (" at=(" + Math.round(snap.x) + "," + Math.round(snap.y) + ")")));
                }
            } else if ("abandoned_station".equals(snap.kind) && existing instanceof CustomCampaignEntityAPI) {
                CargoAPI cargo = getAbandonedStationCargo((CustomCampaignEntityAPI) existing);
                if (cargo != null) applyCargo(cargo, snap.cargoEncoded);
            }
            lastContainerSig.put(snap.entityId, snap.signature());
            if ("pods".equals(snap.kind)) lastContainerLoc.put(snap.entityId, snap.locationId);
            lastContainerCargoSig.put(snap.entityId, snap.cargoSignature());
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying container snapshot", e);
        }
    }

    private void pollMegastructures(SectorAPI sector, MultiplayerSession session, String localId) {
        try {
            List<MegaFlag> diffs = new ArrayList<MegaFlag>();
            List<LocationAPI> locs = new ArrayList<LocationAPI>();
            locs.addAll(sector.getStarSystems());
            for (LocationAPI loc : locs) {
                if (loc == null) continue;
                String locId = LocalFleetState.locationId(loc);
                for (CustomCampaignEntityAPI e : loc.getCustomEntities()) {
                    if (e == null || e.getId() == null || !isMegastructure(e)) continue;
                    MemoryAPI mem = e.getMemoryWithoutUpdate();
                    if (mem == null) continue;
                    for (String k : mem.getKeys()) {
                        if (k == null || !k.startsWith("$") || mem.getExpire(k) >= 0f) continue;
                        Object v = mem.get(k);
                        if (!(v instanceof Boolean) && !(v instanceof String)) continue;
                        String sv = (v instanceof Boolean) ? (((Boolean) v).booleanValue() ? "1" : "0") : v.toString();
                        if (sv.length() > 96) continue;
                        String mapKey = e.getId() + "|" + k;
                        if (!sv.equals(lastMegaSig.get(mapKey))) {
                            lastMegaSig.put(mapKey, sv);
                            diffs.add(new MegaFlag(e.getId(), locId, k, sv));
                        }
                    }
                }
            }
            // Share effective vanilla gate access without copying the physical Janus Device.
            MemoryAPI sm = sector.getMemoryWithoutUpdate();
            if (sm != null && session.isHostSide()) {
                boolean janus = StoryUnlockSync.hasJanus(sector);
                String[] gateKeys = new String[] {
                    com.fs.starfarer.api.impl.campaign.GateEntityPlugin.GATES_ACTIVE,
                    com.fs.starfarer.api.impl.campaign.GateEntityPlugin.PLAYER_CAN_USE_GATES,
                    com.fs.starfarer.api.impl.campaign.GateEntityPlugin.CAN_SCAN_GATES};
                for (String k : gateKeys) {
                    boolean effective = sm.getBoolean(k)
                            || (janus && !com.fs.starfarer.api.impl.campaign.GateEntityPlugin.CAN_SCAN_GATES.equals(k));
                    String mapKey = "_sector|" + k;
                    if (sm.contains(k) || effective || lastMegaSig.containsKey(mapKey)) {
                        String sv = effective ? "1" : "0";
                        if (!sv.equals(lastMegaSig.get(mapKey))) {
                            lastMegaSig.put(mapKey, sv);
                            diffs.add(new MegaFlag("_sector", "", k, sv));
                        }
                    }
                }
                // Share effective Wormhole Scanner access without copying the physical item.
                boolean wormholeScanner = StoryUnlockSync.hasWormholeScanner(sector);
                String wormholeKey = com.fs.starfarer.api.campaign.impl.items.WormholeScannerPlugin.PLAYER_CAN_USE_WORMHOLES;
                boolean wormholeEffective = sm.getBoolean(wormholeKey) || wormholeScanner;
                String wormholeMapKey = "_sector|" + wormholeKey;
                if (sm.contains(wormholeKey) || wormholeEffective || lastMegaSig.containsKey(wormholeMapKey)) {
                    String sv = wormholeEffective ? "1" : "0";
                    if (!sv.equals(lastMegaSig.get(wormholeMapKey))) {
                        lastMegaSig.put(wormholeMapKey, sv);
                        diffs.add(new MegaFlag("_sector", "", wormholeKey, sv));
                    }
                }
            }
            if (session.isHostSide() && !diffs.isEmpty()) {
                for (int i = 0; i < diffs.size(); i += MissionFlagFilter.MAX_MEGA) {
                    int end = Math.min(diffs.size(), i + MissionFlagFilter.MAX_MEGA);
                    session.send(SpaceEntitiesProtocol.buildMegaMsg(localId, ++seq, diffs.subList(i, end)));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling megastructure flags", e);
        }
    }

    private void applyMegaFlags(SectorAPI sector, List<MegaFlag> flags) {
        if (sector == null || flags == null) return;
        for (MegaFlag f : flags) {
            try {
                MemoryAPI mem = null;
                if ("_sector".equals(f.entityId)) {
                    mem = sector.getMemoryWithoutUpdate();
                } else {
                    SectorEntityToken e = sector.getEntityById(f.entityId);
                    if (e == null && !f.locationId.isEmpty()) {
                        // Fall back to the reported location when the global id lookup misses.
                        LocationAPI loc = PartnerFleetController.resolveLocation(sector, f.locationId);
                        if (loc != null) {
                            for (SectorEntityToken c : loc.getAllEntities()) {
                                if (c != null && f.entityId.equals(c.getId())) { e = c; break; }
                            }
                        }
                    }
                    if (e != null) mem = e.getMemoryWithoutUpdate();
                }
                if (mem == null) continue;
                if (MissionScopeClassifier.isGateUnlock(f.key)) {
                    if (!"_sector".equals(f.entityId) || (!"1".equals(f.value) && !"0".equals(f.value))) continue;
                    boolean value = "1".equals(f.value);
                    if (mem.getBoolean(f.key) != value || !mem.contains(f.key)) {
                        log.info("Multiplayer: gate-unlock key=" + f.key + " enabled=" + value);
                    }
                }
                if ("1".equals(f.value)) mem.set(f.key, true);
                else if ("0".equals(f.value)) mem.set(f.key, false);
                else mem.set(f.key, f.value);
                lastMegaSig.put(f.entityId + "|" + f.key, f.value);
            } catch (RuntimeException ignored) {}
        }
    }

    /** Memory flag vanilla 0.98 sets on deployed wormhole jump points. */
    static final String WORMHOLE_MEM_KEY = "$wormhole";
    /** Vanilla marks an unstable wormhole with an expiring "$unstable" flag. */
    static final String WORMHOLE_UNSTABLE_KEY = "$unstable";
    /** Marks a wormhole terminus this game created to mirror the host's world. */
    static final String MIRRORED_WORMHOLE_KEY = "$mpMirroredWormhole";
    private final Set<String> knownWormholeIds = new LinkedHashSet<String>();

    static boolean isWormhole(SectorEntityToken e) {
        if (e == null) return false;
        try {
            if (e instanceof com.fs.starfarer.api.campaign.JumpPointAPI
                    && ((com.fs.starfarer.api.campaign.JumpPointAPI) e).isWormhole()) return true;
            MemoryAPI mem = e.getMemoryWithoutUpdate();
            if (mem != null && mem.getBoolean(WORMHOLE_MEM_KEY)) return true;
            return e.hasTag("wormhole");
        } catch (RuntimeException ex) {
            return false;
        }
    }

    static boolean isWormholeStable(SectorEntityToken e) {
        try {
            MemoryAPI mem = e == null ? null : e.getMemoryWithoutUpdate();
            return mem == null || !mem.contains(WORMHOLE_UNSTABLE_KEY);
        } catch (RuntimeException ex) {
            return true;
        }
    }

    private static List<LocationAPI> allLocations(SectorAPI sector) {
        List<LocationAPI> locs = new ArrayList<LocationAPI>();
        if (sector.getHyperspace() != null) locs.add(sector.getHyperspace());
        locs.addAll(sector.getStarSystems());
        return locs;
    }

    /** All wormhole termini in the sector (0.98 wormholes are jump points, not custom entities). */
    static List<SectorEntityToken> findWormholes(SectorAPI sector) {
        List<SectorEntityToken> out = new ArrayList<SectorEntityToken>();
        Set<String> seen = new LinkedHashSet<String>();
        for (LocationAPI loc : allLocations(sector)) {
            if (loc == null) continue;
            List<SectorEntityToken> candidates = new ArrayList<SectorEntityToken>();
            try {
                if (loc.getJumpPoints() != null) candidates.addAll(loc.getJumpPoints());
            } catch (RuntimeException ignored) {}
            try {
                if (loc.getCustomEntities() != null) candidates.addAll(loc.getCustomEntities());
            } catch (RuntimeException ignored) {}
            for (SectorEntityToken e : candidates) {
                if (e == null || e.getId() == null || e.getId().isEmpty() || !isWormhole(e)) continue;
                if (seen.add(e.getId())) out.add(e);
            }
        }
        return out;
    }

    /** Other end of a wormhole: the first wormhole destination linked from this terminus. */
    static SectorEntityToken wormholePartner(SectorEntityToken e) {
        if (!(e instanceof com.fs.starfarer.api.campaign.JumpPointAPI)) return null;
        try {
            List<com.fs.starfarer.api.campaign.JumpPointAPI.JumpDestination> ds =
                    ((com.fs.starfarer.api.campaign.JumpPointAPI) e).getDestinations();
            if (ds == null) return null;
            for (com.fs.starfarer.api.campaign.JumpPointAPI.JumpDestination d : ds) {
                SectorEntityToken t = d == null ? null : d.getDestination();
                if (t != null && t != e && isWormhole(t)) return t;
            }
        } catch (RuntimeException ignored) {}
        return null;
    }

    private void pollWormholes(SectorAPI sector, MultiplayerSession session, String localId) {
        try {
            List<WormholePair> pairs = new ArrayList<WormholePair>();
            Set<String> paired = new LinkedHashSet<String>();
            for (SectorEntityToken a : findWormholes(sector)) {
                if (paired.contains(a.getId())) continue;
                SectorEntityToken b = wormholePartner(a);
                String locA = LocalFleetState.locationId(a.getContainingLocation());
                float xa = a.getLocation() == null ? 0f : a.getLocation().x;
                float ya = a.getLocation() == null ? 0f : a.getLocation().y;
                boolean stable = isWormholeStable(a);
                paired.add(a.getId());
                if (b != null && b.getId() != null && !b.getId().isEmpty()) {
                    paired.add(b.getId());
                    pairs.add(new WormholePair(a.getId(), locA, xa, ya,
                            b.getId(), LocalFleetState.locationId(b.getContainingLocation()),
                            b.getLocation() == null ? 0f : b.getLocation().x,
                            b.getLocation() == null ? 0f : b.getLocation().y,
                            stable && isWormholeStable(b)));
                } else {
                    pairs.add(new WormholePair(a.getId(), locA, xa, ya, "", "", 0f, 0f, stable));
                }
            }
            MultiplayerMessage msg = SpaceEntitiesProtocol.buildWormholeMsg(localId, ++seq, pairs);
            String sig = msg.get("w", "");
            if (!sig.equals(lastWormholeSig)) {
                lastWormholeSig = sig;
                session.send(msg);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling wormholes", e);
        }
    }

    private static boolean isAbandonedStation(CustomCampaignEntityAPI e) {
        if (e == null) return false;
        if (e.hasTag("abandoned_station")) return true;
        String t = e.getCustomEntityType();
        if (t != null && t.toLowerCase().contains("abandoned")) return true;
        MarketAPI m = e.getMarket();
        return m != null && !m.isInEconomy() && m.isPlanetConditionMarketOnly() && findStorageSubmarket(m) != null;
    }

    /**
     * 0.10.1: Cargo pods, vanilla or modded: the vanilla cargo_pods type, or any custom entity whose
     * plugin is the vanilla cargo pods plugin or a subclass of it.
     */
    static boolean isCargoPods(SectorEntityToken e) {
        if (e == null) return false;
        try {
            if (Entities.CARGO_PODS.equals(e.getCustomEntityType())) return true;
            if (e instanceof CustomCampaignEntityAPI) {
                return ((CustomCampaignEntityAPI) e).getCustomPlugin() instanceof com.fs.starfarer.api.impl.campaign.CargoPodsEntityPlugin;
            }
            return false;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    static boolean isCargoPods(CustomCampaignEntityAPI e) {
        return isCargoPods((SectorEntityToken) e);
    }

    /**
     * 0.10.1: The storage submarket of an abandoned station: the vanilla "storage" submarket when present,
     * otherwise the first submarket backed by the vanilla StoragePlugin (or a subclass) whose id is not
     * this mod's own player-trade submarket.
     */
    static SubmarketAPI findStorageSubmarket(MarketAPI m) {
        if (m == null) return null;
        try {
            SubmarketAPI vanilla = m.getSubmarket(Submarkets.SUBMARKET_STORAGE);
            if (vanilla != null) return vanilla;
            List<SubmarketAPI> subs = m.getSubmarketsCopy();
            if (subs == null) return null;
            for (SubmarketAPI sub : subs) {
                if (sub == null) continue;
                if (PlayerTradeSubmarketPlugin.SUBMARKET_ID.equals(sub.getSpecId())) continue;
                if (sub.getPlugin() instanceof com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin) return sub;
            }
        } catch (RuntimeException ignored) {}
        return null;
    }

    private static CargoAPI getAbandonedStationCargo(CustomCampaignEntityAPI e) {
        if (e == null) return null;
        MarketAPI m = e.getMarket();
        if (m == null || m.isInEconomy()) return null; // NEVER touch colonized market personal storage!
        SubmarketAPI sub = findStorageSubmarket(m);
        return sub == null ? null : sub.getCargo();
    }

    /**
     * Generic megastructure detection (vanilla and modded): an entity counts when it or its spec
     * carries a structure tag (gate, cryosleeper, coronal_tap, megastructure), when its plugin is a
     * vanilla megastructure plugin or a subclass of one, or when it is a wormhole terminus.
     * No entity-type name matching, so modded megastructures that reuse these tags or plugins sync too.
     */
    static boolean isMegastructure(SectorEntityToken e) {
        if (e == null) return false;
        try {
            if (isWormhole(e)) return true;
            if (hasMegastructureTag(e.getTags())) return true;
            com.fs.starfarer.api.campaign.CustomEntitySpecAPI spec = e.getCustomEntitySpec();
            if (spec != null && hasMegastructureTag(spec.getTags())) return true;
            com.fs.starfarer.api.campaign.CustomCampaignEntityPlugin plugin = e.getCustomPlugin();
            if (plugin instanceof com.fs.starfarer.api.impl.campaign.GateEntityPlugin
                    || plugin instanceof com.fs.starfarer.api.impl.campaign.CryosleeperEntityPlugin
                    || plugin instanceof com.fs.starfarer.api.impl.campaign.entities.GateHaulerEntityPlugin) {
                return true;
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    private static boolean hasMegastructureTag(java.util.Collection<String> tags) {
        if (tags == null) return false;
        for (String t : tags) {
            if (t == null) continue;
            String low = t.trim().toLowerCase();
            if (Tags.GATE.equals(low) || Tags.CRYOSLEEPER.equals(low) || Tags.CORONAL_TAP.equals(low)
                    || "megastructure".equals(low) || "inactive_gate".equals(low)) {
                return true;
            }
        }
        return false;
    }

    private static String encodeCargo(CargoAPI cargo) {
        if (cargo == null) return "";
        List<CargoDelta> out = new ArrayList<CargoDelta>();
        for (CargoStackAPI st : cargo.getStacksCopy()) {
            if (st == null || st.getSize() <= 0f) continue;
            if (st.isCommodityStack()) {
                out.add(new CargoDelta(MarketEconomyProtocol.CARGO_RESOURCE, st.getCommodityId(), "", st.getSize()));
            } else if (st.isWeaponStack()) {
                out.add(new CargoDelta(MarketEconomyProtocol.CARGO_WEAPON, st.getWeaponSpecIfWeapon().getWeaponId(), "", st.getSize()));
            } else if (st.isFighterWingStack()) {
                out.add(new CargoDelta(MarketEconomyProtocol.CARGO_FIGHTER, st.getFighterWingSpecIfWing().getId(), "", st.getSize()));
            } else if (st.isSpecialStack() && st.getSpecialDataIfSpecial() != null) {
                SpecialItemData sp = st.getSpecialDataIfSpecial();
                out.add(new CargoDelta(MarketEconomyProtocol.CARGO_SPECIAL, sp.getId(), sp.getData() == null ? "" : sp.getData(), st.getSize()));
            }
        }
        return MarketEconomyProtocol.encodeCargoDeltas(out);
    }

    private static void applyCargo(CargoAPI cargo, String encoded) {
        if (cargo == null) return;
        cargo.clear();
        for (CargoDelta d : MarketEconomyProtocol.decodeCargoDeltas(encoded)) {
            if (d.qty <= 0f) continue;
            try {
                if (MarketEconomyProtocol.CARGO_RESOURCE.equals(d.type)) {
                    cargo.addCommodity(d.id, d.qty);
                } else if (MarketEconomyProtocol.CARGO_WEAPON.equals(d.type)) {
                    cargo.addWeapons(d.id, Math.round(d.qty));
                } else if (MarketEconomyProtocol.CARGO_FIGHTER.equals(d.type)) {
                    cargo.addFighters(d.id, Math.round(d.qty));
                } else if (MarketEconomyProtocol.CARGO_SPECIAL.equals(d.type)) {
                    cargo.addSpecial(new SpecialItemData(d.id, d.data.isEmpty() ? null : d.data), d.qty);
                }
            } catch (RuntimeException ignored) {}
        }
    }
}
