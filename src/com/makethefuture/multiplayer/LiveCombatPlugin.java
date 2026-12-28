package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;
import org.lwjgl.input.Keyboard;
import com.fs.starfarer.api.combat.ViewportAPI;
import org.lwjgl.util.vector.Vector2f;

import com.makethefuture.multiplayer.combat.CombatAttribution;
import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.CombatProtocol.RosterShip;
import com.makethefuture.multiplayer.net.CombatProtocol.ShipState;
import com.makethefuture.multiplayer.net.CombatProtocol.Participant;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.combat.BaseEveryFrameCombatPlugin;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatFleetManagerAPI;
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin;
import com.fs.starfarer.api.combat.ShipAIConfig;
import com.fs.starfarer.api.combat.ShipAIPlugin;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.combat.ShipwideAIFlags;
import com.fs.starfarer.api.ui.CustomPanelAPI;
import com.fs.starfarer.api.ui.TooltipMakerAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.input.InputEventAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.6.0: runs inside a live battle fought together in real time.
 *
 * Every frame it sends the state of the ships this game controls (your own ships, and the computer
 * ships if this game runs the battle authority), and applies the partner's latest ship states to the
 * matching ships on this screen: position, facing, speed, hull, armor, flux, shields, venting,
 * weapon fire and ship system.
 *
 * If the partner leaves or the connection ends, ships that were following the partner's updates are
 * given back to the local computer, so the battle keeps running normally.
 */
public final class LiveCombatPlugin extends BaseEveryFrameCombatPlugin {
    private static final Logger log = Global.getLogger(LiveCombatPlugin.class);

    private CombatEngineAPI engine;
    private long lastSentMs = 0;
    private boolean active = false;
    private boolean released = false;
    private boolean announced = false;
    private final Map<String, ShipAPI> byKey = new LinkedHashMap<String, ShipAPI>();
    private final Map<ShipAPI, String> keys = new IdentityHashMap<ShipAPI, String>();
    private final Set<ShipAPI> remoteControlled = java.util.Collections.newSetFromMap(new IdentityHashMap<ShipAPI, Boolean>());
    /** Ship keys already handed back to native AI after a peer departed/disconnected so stale packets never re-trap them. */
    private final Set<String> releasedPeerShipKeys = new HashSet<String>();
    private final Set<String> spawnedPartner = new HashSet<String>();
    private final Set<String> deployedLocalKeys = new HashSet<String>();
    private final Map<String, ShipState> lastSentLocalState = new LinkedHashMap<String, ShipState>();
    private final Map<String, Integer> missingLocalBroadcastsLeft = new LinkedHashMap<String, Integer>();
    private final Map<String, ShipState> missingLocalTerminalStates = new LinkedHashMap<String, ShipState>();
    private final Map<String, Long> mirroredFighterLastSeenMs = new LinkedHashMap<String, Long>();
    /** Per-ship 60 Hz latch for brief/instant ship system activations between 20 Hz CB_SHIPS ticks. */
    private final Set<String> latchedSystemActiveKeys = new HashSet<String>();
    private final Map<String, String> latchedFiringBitsByKey = new LinkedHashMap<String, String>();
    private long lastBlockedTransferNoticeMs = 0L;
    private ShipAPI lastObservedPlayerShip = null;
    private final Map<ShipAPI, Integer> mirroredSide0Dp = new IdentityHashMap<ShipAPI, Integer>();
    private String lastSentMapSig = "";
    private long lastMapSentMs = 0L;
    private boolean initialScanDone = false;
    private boolean sentEnd = false;
    private boolean sentFinalShipState = false;
    private boolean concedeEnded = false;
    private boolean pvpOpponentHasDeployed = false;
    private boolean prematureEndGuardActive = false;
    private final ClaimVictorySync claimVictory = new ClaimVictorySync();
    private final LiveCombatController.Sender claimSender = new LiveCombatController.Sender() {
        @Override public void send(MultiplayerMessage m) { MultiplayerSession.get().send(m); }
    };
    private int nextKey = 0;
    private int lastLoggedRosterSentCount = -1;
    private boolean loggedFirstMirrorSpawn = false;
    private CustomPanelAPI concedePanel = null;
    private UIPanelAPI concedeParent = null;

    /**
     * 0.7.6: Clean no-op ShipAIPlugin for remotely mirrored ships so Starsector never sees a null AI
     * and never renders the disconnected red lightning bolt icon on partner/opponent ships.
     */
    public static final class RemoteMirrorShipAI implements ShipAIPlugin {
        private final ShipwideAIFlags flags = new ShipwideAIFlags();
        private final ShipAIConfig config = new ShipAIConfig();
        @Override public void setDoNotFireDelay(float amount) {}
        @Override public void forceCircumstanceEvaluation() {}
        @Override public void advance(float amount) {}
        @Override public boolean needsRefit() { return false; }
        @Override public ShipwideAIFlags getAIFlags() { return flags; }
        @Override public void cancelCurrentManeuver() {}
        @Override public ShipAIConfig getConfig() { return config; }
        @Override public void setTargetOverride(ShipAPI ship) {}
    }

    @Override
    public void init(CombatEngineAPI engine) {
        this.engine = engine;
        activePlugin = this;
        LiveCombatController c = LiveCombatController.get();
        this.active = engine != null && engine.isInCampaign() && !engine.isSimulation() && !engine.isMission()
                && MultiplayerSession.get().isLinked();
        if (this.active && c != null) {
            c.markBattleScreenActive();
        }
    }

    /** Pure: deterministic canonical key for a ship with a FleetMember ID. */
    public static String deterministicMemberKey(String rawId, boolean isPvp, boolean isAuthority,
                                                boolean isLocalOwn, int ownerSide,
                                                String localPeerId, String mappedEnemyKey) {
        if (rawId == null || rawId.isEmpty()) return null;
        if (isLocalOwn && localPeerId != null && !localPeerId.isEmpty()) {
            return localPeerId + "_" + rawId;
        }
        if (!isPvp && ownerSide == 1) {
            if (!isAuthority && mappedEnemyKey != null && !mappedEnemyKey.isEmpty()) {
                return mappedEnemyKey;
            }
            return rawId.startsWith("e_") ? rawId : ("e_" + rawId);
        }
        if (!isPvp && ownerSide == 0 && !isLocalOwn) {
            return rawId.startsWith("a_") ? rawId : ("a_" + rawId);
        }
        return rawId;
    }

    /** Pure: deterministic canonical key for a station child module. */
    public static String deterministicModuleKey(String parentKey, String slotId) {
        String p = (parentKey == null || parentKey.isEmpty()) ? "station" : parentKey;
        String sl = (slotId == null || slotId.isEmpty()) ? "0" : slotId;
        return p + ":m:" + sl;
    }

    private static LiveCombatPlugin activePlugin;

