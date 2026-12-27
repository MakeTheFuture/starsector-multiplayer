package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;
import org.lwjgl.util.vector.Vector2f;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.AssignmentTargetAPI;
import com.fs.starfarer.api.combat.BattleObjectiveAPI;
import com.fs.starfarer.api.combat.CombatAssignmentType;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI.AssignmentInfo;
import com.fs.starfarer.api.combat.CombatTaskManagerAPI;
import com.fs.starfarer.api.combat.DeployedFleetMemberAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.makethefuture.multiplayer.combat.CombatAttribution;
import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.CombatProtocol.ShipState;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RiderProtocol;

/**
 * Rider Combat Parity (Ride in Host's Fleet, design Section 4 and Section 13).
 *
 *  - Mid-battle Tab -&gt; click ship -&gt; X shuttle-pod command transfer: a rider may take command of any surviving ship of the
 *    Host's fleet (the Host's own ships and other riders' ships) that no other player is currently piloting.
 *    Piloting ownership is replicated through CB_PILOT claims; the Host validates claims and broadcasts the
 *    authoritative piloting map, so the previously piloted ship returns to AI / its owner and the new ship
 *    becomes rider-controlled on every client.
 *  - Tactical map AI orders: side-0 CombatTaskManagerAPI assignments are synced bidirectionally. Riders send
 *    their local order changes to the Host, the Host applies them to its authoritative task manager and
 *    broadcasts the authoritative order set to every rider.
 *  - Shared Loot Split exclusion helpers for riders.
 *  - Player-coloured rings around ships currently piloted by each player.
 */
public final class RiderCombatParity {
    private static final Logger log = Global.getLogger(RiderCombatParity.class);

    public static final String CB_PILOT = "CB_PILOT";
    public static final String CB_ORDERS = "CB_ORDERS";

    private static final RiderCombatParity INSTANCE = new RiderCombatParity();
    public static RiderCombatParity get() { return INSTANCE; }

    /** shipKey -&gt; peer currently piloting it (absent = AI / default owner). */
    private final Map<String, String> pilotByShip = new LinkedHashMap<String, String>();
    private final List<MultiplayerMessage> pilotInbox = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> ordersInbox = new ArrayList<MultiplayerMessage>();
    private final List<MultiplayerMessage> reinforcementInbox = new ArrayList<MultiplayerMessage>();
    private final Set<String> seenReinforcementRequests = new LinkedHashSet<String>();
    /** Peers that announced which ship they pilot (their default no longer applies to other ships). */
    private final Set<String> announcedPilots = new LinkedHashSet<String>();
    /** Defaults seeded from session data: shipKey -> peer. */
    private final Map<String, String> defaultPilotByShip = new LinkedHashMap<String, String>();
    private String battleId = "";
    private long pilotSeq = 0L;
    private long lastPilotSeenSeq = -1L;
    private String lastSentPilot = null;
    private long lastPilotSentMs = 0L;
    private long orderSeq = 0L;
    private long lastAppliedOrderRev = -1L;
    private long orderRev = 0L;
    private Map<String, String> lastOrders = null;
    private boolean lastFullAssault = false;
    private final Map<String, Long> pendingOrderSeqByShip = new LinkedHashMap<String, Long>();
    private boolean pendingFullAssault = false;
    private long lastOrderSentMs = 0L;
    private String lastLoggedPilots = "";
    private String hostCommanderName = "";
    private String hostCommanderPortrait = "";
    private final Map<String, Long> riderOrderSeqSeen = new LinkedHashMap<String, Long>();
    private final Map<String, String> confirmedPilots = new LinkedHashMap<String, String>();
    private boolean confirmedPilotsInitialized = false;
    private ShipKeyLookup attributionLookup = null;
    private final LinkedHashMap<String, String> orderAttributionHistory = new LinkedHashMap<String, String>();
    private long orderAttributionSerial = 0L;
    private long receivedOrderAttributionSerial = -1L;

    private RiderCombatParity() {}

    /** 1.1.0 lifecycle (HIGH #9): Unconditionally clears all battle state on game load. */
    public synchronized void reset() {
        battleId = "__force_reset__";
        resetForBattle("");
        hostCommanderName = "";
        hostCommanderPortrait = "";
    }

    public synchronized void resetForBattle(String id) {
        String b = id == null ? "" : id;
        if (b.equals(battleId)) return;
        battleId = b;
        pilotByShip.clear();
        pilotInbox.clear();
        ordersInbox.clear();
        reinforcementInbox.clear();
        seenReinforcementRequests.clear();
        hostRiderSpawns.clear();
        hostRiderHeldInReserve.clear();
        announcedPilots.clear();
        defaultPilotByShip.clear();
        riderOrderSeqSeen.clear();
        confirmedPilots.clear();
        confirmedPilotsInitialized = false;
        attributionLookup = null;
        orderAttributionHistory.clear();
        orderAttributionSerial = 0L;
        receivedOrderAttributionSerial = -1L;
        pilotSeq = 0L;
        lastPilotSeenSeq = -1L;
        lastSentPilot = null;
        lastPilotSentMs = 0L;
        orderSeq = 0L;
        orderRev = 0L;
        lastAppliedOrderRev = -1L;
        lastOrders = null;
        pendingOrderSeqByShip.clear();
        pendingFullAssault = false;
        lastLoggedPilots = "";
        hostCommanderName = "";
        hostCommanderPortrait = "";
    }

    public synchronized String getHostCommanderName() { return hostCommanderName; }
    public synchronized String getHostCommanderPortrait() { return hostCommanderPortrait; }

    // ------------------------------------------------------------------ pure rules

    /** Pure: peer that owns a ship key ("host_x" -&gt; "host", "peer_2_x" -&gt; "peer_2"), or "" for NPC keys. */
    public static String keyOwnerPeer(String key, Collection<String> knownPeers) {
        return LiveCombatPlugin.ownerPeerFromKey(key, knownPeers);
    }

    /**
     * Pure: true when the ship key belongs to the Host's fleet in a co-op battle: a Host ship ("host_..."),
     * a ship contributed by a rider of the Host, or (on a rider client) the rider's own ship.
     * Own Fleet guests' ships and allied NPC ships ("a_") are not part of the Host's fleet.
     */
    public static boolean isHostFleetShipKey(String key, String localPeer, boolean localIsHost, boolean localIsRider,
                                             Collection<String> riderPeers, Collection<String> knownPeers) {
        if (key == null || key.isEmpty() || LiveCombatPlugin.isNonPeerShipKey(key)) return false;
        String owner = keyOwnerPeer(key, knownPeers);
        if (owner.isEmpty()) return false;
        if (MultiplayerSession.HOST_PEER_ID.equals(owner)) return true;
        if (riderPeers != null && riderPeers.contains(owner)) return true;
        if (owner.equals(localPeer)) return localIsHost || localIsRider;
        return false;
    }

    /**
     * Pure: may the local rider take command of this ship via the shuttle pod?
     * Allowed for any surviving Host-fleet ship that is not currently piloted by another player.
     */
    public static boolean canRiderTakeCommand(boolean localIsRider, boolean coop, boolean hostFleetShip,
                                              boolean alive, boolean fighterOrPod, String currentPilot,
                                              String localPeer) {
        if (!localIsRider || !coop || !hostFleetShip || !alive || fighterOrPod) return false;
        if (currentPilot == null || currentPilot.isEmpty()) return true;
        return currentPilot.equals(localPeer);
    }