    /** Ship key used by the live battle sync, or null when this battle has no live sync plugin. */
    public static String lookupShipKey(ShipAPI s) {
        LiveCombatPlugin p = activePlugin;
        if (p == null || s == null) return null;
        try {
            return p.keyOf(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private final RiderCombatParity.ShipKeyLookup parityLookup = new RiderCombatParity.ShipKeyLookup() {
        @Override public String keyOfShip(ShipAPI s) { return s == null ? null : keyOf(s); }
        @Override public ShipAPI shipForKey(String key) { return key == null ? null : byKey.get(key); }
        @Override public boolean isPilotedByLocalPlayer(String key) {
            ShipAPI p = engine == null ? null : engine.getPlayerShip();
            return p != null && key != null && key.equals(keyOf(p));
        }
    };
    private final Set<ShipAPI> riderTakeoverShips = java.util.Collections.newSetFromMap(new IdentityHashMap<ShipAPI, Boolean>());
    private final Set<ShipAPI> pilotForcedRemote = java.util.Collections.newSetFromMap(new IdentityHashMap<ShipAPI, Boolean>());
    private final Map<ShipAPI, PersonAPI> originalCaptainsBeforeHostMirror = new IdentityHashMap<ShipAPI, PersonAPI>();
    private PersonAPI cachedHostCommanderPerson = null;
    private String cachedHostCommanderKey = "";
    private ShipAPI lastRiderPilotedShip = null;
    /** True once the local player has piloted a real (non-shuttle, non-remote-mirror) ship in this battle. */
    private boolean localPlayerControlledRealShip = false;

    private boolean parityActive(LiveCombatController c, MultiplayerSession session) {
        return c != null && session != null && session.isLinked() && !c.isPvp()
                && (session.isHostSide() || RiderCombatParity.localIsRider());
    }

    private String hostFlagshipId() {
        try {
            FleetMemberAPI f = Global.getSector().getPlayerFleet().getFlagship();
            return f == null || f.getId() == null ? "" : f.getId();
        } catch (RuntimeException e) {
            return "";
        }
    }

    /**
     * Rider Combat Parity frame: seed default pilots, exchange CB_PILOT / CB_ORDERS, keep piloting ownership
     * consistent with ship-state replication, and revert a rider whose takeover the Host rejected.
     */
    private void advanceRiderCombatParity(LiveCombatController c, MultiplayerSession session) {
        if (!parityActive(c, session) || engine == null) return;
        try {
            RiderCombatParity parity = RiderCombatParity.get();
            parity.resetForBattle(c.getBattleId());
            parity.seedDefaultPilots(session, session.isHostSide() ? hostFlagshipId() : "");
            parity.observeRemotePlayerFlags(c.getPartnerShips(), new java.util.function.Function<String, String>() {
                @Override public String apply(String key) { return c.getPartnerShipSender(key); }
            });
            long now = System.currentTimeMillis();
            boolean shuttle = engine.getShipPlayerIsTransferringCommandFrom() != null
                    || engine.getShipPlayerIsTransferringCommandTo() != null
                    || (engine.getPlayerShip() != null && engine.getPlayerShip().isShuttlePod());
            boolean dialogOpen = engine.getCombatUI() != null && engine.getCombatUI().isShowingDeploymentDialog();
            ShipAPI curr = engine.getPlayerShip();
            if (!shuttle && !dialogOpen) {
                String k = (curr != null && curr.isAlive() && !curr.isHulk()) ? keyOf(curr) : "";
                parity.noteLocalPilotedShip(c, session, k, now);
            }
            Set<String> rejected = parity.processPilotMessages(c, session, parityLookup);
            reconcilePilotOwnership(c, session, parity);
            if (RiderCombatParity.localIsRider() && !rejected.isEmpty() && curr != null && rejected.contains(keyOf(curr))) {
                revertRejectedRiderTakeover(c, curr);
            }
            ShipAPI transferTo = engine.getShipPlayerIsTransferringCommandTo();
            if (transferTo != null && transferTo != engine.getPlayerShip()) {
                String tk = keyOf(transferTo);
                String tPilot = parity.effectivePilotOf(tk);
                if (!tPilot.isEmpty() && !tPilot.equals(session.getLocalPeerId()) && now - lastBlockedTransferNoticeMs >= 2500L) {
                    lastBlockedTransferNoticeMs = now;
                    String pName = session.displayNameForPeer(tPilot);
                    try { engine.getCombatUI().addMessage(0, "Multiplayer: " + RiderCombatParity.pilotedByOtherNotice(pName)); } catch (RuntimeException ignored) {}
                }
            }
            Set<String> piloted = parity.pilotedShipKeys();
            parity.syncOrders(engine, c, session, parityLookup, piloted, now);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: rider combat parity error", e);
        }
    }

    private void flushAttributionNotices(LiveCombatController c) {
        if (engine == null || c == null) return;
        try {
            if (engine.getCombatUI() == null) return;
            for (String notice : c.drainAttributionNotices()) {
                engine.getCombatUI().addMessage(0, notice);
            }
        } catch (RuntimeException ex) {
            log.debug("Multiplayer: could not display combat action notice", ex);
        }
    }

    private String attributionTransferBattle = null;
    private String attributionLocalShip = null;

    private void observeIndependentLocalTransfer(LiveCombatController c, ShipAPI curr, boolean shuttleActive) {
        if (c == null || !c.isInLiveBattle() || shuttleActive) return;
        MultiplayerSession session = MultiplayerSession.get();
        if (session == null || !session.isLinked() || parityActive(c, session)) return;
        if (curr == null || curr.isShuttlePod() || !curr.isAlive() || curr.isHulk() || remoteControlled.contains(curr)) return;
        String battle = c.getBattleId();
        if (battle == null ? attributionTransferBattle != null : !battle.equals(attributionTransferBattle)) {
            attributionTransferBattle = battle;
            attributionLocalShip = null;
        }
        String key = keyOf(curr);
        if (key == null || key.isEmpty()) return;
        String previous = attributionLocalShip;
        attributionLocalShip = key;
        if (previous != null && !previous.equals(key)) {
            String me = c.attributionLocalPeer();
            c.attributeDistinct(CombatAttribution.Action.SHIP_TRANSFER, me,
                    curr.getName() == null ? "" : curr.getName(), "transfer|" + me, key);
        }
    }

    private void reconcilePilotOwnership(LiveCombatController c, MultiplayerSession session, RiderCombatParity parity) {
        String me = session.getLocalPeerId();
        ShipAPI player = engine.getPlayerShip();
        for (ShipAPI s : new ArrayList<ShipAPI>(engine.getShips())) {
            if (s == null || s.isFighter() || s.isShuttlePod() || s.getParentStation() != null) continue;
            if (s.getOwner() != 0) continue;
            String k = keyOf(s);
            String pilot = parity.effectivePilotOf(k);
            if (s == player) {
                if (riderTakeoverShips.contains(s) || pilotForcedRemote.contains(s)) {
                    remoteControlled.remove(s);
                    pilotForcedRemote.remove(s);
                    releaseMirroredShipForLocalControl(s);
                }
                restoreOriginalCaptainIfHostMirrored(s);
                continue;
            }
            if (!session.isHostSide()) {
                syncHostCommanderPortrait(s, pilot, c, parity);
            }
            if (!pilot.isEmpty() && !pilot.equals(me)) {
                // Another player pilots this ship: follow that player's ship states and block Tab -> click ship -> X shuttle transfer.
                try { s.setInvalidTransferCommandTarget(true); } catch (RuntimeException ignored) {}
                if (!remoteControlled.contains(s)) {
                    remoteControlled.add(s);
                    pilotForcedRemote.add(s);
                }
                installRemoteMirrorAi(s);
            } else if (pilot.equals(me)) {
                try { s.setInvalidTransferCommandTarget(false); } catch (RuntimeException ignored) {}
                if (remoteControlled.contains(s)) {
                    remoteControlled.remove(s);
                    releaseMirroredShipForLocalControl(s);
                }
            } else if (pilotForcedRemote.contains(s)) {
                try { s.setInvalidTransferCommandTarget(false); } catch (RuntimeException ignored) {}
                // Pilot left: the ship goes back to its normal owner.
                pilotForcedRemote.remove(s);
                if (spawnedPartner.contains(k)) {
                    remoteControlled.add(s);
                    installRemoteMirrorAi(s);
                } else {
                    remoteControlled.remove(s);
                    releaseMirroredShipForLocalControl(s);
                }
            } else if (riderTakeoverShips.contains(s) && spawnedPartner.contains(k)) {
                // Rider left a Host-fleet ship it had taken over: back to the Host's mirrored AI ship.
                riderTakeoverShips.remove(s);
                remoteControlled.add(s);
                installRemoteMirrorAi(s);
            }
        }
    }

    /** Clears mirror-mode weapon locks, hull death guard, and malfunction suppression when local control takes over a ship. */
    private void releaseMirroredShipForLocalControl(ShipAPI s) {
        if (s == null) return;
        try {
            MirrorShipConditionSync.clearSpuriousMalfunctionSuppression(s);
            MirrorShipConditionSync.clearMirrorHullDeathGuard(s);
            if (s.getAllWeapons() != null) {
                for (com.fs.starfarer.api.combat.WeaponAPI w : s.getAllWeapons()) {
                    if (w != null) {
                        w.setSuspendAutomaticTurning(false);
                        w.setForceNoFireOneFrame(false);
                    }
                }
            }
            s.setHoldFire(false);
            s.setHoldFireOneFrame(false);
            s.setControlsLocked(false);
            if (s.getShipAI() instanceof RemoteMirrorShipAI) {
                s.resetDefaultAI();
            }
        } catch (RuntimeException ignored) {}
    }

    private PersonAPI resolveHostCommanderPerson(LiveCombatController c, RiderCombatParity parity) {
        String name = parity == null ? "" : parity.getHostCommanderName();
        String portrait = parity == null ? "" : parity.getHostCommanderPortrait();
        if ((name == null || name.isEmpty()) && (portrait == null || portrait.isEmpty()) && c != null) {
            try {
                for (RosterShip rs : c.getPartnerRoster()) {
                    if (rs != null && rs.flagship && rs.key != null && rs.key.startsWith(MultiplayerSession.HOST_PEER_ID + "_")) {
                        if (rs.officerName != null && !rs.officerName.isEmpty()) name = rs.officerName;
                        if (rs.officerPortrait != null && !rs.officerPortrait.isEmpty()) portrait = rs.officerPortrait;
                        break;
                    }
                }
            } catch (RuntimeException ignored) {}
        }
        if ((name == null || name.isEmpty()) && (portrait == null || portrait.isEmpty())) return cachedHostCommanderPerson;
        String key = (name == null ? "" : name) + "|" + (portrait == null ? "" : portrait);
        if (!key.equals(cachedHostCommanderKey) || cachedHostCommanderPerson == null) {
            PersonAPI built = MirrorShipGameAdapter.buildCommanderPerson(name, portrait);
            if (built != null) {
                cachedHostCommanderPerson = built;
                cachedHostCommanderKey = key;
            }
        }
        HumanPortraitBadgeController.markCombatHost(cachedHostCommanderPerson);
        return cachedHostCommanderPerson;
    }

    private void syncHostCommanderPortrait(ShipAPI s, String pilot, LiveCombatController c, RiderCombatParity parity) {
        if (s == null) return;
        try {
            if (MultiplayerSession.HOST_PEER_ID.equals(pilot)) {
                PersonAPI hostPerson = resolveHostCommanderPerson(c, parity);
                if (hostPerson == null) return;
                if (!originalCaptainsBeforeHostMirror.containsKey(s)) {
                    originalCaptainsBeforeHostMirror.put(s, s.getCaptain());
                }
                if (s.getCaptain() != hostPerson) {
                    s.setCaptain(hostPerson);
                }
                FleetMemberAPI fm = s.getFleetMember();
                if (fm != null && fm.getCaptain() != hostPerson) {
                    fm.setCaptain(hostPerson);
                }
            } else {
                restoreOriginalCaptainIfHostMirrored(s);
            }
        } catch (RuntimeException ignored) {}
    }

    private void restoreOriginalCaptainIfHostMirrored(ShipAPI s) {
        if (s == null || !originalCaptainsBeforeHostMirror.containsKey(s)) return;
        try {
            PersonAPI orig = originalCaptainsBeforeHostMirror.remove(s);
            s.setCaptain(orig);
            FleetMemberAPI fm = s.getFleetMember();
            if (fm != null) fm.setCaptain(orig);
        } catch (RuntimeException ignored) {}
    }

    private void revertRejectedRiderTakeover(LiveCombatController c, ShipAPI curr) {
        log.info("Multiplayer: combat command_transfer | battleId=" + c.getBattleId()
                + " Host rejected takeover of " + curr.getName() + "; returning control");
        riderTakeoverShips.remove(curr);
        ShipAPI back = null;
        if (lastRiderPilotedShip != null && lastRiderPilotedShip != curr && lastRiderPilotedShip.isAlive()
                && !lastRiderPilotedShip.isHulk() && engine.getShips().contains(lastRiderPilotedShip)) {
            back = lastRiderPilotedShip;
        }
        if (back == null) {
            for (ShipAPI s : engine.getShips()) {
                if (s == null || s == curr || s.getOwner() != 0 || s.isFighter() || s.isShuttlePod()) continue;
                if (!s.isAlive() || s.isHulk() || !isOwnShip(s) || remoteControlled.contains(s)) continue;
                back = s;
                break;
            }
        }
        if (spawnedPartner.contains(keyOf(curr))) {
            remoteControlled.add(curr);
            installRemoteMirrorAi(curr);
        }
        if (back != null) {
            remoteControlled.remove(back);
            releaseMirroredShipForLocalControl(back);
            engine.setPlayerShipExternal(back);
            lastObservedPlayerShip = back;
        }
    }

    private String keyOf(ShipAPI s) {
        String k = keys.get(s);
        if (k != null) return k;
        try {
            if (s.getParentStation() != null) {
                String pk = keyOf(s.getParentStation());
                String slotId = (s.getStationSlot() != null && s.getStationSlot().getId() != null)
                        ? s.getStationSlot().getId() : Integer.toString(nextKey++);
                k = deterministicModuleKey(pk, slotId);
            } else {
                FleetMemberAPI m = s.getFleetMember();
                if (m != null && m.getId() != null && !m.getId().isEmpty()) {
                    String rawId = m.getId();
                    LiveCombatController c = LiveCombatController.get();
                    MultiplayerSession sess = MultiplayerSession.get();
                    boolean localOwn = (c.isPvp() && s.getOwner() == 0 && !remoteControlled.contains(s))
                            || (s.getOwner() == 0 && !remoteControlled.contains(s)
                                && (isOwnShip(s) || (s == engine.getPlayerShip() && !riderTakeoverShips.contains(s) && !isPartnerFleetShip(s))));
                    int effOwner = (s.getOwner() == 1 || s.getOriginalOwner() == 1) ? 1 : s.getOwner();
                    String mapped = (!c.isPvp() && effOwner == 1 && !c.isAuthority())
                            ? LiveCombatGame.canonicalEnemyKeyFor(rawId) : null;
                    k = deterministicMemberKey(rawId, c.isPvp(), c.isAuthority(), localOwn, effOwner,
                            sess != null ? sess.getLocalPeerId() : "", mapped);
                } else if (s.isFighter()) {
                    MultiplayerSession sess = MultiplayerSession.get();
                    String pfx = (sess != null && !sess.getLocalPeerId().isEmpty()) ? sess.getLocalPeerId() : "l";
                    String wid = (s.getHullSpec() != null && s.getHullSpec().getHullId() != null)
                            ? s.getHullSpec().getHullId() : "ftr";
                    k = "f_" + pfx + "_" + s.getOwner() + "_" + wid + "_" + (nextKey++);
                } else {
                    int effOwner = (s.getOwner() == 1 || s.getOriginalOwner() == 1) ? 1 : s.getOwner();
                    String hid = (s.getHullSpec() != null && s.getHullSpec().getHullId() != null)
                            ? s.getHullSpec().getHullId() : "ship";
                    LiveCombatController c = LiveCombatController.get();
                    if (c != null && !c.isPvp() && effOwner == 1) {
                        k = "e_d_" + hid + "_" + (nextKey++);
                    } else {
                        MultiplayerSession sess = MultiplayerSession.get();
                        String pfx = (sess != null && !sess.getLocalPeerId().isEmpty()) ? sess.getLocalPeerId() : "l";
                        k = "d_" + pfx + "_" + effOwner + "_" + hid + "_" + (nextKey++);
                    }
                }
            }
        } catch (RuntimeException e) {
            k = null;
        }
        if (k == null) k = "s" + (nextKey++);
        keys.put(s, k);
        if (!byKey.containsKey(k)) byKey.put(k, s);
        return k;
    }

    /** True when this client's combat map is rotated 180 degrees relative to the Authority frame (PvP Team 1). */
    private boolean needsPvpFrameRotation(LiveCombatController c) {
        return c != null && CombatProtocol.shouldRotatePvpFrame(c.isPvp(), c.getLocalSide());
    }

    /** Side of a ship as seen by the battle authority (0 player side, 1 enemy side). */
    private int authoritySide(ShipAPI s, LiveCombatController c) {
        int owner = s.getOwner();
        if (owner != 0 && owner != 1) return owner;
        if (needsPvpFrameRotation(c)) return owner == 0 ? 1 : 0;
        return owner;
    }

    private ShipState capture(ShipAPI s, LiveCombatController c) {
        ShipState raw = MirrorShipCapture.captureShipState(s, keyOf(s), authoritySide(s, c), s == engine.getPlayerShip());
        try {
            ShipAPI tgt = s.getShipTarget();
            if (tgt != null) {
                raw.targetKey = keyOf(tgt);
            }
        } catch (RuntimeException ignored) {}
        return CombatProtocol.transformPvpState(raw, needsPvpFrameRotation(c));
    }

    /**
     * Pure (Vanilla Combat Parity): resolves whether a fighter is locally authoritative.
     * A fighter ALWAYS inherits authority from its source carrier so a Co-op Host never echoes
     * a Joiner/Rider carrier's fighters back in an echo loop, and a Joiner always owns its own
     * carrier's launched wings even when fighter.getFleetMember() is null.
     */
    public static boolean isFighterLocallyControlled(boolean isRemoteControlled,
                                                     boolean hasSourceCarrier,
                                                     boolean sourceCarrierRemoteControlled,
                                                     boolean sourceCarrierLocallyControlled,
                                                     boolean fallbackLocallyControlled) {
        if (isRemoteControlled) return false;
        if (hasSourceCarrier) {
            if (sourceCarrierRemoteControlled) return false;
            return sourceCarrierLocallyControlled;
        }
        return fallbackLocallyControlled;
    }

    private static ShipAPI resolveFighterSourceShip(ShipAPI fighter) {
        if (fighter == null || !fighter.isFighter()) return null;
        try {
            com.fs.starfarer.api.combat.FighterWingAPI wing = fighter.getWing();
            if (wing == null) return null;
            ShipAPI src = wing.getSourceShip();
            if (src != null) return src;
            com.fs.starfarer.api.combat.FighterLaunchBayAPI bay = wing.getSource();
            return bay != null ? bay.getShip() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** True if this game decides what this ship does (so it sends it). */
    private boolean locallyControlled(ShipAPI s, LiveCombatController c) {
        if (remoteControlled.contains(s)) return false;
        if (s.isFighter()) {
            ShipAPI carrier = resolveFighterSourceShip(s);
            if (carrier != null && carrier != s) {
                boolean carrierRemote = remoteControlled.contains(carrier);
                boolean carrierLocal = !carrierRemote && locallyControlled(carrier, c);
                return isFighterLocallyControlled(false, true, carrierRemote, carrierLocal, false);
            }
        }
        try {
            MultiplayerSession ps = MultiplayerSession.get();
            if (parityActive(c, ps) && !s.isFighter()) {
                String pilot = RiderCombatParity.get().effectivePilotOf(keyOf(s));
                if (!pilot.isEmpty()) return pilot.equals(ps.getLocalPeerId());
            }
        } catch (RuntimeException ignored) {}
        if (isSuppressedHostRiderShip(s)) return false;
        if (s == engine.getPlayerShip()) return true;
        int side = authoritySide(s, c);
        if (c.isPvp()) {
            // Each player controls their own side.
            return s.getOwner() == 0;
        }
        // Co-op: the authority sends computer ships and its own ships; the joiner sends only its own ships.
        if (c.isAuthority()) return true;
        return s.getOwner() == 0 && isPartnerFleetShip(s) == false && side == 0 && isOwnShip(s);
    }

    private final Set<String> ownMemberIds = new HashSet<String>();

    private boolean isOwnShip(ShipAPI s) {
        try {
            FleetMemberAPI m = s.getFleetMember();
            return m != null && ownMemberIds.contains(m.getId());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean isPartnerFleetShip(ShipAPI s) {
        String k = keys.get(s);
        return k != null && spawnedPartner.contains(k);
    }

    @Override
    public void advance(float amount, List<InputEventAPI> events) {
        if (!active || engine == null) return;
        LiveCombatController c = LiveCombatController.get();
        MultiplayerSession session = MultiplayerSession.get();
        HumanPortraitBadgeController.advanceCombat(engine, session);
        try {
            c.markBattleScreenActive();
            LiveCombatGame.ensureCoopBattleAnnouncedInCombat(session, c, engine);
            stripPartnerMirrorReserves();
            suppressHostRiderShips(session);
            broadcastHostDeployLineIfNeeded(c, session);
            suppressSyncedSideDeploymentMessages(c, session);
            boolean live = c.isInLiveBattle() || c.getPhase() == LiveCombatController.Phase.ENDED;
            if (!live && !announced) return; // partner has not joined this battle (yet)
            if (!announced) {
                announced = true;
                rememberOwnShips();
                sendRoster(c, session);
                String battleBanner;
                if (c.isPvp()) {
                    battleBanner = c.isSimulatedPvp()
                            ? "Multiplayer: Simulated PvP Battle (ships and CR will be restored afterward). Click the Concede button to give up."
                            : "Multiplayer: Real PvP Battle - fight well! Click the Concede button to give up.";
                } else {
                    String allies = c.alliedParticipantsSummary("your allies");
                    battleBanner = "Multiplayer: Fighting together with " + allies;
                }
                engine.getCombatUI().addMessage(0, battleBanner);
            }
            if (!c.isInLiveBattle() && c.getPhase() != LiveCombatController.Phase.ENDED) {
                removeConcedePanel();
                releaseRemoteShips();
                return;
            }
            boolean showingDialog = false;
            try { showingDialog = engine.isUIShowingDialog(); } catch (RuntimeException ignored) {}
            if (shouldShowConcedeButton(c.isPvp(), c.isInLiveBattle(), showingDialog, engine.isCombatOver(), concedeEnded)) {
                ensureConcedePanel();
            } else {
                removeConcedePanel();
            }
            long now = System.currentTimeMillis();
            flushAttributionNotices(c);
            if (session.isLinked() && c.isAuthority()) {
                LiveCombatGame.sendEnemyRosterIfNeeded(session, c);
                broadcastMapIfNeeded(c, session, now);
            } else if (session.isLinked() && !c.isAuthority()) {
                applySyncedObjectiveOwners(c);
            }
            if (session.isLinked()) {
                latchLocalWeaponFiring(c);
            }
            if (session.isLinked() && now - lastSentMs >= LiveCombatController.SHIP_SYNC_INTERVAL_MS) {
                sendLocalShipStates(c, session, now);
            }
            if (c.partnerLeft() || !session.isLinked()) {
                releaseRemoteShips();
            } else {
                if (c.isPvp()) {
                    handlePvpConcedeInput(events, c);
                    suppressAutoDeployedEnemies();
                    if (hasRemoteControlledOnSide1()) pvpOpponentHasDeployed = true;
                } else if (!c.isAuthority()) {
                    suppressUnmatchedJoinerEnemies(c);
                }
                updatePrematureCombatEndGuard(c);
                if (session.isLinked() && c.isInLiveBattle() && remoteRosterMissing(c, session)
                        && now - lastRosterSentMs >= 1000L) {
                    sendRoster(c, session);
                }
                releaseRemoteShipsForDisconnectedPeers(c, session);
                        spawnPartnerShipsIfNeeded(c);
                placeRiderAtBottomEdge(c, amount);
                applyPartnerShips(c);
                ensureLocalPlayerShipControl(c);
                advanceRiderCombatParity(c, session);
                reconcilePartnerDpCompensation();
                updateDpStatusHud(c);
            }
            if (!c.isPvp() && session.isLinked() && !c.partnerLeft()) {
                advanceClaimVictory(c, session, now);
            }
            if (claimVictory.isAuthorityClaimSent()) sentEnd = true;
            if (shouldFlushFinalShipStates(engine.isCombatOver(), sentFinalShipState, session.isLinked(), c.isInLiveBattle())) {
                sentFinalShipState = true;
                sendLocalShipStates(c, session, now);
            }
            if (shouldBroadcastCombatEnd(engine.isCombatOver(), sentEnd, c.isAuthority(), session.isLinked(), c.getPhase())) {
                sentEnd = true;
                CombatProtocol.Aftermath af = captureAftermath(c);
                session.send(CombatProtocol.endMessage(c.getBattleId(), af));
            }
            if (!c.isAuthority() && !concedeEnded && !c.isPvp()
                    && ClaimVictorySync.isClaimedEnd(c.getEndMessage())) {
                concedeEnded = true;
                claimVictory.restore(engine, true);
                try { engine.setDoNotEndCombat(false); } catch (RuntimeException ex) { log.warn("Multiplayer: could not release combat-end guard after Claim Victory", ex); }
                if (!claimVictory.finishClaimed(engine)) engine.endCombat(0f);
            }
            flushAttributionNotices(c);
            if (!c.isAuthority() && !concedeEnded && !engine.isCombatOver()
                    && (c.getPhase() == LiveCombatController.Phase.ENDED || c.getEndMessage() != null)) {
                concedeEnded = true;
                try {
                    if (engine.getCombatUI() != null) engine.getCombatUI().addMessage(0, "Multiplayer: Battle ended.");
                } catch (RuntimeException ignored) {}
                try { engine.setDoNotEndCombat(false); } catch (RuntimeException ignored) {}
                engine.endCombat(0f);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: live battle sync error", e);
        }
    }

    /** Pure: true when a combat player (authority OR non-authority) should flush a final CB_SHIPS snapshot immediately. */
    public static boolean shouldFlushFinalShipStates(boolean combatOver, boolean alreadyFlushed,
                                                     boolean linked, boolean inLiveBattle) {
        return combatOver && !alreadyFlushed && linked && inLiveBattle;
    }

    /** Pure: true when a combat player is allowed to broadcast CB_END on combat exit (only battle authority; never a non-authority or early co-op leaver). */
    public static boolean shouldBroadcastCombatEnd(boolean combatOver, boolean alreadySentEnd,
                                                   boolean isAuthority, boolean linked,
                                                   LiveCombatController.Phase phase) {
        return combatOver && !alreadySentEnd && isAuthority && linked
                && phase == LiveCombatController.Phase.IN_BATTLE;
    }

    /** Flushes one final local CB_SHIPS snapshot on combat exit (including early withdrawals) without sending a premature CB_END. */
    public static void flushFinalShipStatesIfActive() {
        LiveCombatPlugin p = activePlugin;
        if (p == null) return;
        p.flushFinalShipStatesNow();
    }

    void flushFinalShipStatesNow() {
        if (!active || sentFinalShipState || engine == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        LiveCombatController c = LiveCombatController.get();
        if (session == null || !session.isLinked() || c == null || !c.isInLiveBattle()) return;
        sentFinalShipState = true;
        try {
            sendLocalShipStates(c, session, System.currentTimeMillis());
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not flush final combat ship states on exit", e);
        }
    }

    private void sendLocalShipStates(LiveCombatController c, MultiplayerSession session, long now) {
        lastSentMs = now;
        List<ShipState> out = new ArrayList<ShipState>();
        Set<String> seenLocalKeys = new HashSet<String>();
        float localDp = 0f;
        for (ShipAPI s : new ArrayList<ShipAPI>(engine.getShips())) {
            if (s == null || s.isShuttlePod() || s.getParentStation() != null || s.isStationModule()) continue;
            if (locallyControlled(s, c)) {
                String k = keyOf(s);
                seenLocalKeys.add(k);
                if (!deployedLocalKeys.contains(k)) {
                    deployedLocalKeys.add(k);
                    if (!s.isFighter() && s.isAlive() && !s.isHulk()) {
                        sendReinforcementDeploy(s, c, session);
                    }
                }
                if (!s.isFighter() && s.isAlive() && !s.isHulk() && s.getFleetMember() != null) {
                    try { localDp += Math.max(0f, s.getFleetMember().getDeploymentPointsCost()); } catch (RuntimeException ignored) { log.debug("Multiplayer: could not read local ship DP cost", ignored); }
                }
                ShipState captured = capture(s, c);
                String latched = latchedFiringBitsByKey.remove(k);
                if (latched != null && !latched.isEmpty()) {
                    captured.firingBits = MirrorShipWeaponsSync.mergeFiringBits(captured.firingBits, latched);
                    for (int wi = 0; wi < 30; wi++) {
                        if (MirrorShipConditionSync.bitAt(captured.firingBits, wi)) captured.firing |= (1 << wi);
                    }
                }
                if (latchedSystemActiveKeys.remove(k)) {
                    captured.set(CombatProtocol.F_SYSTEM, true);
                }
                lastSentLocalState.put(k, captured);
                out.add(captured);
            }
        }
        // Replicate terminal destruction/disabled/retreat for any previously-deployed local ship that disappeared from engine.getShips().
        appendMissingLocalTerminalStates(c, seenLocalKeys, out);
        int myDpUsed = Math.round(localDp);
        c.updateLocalDpUsed(myDpUsed);
        initialScanDone = true;
        for (com.makethefuture.multiplayer.net.MultiplayerMessage chunkMsg : CombatProtocol.shipsMessages(
                c.getBattleId(), session.getLocalPeerId(), c.getBattleEpoch(),
                myDpUsed, c.isLocalCombatSpeedVote(), now, out)) {
            session.send(chunkMsg);
        }
    }

    private void advanceClaimVictory(final LiveCombatController c, MultiplayerSession session, long now) {
        claimVictory.setAftermathSource(new ClaimVictorySync.AftermathSource() {
            @Override public CombatProtocol.Aftermath capture() { return captureAftermath(c); }
        });
        syncRetreatBattle(c);
        if (c.isAuthority()) {
            advanceAuthorityRetreat(c);
            LiveCombatController.Sender attributedSender = new LiveCombatController.Sender() {
                @Override public void send(MultiplayerMessage m) {
                    if (m != null && CombatProtocol.CB_CLAIM_STATE.equals(m.type)
                            && "1".equals(m.get("playerInFullRetreat"))) {
                        CombatProtocol.addRetreatAttribution(m, retreatIssuer, retreatIssuerName, retreatOrder);
                    }
                    claimSender.send(m);
                }
            };
            claimVictory.publish(engine, c, attributedSender, now);
            notifyRetreat(c);
            if (c.hasPendingClaimRequest()) {
                CombatProtocol.Aftermath af = captureAftermath(c);
                if (claimVictory.processAuthorityRequest(engine, c, claimSender, af)) {
                    sentEnd = true;
                    concedeEnded = true;
                }
            }
        } else {
            claimVictory.clientTick(c, claimSender, engine);
            applyCommandState(c);
        }
        claimVictory.hookDialogs(engine, c, claimSender);
    }

    static com.fs.starfarer.api.combat.CombatTaskManagerAPI taskManager(CombatEngineAPI e, int side) {
        try {
            if (e == null) return null;
            CombatFleetManagerAPI fm = e.getFleetManager(side);
            return fm == null ? null : fm.getTaskManager(false);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private boolean commandStateWarned = false;
    private static long retreatRequestCounter = 0L;
    private String retreatBattle;
    private boolean retreatPending;
    private long retreatFirstSeq;
    private long retreatLastSeq;
    private long retreatSentAt;
    private long retreatSentEpoch;
    private boolean retreatConfirmed;
    private boolean retreatAuthorityActive;
    private String retreatIssuer = "";
    private String retreatIssuerName = "";
    private long retreatOrder;
    private boolean retreatNotified;
    private long retreatNotifiedOrder;

    private void syncRetreatBattle(LiveCombatController c) {
        String battle = c.getBattleId();
        if (battle == null ? retreatBattle == null : battle.equals(retreatBattle)) return;
        retreatBattle = battle;
        retreatPending = false;
        retreatConfirmed = false;
        retreatAuthorityActive = false;
        retreatIssuer = "";
        retreatIssuerName = "";
        retreatOrder = 0L;
        retreatNotified = false;
        retreatNotifiedOrder = 0L;
    }

    private void sendRetreatRequest(LiveCombatController c, long now) {
        retreatLastSeq = ++retreatRequestCounter;
        if (retreatFirstSeq == 0L) retreatFirstSeq = retreatLastSeq;
        retreatSentAt = now;
        retreatSentEpoch = c.getBattleEpoch();
        claimSender.send(CombatProtocol.retreatRequestMessage(c.getBattleId(), c.claimLocalPeer(),
                c.retreatAuthority(), c.getBattleEpoch(), retreatLastSeq));
    }

    private void setPlayerRetreatFlag(com.fs.starfarer.api.combat.CombatTaskManagerAPI player, boolean retreat)
            throws Throwable {
        Class<?> cls = Class.forName("com.fs.starfarer.combat.tasks.CombatTaskManager", false,
                player.getClass().getClassLoader());
        if (cls.isInstance(player)) {
            java.lang.invoke.MethodHandle set = java.lang.invoke.MethodHandles
                    .privateLookupIn(cls, java.lang.invoke.MethodHandles.lookup())
                    .findSetter(cls, "private", boolean.class);
            set.asType(java.lang.invoke.MethodType.methodType(void.class, Object.class, boolean.class))
                    .invokeExact((Object) player, retreat);
        }
    }

    private void recordRetreatIssuer(LiveCombatController c, String issuer) {
        retreatIssuer = issuer;
        retreatIssuerName = c.retreatPlayerName(issuer);
        retreatOrder++;
    }

    private void advanceAuthorityRetreat(LiveCombatController c) {
        try {
            com.fs.starfarer.api.combat.CombatTaskManagerAPI player = taskManager(engine, 0);
            Map<String, Long> requests = c.takeRetreatRequests();
            if (player == null) return;

            // Preserve attribution when this client was promoted during an existing retreat.
            if (!retreatAuthorityActive && player.isInFullRetreat()) {
                if (retreatConfirmed && !retreatIssuer.isEmpty()) {
                    retreatAuthorityActive = true;
                } else {
                    recordRetreatIssuer(c, c.claimLocalPeer());
                    retreatAuthorityActive = true;
                }
            } else if (retreatAuthorityActive && !player.isInFullRetreat()) {
                retreatAuthorityActive = false;
                retreatIssuer = "";
                retreatIssuerName = "";
            }

            for (Map.Entry<String, Long> request : requests.entrySet()) {
                String from = request.getKey();
                if (!c.isActiveCoopParticipant(from)) continue;
                if (player.isInFullRetreat()) continue; // The first accepted order keeps its attribution.
                if (!engine.isCombatOver() && !claimVictory.isAuthorityClaimSent()
                        && !player.isPreventFullRetreat()) {
                    try {
                        player.orderFullRetreat();
                    } catch (RuntimeException ex) {
                        warnCommandState(ex);
                    }
                }
                if (player.isInFullRetreat()) {
                    recordRetreatIssuer(c, from);
                    retreatAuthorityActive = true;
                } else {
                    claimSender.send(CombatProtocol.msg(CombatProtocol.CB_RETREAT_NO, c.getBattleId())
                            .put("from", c.claimLocalPeer()).put("ep", c.getBattleEpoch())
                            .put("seq", request.getValue().longValue()).put("to", from));
                }
            }
        } catch (RuntimeException ex) {
            warnCommandState(ex);
        }
    }

    private void notifyRetreat(LiveCombatController c) {
        try {
            com.fs.starfarer.api.combat.CombatTaskManagerAPI player = taskManager(engine, 0);
            if (player == null) return;
            boolean active;
            if (c.isAuthority()) {
                active = player.isInFullRetreat();
            } else {
                CombatProtocol.CommandState state = c.getReceivedCommandState();
                if (state == null || state.playerInFullRetreat == null) return;
                active = state.playerInFullRetreat.booleanValue();
            }
            if (!active) {
                retreatNotified = false;
                c.forgetAttribution("retreat");
                return;
            }
            if (retreatIssuerName.isEmpty()) return;
            if (retreatNotified && (retreatNotifiedOrder == retreatOrder)) return;
            if (engine.getCombatUI() == null) return;
            CombatAttribution.Event e = c.attribute(CombatAttribution.Action.FULL_RETREAT, retreatIssuer,
                    null, "", "retreat", false);
            if (e != null) engine.getCombatUI().addMessage(0, e.message);
            retreatNotified = true;
            retreatNotifiedOrder = retreatOrder;
        } catch (RuntimeException ex) {
            warnCommandState(ex);
        }
    }

    /** Co-op non-authority clients mirror the authority's player retreat and enemy command points. */
    private void applyCommandState(LiveCombatController c) {
        if (engine == null || c == null || c.isPvp() || c.isAuthority() || !c.isInLiveBattle()) return;
        syncRetreatBattle(c);
        CombatProtocol.CommandState state = c.getReceivedCommandState();
        try {
            com.fs.starfarer.api.combat.CombatTaskManagerAPI player = taskManager(engine, 0);
            Boolean authoritative = state == null ? null : state.playerInFullRetreat;
            boolean rejected = false;
            if (retreatPending && c.getRetreatRejectedSeq() >= retreatFirstSeq
                    && c.getRetreatRejectedSeq() <= retreatLastSeq) {
                retreatPending = false;
                rejected = true;
            }
            if (player != null && c.getLocalSide() == 0) {
                if (Boolean.TRUE.equals(authoritative)) {
                    retreatPending = false;
                    retreatConfirmed = true;
                    retreatIssuer = state.retreatIssuer;
                    retreatIssuerName = retreatIssuer.isEmpty() ? "" : c.retreatPlayerName(retreatIssuer);
                    retreatOrder = state.retreatOrder;
                } else if (retreatConfirmed && Boolean.FALSE.equals(authoritative)) {
                    // The authority ended the retreat that this client was mirroring.
                    retreatConfirmed = false;
                    retreatIssuer = "";
                    retreatIssuerName = "";
                } else if (!rejected && player.isInFullRetreat()
                        && c.isActiveCoopParticipant(c.claimLocalPeer())) {
                    long now = System.currentTimeMillis();
                    if (!retreatPending) {
                        retreatPending = true;
                        retreatFirstSeq = 0L;
                        sendRetreatRequest(c, now);
                    } else if (retreatSentEpoch != c.getBattleEpoch()
                            || now - retreatSentAt >= 1000L || now < retreatSentAt) {
                        sendRetreatRequest(c, now);
                    }
                }
            }
            if (player != null && (authoritative != null || rejected)) {
                boolean retreat = Boolean.TRUE.equals(authoritative);
                if (retreat && !player.isInFullRetreat() && !player.isPreventFullRetreat()) {
                    try {
                        player.orderFullRetreat();
                    } catch (RuntimeException ex) {
                        warnCommandState(ex);
                    }
                }
                if (player.isInFullRetreat() != retreat && !(!retreat && retreatPending)) {
                    setPlayerRetreatFlag(player, retreat);
                }
            }
            notifyRetreat(c);
            if (state == null) return;
            com.fs.starfarer.api.combat.CombatTaskManagerAPI enemy = taskManager(engine, 1);
            if (enemy != null && state.enemyCommandPoints >= 0) {
                com.fs.starfarer.api.combat.MutableStat stat = enemy.getCommandPointsStat();
                if (stat != null && stat.getModifiedValue() != state.enemyCommandPointValue) {
                    stat.unmodify();
                    stat.setBaseValue(state.enemyCommandPointValue);
                }
            }
        } catch (Throwable t) {
            warnCommandState(t);
        }
    }

    private void warnCommandState(Throwable t) {
        if (!commandStateWarned) {
            commandStateWarned = true;
            log.warn("Multiplayer: could not synchronize fleet retreat or enemy command points", t);
        }
    }

    private void hookClaimVictoryDialogs() {
        if (!active || engine == null) return;
        LiveCombatController c = LiveCombatController.get();
        if (c.isPvp() || !c.isInLiveBattle() || !MultiplayerSession.get().isLinked()) return;
        claimVictory.setAftermathSource(new ClaimVictorySync.AftermathSource() {
            @Override public CombatProtocol.Aftermath capture() { return captureAftermath(c); }
        });
        claimVictory.hookDialogs(engine, c, claimSender);
    }

    private void rememberOwnShips() {
        try {
            for (FleetMemberAPI m : Global.getSector().getPlayerFleet().getFleetData().getMembersListCopy()) {
                if (m != null && m.getId() != null && RiderFleetController.get().isLocalRiderCombatShip(m)) ownMemberIds.add(m.getId());
            }
        } catch (RuntimeException e) { /* ignore */ }
    }

    /**
     * Battle initiator: enemy ships that exist only inside combat (station defense drones such as Ravelins)
     * and are not part of the campaign battle fleets, keyed exactly as this client's ship states key them.
     */
    static List<RosterShip> captureLiveEnemyRosterExtras(List<FleetMemberAPI> campaignEnemy) {
        List<RosterShip> out = new ArrayList<RosterShip>();
        try {
            com.fs.starfarer.api.combat.CombatEngineAPI eng = Global.getCombatEngine();
            if (eng == null) return out;
            Set<String> known = new HashSet<String>();
            if (campaignEnemy != null) {
                for (FleetMemberAPI m : campaignEnemy) {
                    if (m != null && m.getId() != null) known.add(m.getId());
                }
            }
            for (ShipAPI s : eng.getShips()) {
                if (s == null || s.isFighter() || s.isShuttlePod() || s.isStationModule()) continue;
                if (s.getParentStation() != null) continue;
                if (s.getOwner() != 1 && s.getOriginalOwner() != 1) continue;
                FleetMemberAPI m = s.getFleetMember();
                if (m == null || m.getId() == null || known.contains(m.getId())) continue;
                if (s.isHulk() && !s.isStation()) continue;
                known.add(m.getId());
                String id = m.getId();
                out.add(MirrorShipCapture.captureRosterShip(m, id.startsWith("e_") ? id : ("e_" + id)));
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    static List<RosterShip> rosterOf(List<FleetMemberAPI> members, String prefix) {
        List<RosterShip> out = new ArrayList<RosterShip>();
        if (members == null) return out;
        int i = 0;
        for (FleetMemberAPI m : members) {
            if (m == null || m.isFighterWing()) continue;
            String key = prefix + (m.getId() == null ? Integer.toString(i) : m.getId());
            out.add(MirrorShipCapture.captureRosterShip(m, key));
            i++;
        }
        return out;
    }

    private boolean isSuppressedHostRiderShip(ShipAPI s) {
        if (s == null || remoteControlled.contains(s)) return false;
        try {
            FleetMemberAPI m = s.getFleetMember();
            if (m == null || m.getId() == null) return false;
            return RiderFleetController.get().getSuppressedHostShipIds().contains(m.getId());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Host side: suppresses local deployment and AI of any FleetMemberAPI owned by a rider peer
     * who is piloting that ship in this battle, so the ship never spawns twice on the battlefield.
     */
    private void suppressHostRiderShips(MultiplayerSession session) {
        if (engine == null || session == null || !session.isLinked() || !session.isHostSide()) return;
        Set<String> suppressed = RiderFleetController.get().getSuppressedHostShipIds();
        if (suppressed.isEmpty()) return;
        try {
            CombatFleetManagerAPI fm = engine.getFleetManager(0);
            // 1.1.0 (DESIGN LOCKED): keep Rider ships in Host reserves so the Host stays in full control
            // of the shared fleet deployment screen (choosing whether to deploy or hold them in reserve).
            // When the Host deploys a Rider ship, capture its vanilla bottom-edge spawn coordinates,
            // forward them via CB_RIDER_SPAWN, and remove the Host's local duplicate so it never spawns twice.
            for (ShipAPI s : new ArrayList<ShipAPI>(engine.getShips())) {
                if (s == null || remoteControlled.contains(s) || s.getOwner() != 0) continue;
                FleetMemberAPI m = s.getFleetMember();
                if (m != null && m.getId() != null && suppressed.contains(m.getId())) {
                    if (s.getLocation() != null && !sentHostRiderSpawnIds.contains(m.getId())) {
                        sentHostRiderSpawnIds.add(m.getId());
                        sentHostRiderHeldIds.remove(m.getId());
                        RiderCombatParity.get().sendHostRiderSpawn(LiveCombatController.get(), session,
                                m.getId(), s.getLocation().x, s.getLocation().y, s.getFacing());
                    }
                    if (fm != null) fm.removeDeployed(s, false);
                    engine.removeEntity(s);
                }
            }
            // Once the Host closes the deployment screen, notify any Rider whose ship the Host left in reserve.
            if (fm != null && (engine.getCombatUI() == null || !engine.getCombatUI().isShowingDeploymentDialog())) {
                LiveCombatController lcc = LiveCombatController.get();
                if (lcc.isInLiveBattle() && !lcc.isPvp()) {
                    for (FleetMemberAPI m : new ArrayList<FleetMemberAPI>(fm.getReservesCopy())) {
                        if (m == null || m.getId() == null || !suppressed.contains(m.getId())) continue;
                        if (sentHostRiderSpawnIds.contains(m.getId()) || sentHostRiderHeldIds.contains(m.getId())) continue;
                        sentHostRiderHeldIds.add(m.getId());
                        RiderCombatParity.get().sendHostRiderHeldInReserve(lcc, session, m.getId());
                    }
                }
            }
        } catch (RuntimeException ignored) {}
    }


    /**
     * Extracts the owning peer id from a roster/ship key of the form "<peerId>_<shipId>". Peer ids themselves
     * contain underscores (e.g. "peer_1"), so the owner is the longest known participant peer id that prefixes
     * the key. Falls back to the "peer_<n>" convention, then to the text before the first underscore.
     */
    /** Pure: true for non-player ship key prefixes (enemy "e_", allied NPC "a_", combat drone "d_"). */
    public static boolean isNonPeerShipKey(String key) {
        if (key == null || key.isEmpty()) return true;
        return key.startsWith("e_") || key.startsWith("a_") || key.startsWith("d_");
    }

    public static String ownerPeerFromKey(String key, java.util.Collection<String> knownPeerIds) {
        if (isNonPeerShipKey(key)) return "";
        String best = "";
        if (knownPeerIds != null) {
            for (String pid : knownPeerIds) {
                if (pid == null || pid.isEmpty()) continue;
                if (key.startsWith(pid + "_") && pid.length() > best.length()) best = pid;
            }
        }
        if (!best.isEmpty()) return best;
        if (key.startsWith("peer_")) {
            int second = key.indexOf('_', 5);
            if (second > 5) return key.substring(0, second);
        }
        int u = key.indexOf('_');
        return u > 0 ? key.substring(0, u) : "";
    }

    static String ownerPeerFromKey(String key, LiveCombatController c) {
        java.util.List<String> ids = new ArrayList<String>();
        try {
            if (c != null) {
                for (Participant p : c.getParticipants()) {
                    if (p != null && p.peerId != null) ids.add(p.peerId);
                }
                String lp = c.getLocalPeerId();
                if (lp != null && !lp.isEmpty()) ids.add(lp);
            }
        } catch (RuntimeException ignored) {}
        return ownerPeerFromKey(key, ids);
    }

    private long lastRosterSentMs = 0L;
    private final CombatInterpolationBuffer interpolation = new CombatInterpolationBuffer();
    private final Map<String, Long> sampledRecvMs = new LinkedHashMap<String, Long>();

    /** True when some fighting remote participant's roster has not arrived yet. */
    private boolean remoteRosterMissing(LiveCombatController c, MultiplayerSession session) {
        try {
            Map<String, List<RosterShip>> byPeer = c.getRemoteRostersByPeer();
            String local = session.getLocalPeerId();
            for (Participant p : c.getParticipants()) {
                if (p == null || p.peerId == null || p.peerId.isEmpty() || p.peerId.equals(local)) continue;
                List<RosterShip> r = byPeer.get(p.peerId);
                if (r == null || r.isEmpty()) return true;
            }
            return c.isPvp() && c.getPartnerRoster().isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void sendRoster(LiveCombatController c, MultiplayerSession session) {
        try {
            if (!session.isLinked()) return;
            // PvP rosters are also sent before launch (LiveCombatGame.sendLocalRosterNow). Re-sending here on combat
            // start, and periodically while a remote roster is missing, is idempotent and heals a dropped one-shot
            // CB_ROSTER so every incoming CB_SHIPS can find its roster entry and spawn the mirrored ship.
            lastRosterSentMs = System.currentTimeMillis();
            List<FleetMemberAPI> raw = Global.getSector().getPlayerFleet().getFleetData().getMembersListCopy();
            Set<String> suppressed = session.isHostSide()
                    ? RiderFleetController.get().getSuppressedHostShipIds()
                    : java.util.Collections.<String>emptySet();
            List<FleetMemberAPI> mine = new ArrayList<FleetMemberAPI>(raw.size());
            for (FleetMemberAPI m : raw) {
                if (m == null) continue;
                if (!RiderFleetController.get().isLocalRiderCombatShip(m)) continue;
                if (m.getId() != null && suppressed.contains(m.getId())) continue;
                mine.add(m);
            }
            List<RosterShip> outRoster = rosterOf(mine, session.getLocalPeerId() + "_");
            if (outRoster.size() != lastLoggedRosterSentCount) {
                lastLoggedRosterSentCount = outRoster.size();
                log.info("Multiplayer: combat roster_send | battleId=" + c.getBattleId()
                        + " from=" + session.getLocalPeerId() + " side=" + c.getLocalSide()
                        + " ships=" + outRoster.size());
            }
            session.send(CombatProtocol.msg(CombatProtocol.CB_ROSTER, c.getBattleId())
                    .put("from", session.getLocalPeerId())
                    .put("side", c.getLocalSide())
                    .put("ships", CombatProtocol.encodeRoster(outRoster)));
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not send battle ship list", e);
        }
    }

    /**
     * Pure: resolves local combat side (0 = player/ally, 1 = enemy) for a CB_DEPLOY ship.
     * In co-op, enemy ships (keys prefixed with "e_") MUST deploy on Side 1, never Side 0 as allies.
     */
    public static int resolveDeployLocalSide(boolean isPvp, String shipKey, int peerTeamSide, int localSide) {
        if (isPvp) return CombatProtocol.localSideFor(peerTeamSide, localSide);
        if (shipKey != null && shipKey.startsWith("e_")) return 1;
        return 0;
    }

    private ShipAPI findExistingSide1ShipForKey(String key) {
        if (engine == null || key == null || key.isEmpty()) return null;
        for (ShipAPI o : engine.getShips()) {
            if (o == null || o.isFighter() || o.isShuttlePod()) continue;
            if (o.getOwner() != 1 && o.getOriginalOwner() != 1) continue;
            if (key.equals(keyOf(o))) return o;
        }
        return null;
    }

    /** Adds newly deployed partner ships to this battle via MirrorShipFactory with DP compensation. */
    private void spawnPartnerShipsIfNeeded(LiveCombatController c) {
        List<RosterShip> roster = new ArrayList<RosterShip>(c.drainDeployShips());
        if (roster.isEmpty()) return;
        boolean rotate180 = needsPvpFrameRotation(c);
        for (RosterShip r : roster) {
            if (r == null || r.key == null || r.key.isEmpty()) continue;
            if (byKey.containsKey(r.key) || spawnedPartner.contains(r.key)) continue;
            String ownerPeer = ownerPeerFromKey(r.key, c);
            int peerTeamSide = c.getParticipantSide(ownerPeer);
            int localShipSide = resolveDeployLocalSide(c.isPvp(), r.key, peerTeamSide, c.getLocalSide());
            if (!c.isPvp() && localShipSide == 1) {
                ShipAPI existingEnemy = findExistingSide1ShipForKey(r.key);
                if (existingEnemy != null) {
                    keys.put(existingEnemy, r.key);
                    byKey.put(r.key, existingEnemy);
                    remoteControlled.add(existingEnemy);
                    spawnedPartner.add(r.key);
                    installRemoteMirrorAi(existingEnemy);
                    continue;
                }
            }
            // Find exact remote coordinates if a ShipState has already arrived (wire is in Authority frame)
            if (c.isRemoteShipDestroyed(r.key)) continue;
            Vector2f at = null;
            float spawnFacing = localShipSide == 0 ? 90f : 270f;
            boolean skipDeadOrDisabled = false;
            for (ShipState st0 : c.getPartnerShips()) {
                if (r.key.equals(st0.key)) {
                    if (!shouldSpawnMirroredShip(st0.has(CombatProtocol.F_FIGHTER), false,
                            st0.has(CombatProtocol.F_ALIVE), st0.has(CombatProtocol.F_DESTROYED),
                            st0.has(CombatProtocol.F_DISABLED))) {
                        skipDeadOrDisabled = true;
                        break;
                    }
                    ShipState ms = CombatProtocol.transformPvpState(st0, rotate180);
                    at = new Vector2f(ms.x, ms.y);
                    spawnFacing = ms.facing;
                    break;
                }
            }
            if (skipDeadOrDisabled) continue;
            if (at == null) {
                int peerSlot = c.getParticipantSlot(ownerPeer);
                int playersOnSide = c.getPlayersOnSide(peerTeamSide);
                CombatProtocol.SpawnPos sp = CombatProtocol.computeSpawnPosition(
                        localShipSide, peerSlot, playersOnSide, spawnedPartner.size(),
                        engine.getMapWidth(), engine.getMapHeight());
                at = new Vector2f(sp.x, sp.y);
                spawnFacing = sp.facing;
            }
            spawnMirroredShipTracked(r, at, spawnFacing, localShipSide, mirroredAllyFor(r.key, localShipSide, c));
        }
    }

    /**
     * 1.1.0: ally flag for a mirrored ship. Side-0 mirrors are allies, except on a rider client where the
     * Host's shared-fleet ships are the rider's own fleet: those spawn with ally=false (green, orderable on
     * the Tab map, valid Tab -> click ship -> X shuttle targets). Separate Own-Fleet co-op partners stay ally=true.
     */
    // ------------------------------------------------------------------ 1.1.0 rider bottom-edge spawn & G reinforcements

    private boolean riderSpawnPlaced = false;
    private float riderBattleSeconds = 0f;
    private long lastRiderReinforceNoticeMs = 0L;
    private String riderReinforcementBattleId = "";
    private final Set<String> sentHostRiderSpawnIds = new HashSet<String>();
    private final Set<String> sentHostRiderHeldIds = new HashSet<String>();
    private boolean hostDeployLineSent = false;

    private void resetRiderReinforcementStateIfNewBattle(LiveCombatController c) {
        String id = c == null || c.getBattleId() == null ? "" : c.getBattleId();
        if (!id.equals(riderReinforcementBattleId)) {
            riderReinforcementBattleId = id;
            riderSpawnPlaced = false;
            riderBattleSeconds = 0f;
            sentHostRiderSpawnIds.clear();
            sentHostRiderHeldIds.clear();
            hostDeployLineSent = false;
        }
    }

    /** Host side: broadcasts the Host's side-0 deployment line once the first Host ship spawns after deploy. */
    private void broadcastHostDeployLineIfNeeded(LiveCombatController c, MultiplayerSession session) {
        if (engine == null || c == null || c.isPvp() || !c.isInLiveBattle()) return;
        if (session == null || !session.isLinked() || !session.isHostSide()) return;
        resetRiderReinforcementStateIfNewBattle(c);
        if (hostDeployLineSent) return;
        try {
            if (engine.getCombatUI() != null && engine.getCombatUI().isShowingDeploymentDialog()) return;
            ShipAPI anchor = engine.getPlayerShip();
            if (anchor == null || !anchor.isAlive() || anchor.isHulk() || anchor.isShuttlePod() || anchor.getLocation() == null) {
                anchor = null;
                for (ShipAPI s : engine.getShips()) {
                    if (s == null || s.getOwner() != 0 || s.isFighter() || s.isShuttlePod()
                            || !s.isAlive() || s.isHulk() || s.getLocation() == null) continue;
                    if (remoteControlled.contains(s)) continue;
                    anchor = s;
                    break;
                }
            }
            if (anchor == null) return;
            hostDeployLineSent = true;
            RiderCombatParity.get().sendHostRiderSpawn(c, session, RiderCombatParity.HOST_DEPLOY_LINE_KEY,
                    anchor.getLocation().x, anchor.getLocation().y, anchor.getFacing());
        } catch (RuntimeException ignored) {}
    }

    /**
     * Rider: place the rider's own ship at the exact position where the Host's deploy screen spawns ships
     * (exact Host-deployed memberId coordinates if available, else the Host's side-0 deploy line, falling back
     * to the vanilla bottom deployment edge only if Host coordinates have not arrived).
     */
    private void placeRiderAtBottomEdge(LiveCombatController c, float amount) {
        if (engine == null || c == null || c.isPvp() || !RiderCombatParity.localIsRider()) return;
        resetRiderReinforcementStateIfNewBattle(c);
        if (riderSpawnPlaced) return;
        try {
            // Do NOT tick riderBattleSeconds while the deployment dialog is open!
            if (engine.getCombatUI() != null && engine.getCombatUI().isShowingDeploymentDialog()) return;
            ShipAPI ps = engine.getPlayerShip();
            if (ps == null || !ps.isAlive() || ps.isHulk() || ps.isShuttlePod() || ps.getLocation() == null) return;
            riderBattleSeconds += Math.max(0f, amount);
            if (riderBattleSeconds > 6f) { riderSpawnPlaced = true; return; }

            String myMemberId = "";
            try {
                FleetMemberAPI fm = ps.getFleetMember();
                if (fm != null && fm.getId() != null) myMemberId = fm.getId();
            } catch (RuntimeException ignored) {}

            // If the Host chose to keep this Rider's ship in reserve, hold it off-field so the Rider watches
            // live and can shuttle into any deployed shared ship with Tab -> click ship -> X (or wait for Host G-reinforcement).
            if (!myMemberId.isEmpty() && RiderCombatParity.get().isHostRiderHeldInReserve(c.getBattleId(), myMemberId)) {
                CombatFleetManagerAPI fm = engine.getFleetManager(0);
                if (fm != null) fm.removeDeployed(ps, false);
                engine.removeEntity(ps);
                riderSpawnPlaced = true;
                log.info("Multiplayer: combat rider_held_in_reserve | battleId=" + c.getBattleId()
                        + " memberId=" + myMemberId);
                return;
            }

            float[] exactHost = RiderCombatParity.get().getHostRiderSpawn(c.getBattleId(), myMemberId);
            if (exactHost == null && riderBattleSeconds < 0.4f) return;

            int formationIndex = 0;
            for (ShipAPI ally : engine.getShips()) {
                if (ally == null || ally == ps || ally.getOwner() != 0 || ally.isFighter() || ally.isShuttlePod()
                        || !ally.isAlive() || ally.isHulk()) continue;
                formationIndex++;
            }
            float[] resolved = RiderCombatParity.resolveRiderSpawnTarget(
                    exactHost, engine.getMapHeight(), ps.getCollisionRadius(), formationIndex);
            float targetX = resolved[0];
            float targetY = resolved[1];
            float targetFacing = resolved[2];
            String source = exactHost != null ? "host_exact" : "vanilla_bottom_edge";

            if (RiderCombatParity.shouldPlaceRiderAtHostSpawn(true, false, riderBattleSeconds,
                    ps.getLocation().x, ps.getLocation().y, targetX, targetY)) {
                ps.getLocation().set(targetX, targetY);
                Vector2f v = ps.getVelocity();
                if (v != null) v.set(0f, 0f);
                ps.setFacing(targetFacing);
                log.info("Multiplayer: combat rider_spawn | battleId=" + c.getBattleId()
                        + " source=" + source + " x=" + Math.round(targetX) + " y=" + Math.round(targetY)
                        + " facing=" + Math.round(targetFacing));
            }
            riderSpawnPlaced = true;
        } catch (RuntimeException ignored) {}
    }

    /** Rider: reinforcements are managed by the fleet captain (Host); consume G and show a brief yellow notice. */
    private void handleRiderReinforcementInput(List<InputEventAPI> events, LiveCombatController c, MultiplayerSession session) {
        if (events == null || engine == null || c == null || session == null) return;
        if (c.isPvp() || !c.isInLiveBattle() || !session.isLinked() || !RiderCombatParity.localIsRider()) return;
        if (MultiplayerChatUI.isOpen()) return;
        try {
            if (engine.getCombatUI() != null && engine.getCombatUI().isShowingDeploymentDialog()) return;
        } catch (RuntimeException ignored) {}
        for (InputEventAPI e : events) {
            if (e == null || e.isConsumed() || !e.isKeyboardEvent() || !e.isKeyDownEvent() || e.isRepeat()) continue;
            if (e.getEventValue() != Keyboard.KEY_G) continue;
            if (e.isCtrlDown() || e.isAltDown()) continue;
            e.consume();
            long now = System.currentTimeMillis();
            if (now - lastRiderReinforceNoticeMs >= 2500L) {
                lastRiderReinforceNoticeMs = now;
                try {
                    engine.getCombatUI().addMessage(0, Misc.getHighlightColor(),
                            "Multiplayer: Only the fleet captain can deploy reinforcements.");
                } catch (RuntimeException ignored) {}
            }
        }
    }

    private boolean mirroredAllyFor(String key, int localSide, LiveCombatController c) {
        if (localSide != 0) return false;
        try {
            MultiplayerSession session = MultiplayerSession.get();
            boolean rider = RiderCombatParity.localIsRider();
            if (!rider) return true;
            java.util.Set<String> riders = RiderCombatParity.riderPeers(session);
            boolean hostFleet = RiderCombatParity.isHostFleetShipKey(key, session.getLocalPeerId(), false, true,
                    riders, RiderCombatParity.knownPeers(c, session));
            return RiderCombatParity.mirroredShipAllyFlag(true, localSide, hostFleet);
        } catch (RuntimeException e) {
            return true;
        }
    }

    private ShipAPI spawnMirroredShipTracked(RosterShip r, Vector2f at, float facing, int side, boolean ally) {
        if (r == null || r.key == null || r.key.isEmpty()) return null;
        if (spawnedPartner.contains(r.key) && byKey.containsKey(r.key)) return byKey.get(r.key);
        try {
            CombatFleetManagerAPI fm = engine.getFleetManager(side);
            if (fm == null) return null;
            boolean prevSuppress = fm.isSuppressDeploymentMessages();
            fm.setSuppressDeploymentMessages(true);
            int beforeStrength = fm.getCurrStrength();
            ShipAPI s;
            try {
                s = MirrorShipSpawner.spawnMirroredShip(fm, engine, r, at, facing, side, ally);
            } finally {
                fm.setSuppressDeploymentMessages(prevSuppress);
            }
            if (s != null) {
                // Mirrored side-0 ships never cost local DP, whether shown as allies or (rider view) as own-fleet green.
                if (side == 0 && s.getFleetMember() != null) {
                    try {
                        s.getFleetMember().setFlagship(false);
                        if (s.getFleetMember().getStats() != null && s.getFleetMember().getStats().getDynamic() != null) {
                            s.getFleetMember().getStats().getDynamic().getMod("deployment_points_mod").modifyMult("mp_partner_dp_zero", 0f);
                        }
                    } catch (RuntimeException ignored) {}
                }
                int afterStrength = fm.getCurrStrength();
                if (side == 0) {
                    int delta = Math.max(0, afterStrength - beforeStrength);
                    mirroredSide0Dp.put(s, Integer.valueOf(delta));
                    log.info("Multiplayer: spawned mirrored ally " + r.key + " on side 0 (local DP delta=" + delta + ")");
                }
                spawnedPartner.add(r.key);
                keys.put(s, r.key);
                byKey.put(r.key, s);
                remoteControlled.add(s);
                if (!loggedFirstMirrorSpawn) {
                    loggedFirstMirrorSpawn = true;
                    log.info("Multiplayer: combat first_mirror_spawn | battleId=" + LiveCombatController.get().getBattleId()
                            + " key=" + r.key + " hull=" + (r.variant == null ? "" : r.variant) + " side=" + side);
                }
            }
            return s;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not add mirrored ship " + r.key + " to the battle", e);
            return null;
        }
    }

    private void applyPartnerShips(LiveCombatController c) {
        boolean pvp = c.isPvp();
        boolean rotate180 = needsPvpFrameRotation(c);
        long now = System.currentTimeMillis();
        for (ShipState rawSt : c.getPartnerShips()) {
            if (rawSt == null || rawSt.key == null || releasedPeerShipKeys.contains(rawSt.key)) continue;
            ShipState st = CombatProtocol.transformPvpState(rawSt, rotate180);
            int localSide = pvp ? CombatProtocol.localSideFor(st.side, c.getLocalSide()) : CombatProtocol.localSide(st.side, false);
            ShipAPI s = byKey.get(st.key);
            if (s == null && !pvp) {
                // Match by canonical key for computer-controlled enemy ships in co-op only.
                // Never match locally owned player ships (side 0).
                for (ShipAPI o : engine.getShips()) {
                    if (o == null) continue;
                    if (o.getOwner() == 0 && isOwnShip(o)) continue;
                    String k = keyOf(o);
                    if (st.key.equals(k)) { s = o; break; }
                }
            }
            if (s != null && s.getOwner() == 0 && isOwnShip(s) && !pilotForcedRemote.contains(s)) continue;
            // On-demand spawn for any live remote capital/frigate/enemy ship not yet present locally
            if (s == null && !spawnedPartner.contains(st.key) && !c.isRemoteShipDestroyed(st.key)
                    && shouldSpawnMirroredShip(st.has(CombatProtocol.F_FIGHTER), false,
                            st.has(CombatProtocol.F_ALIVE), st.has(CombatProtocol.F_DESTROYED),
                            st.has(CombatProtocol.F_DISABLED))) {
                RosterShip rs = null;
                if (pvp) {
                    rs = c.findPartnerRosterShip(st.key);
                } else if (localSide == 1 && !c.isAuthority()) {
                    rs = c.findEnemyRosterShip(st.key);
                } else if (localSide == 0) {
                    rs = c.findPartnerRosterShip(st.key);
                }
                if (rs == null && st.hullOrWing != null && !st.hullOrWing.isEmpty()
                        && (pvp || localSide == 0 || (localSide == 1 && !c.isAuthority()))) {
                    rs = synthesizeCombatSpawnRosterShip(st.key, st.hullOrWing);
                }
                if (rs != null) {
                    s = spawnMirroredShipTracked(rs, new Vector2f(st.x, st.y), st.facing, localSide, mirroredAllyFor(rs.key, localSide, c));
                    if (s == null && st.hullOrWing != null && !st.hullOrWing.isEmpty()) {
                        CombatFleetManagerAPI fm = engine.getFleetManager(localSide);
                        s = MirrorShipSpawner.spawnMirroredFighter(fm, engine, st, localSide);
                        if (s != null) {
                            keys.put(s, st.key);
                            byKey.put(st.key, s);
                            remoteControlled.add(s);
                            spawnedPartner.add(st.key);
                        }
                    }
                }
            }
            if (s == null && st.has(CombatProtocol.F_FIGHTER) && st.has(CombatProtocol.F_ALIVE)
                    && !st.has(CombatProtocol.F_DESTROYED) && !st.has(CombatProtocol.F_DISABLED)
                    && st.hullOrWing != null && !st.hullOrWing.isEmpty()) {
                int spawnSide = (localSide == 0 || localSide == 1) ? localSide : (pvp ? 1 : 0);
                CombatFleetManagerAPI fm = engine.getFleetManager(spawnSide);
                s = MirrorShipSpawner.spawnMirroredFighter(fm, engine, st, spawnSide);
                if (s != null) {
                    keys.put(s, st.key);
                    byKey.put(st.key, s);
                    remoteControlled.add(s);
                    mirroredFighterLastSeenMs.put(st.key, Long.valueOf(now));
                }
            }
            if (s == null) continue;
            if (s == engine.getPlayerShip()
                    || s == engine.getShipPlayerIsTransferringCommandFrom()
                    || s == engine.getShipPlayerIsTransferringCommandTo()
                    || (s.getOwner() == 0 && isOwnShip(s) && !pilotForcedRemote.contains(s))) continue; // never overwrite local player's own ship or shuttle transfer target
            if (s.getOwner() == 0 && !c.isPvp()) {
                String pilot = RiderCombatParity.get().effectivePilotOf(st.key);
                String sender = c.getPartnerShipSender(st.key);
                if (!pilot.isEmpty() && sender != null && !sender.isEmpty() && !pilot.equals(sender)
                        && !pilot.equals(MultiplayerSession.get().getLocalPeerId())) {
                    continue; // stale state from a client that no longer pilots this ship
                }
            }
            remoteControlled.add(s);
            installRemoteMirrorAi(s);
            if (st.has(CombatProtocol.F_FIGHTER)) {
                mirroredFighterLastSeenMs.put(st.key, Long.valueOf(now));
            }
            // Smooth interpolation: buffer timestamped samples (already in the local frame, so the PvP 180-degree
            // transform is preserved exactly) and render ~100 ms behind the newest sample.
            try {
                long recv = c.getPartnerShipRecvMs(st.key);
                Long prev = sampledRecvMs.get(st.key);
                if (recv > 0L && (prev == null || prev.longValue() != recv)) {
                    sampledRecvMs.put(st.key, Long.valueOf(recv));
                    interpolation.addSample(c.getPartnerShipSender(st.key), st.key, c.getPartnerShipSenderT(st.key), recv, st);
                }
                if (st.has(CombatProtocol.F_ALIVE) && !st.has(CombatProtocol.F_DESTROYED)) {
                    st = interpolation.interpolate(c.getPartnerShipSender(st.key), st.key, st, now);
                }
            } catch (RuntimeException ignored) {}
            try {
                MirrorShipWeaponsSync.suppressMirroredCarrierLaunchBays(s, engine, remoteControlled);
                MirrorShipSpawner.applyShipStateToGame(engine, st, s, localSide, true,
                        new MirrorShipFactory.ShipTargetResolver() {
                            @Override public ShipAPI resolveTarget(String targetKey) {
                                return resolveShipByKey(targetKey);
                            }
                        });
            } catch (RuntimeException e) {
                // keep the battle running
            }
        }
        // Expire dynamically spawned mirrored fighters that are no longer reported by the remote peer.
        if (!mirroredFighterLastSeenMs.isEmpty()) {
            List<String> stale = new ArrayList<String>();
            for (Map.Entry<String, Long> e : mirroredFighterLastSeenMs.entrySet()) {
                if (now - e.getValue().longValue() > 2500L) stale.add(e.getKey());
            }
            for (String k : stale) {
                mirroredFighterLastSeenMs.remove(k);
                ShipAPI f = byKey.remove(k);
                if (f != null) {
                    keys.remove(f);
                    remoteControlled.remove(f);
                    MirrorShipConditionSync.clearMirrorHullDeathGuard(f);
                    try { engine.removeEntity(f); } catch (RuntimeException ignored) {}
                }
            }
        }
    }

    private void updateDpStatusHud(LiveCombatController c) {
        try {
            if (c.isPvp() || c.getLocalDpBudget() <= 0) return;
            String summary = c.formatDpSummary();
            if (summary != null && !summary.isEmpty()) {
                engine.maintainStatusForPlayerShip("mp_coop_dp", null, "Co-op Deployment", summary, false);
            }
        } catch (RuntimeException ignored) {}
    }

    /** Pure: never spawn fighters, station modules, or already-disabled/destroyed ships as standalone mirrors. */
    public static boolean shouldSpawnMirroredShip(boolean isFighter, boolean isStationModule,
                                                  boolean alive, boolean destroyed, boolean disabled) {
        return !isFighter && !isStationModule && alive && !destroyed && !disabled;
    }

    /** Pure: true when a remote peer's mirrored ships should be handed over to Starsector's native ship AI. */
    public static boolean shouldReleasePeerShips(String ownerPeer, boolean peerMarkedDisconnected, boolean peerStillConnected) {
        if (ownerPeer == null || ownerPeer.isEmpty()) return false;
        return peerMarkedDisconnected || !peerStillConnected;
    }

    /**
     * Pure (M5.2): only the authoritative (or newly promoted authoritative) client releases disconnected
     * peers' ships to native AI; non-authority clients keep mirroring unless a disconnected rider was
     * piloting one of this client's own ships (forcedRemote).
     */
    public static boolean shouldReleasePeerShipsForRole(boolean localIsAuthority, boolean forcedRemote,
                                                        String ownerPeer, boolean peerMarkedDisconnected,
                                                        boolean peerStillConnected) {
        if (!localIsAuthority && !forcedRemote) return false;
        return shouldReleasePeerShips(ownerPeer, peerMarkedDisconnected, peerStillConnected);
    }

    /**
     * Pure: peer currently controlling a remoteControlled ship for disconnect-release checks.
     * When a local ship is handed over to a remote human pilot (pilotForcedRemote), check that pilot's
     * peer id rather than the ship's key owner; never treat the local peer itself as disconnected.
     */
    public static String controllingPeerForDisconnectCheck(String ownerPeer, String effectivePilot,
                                                           boolean forcedRemotePilot, String localPeerId) {
        String cand = (forcedRemotePilot && effectivePilot != null && !effectivePilot.isEmpty())
                ? effectivePilot : ownerPeer;
        if (cand == null || cand.isEmpty()) return "";
        if (localPeerId != null && !localPeerId.isEmpty() && cand.equals(localPeerId)) return "";
        return cand;
    }

    /** Pure: true only when a previously-deployed local ship truly vanished (not handed to a remote human pilot). */
    public static boolean shouldEmitMissingLocalTerminalState(boolean seenLocal, boolean handedToRemotePilot) {
        return !seenLocal && !handedToRemotePilot;
    }

    private ShipAPI resolveShipByKey(String key) {
        if (key == null || key.isEmpty()) return null;
        ShipAPI found = byKey.get(key);
        if (found != null && found.isAlive() && !found.isHulk()) return found;
        if (engine == null) return null;
        try {
            for (ShipAPI o : engine.getShips()) {
                if (o == null || !o.isAlive() || o.isHulk()) continue;
                if (key.equals(keyOf(o))) return o;
            }
        } catch (RuntimeException ignored) {}
        return null;
    }

    private void handShipBackToNativeAi(ShipAPI s) {
        if (s == null) return;
        try {
            MirrorShipConditionSync.clearSpuriousMalfunctionSuppression(s);
            MirrorShipConditionSync.clearMirrorHullDeathGuard(s);
            MirrorShipWeaponsSync.restoreCarrierLaunchBays(s);
            if (s.getAllWeapons() != null) {
                for (com.fs.starfarer.api.combat.WeaponAPI w : s.getAllWeapons()) {
                    if (w != null) w.setSuspendAutomaticTurning(false);
                }
            }
            s.setControlsLocked(false);
            if (s.isAlive() && (s.getShipAI() == null || s.getShipAI() instanceof RemoteMirrorShipAI) && s != engine.getPlayerShip()) {
                s.resetDefaultAI();
            }
        } catch (RuntimeException e) {
            try { engine.removeEntity(s); } catch (RuntimeException ignored) {}
        }
    }

    /** Hands any disconnected/crashed peer's still-alive mirrored ships over to native AI so they never sit frozen. */
    private void releaseRemoteShipsForDisconnectedPeers(LiveCombatController c, MultiplayerSession session) {
        if (c == null || remoteControlled.isEmpty()) return;
        Set<String> connectedPeers = new HashSet<String>();
        if (session != null) {
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp != null && rp.id != null && !rp.id.isEmpty()) connectedPeers.add(rp.id);
            }
        }
        String localPeer = session == null ? "" : session.getLocalPeerId();
        RiderCombatParity parity = RiderCombatParity.get();
        List<ShipAPI> toRelease = new ArrayList<ShipAPI>();
        for (ShipAPI s : new ArrayList<ShipAPI>(remoteControlled)) {
            if (s == null) continue;
            String k = keys.get(s);
            if (isNonPeerShipKey(k) || releasedPeerShipKeys.contains(k)) continue;
            String ownerPeer = ownerPeerFromKey(k, c);
            boolean forcedRemote = pilotForcedRemote.contains(s);
            String effPilot = (forcedRemote && k != null) ? parity.effectivePilotOf(k) : "";
            String checkPeer = controllingPeerForDisconnectCheck(ownerPeer, effPilot, forcedRemote, localPeer);
            if (checkPeer.isEmpty()) continue;
            boolean disc = c.isPeerDisconnected(checkPeer);
            boolean stillConn = connectedPeers.contains(checkPeer);
            if (shouldReleasePeerShipsForRole(c.isAuthority(), forcedRemote, checkPeer, disc, stillConn)) {
                toRelease.add(s);
            }
        }
        for (ShipAPI s : toRelease) {
            remoteControlled.remove(s);
            pilotForcedRemote.remove(s);
            handShipBackToNativeAi(s);
            String k = keys.get(s);
            if (k != null && !k.isEmpty()) releasedPeerShipKeys.add(k);
            log.info("Multiplayer: handed departed peer's ship " + (k == null ? s.getName() : k) + " to native AI");
        }
    }

    /** Hands ships that followed the partner back to the local computer. */
    private void releaseRemoteShips() {
        if (released) return;
        released = true;
        claimVictory.restore(engine, false);
        claimVictory.unhookDialogs();
        for (ShipAPI s : new ArrayList<ShipAPI>(remoteControlled)) {
            handShipBackToNativeAi(s);
        }
        remoteControlled.clear();
        pilotForcedRemote.clear();
        mirroredFighterLastSeenMs.clear();
        // Sweep every live ship/fighter in the engine so no lingering hull-death guard can ever leave a 1-HP immortal husk.
        try {
            if (engine != null && engine.getShips() != null) {
                for (ShipAPI s : new ArrayList<ShipAPI>(engine.getShips())) {
                    if (s != null) MirrorShipConditionSync.clearMirrorHullDeathGuard(s);
                }
            }
        } catch (RuntimeException ignored) { log.debug("Multiplayer: could not sweep hull-death guards on release", ignored); }
        try { if (engine != null) engine.setDoNotEndCombat(false); } catch (RuntimeException ignored) { log.debug("Multiplayer: could not clear doNotEndCombat on release", ignored); }
    }

    /** Pure: synthesizes a RosterShip for a combat-spawned ship/drone (e.g. station Ravelin) that has no FleetMemberAPI. */
    public static RosterShip synthesizeCombatSpawnRosterShip(String key, String variantOrHull) {
        if (key == null || key.isEmpty() || variantOrHull == null || variantOrHull.isEmpty()) return null;
        RosterShip r = new RosterShip();
        r.key = key;
        r.variant = variantOrHull;
        int idx = variantOrHull.lastIndexOf('_');
        r.hull = (idx > 0) ? variantOrHull.substring(0, idx) : variantOrHull;
        r.name = "";
        r.cr = 0.7f;
        r.hullFraction = 1f;
        return r;
    }

    private void sendReinforcementDeploy(ShipAPI s, LiveCombatController c, MultiplayerSession session) {
        try {
            FleetMemberAPI m = s.getFleetMember();
            RosterShip rs;
            if (m != null) {
                List<FleetMemberAPI> one = new ArrayList<FleetMemberAPI>(1);
                one.add(m);
                List<RosterShip> list = rosterOf(one, c.isAuthority() ? "h_" : "g_");
                if (list.isEmpty()) return;
                rs = list.get(0);
                rs.key = keyOf(s);
            } else {
                String vh = MirrorShipCapture.resolveFighterVariantId(s);
                rs = synthesizeCombatSpawnRosterShip(keyOf(s), vh);
                if (rs == null) return;
                if (s.getHullSpec() != null && s.getHullSpec().getHullId() != null && !s.getHullSpec().getHullId().isEmpty()) {
                    rs.hull = s.getHullSpec().getHullId();
                }
                if (s.getName() != null) rs.name = s.getName();
            }
            int side = authoritySide(s, c);
            MultiplayerMessage deployment = CombatProtocol.deploy(c.getBattleId(), side, rs);
            boolean initial = !initialScanDone;
            if (initial) deployment.put("initial", true);
            session.send(deployment);
            if (!initial && (c.isPvp() || (side == 0 && !isNonPeerShipKey(rs.key)))) {
                String me = c.attributionLocalPeer();
                String name = rs.name == null || rs.name.isEmpty() ? rs.hull : rs.name;
                c.attribute(CombatAttribution.Action.REINFORCEMENT_DEPLOY, me, null,
                        name == null ? "" : name, "deploy|" + me + "|" + rs.key);
            }
        } catch (RuntimeException e) { /* ignore */ }
    }

    private CombatProtocol.Aftermath captureAftermath(LiveCombatController c) {
        CombatProtocol.Aftermath af = new CombatProtocol.Aftermath();
        af.enemyId = LiveCombatGame.getActiveEnemyFleetId();
        int aliveSide0 = 0, aliveSide1 = 0, destroyedEnemy = 0;
        for (ShipAPI s : new ArrayList<ShipAPI>(engine.getShips())) {
            if (s == null || s.isFighter() || s.isShuttlePod()) continue;
            int side = authoritySide(s, c);
            boolean alive = s.isAlive() && !s.isHulk() && !s.isRetreating();
            if (side == 0 && alive) aliveSide0++;
            if (side == 1) {
                if (alive) aliveSide1++;
                else destroyedEnemy++;
            }
            CombatProtocol.ShipOutcome o = new CombatProtocol.ShipOutcome();
            o.key = keyOf(s);
            o.hull = s.getMaxHitpoints() > 0f ? Math.max(0f, Math.min(1f, s.getHitpoints() / s.getMaxHitpoints())) : 0f;
            o.cr = s.getCurrentCR();
            o.lost = !s.isAlive() || s.isHulk();
            af.ships.add(o);
        }
        af.enemyDefeated = (aliveSide1 == 0 && (destroyedEnemy > 0 || aliveSide0 > 0));
        af.winner = af.enemyDefeated ? "0" : (aliveSide0 == 0 ? "1" : "");
        af.xp = destroyedEnemy * 500L;
        return af;
    }


    /**
     * Pure bounds for the clickable PvP "Concede" button shown during live PvP combat.
     * Positioned at bottom-right so it never overlaps the top-left/top-center vanilla combat message feed,
     * the top-right Reinforcements/Deployment panel, the bottom-left ship HUD, or the bottom-center FPS readout
     * across 100%, 125%, and 150% UI scaling.
     */
    public static float[] computeConcedeButtonBounds(float screenW, float screenH) {
        float w = 136f;
        float h = 30f;
        float x = Math.max(16f, screenW - w - 16f);
        float y = 28f;
        return new float[] {x, y, w, h};
    }

    /**
     * Pure visibility check: hide the Concede overlay whenever Starsector's deployment dialog (or any modal UI)
     * is open, or outside an active PvP battle.
     */
    public static boolean shouldShowConcedeButton(boolean isPvp, boolean inLiveBattle,
                                                  boolean showingDeploymentDialog,
                                                  boolean combatOver, boolean concedeEnded) {
        return isPvp && inLiveBattle && !showingDeploymentDialog && !combatOver && !concedeEnded;
    }

    private static final String CONCEDE_BUTTON_ID = "mp_concede";

    private final class ConcedeButtonPlugin extends BaseCustomUIPanelPlugin {
        @Override public void buttonPressed(Object buttonId) {
            if (!CONCEDE_BUTTON_ID.equals(buttonId) || !active || engine == null || concedeEnded) return;
            LiveCombatController c = LiveCombatController.get();
            boolean showingDialog = false;
            try { showingDialog = engine.isUIShowingDialog(); }
            catch (RuntimeException e) { log.debug("Multiplayer: could not read combat dialog state", e); }
            if (shouldShowConcedeButton(c.isPvp(), c.isInLiveBattle(), showingDialog, engine.isCombatOver(), concedeEnded)) {
                triggerLocalPvpConcede(c);
            }
        }
    }

    private void ensureConcedePanel() {
        if (concedePanel != null) return;
        try {
            UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) return;
            float sw = Global.getSettings().getScreenWidth();
            float sh = Global.getSettings().getScreenHeight();
            float[] b = computeConcedeButtonBounds(sw, sh);
            CustomPanelAPI p = Global.getSettings().createCustom(b[2], b[3], new ConcedeButtonPlugin());
            TooltipMakerAPI host = p.createUIElement(b[2], b[3], false);
            MpUiPrimitives.addDestructiveButton(host, "Concede", CONCEDE_BUTTON_ID, b[2], b[3], 0f);
            p.addUIElement(host).inBL(0f, 0f);
            p.getPosition().inBL(b[0], b[1]);
            screen.addComponent(p);
            concedePanel = p;
            concedeParent = screen;
        } catch (RuntimeException e) {
            log.debug("Multiplayer: could not create Concede button", e);
        }
    }

    private void removeConcedePanel() {
        try {
            if (concedePanel != null && concedeParent != null) concedeParent.removeComponent(concedePanel);
        } catch (RuntimeException ignored) {}
        concedePanel = null;
        concedeParent = null;
    }

    @Override
    public void renderInWorldCoords(ViewportAPI viewport) {
        // Ship identification uses vanilla's native captain/officer portraits (no custom GL circles or overlays).
    }

    @Override
    public void renderInUICoords(ViewportAPI viewport) {
        hookClaimVictoryDialogs();
        if (claimVictory.isAuthorityClaimSent()) sentEnd = true;
        // Concede button is rendered via native CustomPanelAPI (ensureConcedePanel); no custom GL ship icons.
    }

    /** Pure: true when the ship is currently piloted by a ride-along co-pilot (never for AI or captains). */
    public static boolean isCoPilotPilotedShip(String pilotPeer, java.util.Set<String> riderPeers, String localPeer,
                                               boolean localIsRider) {
        if (pilotPeer == null || pilotPeer.isEmpty()) return false;
        if (riderPeers != null && riderPeers.contains(pilotPeer)) return true;
        return localIsRider && pilotPeer.equals(localPeer);
    }

    @Override
    public void processInputPreCoreControls(float amount, List<InputEventAPI> events) {
        hookClaimVictoryDialogs();
        if (claimVictory.isAuthorityClaimSent()) sentEnd = true;
        if (!active || engine == null || events == null || concedeEnded || engine.isCombatOver()) return;
        if (MultiplayerChatUI.isOpen()) return;
        LiveCombatController c = LiveCombatController.get();
        handleRiderReinforcementInput(events, c, MultiplayerSession.get());
    }

    private void triggerLocalPvpConcede(LiveCombatController c) {
        if (concedeEnded) return;
        concedeEnded = true;
        removeConcedePanel();
        String who = c.attributionName(c.attributionLocalPeer());
        who = CombatAttribution.sanitize(who, CombatAttribution.MAX_NAME_LENGTH);
        if (who.isEmpty()) who = "A player";
        log.info("Multiplayer: combat end | battleId=" + c.getBattleId() + " reason=concede by=" + who);
        c.concedePvp(who, new LiveCombatController.Sender() {
            @Override public void send(MultiplayerMessage m) { MultiplayerSession.get().send(m); }
        });
        engine.getCombatUI().addMessage(0, "Multiplayer: You conceded the battle.");
        try { engine.setDoNotEndCombat(false); } catch (RuntimeException ignored) {}
        engine.endCombat(0f);
    }

    /** Handles remote CB_CONCEDE (local Concede button clicks are caught in processInputPreCoreControls). */
    private void handlePvpConcedeInput(List<InputEventAPI> events, LiveCombatController c) {
        if (concedeEnded || engine.isCombatOver()) {
            removeConcedePanel();
            return;
        }
        if (c.getConcededBy() != null) {
            concedeEnded = true;
            removeConcedePanel();
            log.info("Multiplayer: combat end | battleId=" + c.getBattleId()
                    + " reason=remote_concede by=" + c.getConcededBy());
            engine.getCombatUI().addMessage(0, "Multiplayer: " + CombatAttribution.format(
                    CombatAttribution.Action.CONCEDE,
                    CombatAttribution.sanitize(c.getConcededBy(), CombatAttribution.MAX_NAME_LENGTH), ""));
            engine.endCombat(0f);
        }
    }

    /**
     * 0.7.1: In PvP, prevent Starsector's enemy CombatFleetManagerAPI from leaving auto-deployed
     * placeholder ships (undeployed opponent reserves) on the battlefield with disabled/EMP icons.
     */
    private void suppressAutoDeployedEnemies() {
        try {
            CombatFleetManagerAPI fm1 = engine.getFleetManager(1);
            if (fm1 != null) fm1.setSuppressDeploymentMessages(true);
            for (ShipAPI s : new ArrayList<ShipAPI>(engine.getShips())) {
                if (s == null || s.isFighter() || s.isShuttlePod()) continue;
                if (s.getOwner() == 1 && !remoteControlled.contains(s)) {
                    // Unregister from the enemy fleet manager first (removes it from the deployed list, refunds its
                    // deployment points and removes it and its modules from the battle). Removing the entity alone
                    // leaves a stale deployed entry in fm1, which can corrupt its bookkeeping.
                    boolean removed = false;
                    if (fm1 != null && fm1.getDeployedFleetMember(s) != null) {
                        fm1.removeDeployed(s, true);
                        removed = true;
                    }
                    if (!removed || engine.isEntityInPlay(s)) engine.removeEntity(s);
                    try {
                        FleetMemberAPI m = s.getFleetMember();
                        if (fm1 != null && m != null && fm1.getReservesCopy().contains(m)) fm1.removeFromReserves(m);
                    } catch (RuntimeException ignored) {}
                }
            }
            // Once mirrored opponent ships are active on Side 1, strip any remaining non-mirrored placeholder
            // reserves from fm1 so the deployment picker never shows a duplicated enemy fleet.
            if (fm1 != null && hasRemoteControlledOnSide1()) {
                for (FleetMemberAPI m : new ArrayList<FleetMemberAPI>(fm1.getReservesCopy())) {
                    if (m == null) continue;
                    fm1.removeFromReserves(m);
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** 0.10.0: Removes any partner stand-in mirror ships from local combat reserves so the deployment picker shows ONLY the player's own fleet. */
    private void stripPartnerMirrorReserves() {
        if (engine == null) return;
        try {
            for (int side = 0; side <= 1; side++) {
                CombatFleetManagerAPI fm = engine.getFleetManager(side);
                if (fm == null) continue;
                for (FleetMemberAPI m : new ArrayList<FleetMemberAPI>(fm.getReservesCopy())) {
                    if (m != null && PartnerFleetController.isPartnerMirrorMember(m)) {
                        fm.removeFromReserves(m);
                    }
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** 0.10.0: Compensates side-0 CombatFleetManagerAPI max strength for mirrored Co-op partner ships so local Reinforcements DP never goes negative. */
    private void reconcilePartnerDpCompensation() {
        if (engine == null) return;
        try {
            CombatFleetManagerAPI fm0 = engine.getFleetManager(0);
            if (fm0 == null) return;
            int total = 0;
            for (Map.Entry<ShipAPI, Integer> e : mirroredSide0Dp.entrySet()) {
                ShipAPI s = e.getKey();
                if (s != null && s.isAlive() && !s.isHulk() && !s.isRetreating()) {
                    total += Math.max(0, e.getValue().intValue());
                }
            }
            if (total > 0) {
                fm0.modifyFlatMax("mp_partner_dp", total);
            } else {
                fm0.modifyFlatMax("mp_partner_dp", 0);
            }
        } catch (RuntimeException ignored) {}
    }

    /** 0.10.0: Authority broadcasts map dimensions and Battle Objectives (types, coordinates, owners) to peers. */
    private void broadcastMapIfNeeded(LiveCombatController c, MultiplayerSession session, long now) {
        if (engine == null || session == null || !session.isLinked() || !c.isAuthority()) return;
        if (c.consumeMapResendNeeded()) {
            lastSentMapSig = "";
            lastMapSentMs = 0L;
        }
        if (!lastSentMapSig.isEmpty() && now - lastMapSentMs < 250L) return;
        try {
            List<CombatProtocol.ObjectiveState> objs = new ArrayList<CombatProtocol.ObjectiveState>();
            List<com.fs.starfarer.api.combat.BattleObjectiveAPI> raw = engine.getObjectives();
            if (raw != null) {
                for (com.fs.starfarer.api.combat.BattleObjectiveAPI o : raw) {
                    if (o == null || o.getLocation() == null) continue;
                    String imp = o.getImportance() == null ? "NORMAL" : o.getImportance().name();
                    objs.add(new CombatProtocol.ObjectiveState(o.getType(), imp, o.getLocation().x, o.getLocation().y, o.getOwner()));
                }
            }
            String sig = Math.round(engine.getMapWidth()) + "x" + Math.round(engine.getMapHeight()) + "|" + CombatProtocol.encodeObjectives(objs);
            if (!sig.equals(lastSentMapSig)) {
                lastSentMapSig = sig;
                lastMapSentMs = now;
                session.send(CombatProtocol.mapMessage(c.getBattleId(), engine.getMapWidth(), engine.getMapHeight(), objs));
            }
        } catch (RuntimeException ignored) {}
    }

    /** 0.10.0: Joiner syncs Battle Objective ownership (and positions if needed) from Authority's CB_MAP (flipping 0 <-> 1 in PvP). */
    private void applySyncedObjectiveOwners(LiveCombatController c) {
        if (engine == null || c == null || c.isAuthority()) return;
        List<CombatProtocol.ObjectiveState> synced = c.getSyncedObjectives();
        if (synced.isEmpty()) return;
        try {
            List<com.fs.starfarer.api.combat.BattleObjectiveAPI> local = engine.getObjectives();
            if (local == null || local.isEmpty()) return;
            boolean pvpFlip = needsPvpFrameRotation(c);
            for (CombatProtocol.ObjectiveState raw : synced) {
                CombatProtocol.ObjectiveState target = CombatProtocol.transformObjective(raw, pvpFlip);
                if (target == null) continue;
                com.fs.starfarer.api.combat.BattleObjectiveAPI best = null;
                float bestDist = Float.MAX_VALUE;
                for (com.fs.starfarer.api.combat.BattleObjectiveAPI lo : local) {
                    if (lo == null || lo.getLocation() == null) continue;
                    float dx = lo.getLocation().x - target.x;
                    float dy = lo.getLocation().y - target.y;
                    float d = dx * dx + dy * dy;
                    if (target.type.equals(lo.getType()) && d < bestDist) {
                        bestDist = d;
                        best = lo;
                    }
                }
                if (best != null && best.getOwner() != target.owner) {
                    best.setOwner(target.owner);
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /**
     * 0.10.0: Keeps vanilla "Incoming vessels:" feed rows from synced ships. On a Co-op/PvP Joiner the enemy side (fm1)
     * is driven by synced Authority/opponent ships, so its deployment messages stay hidden for the whole live battle.
     * On a Co-op Authority client, partner ally ships are mirrored onto the player's own side (fm0); that side is kept
     * hidden only while the deployment dialog is closed, so the player's own deployment-picker waves still print
     * exactly as in vanilla.
     */
    private void suppressSyncedSideDeploymentMessages(LiveCombatController c, MultiplayerSession session) {
        if (engine == null || c == null || session == null || !session.isLinked()) return;
        if (!(c.isInLiveBattle() || c.getPhase() == LiveCombatController.Phase.ENDED)) return;
        try {
            if (!c.isAuthority()) {
                CombatFleetManagerAPI fm1 = engine.getFleetManager(1);
                if (fm1 != null && !fm1.isSuppressDeploymentMessages()) fm1.setSuppressDeploymentMessages(true);
            }
            if (!c.isPvp()) {
                CombatFleetManagerAPI fm0 = engine.getFleetManager(0);
                if (fm0 != null) {
                    boolean dialogOpen = engine.getCombatUI() != null && engine.getCombatUI().isShowingDeploymentDialog();
                    if (!dialogOpen) {
                        if (!fm0.isSuppressDeploymentMessages()) fm0.setSuppressDeploymentMessages(true);
                    } else if (fm0.isSuppressDeploymentMessages()) {
                        fm0.setSuppressDeploymentMessages(false);
                    }
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** Pure helper: synthesizes a terminal ShipState when a previously-deployed local ship disappears from engine.getShips(). */
    public static ShipState buildMissingShipTerminalState(ShipState last, boolean retreated, boolean disabled) {
        if (last == null || last.key == null || last.key.isEmpty()) return null;
        ShipState st = new ShipState();
        st.key = last.key;
        st.side = last.side;
        st.x = last.x;
        st.y = last.y;
        st.facing = last.facing;
        st.vx = last.vx;
        st.vy = last.vy;
        st.angVel = last.angVel;
        st.hull = 0f;
        st.armor = 0f;
        st.cr = last.cr;
        st.set(CombatProtocol.F_ALIVE, false);
        st.set(CombatProtocol.F_RETREATED, retreated);
        st.set(CombatProtocol.F_DISABLED, !retreated && disabled);
        st.set(CombatProtocol.F_DESTROYED, !retreated && !disabled);
        st.set(CombatProtocol.F_FIGHTER, last.has(CombatProtocol.F_FIGHTER));
        return st;
    }

    private void appendMissingLocalTerminalStates(LiveCombatController c, Set<String> seenLocalKeys, List<ShipState> out) {
        Set<String> retreatedIds = new HashSet<String>();
        Set<String> disabledIds = new HashSet<String>();
        try {
            for (int side = 0; side <= 1; side++) {
                CombatFleetManagerAPI fm = engine.getFleetManager(side);
                if (fm == null) continue;
                for (FleetMemberAPI m : fm.getRetreatedCopy()) {
                    if (m != null && m.getId() != null) retreatedIds.add(m.getId());
                }
                for (FleetMemberAPI m : fm.getDisabledCopy()) {
                    if (m != null && m.getId() != null) disabledIds.add(m.getId());
                }
            }
        } catch (RuntimeException ignored) {}
        for (String k : deployedLocalKeys) {
            ShipAPI liveShip = byKey.get(k);
            boolean handedToRemotePilot = liveShip != null && pilotForcedRemote.contains(liveShip)
                    && engine.getShips().contains(liveShip);
            if (!shouldEmitMissingLocalTerminalState(seenLocalKeys.contains(k), handedToRemotePilot)) {
                missingLocalBroadcastsLeft.remove(k);
                missingLocalTerminalStates.remove(k);
                continue;
            }
            ShipState last = lastSentLocalState.get(k);
            if (last == null || last.has(CombatProtocol.F_FIGHTER)) continue;
            if (!missingLocalBroadcastsLeft.containsKey(k)) {
                boolean retreated = false;
                boolean disabled = false;
                for (String rid : retreatedIds) {
                    if (k.equals(rid) || k.endsWith("_" + rid)) { retreated = true; break; }
                }
                if (!retreated) {
                    for (String did : disabledIds) {
                        if (k.equals(did) || k.endsWith("_" + did)) { disabled = true; break; }
                    }
                }
                ShipState term = buildMissingShipTerminalState(last, retreated, disabled);
                if (term != null) {
                    missingLocalTerminalStates.put(k, term);
                    missingLocalBroadcastsLeft.put(k, Integer.valueOf(6));
                    log.info("Multiplayer: replicating terminal state for local ship " + k
                            + " (destroyed=" + term.has(CombatProtocol.F_DESTROYED)
                            + ", disabled=" + term.has(CombatProtocol.F_DISABLED)
                            + ", retreated=" + term.has(CombatProtocol.F_RETREATED) + ")");
                }
            }
            Integer left = missingLocalBroadcastsLeft.get(k);
            if (left != null && left.intValue() > 0) {
                ShipState term = missingLocalTerminalStates.get(k);
                if (term != null) out.add(term);
                missingLocalBroadcastsLeft.put(k, Integer.valueOf(left.intValue() - 1));
            }
        }
    }

    /**
     * Pure decision: returns true only when we should bind local player control to an own ship.
     * Always returns false while the deployment dialog is open or a vanilla Tab -> click ship -> X shuttle pod transfer is in progress.
     */
    public static boolean shouldEnsurePlayerControl(boolean showingDeploymentDialog, boolean shuttleTransferActive,
                                                    boolean playerShipMissingOrDead, boolean playerShipIsRemoteMirror) {
        if (showingDeploymentDialog || shuttleTransferActive) return false;
        return playerShipMissingOrDead || playerShipIsRemoteMirror;
    }

    /**
     * Ensures the local player (especially Player 2 joining an active co-op battle) always has control of their
     * own ship and never loses control to a mirrored ship, while staying completely out of the way of vanilla
     * Tab -> click ship -> X shuttle pod ship transfers.
     */
    private void ensureLocalPlayerShipControl(LiveCombatController c) {
        if (engine == null) return;
        try {
            boolean dialogOpen = engine.getCombatUI() != null && engine.getCombatUI().isShowingDeploymentDialog();
            ShipAPI curr = engine.getPlayerShip();
            ShipAPI xferFrom = engine.getShipPlayerIsTransferringCommandFrom();
            ShipAPI xferTo = engine.getShipPlayerIsTransferringCommandTo();
            boolean shuttleActive = xferFrom != null || xferTo != null || (curr != null && curr.isShuttlePod());
            observeIndependentLocalTransfer(LiveCombatController.get(), curr, shuttleActive);

            if (!shuttleActive && curr != null && RiderCombatParity.localIsRider() && !c.isPvp()
                    && remoteControlled.contains(curr) && curr.isAlive() && !curr.isHulk()
                    && !riderTakeoverShips.contains(curr)) {
                MultiplayerSession rs = MultiplayerSession.get();
                RiderCombatParity parity = RiderCombatParity.get();
                String k = keyOf(curr);
                String me = rs.getLocalPeerId();
                Set<String> riders = RiderCombatParity.riderPeers(rs);
                boolean fleetShip = RiderCombatParity.isHostFleetShipKey(k, me, false, true, riders,
                        RiderCombatParity.knownPeers(c, rs));
                String pilot = parity.effectivePilotOf(k);
                if (RiderCombatParity.canRiderTakeCommand(true, true, fleetShip, true, false, pilot, me)) {
                    remoteControlled.remove(curr);
                    riderTakeoverShips.add(curr);
                    releaseMirroredShipForLocalControl(curr);
                    log.info("Multiplayer: combat command_transfer | battleId=" + c.getBattleId()
                            + " rider=" + me + " took command of Host-fleet ship " + k);
                } else {
                    log.info("Multiplayer: combat command_transfer | battleId=" + c.getBattleId()
                            + " rider=" + me + " cannot take " + k + " (hostFleetShip=" + fleetShip
                            + ", pilotedBy=" + (pilot.isEmpty() ? "-" : pilot) + ")");
                }
            }
            if (!shuttleActive && curr != null && curr != lastObservedPlayerShip
                    && curr.isAlive() && !curr.isHulk() && !remoteControlled.contains(curr)) {
                if (lastObservedPlayerShip != null) {
                    log.info("Multiplayer: player command transferred to " + curr.getName());
                }
                curr.setControlsLocked(false);
                lastObservedPlayerShip = curr;
            }

            boolean isRemote = (curr != null && remoteControlled.contains(curr) && !riderTakeoverShips.contains(curr));
            if (curr != null && !isRemote && !curr.isShuttlePod() && curr.isAlive() && !curr.isHulk()) {
                localPlayerControlledRealShip = true;
            }
            boolean missingOrDead = (curr == null || !curr.isAlive() || curr.isHulk());
            if (curr != null && localPlayerControlledRealShip && (!curr.isAlive() || curr.isHulk())) {
                // Vanilla: when your piloted ship is destroyed you stay on the hulk until you press Tab -> click ship -> X
                // to launch a Command Shuttle. Never auto-transfer to another ship.
                missingOrDead = false;
            }
            if (!shuttleActive && curr != null && !isRemote && curr.isAlive() && !curr.isHulk()
                    && RiderCombatParity.localIsRider()) {
                if (lastRiderPilotedShip != curr && lastRiderPilotedShip != null
                        && riderTakeoverShips.contains(lastRiderPilotedShip)) {
                    // handled by reconcilePilotOwnership once the pilot map updates
                }
                lastRiderPilotedShip = curr;
            }
            if (!shouldEnsurePlayerControl(dialogOpen, shuttleActive, missingOrDead, isRemote)) return;

            ShipAPI best = null;
            float bestDp = -1f;
            for (ShipAPI s : engine.getShips()) {
                if (s == null || s.getOwner() != 0 || s.isFighter() || s.isShuttlePod() || s.getParentStation() != null) continue;
                if (!s.isAlive() || s.isHulk() || remoteControlled.contains(s) || !isOwnShip(s)) continue;
                FleetMemberAPI fm = s.getFleetMember();
                if (fm != null && fm.isFlagship()) {
                    best = s;
                    break;
                }
                float dp = fm != null ? fm.getDeploymentPointsCost() : 0f;
                if (dp > bestDp) {
                    bestDp = dp;
                    best = s;
                }
            }
            if (best != null) {
                best.setControlsLocked(false);
                if (best.getShipAI() instanceof RemoteMirrorShipAI) {
                    best.resetDefaultAI();
                }
                engine.setPlayerShipExternal(best);
                lastObservedPlayerShip = best;
                log.info("Multiplayer: assigned local player control to " + best.getName()
                        + " (wasRemote=" + isRemote + ", wasMissingOrDead=" + missingOrDead + ")");
            }
        } catch (RuntimeException ignored) {}
    }

    private boolean hasRemoteControlledOnSide1() {
        for (ShipAPI s : remoteControlled) {
            if (s != null && s.getOwner() == 1 && !s.isFighter()) return true;
        }
        return false;
    }

    /** Pure: true when a ship system is active, charging up, or on and should be latched for the next 20 Hz CB_SHIPS tick. */
    public static boolean shouldLatchSystemActive(boolean isActive, boolean isOn, boolean isChargeup) {
        return isActive || isOn || isChargeup;
    }

    /** Every-frame weapon firing & ship-system latch so rapid shots and instant systems between 50ms ticks are never missed. */
    private void latchLocalWeaponFiring(LiveCombatController c) {
        if (engine == null || c == null) return;
        try {
            for (ShipAPI s : engine.getShips()) {
                if (s == null || s.isShuttlePod() || s.getParentStation() != null || s.isStationModule()) continue;
                if (!locallyControlled(s, c)) continue;
                String k = keyOf(s);
                String bits = MirrorShipWeaponsSync.captureFiringBits(s);
                if (bits != null && !bits.isEmpty()) {
                    latchedFiringBitsByKey.put(k, MirrorShipWeaponsSync.mergeFiringBits(latchedFiringBitsByKey.get(k), bits));
                }
                com.fs.starfarer.api.combat.ShipSystemAPI sys = s.getSystem();
                if (sys != null && shouldLatchSystemActive(sys.isActive(), sys.isOn(), sys.isChargeup())) {
                    latchedSystemActiveKeys.add(k);
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** Installs RemoteMirrorShipAI on a bound remote-controlled ship so local vanilla AI never diverges. */
    private void installRemoteMirrorAi(ShipAPI s) {
        if (s == null || s == engine.getPlayerShip()) return;
        try {
            if (!(s.getShipAI() instanceof RemoteMirrorShipAI)) {
                s.setShipAI(new RemoteMirrorShipAI());
            }
            s.setHoldFire(false);
            MirrorShipWeaponsSync.suppressMirroredCarrierLaunchBays(s, engine, remoteControlled);
            List<com.fs.starfarer.api.combat.WeaponGroupAPI> groups = s.getWeaponGroupsCopy();
            if (groups != null) {
                for (com.fs.starfarer.api.combat.WeaponGroupAPI grp : groups) {
                    if (grp != null && grp.isAutofiring()) grp.toggleOff();
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /**
     * Pure: returns true when Starsector's vanilla CombatEngine must be prevented from prematurely ending
     * combat (e.g., PvP while waiting for the opponent to click Deploy and side 1 has 0 ships, or Co-op
     * joiner while authority is still driving the battle).
     */
    public static boolean shouldPreventPrematureCombatEnd(boolean isPvp, boolean isAuthority,
                                                          boolean inLiveBattle, boolean concedeEnded,
                                                          boolean hasEndMessage, boolean partnerLeft,
                                                          boolean pvpOpponentHasDeployed,
                                                          boolean joinerHasMirroredEnemies) {
        if (!inLiveBattle || concedeEnded || hasEndMessage || partnerLeft) return false;
        if (isPvp) {
            // Only while the opponent has not deployed yet: once their mirrored ships are on Side 1,
            // vanilla decides the end normally (a wiped side, retreat, or concede must still finish).
            return !pvpOpponentHasDeployed;
        }
        // Co-op joiner: authority owns combat end (CB_END), so keep combat alive until CB_END or partnerLeft.
        return !isAuthority;
    }

    private void updatePrematureCombatEndGuard(LiveCombatController c) {
        if (engine == null || c == null) return;
        try {
            boolean hold = shouldPreventPrematureCombatEnd(
                    c.isPvp(), c.isAuthority(), c.isInLiveBattle(), concedeEnded,
                    c.getEndMessage() != null, c.partnerLeft(), pvpOpponentHasDeployed,
                    hasRemoteControlledOnSide1());
            if (hold) {
                if (c.isPvp()) {
                    engine.setCombatNotOverForAtLeast(2f);
                    engine.setDoNotEndCombat(true);
                } else {
                    claimVictory.applyGuard(engine, c, true);
                }
            } else {
                if (!c.isPvp()) claimVictory.applyGuard(engine, c, false);
                if (prematureEndGuardActive) {
                    engine.setDoNotEndCombat(false);
                    engine.setCombatNotOverFor(0f);
                }
            }
            prematureEndGuardActive = hold;
        } catch (RuntimeException ignored) {}
    }

    /** Pure: finds an unbound authority enemy key whose roster hull matches a local station hull. */
    public static String matchUnboundStationKey(String localHullId, Set<String> authEnemyKeys,
                                                Set<String> alreadyBoundKeys, List<RosterShip> enemyRoster) {
        if (localHullId == null || localHullId.isEmpty() || authEnemyKeys == null || enemyRoster == null) return null;
        for (RosterShip r : enemyRoster) {
            if (r == null || r.key == null || !authEnemyKeys.contains(r.key)) continue;
            if (alreadyBoundKeys != null && alreadyBoundKeys.contains(r.key)) continue;
            if (localHullId.equals(r.hull)) return r.key;
        }
        return null;
    }

    /** 0.10.1: On Co-op Joiner, binds matched Side 1 enemy ships/stations to authority AI mirror and cleanly unregisters unmatched local AI duplicates. */
    private void suppressUnmatchedJoinerEnemies(LiveCombatController c) {
        if (engine == null || c == null || c.isAuthority() || c.isPvp() || !c.hasReceivedAuthorityShips()) return;
        try {
            CombatFleetManagerAPI fm1 = engine.getFleetManager(1);
            if (fm1 != null) fm1.setSuppressDeploymentMessages(true);
            Set<String> authEnemies = c.getLatestAuthorityEnemyKeys();
            for (ShipAPI s : new ArrayList<ShipAPI>(engine.getShips())) {
                if (s == null || s.isFighter() || s.isShuttlePod() || s.isStationModule() || s.getParentStation() != null) continue;
                if (s.getOwner() != 1) continue;
                if (remoteControlled.contains(s)) continue;
                String k = keyOf(s);
                if (authEnemies != null && authEnemies.contains(k) && !spawnedPartner.contains(k)) {
                    byKey.put(k, s);
                    remoteControlled.add(s);
                    spawnedPartner.add(k);
                    installRemoteMirrorAi(s);
                    continue;
                }
                if (s.isStation() && authEnemies != null) {
                    String localHull = (s.getHullSpec() != null) ? s.getHullSpec().getHullId() : null;
                    String stationKey = matchUnboundStationKey(localHull, authEnemies, spawnedPartner, c.getEnemyRoster());
                    if (stationKey != null) {
                        keys.put(s, stationKey);
                        byKey.put(stationKey, s);
                        remoteControlled.add(s);
                        spawnedPartner.add(stationKey);
                        installRemoteMirrorAi(s);
                        continue;
                    }
                }
                // Cleanly unregister unmatched local AI ship from fm1 before removing entity so DP bookkeeping stays exact.
                boolean removed = false;
                if (fm1 != null && fm1.getDeployedFleetMember(s) != null) {
                    fm1.removeDeployed(s, true);
                    removed = true;
                }
                if (!removed || engine.isEntityInPlay(s)) engine.removeEntity(s);
                try {
                    FleetMemberAPI m = s.getFleetMember();
                    if (fm1 != null && m != null && fm1.getReservesCopy().contains(m)) fm1.removeFromReserves(m);
                } catch (RuntimeException ignored) {}
            }
            // Once authority-driven Side 1 ships are active, strip remaining placeholder reserves so local Side 1 AI
            // cannot independently deploy divergent ships.
            if (fm1 != null && hasRemoteControlledOnSide1()) {
                for (FleetMemberAPI m : new ArrayList<FleetMemberAPI>(fm1.getReservesCopy())) {
                    if (m == null) continue;
                    fm1.removeFromReserves(m);
                }
            }
        } catch (RuntimeException ignored) {}
    }
}