    /**
     * Pure: Host-side validation of a rider's piloting claim. Returns "" when accepted, otherwise the reason.
     */
    public static String validatePilotClaim(boolean senderIsRider, boolean hostFleetShip, String currentPilot,
                                            String claimant) {
        return validatePilotClaim(senderIsRider, hostFleetShip, true, false, currentPilot, claimant);
    }

    /**
     * Pure (M5.2): Host-side validation of a rider's piloting claim including alive and fighter/pod checks.
     * Returns "" when accepted, otherwise the rejection reason.
     */
    public static String validatePilotClaim(boolean senderIsRider, boolean hostFleetShip, boolean shipAlive,
                                            boolean shipFighterOrPod, String currentPilot, String claimant) {
        if (!senderIsRider) return "sender is not a rider of this Host";
        if (!hostFleetShip) return "ship is not part of the Host's fleet";
        if (!shipAlive) return "ship is destroyed or disabled";
        if (shipFighterOrPod) return "fighters and shuttle pods cannot be claimed";
        if (currentPilot != null && !currentPilot.isEmpty() && !currentPilot.equals(claimant)) {
            return "ship is piloted by " + currentPilot;
        }
        return "";
    }

    /**
     * Pure: ally flag for a side-0 mirrored ship. Riders see Host shared-fleet ships as their own fleet
     * (ally=false); Own-Fleet co-op partners' ships remain allies (ally=true).
     */
    public static boolean mirroredShipAllyFlag(boolean localIsRider, int localSide, boolean hostFleetShip) {
        if (localSide != 0) return false;
        if (localIsRider && hostFleetShip) return false;
        return true;
    }

    public static final String CB_REINF_REQ = "CB_REINF_REQ";
    public static final String CB_RIDER_SPAWN = "CB_RIDER_SPAWN";
    /** Special memberId key representing the Host's authoritative side-0 deploy line. */
    public static final String HOST_DEPLOY_LINE_KEY = "*";
    /** memberId (or "*") -> {x, y, facing} synced from Host's deploy screen for the current battle. */
    private final Map<String, float[]> hostRiderSpawns = new LinkedHashMap<String, float[]>();
    /** memberIds of Rider ships the Host chose to keep in reserve for this battle. */
    private final Set<String> hostRiderHeldInReserve = new LinkedHashSet<String>();

    /**
     * Pure: true when a rider's own ship should be moved to the bottom deployment edge. Only during the
     * opening seconds of the battle, only before the rider has flown the ship, and only when the ship sits
     * well away from the bottom edge (e.g. snapped onto the Host's already-deployed position).
     */
    /**
     * Pure: vanilla CombatFleetManager bottom-edge Y coordinate for a Ride-Along ship entering on side 0.
     * Vanilla's bottom map boundary is -mapHeight / 2; placing the ship just inside that edge matches
     * vanilla bottom-edge deployment instead of spawning 1800 units up into the southern quadrant.
     */
    public static float riderBottomEdgeY(float mapHeight, float shipCollisionRadius) {
        float h = mapHeight > 0f ? mapHeight : 12000f;
        float halfH = h * 0.5f;
        float r = shipCollisionRadius > 0f ? shipCollisionRadius : 100f;
        float margin = Math.max(250f, Math.min(600f, r + 150f));
        return -halfH + margin;
    }

    /**
     * Pure: vanilla CombatFleetManager.deploy bottom-edge formation position for side 0.
     * Spawns below the bottom edge at -mapHeight/2 - (hullCollisionRadius + 500) - row * 1000,
     * arranged in rows of 5 spaced 1,000 units apart horizontally (each extra row farther outside).
     */
    public static float[] vanillaBottomEdgeSpawnPosition(float mapHeight, float shipCollisionRadius, int formationIndex) {
        float h = (Float.isFinite(mapHeight) && mapHeight > 0f) ? mapHeight : 12000f;
        float r = (Float.isFinite(shipCollisionRadius) && shipCollisionRadius > 0f) ? shipCollisionRadius : 100f;
        int idx = Math.max(0, formationIndex);
        int row = idx / 5;
        int slot = idx % 5;
        // Symmetrical horizontal spacing in rows of 5, 1,000 units apart: 0, -1000, +1000, -2000, +2000
        int offsetIndex = slot == 0 ? 0 : ((slot % 2 == 1) ? -((slot + 1) / 2) : (slot / 2));
        float x = offsetIndex * 1000f;
        float y = -(h * 0.5f) - (r + 500f) - (row * 1000f);
        return new float[] {x, y, 90f};
    }

    /**
     * Pure: resolves the Rider's spawn target {x, y, facing}. Uses the Host's exact deploy-screen
     * spawn position when available, otherwise vanilla bottom-edge formation — NEVER snapping onto
     * the Host's already-deployed position + 320.
     */
    public static float[] resolveRiderSpawnTarget(float[] exactHostSpawn, float mapHeight,
                                                  float shipCollisionRadius, int formationIndex) {
        if (exactHostSpawn != null && exactHostSpawn.length >= 3
                && Float.isFinite(exactHostSpawn[0]) && Float.isFinite(exactHostSpawn[1]) && Float.isFinite(exactHostSpawn[2])) {
            return new float[] {exactHostSpawn[0], exactHostSpawn[1], exactHostSpawn[2]};
        }
        return vanillaBottomEdgeSpawnPosition(mapHeight, shipCollisionRadius, formationIndex);
    }

    /** Records whether the Host left a Rider ship in reserve for this battle. */
    public synchronized void recordHostRiderHeldInReserve(String bId, String memberId, boolean held) {
        if (memberId == null || memberId.isEmpty()) return;
        if (bId != null && !bId.isEmpty() && !bId.equals(battleId)) resetForBattle(bId);
        if (held) {
            hostRiderHeldInReserve.add(memberId);
            hostRiderSpawns.remove(memberId);
        } else {
            hostRiderHeldInReserve.remove(memberId);
        }
    }

    /** Host side: notifies the Rider that the Host left their ship in reserve (so Rider watches live / Tab -> click ship -> X). */
    public void sendHostRiderHeldInReserve(LiveCombatController c, MultiplayerSession session, String memberId) {
        if (c == null || session == null || !session.isLinked() || !session.isHostSide()) return;
        if (memberId == null || memberId.isEmpty()) return;
        recordHostRiderHeldInReserve(c.getBattleId(), memberId, true);
        session.send(CombatProtocol.msg(CB_RIDER_SPAWN, c.getBattleId())
                .put("from", session.getLocalPeerId())
                .put("mid", memberId)
                .put("held", "1"));
    }

    /** Rider side: true when the Host chose to hold this Rider ship in reserve. */
    public synchronized boolean isHostRiderHeldInReserve(String bId, String memberId) {
        if (memberId == null || memberId.isEmpty()) return false;
        if (bId != null && !bId.isEmpty() && !battleId.isEmpty() && !bId.equals(battleId)) return false;
        return hostRiderHeldInReserve.contains(memberId);
    }

    /** Records a Host-authoritative deploy position for a Rider ship (or "*" for Host deploy line). */
    public synchronized void recordHostRiderSpawn(String bId, String memberId, float x, float y, float facing) {
        if (memberId == null || memberId.isEmpty()) return;
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(facing)) return;
        if (bId != null && !bId.isEmpty() && !bId.equals(battleId)) resetForBattle(bId);
        hostRiderHeldInReserve.remove(memberId);
        hostRiderSpawns.put(memberId, new float[]{x, y, facing});
    }

    /** Host side: broadcasts the exact deploy-screen spawn coordinate for a Rider ship or Host deploy line. */
    public void sendHostRiderSpawn(LiveCombatController c, MultiplayerSession session,
                                   String memberId, float x, float y, float facing) {
        if (c == null || session == null || !session.isLinked() || !session.isHostSide()) return;
        if (memberId == null || memberId.isEmpty()) return;
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(facing)) return;
        recordHostRiderSpawn(c.getBattleId(), memberId, x, y, facing);
        session.send(CombatProtocol.msg(CB_RIDER_SPAWN, c.getBattleId())
                .put("from", session.getLocalPeerId())
                .put("mid", memberId)
                .put("x", x)
                .put("y", y)
                .put("f", facing));
    }

    /** Rider side: returns the Host-synced {x, y, facing} for this ship memberId, or null if not received. */
    public synchronized float[] getHostRiderSpawn(String bId, String memberId) {
        if (memberId == null || memberId.isEmpty()) return null;
        if (bId != null && !bId.isEmpty() && !battleId.isEmpty() && !bId.equals(battleId)) return null;
        float[] v = hostRiderSpawns.get(memberId);
        return v == null ? null : new float[]{v[0], v[1], v[2]};
    }

    /** Rider side: returns the Host-synced side-0 deploy line {x, y, facing}, or null if not received. */
    public synchronized float[] getHostDeployLine(String bId) {
        return getHostRiderSpawn(bId, HOST_DEPLOY_LINE_KEY);
    }

    /** Pure: true when a Rider ship should be snapped to the Host's deploy-screen position. */
    public static boolean shouldPlaceRiderAtHostSpawn(boolean localIsRider, boolean alreadyPlaced,
                                                      float liveBattleSeconds, float shipX, float shipY,
                                                      float targetX, float targetY) {
        if (!localIsRider || alreadyPlaced) return false;
        if (liveBattleSeconds < 0f || liveBattleSeconds > 6f) return false;
        float dx = shipX - targetX;
        float dy = shipY - targetY;
        return (dx * dx + dy * dy) > (120f * 120f);
    }

    public static boolean shouldMoveRiderToBottomEdge(boolean localIsRider, boolean alreadyPlaced, float battleSeconds,
                                                      float shipY, float bottomEdgeY, float shipSpeed) {
        if (!localIsRider || alreadyPlaced) return false;
        if (battleSeconds < 0f || battleSeconds > 6f) return false;
        // Starsector spawns auto-deployed ships with forward cruising speed; allow snap during initial 0.6s spawn window.
        if (battleSeconds > 0.6f && shipSpeed > 25f) return false;
        return shipY > bottomEdgeY + 900f;
    }

    /** Pure: player-facing notice when Tab -> click ship -> X command transfer targets a ship piloted by another human. */
    public static String pilotedByOtherNotice(String pilotName) {
        String who = (pilotName == null || pilotName.trim().isEmpty()) ? "another player" : pilotName.trim();
        return "That ship is already piloted by " + who + ".";
    }

    /** Pure: flat stat modifier delta to align Rider's Command Points left with Host's authoritative pool. */
    public static float computeCommandPointFlatAdjustment(float currentFlatMod, int currentLeft, int targetLeft) {
        if (targetLeft < 0) return currentFlatMod;
        return currentFlatMod + (float) (targetLeft - currentLeft);
    }

    private static final String RIDER_CP_MOD_ID = "mp_rider_cp";
    private int lastHostCpSent = -1;
    private boolean riderCpSyncedFromHost = false;

    /** Pure: Host accepts a reinforcement request only from a rider of this Host, in a live co-op battle. */
    public static boolean hostAcceptsReinforcementRequest(boolean localIsHost, boolean pvp, boolean inLiveBattle,
                                                          boolean senderIsRider) {
        return localIsHost && !pvp && inLiveBattle && senderIsRider;
    }

    /**
     * Pure: index of the next reserve ship the Host may deploy for a rider request, or -1.
     * Skips fighter wings, ships already deployed/requested, rider-piloted ships, and ships whose DP cost
     * does not fit in the Host's remaining authoritative deployment points.
     */
    public static int pickReinforcementIndex(java.util.List<String> reserveIds, java.util.List<Float> reserveDp,
                                             java.util.Set<String> excludedIds, float remainingDp) {
        if (reserveIds == null) return -1;
        for (int i = 0; i < reserveIds.size(); i++) {
            String id = reserveIds.get(i);
            if (id == null || id.isEmpty()) continue;
            if (excludedIds != null && excludedIds.contains(id)) continue;
            float dp = reserveDp != null && i < reserveDp.size() && reserveDp.get(i) != null ? reserveDp.get(i).floatValue() : 0f;
            if (dp > remainingDp + 0.01f) continue;
            return i;
        }
        return -1;
    }

    /** Pure: recipients of a Shared Loot Split, with riders removed (they share the Host wallet). */
    public static List<String> lootSplitRecipientsExcludingRiders(Collection<String> recipients,
                                                                 Collection<String> riderPeers) {
        List<String> out = new ArrayList<String>();
        if (recipients == null) return out;
        for (String r : recipients) {
            if (r == null || r.isEmpty()) continue;
            if (riderPeers != null && riderPeers.contains(r)) continue;
            out.add(r);
        }
        return out;
    }

    // ------------------------------------------------------------------ order encoding

    public static String encodeOrders(Map<String, String> orders) {
        return CombatProtocol.encodeOrders(orders);
    }

    public static Map<String, String> decodeOrders(String s) {
        return CombatProtocol.decodeOrders(s);
    }

    /** Pure: keys whose order differs between two snapshots. */
    public static Set<String> changedOrderKeys(Map<String, String> before, Map<String, String> after) {
        Set<String> out = new LinkedHashSet<String>();
        if (before != null) out.addAll(before.keySet());
        if (after != null) out.addAll(after.keySet());
        Set<String> changed = new LinkedHashSet<String>();
        for (String k : out) {
            String a = before == null ? null : before.get(k);
            String b = after == null ? null : after.get(k);
            if (a == null) a = "";
            if (b == null) b = "";
            if (!a.equals(b)) changed.add(k);
        }
        return changed;
    }

    // ------------------------------------------------------------------ network inbox

    public static boolean isParityMessage(String type) {
        return CB_PILOT.equals(type) || CB_ORDERS.equals(type) || CB_REINF_REQ.equals(type) || CB_RIDER_SPAWN.equals(type);
    }

    public synchronized void onMessage(MultiplayerMessage m) {
        if (m == null) return;
        String id = m.get("id", "");
        if (!battleId.isEmpty() && !id.isEmpty() && !id.equals(battleId)) return;
        if (CB_REINF_REQ.equals(m.type)) {
            if (reinforcementInbox.size() < 32) reinforcementInbox.add(m);
            return;
        }
        if (CB_RIDER_SPAWN.equals(m.type)) {
            String mid = m.get("mid", "");
            if (mid.isEmpty()) return;
            if (m.getBool("held", false) || "1".equals(m.get("held", ""))) {
                hostRiderHeldInReserve.add(mid);
                hostRiderSpawns.remove(mid);
                return;
            }
            float x = m.getFloat("x", Float.NaN);
            float y = m.getFloat("y", Float.NaN);
            float f = m.getFloat("f", 90f);
            if (Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(f)) {
                hostRiderHeldInReserve.remove(mid);
                hostRiderSpawns.put(mid, new float[]{x, y, f});
            }
            return;
        }
        if (CB_PILOT.equals(m.type)) pilotInbox.add(m); else if (CB_ORDERS.equals(m.type)) ordersInbox.add(m);
    }

    /** Host side: drains rider reinforcement requests, dropping duplicates (same sender + seq). */
    public synchronized List<MultiplayerMessage> drainReinforcementRequests() {
        List<MultiplayerMessage> out = new ArrayList<MultiplayerMessage>();
        for (MultiplayerMessage m : reinforcementInbox) {
            String k = m.get("from", "") + "#" + m.get("seq", "");
            if (!seenReinforcementRequests.add(k)) continue;
            out.add(m);
        }
        reinforcementInbox.clear();
        if (seenReinforcementRequests.size() > 512) seenReinforcementRequests.clear();
        return out;
    }

    private synchronized List<MultiplayerMessage> drainPilotInbox() {
        List<MultiplayerMessage> out = new ArrayList<MultiplayerMessage>(pilotInbox);
        pilotInbox.clear();
        return out;
    }

    private synchronized List<MultiplayerMessage> drainOrdersInbox() {
        List<MultiplayerMessage> out = new ArrayList<MultiplayerMessage>(ordersInbox);
        ordersInbox.clear();
        return out;
    }

    /**
     * Seeds default piloting: each rider pilots their assigned ship (key "<riderPeer>_<shipId>") and the Host
     * pilots its flagship (key "host_<flagshipId>"). Called every frame; cheap and idempotent.
     */
    public void seedDefaultPilots(MultiplayerSession session, String hostFlagshipId) {
        if (session == null) return;
        try {
            Map<String, String> d = new LinkedHashMap<String, String>();
            if (hostFlagshipId != null && !hostFlagshipId.isEmpty()) {
                d.put(MultiplayerSession.HOST_PEER_ID + "_" + hostFlagshipId, MultiplayerSession.HOST_PEER_ID);
            }
            if (localIsRider()) {
                String sid = RiderFleetController.get().getLocalRiderShipId();
                String me = session.getLocalPeerId();
                if (sid != null && !sid.isEmpty() && me != null && !me.isEmpty()) d.put(me + "_" + sid, me);
            }
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp == null || rp.id == null) continue;
                if (RiderProtocol.isRiderPeer(session.getPeerRiderOf(rp.id))) {
                    String sid = session.getPeerRiderShipId(rp.id);
                    if (sid != null && !sid.isEmpty()) d.put(rp.id + "_" + sid, rp.id);
                }
            }
            synchronized (this) {
                defaultPilotByShip.clear();
                defaultPilotByShip.putAll(d);
            }
        } catch (RuntimeException ignored) {}
    }

    /**
     * Authoritative current pilot of a ship: an explicit piloting entry, otherwise the seeded default unless
     * that default peer has since announced piloting a different ship. "" means AI / no player.
     */
    public synchronized String effectivePilotOf(String shipKey) {
        if (shipKey == null) return "";
        String p = pilotByShip.get(shipKey);
        if (p != null && !p.isEmpty()) return p;
        String d = defaultPilotByShip.get(shipKey);
        if (d == null || d.isEmpty()) return "";
        if (announcedPilots.contains(d)) {
            // The default peer announced its piloted ship; if it still pilots this one it is in pilotByShip.
            for (Map.Entry<String, String> e : pilotByShip.entrySet()) {
                if (d.equals(e.getValue())) return "";
            }
        }
        return d;
    }

    /**
     * Learns who pilots which ship from the F_PLAYER flag on incoming CB_SHIPS states: the sender of a state
     * flagged F_PLAYER is piloting that ship. Only applied for ships whose pilot is not already known from the
     * authoritative CB_PILOT map, so explicit takeover results are never overwritten by a stale flag.
     */
    public synchronized void observeRemotePlayerFlags(List<ShipState> states, java.util.function.Function<String, String> senderOf) {
        if (states == null) return;
        for (ShipState st : states) {
            if (st == null || st.key == null || !st.has(CombatProtocol.F_PLAYER)) continue;
            if (pilotByShip.containsKey(st.key)) continue;
            String sender = senderOf == null ? "" : senderOf.apply(st.key);
            if (sender == null || sender.isEmpty()) continue;
            if (LiveCombatPlugin.isNonPeerShipKey(st.key)) continue;
            String cur = effectivePilotOf(st.key);
            if (cur.isEmpty() || cur.equals(sender)) pilotByShip.put(st.key, sender);
        }
    }

    public synchronized Set<String> pilotedShipKeys() {
        Set<String> out = new LinkedHashSet<String>(pilotByShip.keySet());
        for (String k : defaultPilotByShip.keySet()) {
            if (!effectivePilotOf(k).isEmpty()) out.add(k);
        }
        return out;
    }

    private synchronized void markAnnounced(String peer) {
        if (peer != null && !peer.isEmpty()) announcedPilots.add(peer);
    }

    public synchronized String pilotOf(String shipKey) {
        String p = shipKey == null ? null : pilotByShip.get(shipKey);
        return p == null ? "" : p;
    }

    public synchronized Map<String, String> pilotsSnapshot() {
        return new LinkedHashMap<String, String>(pilotByShip);
    }

    /** Records that {@code peer} now pilots {@code shipKey}; clears any other ship that peer piloted. */
    private synchronized void setPilot(String peer, String shipKey) {
        if (peer == null || peer.isEmpty()) return;
        announcedPilots.add(peer);
        List<String> clear = new ArrayList<String>();
        for (Map.Entry<String, String> e : pilotByShip.entrySet()) {
            if (peer.equals(e.getValue()) && !e.getKey().equals(shipKey)) clear.add(e.getKey());
        }
        for (String k : clear) pilotByShip.remove(k);
        if (shipKey != null && !shipKey.isEmpty()) pilotByShip.put(shipKey, peer);
    }

    private synchronized void replacePilots(Map<String, String> m) {
        pilotByShip.clear();
        pilotByShip.putAll(m);
    }

    // ------------------------------------------------------------------ helpers

    static Set<String> riderPeers(MultiplayerSession session) {
        Set<String> out = new LinkedHashSet<String>();
        if (session == null) return out;
        try {
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp != null && rp.id != null && RiderProtocol.isRiderPeer(session.getPeerRiderOf(rp.id))) out.add(rp.id);
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    static List<String> knownPeers(LiveCombatController c, MultiplayerSession session) {
        List<String> ids = new ArrayList<String>();
        try {
            for (CombatProtocol.Participant p : c.getParticipants()) {
                if (p != null && p.peerId != null && !p.peerId.isEmpty()) ids.add(p.peerId);
            }
            String lp = session.getLocalPeerId();
            if (lp != null && !lp.isEmpty() && !ids.contains(lp)) ids.add(lp);
            if (!ids.contains(MultiplayerSession.HOST_PEER_ID)) ids.add(MultiplayerSession.HOST_PEER_ID);
        } catch (RuntimeException ignored) {}
        return ids;
    }

    static boolean localIsRider() {
        try { return RiderFleetController.get().isLocalRider(); } catch (RuntimeException e) { return false; }
    }

    // ------------------------------------------------------------------ piloting sync

    /**
     * Called by LiveCombatPlugin when the local player ship settles on {@code key} after a shuttle transfer
     * (or at battle start). Broadcasts the local piloting change.
     */
    private static Map<String, String> shipsByPilot(Map<String, String> pilots) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> e : pilots.entrySet()) {
            if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                out.put(e.getValue(), e.getKey());
            }
        }
        return out;
    }

    private String defaultShipOf(String peer) {
        synchronized (this) {
            for (Map.Entry<String, String> e : defaultPilotByShip.entrySet()) {
                if (peer.equals(e.getValue())) return e.getKey();
            }
        }
        return "";
    }

    private void attributeTransfer(LiveCombatController c, String peer, String ship, ShipKeyLookup lookup) {
        if (c == null || peer == null || peer.isEmpty() || ship == null || ship.isEmpty()) return;
        String name = "";
        try {
            ShipKeyLookup l = lookup != null ? lookup : attributionLookup;
            ShipAPI s = l == null ? null : l.shipForKey(ship);
            if (s != null && s.getName() != null) name = s.getName();
        } catch (RuntimeException e) { log.warn("Multiplayer: could not read ship name for transfer attribution", e); }
        if (name.isEmpty()) name = c.attributionShipName(ship);
        c.attributeDistinct(CombatAttribution.Action.SHIP_TRANSFER, peer, name, "transfer|" + peer, ship);
    }

    public void noteLocalPilotedShip(LiveCombatController c, MultiplayerSession session, String key, long now) {
        if (c == null || session == null || !session.isLinked() || c.isPvp()) return;
        String me = session.getLocalPeerId();
        if (me == null || me.isEmpty()) return;
        boolean rider = localIsRider();
        if (!rider && !session.isHostSide()) return;
        String k = key == null ? "" : key;
        boolean changed;
        synchronized (this) {
            changed = lastSentPilot == null || !lastSentPilot.equals(k);
            if (!changed && now - lastPilotSentMs < 2000L) return;
            if (changed && lastSentPilot != null) {
                log.info("Multiplayer: combat command_transfer | battleId=" + c.getBattleId() + " peer=" + me
                        + " from=" + lastSentPilot + " to=" + k);
            }
            lastSentPilot = k;
            lastPilotSentMs = now;
            pilotSeq++;
        }
        if (rider && !k.isEmpty()) {
            if (!isHostFleetShipKey(k, me, false, true, riderPeers(session), knownPeers(c, session))) {
                return;
            }
        }
        if (!k.isEmpty()) setPilot(me, k); else setPilot(me, "");
        if (session.isHostSide()) {
            if (!k.isEmpty()) {
                String previous = confirmedPilots.put(me, k);
                if (previous != null && !previous.equals(k)) attributeTransfer(c, me, k, attributionLookup);
            }
            broadcastPilotMap(c, session);
        } else {
            session.send(CombatProtocol.msg(CB_PILOT, c.getBattleId()).put("from", me).put("claim", "1")
                    .put("ship", k).put("seq", pilotSeq));
        }
    }

    private void broadcastPilotMap(LiveCombatController c, MultiplayerSession session) {
        long seq;
        Map<String, String> snap;
        synchronized (this) { seq = ++pilotSeq; snap = new LinkedHashMap<String, String>(pilotByShip); }
        String hName = "";
        String hPortrait = "";
        try {
            com.fs.starfarer.api.characters.PersonAPI pp = com.fs.starfarer.api.Global.getSector() == null
                    ? null : com.fs.starfarer.api.Global.getSector().getPlayerPerson();
            if (pp != null) {
                hName = pp.getNameString() == null ? "" : pp.getNameString();
                hPortrait = HumanPortraitBadgeController.originalPath(pp) == null ? "" : HumanPortraitBadgeController.originalPath(pp);
            }
        } catch (RuntimeException ignored) {}
        MultiplayerMessage pm = CombatProtocol.msg(CB_PILOT, c.getBattleId()).put("from", session.getLocalPeerId())
                .put("auth", "1").put("seq", seq).put("map", encodeOrders(snap));
        if (!hName.isEmpty()) pm.put("hn", hName);
        if (!hPortrait.isEmpty()) pm.put("hp", hPortrait);
        session.send(pm);
        String s = encodeOrders(snap);
        if (!s.equals(lastLoggedPilots)) {
            lastLoggedPilots = s;
            log.info("Multiplayer: combat pilot_map | battleId=" + c.getBattleId() + " pilots=" + (s.isEmpty() ? "-" : s));
        }
    }

    /** Processes piloting messages. Returns ship keys the local rider must give up (claim rejected). */
    public Set<String> processPilotMessages(LiveCombatController c, MultiplayerSession session,
                                            ShipKeyLookup lookup) {
        Set<String> rejectedLocal = new LinkedHashSet<String>();
        if (lookup != null) attributionLookup = lookup;
        String me = session.getLocalPeerId();
        boolean host = session.isHostSide();
        Set<String> riders = riderPeers(session);
        List<String> known = knownPeers(c, session);
        boolean mapChanged = false;
        for (MultiplayerMessage m : drainPilotInbox()) {
            if (CB_PILOT.equals(m.type)) {
                String from = m.get("from", "");
                if (from.equals(me)) continue;
                if (host && "1".equals(m.get("claim", ""))) {
                    String ship = m.get("ship", "");
                    if (ship.isEmpty()) {
                        setPilot(from, "");
                        mapChanged = true;
                        continue;
                    }
                    boolean senderRider = riders.contains(from);
                    boolean fleetShip = isHostFleetShipKey(ship, me, true, false, riders, known);
                    String cur = effectivePilotOf(ship);
                    if (cur.isEmpty() && lookup != null && lookup.isPilotedByLocalPlayer(ship)) cur = me;
                    // A ship owned by another rider / the Host that nobody announced yet is piloted by its owner
                    // only if it is that owner's default ship (handled by effectivePilotOf).
                    boolean shipAlive = true;
                    boolean shipFighterOrPod = false;
                    if (lookup != null) {
                        ShipAPI target = lookup.shipForKey(ship);
                        if (target != null) {
                            shipAlive = target.isAlive() && !target.isHulk();
                            shipFighterOrPod = target.isFighter() || target.isShuttlePod();
                        }
                    }
                    String why = validatePilotClaim(senderRider, fleetShip, shipAlive, shipFighterOrPod, cur, from);
                    if (why.isEmpty()) {
                        boolean unchanged = from.equals(cur) && from.equals(pilotOf(ship));
                        setPilot(from, ship);
                        String previous = confirmedPilots.put(from, ship);
                        if (previous == null) previous = defaultShipOf(from);
                        if (!previous.isEmpty() && !previous.equals(ship)) {
                            attributeTransfer(c, from, ship, lookup);
                        }
                        if (!unchanged) {
                            log.info("Multiplayer: combat command_transfer | battleId=" + c.getBattleId()
                                    + " accepted rider=" + from + " ship=" + ship);
                            mapChanged = true;
                        }
                    } else {
                        log.info("Multiplayer: combat command_transfer | battleId=" + c.getBattleId()
                                + " rejected rider=" + from + " ship=" + ship + " reason=" + why);
                        mapChanged = true;
                    }
                } else if (!host && "1".equals(m.get("auth", ""))) {
                    // 1.1.0 security (M5.2): Non-Host clients only accept authoritative pilot maps from the Host.
                    if (!MultiplayerSession.HOST_PEER_ID.equals(from)) continue;
                    long seq = m.getLong("seq", 0L);
                    synchronized (this) {
                        if (seq < lastPilotSeenSeq) continue;
                        lastPilotSeenSeq = seq;
                        String hn = m.get("hn", "");
                        String hp = m.get("hp", "");
                        if (!hn.isEmpty()) hostCommanderName = hn;
                        if (!hp.isEmpty()) hostCommanderPortrait = hp;
                    }
                    Map<String, String> snap = decodeOrders(m.get("map", ""));
                    replacePilots(snap);
                    if (MultiplayerSession.HOST_PEER_ID.equals(from)) {
                        Map<String, String> confirmed = shipsByPilot(snap);
                        for (Map.Entry<String, String> e : confirmed.entrySet()) {
                            String previous = confirmedPilots.put(e.getKey(), e.getValue());
                            if (previous == null && confirmedPilotsInitialized) previous = defaultShipOf(e.getKey());
                            if (confirmedPilotsInitialized && previous != null && !previous.isEmpty()
                                    && !previous.equals(e.getValue())) {
                                attributeTransfer(c, e.getKey(), e.getValue(), lookup);
                            }
                        }
                        confirmedPilotsInitialized = true;
                    }
                    String mine;
                    synchronized (this) { mine = lastSentPilot; }
                    if (mine != null && !mine.isEmpty()) {
                        String p = pilotOf(mine);
                        if (!p.isEmpty() && !p.equals(me)) rejectedLocal.add(mine);
                    }
            }
                }
        }
        if (host && mapChanged) broadcastPilotMap(c, session);
        return rejectedLocal;
    }


    public interface ShipKeyLookup {
        String keyOfShip(ShipAPI s);
        ShipAPI shipForKey(String key);
        boolean isPilotedByLocalPlayer(String key);
    }

    // ------------------------------------------------------------------ tactical orders

    private static String targetSig(CombatEngineAPI engine, AssignmentTargetAPI t, ShipKeyLookup lookup) {
        if (t == null) return "none";
        if (t instanceof DeployedFleetMemberAPI) {
            ShipAPI s = ((DeployedFleetMemberAPI) t).getShip();
            String k = s == null ? null : lookup.keyOfShip(s);
            return "ship:" + (k == null ? "" : k);
        }
        if (t instanceof BattleObjectiveAPI) {
            int idx = engine.getObjectives() == null ? -1 : engine.getObjectives().indexOf(t);
            return "obj:" + idx;
        }
        Vector2f l = t.getLocation();
        if (l == null) return "none";
        return "wp:" + Math.round(l.x) + "," + Math.round(l.y);
    }

    /** Captures side-0 orders per deployed ship (direct orders and task assignments) as shipKey -> "TYPE|targetSig". */
    public Map<String, String> captureOrders(CombatEngineAPI engine, ShipKeyLookup lookup) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        try {
            CombatFleetManagerAPI fm = engine.getFleetManager(0);
            if (fm == null) return out;
            CombatTaskManagerAPI tm = fm.getTaskManager(false);
            if (tm == null) return out;
            for (DeployedFleetMemberAPI d : fm.getDeployedCopyDFM()) {
                if (d == null || d.getShip() == null || d.isFighterWing()) continue;
                ShipAPI ship = d.getShip();
                if (ship.isFighter() || ship.isShuttlePod()) continue;
                AssignmentInfo ai = tm.getAssignmentFor(ship);
                if (ai == null || ai.getType() == null) continue;
                String k = lookup.keyOfShip(ship);
                if (k == null || k.isEmpty()) continue;
                out.put(k, ai.getType().name() + "|" + targetSig(engine, ai.getTarget(), lookup));
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    /**
     * Removes whatever order {@code d} currently has. Direct orders are cancelled per member with
     * cancelDirectOrdersForMember2. A task assignment shared by several ships cannot drop one member through the
     * public API, so it is removed and re-created for the remaining members.
     */
    private void clearOrderFor(CombatEngineAPI engine, CombatTaskManagerAPI tm, CombatFleetManagerAPI fm,
                               DeployedFleetMemberAPI d, ShipKeyLookup lookup) {
        tm.cancelDirectOrdersForMember2(d);
        ShipAPI ship = d.getShip();
        if (ship == null) return;
        for (AssignmentInfo ai : new ArrayList<AssignmentInfo>(tm.getAllAssignments())) {
            if (ai == null || ai.getAssignedMembers() == null) continue;
            boolean has = false;
            List<DeployedFleetMemberAPI> others = new ArrayList<DeployedFleetMemberAPI>();
            for (DeployedFleetMemberAPI m : ai.getAssignedMembers()) {
                if (m == null) continue;
                if (m == d || (m.getShip() != null && m.getShip() == ship)) has = true; else others.add(m);
            }
            if (!has) continue;
            CombatAssignmentType type = ai.getType();
            AssignmentTargetAPI target = ai.getTarget();
            tm.removeAssignment(ai);
            if (!others.isEmpty() && type != null && target != null) {
                AssignmentInfo again = tm.createAssignment(type, target, true);
                if (again != null) {
                    for (DeployedFleetMemberAPI m : others) tm.giveAssignment(m, again, true);
                }
            }
        }
    }

    private AssignmentTargetAPI resolveTarget(CombatEngineAPI engine, CombatTaskManagerAPI tm, String sig,
                                              ShipKeyLookup lookup) {
        if (sig == null) return null;
        if (sig.startsWith("ship:")) {
            ShipAPI s = lookup.shipForKey(sig.substring(5));
            if (s == null) return null;
            DeployedFleetMemberAPI d = engine.getFleetManager(0).getDeployedFleetMember(s);
            if (d == null) d = engine.getFleetManager(1).getDeployedFleetMember(s);
            return d;
        }
        if (sig.startsWith("obj:")) {
            try {
                int idx = Integer.parseInt(sig.substring(4));
                List<BattleObjectiveAPI> objs = engine.getObjectives();
                if (objs != null && idx >= 0 && idx < objs.size()) return objs.get(idx);
            } catch (NumberFormatException ignored) {}
            return null;
        }
        if (sig.startsWith("wp:")) {
            String[] xy = sig.substring(3).split(",");
            if (xy.length != 2) return null;
            try {
                Vector2f at = new Vector2f(com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(xy[0]), com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(xy[1]));
                for (AssignmentInfo ai : tm.getAllAssignments()) {
                    if (ai != null && ai.getTarget() != null && !(ai.getTarget() instanceof DeployedFleetMemberAPI)
                            && !(ai.getTarget() instanceof BattleObjectiveAPI) && ai.getTarget().getLocation() != null
                            && Math.round(ai.getTarget().getLocation().x) == Math.round(at.x)
                            && Math.round(ai.getTarget().getLocation().y) == Math.round(at.y)) {
                        return ai.getTarget();
                    }
                }
                return tm.createWaypoint2(at, false);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** Applies the given per-ship orders (value "" clears). Skips ships currently piloted by any player. */
    public int applyOrders(CombatEngineAPI engine, Map<String, String> orders, ShipKeyLookup lookup,
                           Set<String> pilotedKeys) {
        int applied = 0;
        if (orders == null || orders.isEmpty()) return 0;
        try {
            CombatFleetManagerAPI fm = engine.getFleetManager(0);
            CombatTaskManagerAPI tm = fm == null ? null : fm.getTaskManager(false);
            if (tm == null) return 0;
            for (Map.Entry<String, String> e : orders.entrySet()) {
                String key = e.getKey();
                if (pilotedKeys != null && pilotedKeys.contains(key)) continue;
                ShipAPI s = lookup.shipForKey(key);
                if (s == null) continue;
                DeployedFleetMemberAPI d = fm.getDeployedFleetMember(s);
                if (d == null) continue;
                String sig = e.getValue() == null ? "" : e.getValue();
                try {
                    clearOrderFor(engine, tm, fm, d, lookup);
                    if (sig.isEmpty()) {
                        applied++;
                        continue;
                    }
                    int bar = sig.indexOf('|');
                    if (bar <= 0) continue;
                    CombatAssignmentType type = CombatAssignmentType.valueOf(sig.substring(0, bar));
                    String tsig = sig.substring(bar + 1);
                    if (type == CombatAssignmentType.RETREAT) {
                        tm.orderRetreat(d, false, false);
                        applied++;
                        continue;
                    }
                    if (type == CombatAssignmentType.SEARCH_AND_DESTROY && "none".equals(tsig)) {
                        tm.orderSearchAndDestroy(d, false);
                        applied++;
                        continue;
                    }
                    AssignmentTargetAPI target = resolveTarget(engine, tm, tsig, lookup);
                    if (target == null) continue;
                    AssignmentInfo use = tm.createAssignment(type, target, true);
                    if (use == null) continue;
                    tm.giveAssignment(d, use, false);
                    applied++;
                } catch (RuntimeException ignored) {}
            }
            try { tm.clearEmptyWaypoints(); } catch (RuntimeException ignored) {}
        } catch (RuntimeException ignored) {}
        return applied;
    }

    private Map<String, String> ackStrings() {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (Map.Entry<String, Long> e : riderOrderSeqSeen.entrySet()) out.put(e.getKey(), Long.toString(e.getValue().longValue()));
        return out;
    }

    private boolean fullAssault(CombatEngineAPI engine) {
        try {
            CombatTaskManagerAPI tm = engine.getFleetManager(0).getTaskManager(false);
            return tm != null && tm.isFullAssault();
        } catch (RuntimeException e) { return false; }
    }

    private void setFullAssault(CombatEngineAPI engine, boolean on) {
        try {
            CombatTaskManagerAPI tm = engine.getFleetManager(0).getTaskManager(false);
            if (tm != null && tm.isFullAssault() != on) tm.setFullAssault(on);
        } catch (RuntimeException ignored) {}
    }

    private static int readCommandPointsLeft(CombatEngineAPI engine) {
        try {
            if (engine == null || engine.getFleetManager(0) == null) return -1;
            CombatTaskManagerAPI tm = engine.getFleetManager(0).getTaskManager(false);
            return tm == null ? -1 : tm.getCommandPointsLeft();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static void applyCommandPoints(CombatEngineAPI engine, int targetLeft) {
        if (targetLeft < 0 || engine == null) return;
        try {
            if (engine.getFleetManager(0) == null) return;
            CombatTaskManagerAPI tm = engine.getFleetManager(0).getTaskManager(false);
            if (tm == null || tm.getCommandPointsStat() == null) return;
            int curLeft = tm.getCommandPointsLeft();
            if (curLeft == targetLeft) return;
            com.fs.starfarer.api.combat.MutableStat stat = tm.getCommandPointsStat();
            com.fs.starfarer.api.combat.MutableStat.StatMod existing = stat.getFlatStatMod(RIDER_CP_MOD_ID);
            float curFlat = existing == null ? 0f : existing.getValue();
            float nextFlat = computeCommandPointFlatAdjustment(curFlat, curLeft, targetLeft);
            stat.modifyFlat(RIDER_CP_MOD_ID, nextFlat);
        } catch (RuntimeException ignored) {}
    }

    /**
     * Bidirectional tactical order sync. Host: applies rider deltas to its authoritative task manager and
     * broadcasts the authoritative order set whenever it changes. Rider: sends local changes to the Host and
     * applies authoritative snapshots from the Host.
     */
    private void recordOrderAttribution(LiveCombatController c, String peer, String order) {
        orderAttributionSerial++;
        String serial = Long.toString(orderAttributionSerial);
        orderAttributionHistory.put(serial, peer + "|" + order);
        while (orderAttributionHistory.size() > 32) {
            orderAttributionHistory.remove(orderAttributionHistory.keySet().iterator().next());
        }
        emitOrderAttribution(c, peer, order, serial);
    }

    private static void emitOrderAttribution(LiveCombatController c, String peer, String order, String serial) {
        // Each authoritative order change has its own serial; repeated snapshots are filtered by the receiver.
        c.attributeDistinct(CombatAttribution.Action.TACTICAL_ORDER, peer,
                CombatAttribution.orderName(order), "orders", serial + "|" + order);
    }

    private void recordOrderChanges(LiveCombatController c, String peer, Map<String, String> before,
                                    Map<String, String> after, Set<String> only, ShipKeyLookup lookup) {
        Set<String> grouped = new LinkedHashSet<String>();
        Set<String> keys = changedOrderKeys(before, after);
        for (String k : keys) {
            if (only != null && !only.contains(k)) continue;
            String value = after.containsKey(k) ? after.get(k) : "";
            if (value.isEmpty()) {
                ShipAPI ship = null;
                try { ship = lookup == null ? null : lookup.shipForKey(k); } catch (RuntimeException e) { log.warn("Multiplayer: could not read ship for tactical order attribution", e); }
                if (ship == null || !ship.isAlive() || ship.isHulk()) continue;
            }
            grouped.add(value);
        }
        for (String order : grouped) recordOrderAttribution(c, peer, order);
    }

    private void receiveOrderAttribution(LiveCombatController c, MultiplayerMessage m) {
        String raw = m.get("orderAttribution");
        if (raw == null) return;
        long latest = m.getLong("orderAttributionSeq", 0L);
        if (receivedOrderAttributionSerial < 0L) {
            // The first snapshot establishes the baseline for a player entering the battle.
            receivedOrderAttributionSerial = latest;
            return;
        }
        if (latest < receivedOrderAttributionSerial) return;
        Map<String, String> history = decodeOrders(raw);
        int processed = 0;
        for (Map.Entry<String, String> e : history.entrySet()) {
            if (++processed > 32) break;
            long serial;
            try { serial = Long.parseLong(e.getKey()); }
            catch (NumberFormatException ex) { continue; }
            if (serial <= receivedOrderAttributionSerial || serial > latest) continue;
            int bar = e.getValue().indexOf('|');
            if (bar <= 0) continue;
            String peer = e.getValue().substring(0, bar);
            String order = e.getValue().substring(bar + 1);
            emitOrderAttribution(c, peer, order, Long.toString(serial));
        }
        receivedOrderAttributionSerial = latest;
    }

    public void syncOrders(CombatEngineAPI engine, LiveCombatController c, MultiplayerSession session,
                           ShipKeyLookup lookup, Set<String> pilotedKeys, long now) {
        if (engine == null || c == null || session == null || !session.isLinked() || c.isPvp()) return;
        boolean host = session.isHostSide();
        boolean rider = localIsRider();
        if (!host && !rider) { drainOrdersInbox(); return; }
        String me = session.getLocalPeerId();
        Set<String> riders = riderPeers(session);
        Map<String, String> local = captureOrders(engine, lookup);
        boolean fa = fullAssault(engine);
        List<MultiplayerMessage> msgs;
        msgs = drainOrdersInbox();

        if (host) {
            if (lastOrders != null) {
                recordOrderChanges(c, me, lastOrders, local, null, lookup);
                if (fa != lastFullAssault) {
                    recordOrderAttribution(c, me, fa ? "FULL_ASSAULT_ON|none" : "FULL_ASSAULT_OFF|none");
                }
            }
            boolean changedByRider = false;
            for (MultiplayerMessage m : msgs) {
                String from = m.get("from", "");
                if (!"delta".equals(m.get("kind", "")) || !riders.contains(from)) continue;
                riderOrderSeqSeen.put(from, Long.valueOf(m.getLong("seq", 0L)));
                Map<String, String> delta = decodeOrders(m.get("o", ""));
                Map<String, String> beforeRider = captureOrders(engine, lookup);
                int n = applyOrders(engine, delta, lookup, pilotedKeys);
                recordOrderChanges(c, from, beforeRider, captureOrders(engine, lookup), delta.keySet(), lookup);
                boolean rfa = "1".equals(m.get("fa", fa ? "1" : "0"));
                if (rfa != fa) {
                    setFullAssault(engine, rfa);
                    fa = rfa;
                    if (fullAssault(engine) == rfa) {
                        recordOrderAttribution(c, from, rfa ? "FULL_ASSAULT_ON|none" : "FULL_ASSAULT_OFF|none");
                    }
                }
                changedByRider = true;
                log.info("Multiplayer: combat orders_recv | battleId=" + c.getBattleId() + " from=" + from
                        + " ships=" + delta.size() + " applied=" + n + " fullAssault=" + fa);
            }
            if (changedByRider) local = captureOrders(engine, lookup);
            int hostCp = readCommandPointsLeft(engine);
            boolean cpChanged = hostCp >= 0 && hostCp != lastHostCpSent;
            boolean changed = lastOrders == null || !changedOrderKeys(lastOrders, local).isEmpty() || fa != lastFullAssault || cpChanged;
            if (changed || changedByRider || now - lastOrderSentMs >= 1500L) {
                if (changed) orderRev++;
                lastOrders = local;
                lastFullAssault = fa;
                lastHostCpSent = hostCp;
                lastOrderSentMs = now;
                MultiplayerMessage snapMsg = CombatProtocol.msg(CB_ORDERS, c.getBattleId()).put("from", me).put("kind", "snap")
                        .put("rev", orderRev).put("fa", fa).put("o", encodeOrders(local))
                        .put("acks", encodeOrders(ackStrings()));
                if (hostCp >= 0) snapMsg.put("cp", hostCp);
                CombatProtocol.addOrderAttribution(snapMsg, orderAttributionSerial, encodeOrders(orderAttributionHistory));
                session.send(snapMsg);
                if (changed) {
                    log.info("Multiplayer: combat orders_sync | battleId=" + c.getBattleId() + " authority rev="
                            + orderRev + " assignments=" + local.size() + " fullAssault=" + fa);
                }
            }
            return;
        }

        // Rider.
        if (!riderCpSyncedFromHost && readCommandPointsLeft(engine) == 0) {
            applyCommandPoints(engine, 5);
        }
        boolean appliedSnap = false;
        for (MultiplayerMessage m : msgs) {
            if (!"snap".equals(m.get("kind", ""))) continue;
            if (!MultiplayerSession.HOST_PEER_ID.equals(m.get("from", ""))) continue;
            long rev = m.getLong("rev", 0L);
            if (rev <= lastAppliedOrderRev) continue;
            lastAppliedOrderRev = rev;
            receiveOrderAttribution(c, m);
            int hostCp = m.getInt("cp", -1);
            if (hostCp >= 0) {
                riderCpSyncedFromHost = true;
                applyCommandPoints(engine, hostCp);
            }
            Map<String, String> snap = decodeOrders(m.get("o", ""));
            // Keep local edits the Host has not answered yet.
            Map<String, String> apply = new LinkedHashMap<String, String>();
            Set<String> all = new LinkedHashSet<String>(snap.keySet());
            if (lastOrders != null) all.addAll(lastOrders.keySet());
            for (String k : all) {
                if (pendingOrderSeqByShip.containsKey(k)) continue;
                String v = snap.containsKey(k) ? snap.get(k) : "";
                String cur = local.containsKey(k) ? local.get(k) : "";
                if (!v.equals(cur)) apply.put(k, v);
            }
            int n = applyOrders(engine, apply, lookup, pilotedKeys);
            boolean sfa = "1".equals(m.get("fa", "0"));
            if (!pendingFullAssault) setFullAssault(engine, sfa);
            if (n > 0) {
                log.info("Multiplayer: combat orders_sync | battleId=" + c.getBattleId() + " from=host rev=" + rev
                        + " applied=" + n);
            }
            appliedSnap = true;
            Map<String, String> acks = decodeOrders(m.get("acks", ""));
            String myAck = acks.get(me);
            if (myAck != null) {
                long ackSeq = Long.parseLong(myAck.trim().isEmpty() ? "0" : myAck.trim());
                List<String> acked = new ArrayList<String>();
                for (Map.Entry<String, Long> pe : pendingOrderSeqByShip.entrySet()) {
                    if (pe.getValue().longValue() <= ackSeq) acked.add(pe.getKey());
                }
                for (String k : acked) pendingOrderSeqByShip.remove(k);
                if (pendingFullAssault && orderSeq <= ackSeq) pendingFullAssault = false;
                if (!acked.isEmpty()) {
                    Map<String, String> fix = new LinkedHashMap<String, String>();
                    Map<String, String> nowLocal = captureOrders(engine, lookup);
                    for (String k : acked) {
                        String want = snap.containsKey(k) ? snap.get(k) : "";
                        String cur = nowLocal.containsKey(k) ? nowLocal.get(k) : "";
                        if (!want.equals(cur)) fix.put(k, want);
                    }
                    applyOrders(engine, fix, lookup, pilotedKeys);
                }
            }
        if (appliedSnap) {
            local = captureOrders(engine, lookup);
            fa = fullAssault(engine);
            if (lastOrders == null) lastOrders = new LinkedHashMap<String, String>();
            // Treat the post-apply state as baseline, but keep pending local edits visible as changes? No:
            // baseline becomes current local state.
            lastOrders = local;
            lastFullAssault = fa;
            return;
        }
        if (lastOrders == null) {
            lastOrders = local;
            lastFullAssault = fa;
            return;
        }
        Set<String> changed = changedOrderKeys(lastOrders, local);
        boolean faChanged = fa != lastFullAssault;
        if (changed.isEmpty() && !faChanged) return;
        Map<String, String> delta = new LinkedHashMap<String, String>();
        orderSeq++;
        for (String k : changed) {
            if (pilotedKeys != null && pilotedKeys.contains(k)) continue;
            delta.put(k, local.containsKey(k) ? local.get(k) : "");
            pendingOrderSeqByShip.put(k, Long.valueOf(orderSeq));
        }
        if (faChanged) pendingFullAssault = true;
        lastOrders = local;
        lastFullAssault = fa;
        if (delta.isEmpty() && !faChanged) return;
        session.send(CombatProtocol.msg(CB_ORDERS, c.getBattleId()).put("from", me).put("kind", "delta")
                .put("seq", orderSeq).put("fa", fa).put("o", encodeOrders(delta)));
        log.info("Multiplayer: combat orders_send | battleId=" + c.getBattleId() + " to=host ships=" + delta.size()
                + " fullAssault=" + fa);
    }
}
}
