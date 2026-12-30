package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.campaign.CargoAPI.CargoItemType;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.CustomCampaignEntityAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.LocationAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.impl.campaign.ids.Entities;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI.SkillLevelAPI;
import com.fs.starfarer.api.characters.OfficerDataAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.util.Misc;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.SharedFleetProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.SharedFleetProtocol.EditLock;
import com.makethefuture.multiplayer.net.SharedFleetProtocol.OfficerRec;
import com.makethefuture.multiplayer.net.SharedFleetProtocol.ShipRec;
import com.makethefuture.multiplayer.net.SharedFleetProtocol.Snapshot;
import com.makethefuture.multiplayer.net.TradeProtocol.Bundle;
import com.makethefuture.multiplayer.net.TradeProtocol.Entry;
import com.makethefuture.multiplayer.net.TradeProtocol.ShipDesign;

/**
 * Mirrored rider playerFleet + fleet-wide single-editor lock.
 *
 * Host: captures the shared fleet (ships, fits, hull/CR, officers, captains, cargo, supplies, fuel,
 * crew, marines, credits) and sends SHARED_FLEET_SYNC to every rider; arbitrates the lock;
 * applies SHARED_FLEET_EDIT_PUSH from the lock holder and rebroadcasts.
 *
 * Rider: applies the mirror onto the local playerFleet (keeping ship ids so riderShipId and owner
 * tags stay meaningful), and while it does not hold the lock pins supplies, fuel, credits, crew and
 * marines to the latest Host snapshot so local logistics drain and monthly salaries never drift.
 *
 * Vanilla: O (CORE_OFFICERS) opens the Officers sub-panel inside CoreUITabId.FLEET, so the managed
 * screens are the FLEET and CARGO core tabs.
 */
public final class SharedFleetMirrorController {
    private static final Logger log = Global.getLogger(SharedFleetMirrorController.class);
    private static final SharedFleetMirrorController INSTANCE = new SharedFleetMirrorController();
    public static SharedFleetMirrorController get() { return INSTANCE; }
    private SharedFleetMirrorController() {}

    private static final long HOST_SYNC_INTERVAL_MS = 1000L;
    static final long LIVE_PUSH_INTERVAL_MS = 250L;
    private static final String CAPTAIN_PLAYER = "@player";

    private final EditLock lock = new EditLock();
    private Snapshot lastHostSnapshot = null;
    private String lastHostEncoded = "";
    private long lastHostSyncMs = 0L;
    private long seq = 0L;

    private Snapshot riderMirror = null;
    private Map<String, String> lastBroadcastRiderAssignments = new LinkedHashMap<String, String>();
    private Set<String> lastBroadcastMirrorPeers = new LinkedHashSet<String>();
    private long lastRiderCaptainRestoreMs = 0L;
    private boolean localHoldsLock = false;
    private boolean lockRequested = false;
    private boolean deniedWhileOpen = false;
    private boolean managedTabWasOpen = false;
    private long localLockToken = 0L;
    private long localLockBaseSeq = 0L;
    private long localEditSeq = 0L;
    private String lastLivePushedBody = "";
    private long lastLivePushMs = 0L;
    private final Set<String> knownPodIdsBeforeDenied = new LinkedHashSet<String>();
    private boolean knownPodIdsCaptured = false;
    /** Rider pod guard survives closing a denied screen, until the rider is granted the edit lock. */
    private boolean riderDeniedPodGuard = false;
    private boolean riderPendingPodBaseline = false;
    private LocationAPI riderPodGuardLocation = null;
    private boolean riderSharedMarketView = false;
    private Snapshot riderConcurrentBaseline = null;
    private final Map<String, Integer> riderMarketBaseline = new LinkedHashMap<String, Integer>();
    private long riderMarketBaselineCredits = 0L;
    private boolean riderMarketBaselineValid = false;
    private final Set<String> pendingMarketTxIds = new LinkedHashSet<String>();
    private long pendingMarketTxUntilMs = 0L;
    private long marketTxSeq = 0L;
    private String lastNotice = "";
    private long lastPinLogMs = 0L;
    private int pinCorrections = 0;

    private boolean hasSavedPreRideStoryPoints = false;
    private int savedPreRideStoryPoints = 0;
    private long savedPreRideBonusXp = 0L;

    /** Restores a rider's own pre-ride Story Points and bonus XP when leaving the Host's fleet. */
    public void restorePreRideStoryPoints(SectorAPI sector) {
        int sp;
        long bxp;
        synchronized (this) {
            if (!hasSavedPreRideStoryPoints) return;
            sp = savedPreRideStoryPoints;
            bxp = savedPreRideBonusXp;
        }
        try {
            PersonAPI player = sector == null ? null : sector.getPlayerPerson();
            if (player == null || player.getStats() == null) {
                log.warn("Multiplayer: pre-ride Story Points not restored because player stats are unavailable; saved values retained");
                return;
            }
            player.getStats().setStoryPoints(Math.max(0, sp));
            player.getStats().setBonusXp(Math.max(0L, bxp));
            synchronized (this) {
                hasSavedPreRideStoryPoints = false;
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not restore pre-ride Story Points; saved values retained | error=" + e);
        }
    }

    private final List<FleetMemberAPI> stashedForBattle = new ArrayList<FleetMemberAPI>();
    private final List<String> stashedOrderIds = new ArrayList<String>();

    /**
     * Rider combat deployment scope until combat parity lands: temporarily take every mirrored ship
     * except the assigned rider ship out of the local playerFleet before the battle starts.
     */
    public void stashMirroredShipsForRiderBattle(SectorAPI sector) {
        if (sector == null || !RiderFleetController.get().isLocalRider()) return;
        String assigned = RiderFleetController.get().getLocalRiderShipId();
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null || pf.getFleetData() == null) return;
        stashedOrderIds.clear();
        int n = 0;
        for (FleetMemberAPI m : new ArrayList<FleetMemberAPI>(pf.getFleetData().getMembersListCopy())) {
            if (m == null || m.isFighterWing()) continue;
            if (m.getId() != null && !m.getId().isEmpty()) stashedOrderIds.add(m.getId());
            if (assigned.equals(m.getId())) continue;
            stashedForBattle.add(m);
            pf.getFleetData().removeFleetMember(m);
            n++;
        }
        if (n > 0) log.info("Multiplayer: rider battle deployment scoped to assigned ship | stashed=" + n);
    }

    /** Restores ships stashed for a rider battle (the next Host sync reconciles any battle changes). */
    public void restoreMirroredShipsAfterRiderBattle(SectorAPI sector) {
        if (stashedForBattle.isEmpty() || sector == null) return;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null || pf.getFleetData() == null) return;
        int n = 0;
        for (FleetMemberAPI m : stashedForBattle) {
            boolean present = false;
            for (FleetMemberAPI e : pf.getFleetData().getMembersListCopy()) {
                if (e != null && m.getId() != null && m.getId().equals(e.getId())) { present = true; break; }
            }
            if (!present) { pf.getFleetData().addFleetMember(m); n++; }
        }
        if (!stashedOrderIds.isEmpty()) {
            reorderFleetMembers(pf.getFleetData(), stashedOrderIds);
        }
        stashedForBattle.clear();
        stashedOrderIds.clear();
        log.info("Multiplayer: rider battle ended, mirrored ships restored | restored=" + n);
    }

    /** Host fleet captured when a rider acquired the lock; Host edits are reverted to it while the rider edits. */
    private Snapshot riderEditBaseline = null;
    private boolean hostDeniedNoticeShown = false;
    private boolean hostWasOnBlockedScreen = false;
    private long lastHostRevertLogMs = 0L;

    private final List<MultiplayerMessage> inbox = new ArrayList<MultiplayerMessage>();

    /** True while the local player has the partner menu open or a trade pending/active: the lock is kept for it. */
    private boolean tradeLockWanted = false;
    /** Rider: the Host refused the trade lock request. */
    private boolean tradeLockDenied = false;
    /** Rider: a trade lock request is waiting for the Host's answer. */
    private boolean tradeLockPending = false;

    public synchronized boolean localHoldsLock() { return localHoldsLock; }
    public EditLock lock() { return lock; }

    List<FleetMemberAPI> stashedMembersForPortraits() {
        return new ArrayList<FleetMemberAPI>(stashedForBattle);
    }

    public synchronized void reset() {
        lock.clear();
        lastHostSnapshot = null;
        lastHostEncoded = "";
        riderMirror = null;
        lastBroadcastRiderAssignments = new LinkedHashMap<String, String>();
        lastBroadcastMirrorPeers = new LinkedHashSet<String>();
        lastRiderCaptainRestoreMs = 0L;
        localHoldsLock = false;
        lockRequested = false;
        deniedWhileOpen = false;
        managedTabWasOpen = false;
        localLockToken = 0L;
        localLockBaseSeq = 0L;
        localEditSeq = 0L;
        lastLivePushedBody = "";
        lastLivePushMs = 0L;
        knownPodIdsBeforeDenied.clear();
        knownPodIdsCaptured = false;
        riderDeniedPodGuard = false;
        riderPendingPodBaseline = false;
        riderPodGuardLocation = null;
        riderSharedMarketView = false;
        riderConcurrentBaseline = null;
        riderMarketBaseline.clear();
        riderMarketBaselineCredits = 0L;
        riderMarketBaselineValid = false;
        pendingMarketTxIds.clear();
        pendingMarketTxUntilMs = 0L;
        tradeLockWanted = false;
        tradeLockDenied = false;
        tradeLockPending = false;
        hasSavedPreRideStoryPoints = false;
        inbox.clear();
    }

    // ------------------------------------------------------------------ trade lock (rider trade initiation)

    public synchronized boolean isTradeLockWanted() { return tradeLockWanted; }

    /** True when the shared fleet exists locally: the Host with at least one rider, or a local rider. */
    public boolean sharedFleetActive(MultiplayerSession session) {
        if (session == null) return false;
        if (session.isHostSide()) return session.isLinked() && hasRiders(session);
        return session.isLinked() && RiderFleetController.get().isLocalRider();
    }

    /**
     * Asks for the single-editor lock on behalf of a trade (partner menu / trade session).
     * Returns 1 when the local player holds it, 0 while a rider waits for the Host, -1 when refused.
     */
    public int requestTradeLock(SectorAPI sector) {
        MultiplayerSession session = MultiplayerSession.get();
        if (!sharedFleetActive(session)) return 1;
        boolean host = session.isHostSide();
        if (host) {
            synchronized (this) { tradeLockWanted = true; }
            if (lock.request(SharedFleetProtocol.HOST_PEER_ID, session.myDisplayName())) {
                synchronized (this) { localHoldsLock = true; }
                return 1;
            }
            synchronized (this) { tradeLockWanted = false; }
            return -1;
        }
        synchronized (this) {
            tradeLockWanted = true;
            if (localHoldsLock) return 1;
            if (tradeLockDenied) return -1;
            if (tradeLockPending) return 0;
            tradeLockPending = true;
        }
        String me = session.getMyPeerId();
        session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_REQ)
                .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", me));
        log.info("Multiplayer: shared fleet lock requested for trade | peer=" + me);
        return 0;
    }

    /** Name of the player currently holding the lock, for the refusal notice. */
    public String tradeLockHolderName(MultiplayerSession session) {
        if (session != null && session.isHostSide()) return lock.holderName();
        return tradeLockHolderNameSeen;
    }
    private volatile String tradeLockHolderNameSeen = "";

    /**
     * Trade / partner menu finished: stop keeping the lock for the trade. When no managed screen is open,
     * a rider pushes the (possibly traded) shared fleet back to the Host and releases the lock; the Host
     * releases its own lock and rebroadcasts.
     */
    public void endTradeLock(SectorAPI sector, boolean pushRiderChanges) {
        MultiplayerSession session = MultiplayerSession.get();
        boolean wanted;
        synchronized (this) {
            wanted = tradeLockWanted;
            tradeLockWanted = false;
            tradeLockDenied = false;
            tradeLockPending = false;
        }
        if (!wanted || sector == null || !sharedFleetActive(session)) return;
        if (managedTabOpen(sector)) return; // the open Fleet/Cargo screen keeps the lock until it closes
        boolean host = session.isHostSide();
        boolean holds;
        synchronized (this) { holds = localHoldsLock; }
        if (host) {
            if (holds && lock.release(SharedFleetProtocol.HOST_PEER_ID)) {
                log.info("Multiplayer: shared fleet lock released after trade | holder=host");
                broadcastSnapshot(sector, session, true);
            }
            synchronized (this) { localHoldsLock = false; }
            return;
        }
        String me = session.getMyPeerId();
        if (holds && pushRiderChanges && sector.getPlayerFleet() != null) {
            Snapshot edited = capture(sector.getPlayerFleet(), 0L, true);
            Snapshot baseSnap;
            synchronized (this) { baseSnap = riderMirror; }
            enforceRiderHumanShipGuardrails(sector, session, sector.getPlayerFleet(), edited, baseSnap, false, me);
            long tok;
            long bSeq;
            long eSeq;
            synchronized (this) {
                tok = localLockToken;
                bSeq = localLockBaseSeq;
                eSeq = ++localEditSeq;
            }
            session.send(new MultiplayerMessage(SharedFleetProtocol.SHARED_FLEET_EDIT_PUSH)
                    .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", me)
                    .put("live", false)
                    .put("token", tok)
                    .put("editSeq", eSeq)
                    .put("baseSeq", bSeq)
                    .put("snap", SharedFleetProtocol.encodeSnapshot(edited)));
            log.info("Multiplayer: rider trade result pushed to Host | peer=" + me + " ships=" + edited.shipCount()
                    + " credits=" + edited.credits);
        }
        session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_RELEASE)
                .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", me));
        synchronized (this) {
            localHoldsLock = false;
            localLockToken = 0L;
            localLockBaseSeq = 0L;
            localEditSeq = 0L;
        }
        if (holds) log.info("Multiplayer: shared fleet lock released after trade | peer=" + me);
    }

    /**
     * Host disconnect recovery: clears the single-editor lock and any pending trade lock request so no
     * player is left with a locked Fleet, Cargo, Officers, or trade screen after the Host is gone.
     */
    public synchronized void clearLocksForDisconnect() {
        boolean held = lock.isHeld() || localHoldsLock || tradeLockWanted || tradeLockPending;
        lock.clear();
        localHoldsLock = false;
        lockRequested = false;
        tradeLockWanted = false;
        tradeLockDenied = false;
        tradeLockPending = false;
        riderEditBaseline = null;
        if (held) log.info("Multiplayer: shared fleet lock cleared | reason=host-disconnect");
    }

    /** Host side: release the lock if its holder disconnected. */
    public void onPeerDisconnected(String peerId) {
        if (lock.onPeerDisconnected(peerId)) {
            log.info("Multiplayer: shared fleet lock auto-released | holder=" + peerId + " reason=disconnect");
            synchronized (this) { lastHostEncoded = ""; }
        }
        RiderTradeLockController.get().onPeerDisconnected(peerId);
    }

    // ------------------------------------------------------------------ capture / apply

    static Snapshot capture(CampaignFleetAPI fleet, long seq) {
        boolean riderLocal = false;
        try {
            MultiplayerSession sess = MultiplayerSession.get();
            riderLocal = sess != null && !sess.isHostSide() && RiderFleetController.get().isLocalRider();
        } catch (RuntimeException ignored) {}
        return capture(fleet, seq, riderLocal);
    }

    static Snapshot capture(CampaignFleetAPI fleet, long seq, boolean riderLocal) {
        Snapshot s = new Snapshot();
        s.seq = seq;
        if (fleet == null) return s;
        FleetDataAPI fd = fleet.getFleetData();
        CargoAPI cargo = fleet.getCargo();
        PersonAPI player = null;
        try { player = Global.getSector().getPlayerPerson(); } catch (RuntimeException ignored) {}
        if (player != null && player.getStats() != null) {
            try { s.storyPoints = Math.max(0, player.getStats().getStoryPoints()); } catch (RuntimeException ignored) {}
            try { s.bonusXp = Math.max(0L, player.getStats().getBonusXp()); } catch (RuntimeException ignored) {}
        }
        if (cargo != null) {
            try { s.credits = Math.max(0L, Math.round(cargo.getCredits().get())); } catch (RuntimeException ignored) {}
            try { s.supplies = Math.max(0f, cargo.getSupplies()); } catch (RuntimeException ignored) {}
            try { s.fuel = Math.max(0f, cargo.getFuel()); } catch (RuntimeException ignored) {}
            try { s.crew = Math.max(0, cargo.getCrew()); } catch (RuntimeException ignored) {}
            try { s.marines = Math.max(0, cargo.getMarines()); } catch (RuntimeException ignored) {}
            Bundle items = new Bundle();
            for (CargoStackAPI st : cargo.getStacksCopy()) {
                try {
                    if (st == null || st.isNull() || st.getSize() <= 0) continue;
                    if (st.isSupplyStack() || st.isFuelStack() || st.isCrewStack() || st.isMarineStack()) continue;
                    if (st.isCommodityStack() && PlayerTradeSubmarketPlugin.CASH_COMMODITY_ID.equals(st.getCommodityId())) continue;
                    CargoItemType t = st.getType();
                    if (t == CargoItemType.SPECIAL) {
                        SpecialItemData sd = st.getSpecialDataIfSpecial();
                        if (sd != null) items.entries.add(Entry.item("SPECIAL", sd.getId(), sd.getData(), st.getSize()));
                    } else if (t != CargoItemType.NULL) {
                        Object d = st.getData();
                        if (d instanceof String) items.entries.add(Entry.item(t.name(), (String) d, "", st.getSize()));
                    }
                } catch (RuntimeException ignored) {}
            }
            s.items = com.makethefuture.multiplayer.net.TradeProtocol.encodeBundle(items);
            try {
                FleetDataAPI moth = cargo.getMothballedShips();
                if (moth != null) {
                    for (FleetMemberAPI m : moth.getMembersListCopy()) {
                        if (m == null || m.isFighterWing()) continue;
                        s.mothballed.add(shipRec(fleet, m, player, false, riderLocal));
                    }
                }
            } catch (RuntimeException ignored) {}
        }
        if (fd != null) {
            Set<String> capturedOfficerIds = new LinkedHashSet<String>();
            try {
                for (OfficerDataAPI od : fd.getOfficersCopy()) {
                    if (od == null || od.getPerson() == null) continue;
                    PersonAPI p = od.getPerson();
                    if (!SharedFleetProtocol.isOfficerPoolEligible(p.getId(), p.isPlayer(), RiderOfficerController.isRiderOfficer(p))) {
                        continue;
                    }
                    OfficerRec o = officerRec(p);
                    s.officers.add(o);
                    if (!o.id.isEmpty()) capturedOfficerIds.add(o.id);
                }
            } catch (RuntimeException ignored) {}
            FleetMemberAPI flag = fleet.getFlagship();
            if (flag != null) s.flagshipId = flag.getId() == null ? "" : flag.getId();
            for (FleetMemberAPI m : fd.getMembersListCopy()) {
                if (m == null || m.isFighterWing()) continue;
                ShipRec r = shipRec(fleet, m, player, m == flag || m.isFlagship(), riderLocal);
                s.ships.add(r);
                // Also carry non-pool captains (Host commander "@player" and cap-exempt rider officers)
                // in s.officers so riders see both the Host's captain portrait and every rider's officer
                // portrait on the Fleet screen without adding them to FleetDataAPI.addOfficer.
                if (!r.captainId.isEmpty() && !capturedOfficerIds.contains(r.captainId)) {
                    try {
                        PersonAPI cap = m.getCaptain();
                        boolean maskedFlagshipCaptain = riderLocal && cap != null
                                && (cap.isPlayer() || cap == player)
                                && !isLocalRiderOfficerId(r.captainId);
                        boolean mirroredHumanCaptain = riderLocal && cap != null && !cap.isDefault()
                                && isMirroredHumanOfficerId(r.captainId, true);
                        if (maskedFlagshipCaptain || mirroredHumanCaptain) {
                            // Mirrored non-local human captains ("@player" and other riders' officers) have
                            // rankId/postId cleared and " (Player)" appended locally by labelMirroredHumanOfficer()
                            // for display (and vanilla's flagship getter can mask the Host captain). Preserve the
                            // authoritative Host OfficerRec from riderMirror so round-trip capture stays exact.
                            OfficerRec known = findMirroredOfficer(r.captainId);
                            if (known != null) {
                                s.officers.add(known);
                                capturedOfficerIds.add(r.captainId);
                                continue;
                            }
                            if (maskedFlagshipCaptain) continue;
                        }
                        if (cap != null && !cap.isDefault()) {
                            OfficerRec o = officerRec(cap);
                            o.id = r.captainId;
                            s.officers.add(o);
                            capturedOfficerIds.add(r.captainId);
                        }
                    } catch (RuntimeException ignored) {}
                }
            }
        }
        return s;
    }

    private static ShipRec shipRec(CampaignFleetAPI fleet, FleetMemberAPI m, PersonAPI player,
                                   boolean flagship, boolean riderLocal) {
        ShipRec r = new ShipRec();
        r.shipId = m.getId() == null ? "" : m.getId();
        r.hullId = m.getHullId() == null ? "" : m.getHullId();
        r.name = m.getShipName() == null ? "" : m.getShipName();
        try {
            ShipDesign d = PlayerGoods.captureShipDesign(m);
            r.fit = d == null ? "" : d.encodeVariantField();
        } catch (RuntimeException ignored) {}
        r.flagship = flagship;
        try { r.ownerTag = RiderFleetController.getRiderOwner(fleet, m); } catch (RuntimeException ignored) {}
        try {
            PersonAPI cap = m.getCaptain();
            if (cap != null && !cap.isDefault()) {
                if (CAPTAIN_PLAYER.equals(cap.getId())) {
                    r.captainId = CAPTAIN_PLAYER;
                } else if (!riderLocal && (cap.isPlayer() || (player != null && cap == player))) {
                    r.captainId = CAPTAIN_PLAYER;
                } else if (riderLocal && (cap.isPlayer() || (player != null && cap == player))) {
                    String myOff = localRiderOfficerId();
                    r.captainId = myOff.isEmpty() ? (cap.getId() == null ? "" : cap.getId()) : myOff;
                    // Vanilla reports the local player for the local flagship. Preserve the Host's
                    // captain identity when that ship is not commanded by this rider.
                    Snapshot mirror;
                    synchronized (SharedFleetMirrorController.get()) {
                        mirror = SharedFleetMirrorController.get().riderMirror;
                    }
                    if (mirror != null) {
                        for (ShipRec known : mirror.ships) {
                            if (known != null && r.shipId.equals(known.shipId)) {
                                String assigned = RiderFleetController.get().getLocalRiderShipId();
                                if (!known.captainId.isEmpty()
                                        && (!r.shipId.equals(assigned) || isLocalRiderCaptain(known))) {
                                    r.captainId = known.captainId;
                                }
                                break;
                            }
                        }
                    }
                } else if (cap.getId() != null) {
                    r.captainId = cap.getId();
                }
            }
        } catch (RuntimeException ignored) {}
        return r;
    }

    private static OfficerRec officerRec(PersonAPI p) {
        OfficerRec o = new OfficerRec();
        try { o.id = p.getId() == null ? "" : p.getId(); } catch (RuntimeException ignored) {}
        try {
            FullName n = p.getName();
            if (n != null) {
                o.first = n.getFirst() == null ? "" : n.getFirst();
                o.last = n.getLast() == null ? "" : n.getLast();
                if (n.getGender() != null) o.gender = n.getGender().name();
            }
        } catch (RuntimeException ignored) {}
        try { o.portrait = HumanPortraitBadgeController.originalPath(p) == null ? "" : HumanPortraitBadgeController.originalPath(p); } catch (RuntimeException e) { log.debug("Multiplayer: could not read officer portrait", e); }
        try { if (p.getPersonalityAPI() != null) o.personality = p.getPersonalityAPI().getId(); } catch (RuntimeException ignored) {}
        try { o.rankId = p.getRankId() == null ? "" : p.getRankId(); } catch (RuntimeException ignored) {}
        // Never persist the local " (Player)" display label of a mirrored human player officer.
        o.last = stripPlayerLabel(o.last);
        if (o.last.isEmpty()) o.first = stripPlayerLabel(o.first);
        try { o.postId = p.getPostId() == null ? "" : p.getPostId(); } catch (RuntimeException ignored) {}
        try { o.aiCoreId = p.getAICoreId() == null ? "" : p.getAICoreId(); } catch (RuntimeException ignored) {}
        try {
            o.level = p.getStats() == null ? 1 : p.getStats().getLevel();
            o.xp = p.getStats() == null ? 0L : Math.max(0L, p.getStats().getXP());
            if (p.getStats() != null) {
                for (SkillLevelAPI sl : p.getStats().getSkillsCopy()) {
                    if (sl == null || sl.getSkill() == null || sl.getLevel() <= 0f) continue;
                    o.skills.add(sl.getSkill().getId() + "=" + sl.getLevel());
                }
            }
        } catch (RuntimeException ignored) {}
        return o;
    }

    static final String PLAYER_LABEL_SUFFIX = " (Player)";

    /** Removes a trailing " (Player)" display label, if present. */
    static String stripPlayerLabel(String s) {
        if (s == null) return "";
        String t = s;
        while (t.endsWith(PLAYER_LABEL_SUFFIX)) t = t.substring(0, t.length() - PLAYER_LABEL_SUFFIX.length());
        return t;
    }

    /**
     * Mirrored non-local human player officers show as "<Name> (Player)" with no "Commander" rank prefix,
     * matching how vanilla shows the local player as "<Name> (You)".
     */
    static void labelMirroredHumanOfficer(PersonAPI p) {
        if (p == null) return;
        try { p.setRankId(null); } catch (RuntimeException ignored) {}
        try { p.setPostId(null); } catch (RuntimeException ignored) {}
        try {
            FullName n = p.getName();
            if (n == null) return;
            String first = stripPlayerLabel(n.getFirst() == null ? "" : n.getFirst());
            String last = stripPlayerLabel(n.getLast() == null ? "" : n.getLast());
            if (last.isEmpty()) first = first + PLAYER_LABEL_SUFFIX;
            else last = last + PLAYER_LABEL_SUFFIX;
            p.setName(new FullName(first, last, n.getGender() == null ? FullName.Gender.MALE : n.getGender()));
        } catch (RuntimeException ignored) {}
    }

    /** Canonical rider officer PersonAPI id for the local player when riding, or "" if unknown. */
    static String localRiderOfficerId() {
        try {
            MultiplayerSession sess = MultiplayerSession.get();
            String peer = sess == null ? "" : sess.getMyPeerId();
            String localKey = RiderProtocol.ownerKeyFor(MultiplayerHelperClient.getLocalNodeId(), peer);
            if (localKey == null || localKey.isEmpty()) return "";
            return RiderProtocol.riderOfficerPersonId(localKey);
        } catch (RuntimeException ignored) {
            return "";
        }
    }

    private static boolean isLocalRiderOfficerId(String id) {
        if (id == null || id.isEmpty() || !RiderProtocol.isRiderOfficerIdentity(id, null)) return false;
        String mine = localRiderOfficerId();
        return !mine.isEmpty() && id.equals(mine);
    }

    private static OfficerRec findMirroredOfficer(String officerId) {
        if (officerId == null || officerId.isEmpty()) return null;
        Snapshot mirror;
        synchronized (SharedFleetMirrorController.get()) {
            mirror = SharedFleetMirrorController.get().riderMirror;
        }
        if (mirror == null || mirror.officers == null) return null;
        for (OfficerRec known : mirror.officers) {
            if (known != null && officerId.equals(known.id)) {
                return SharedFleetProtocol.copyOfficerRec(known);
            }
        }
        return null;
    }

    private static boolean isMirroredHumanOfficerId(String id, boolean riderLocal) {
        if (id == null || id.isEmpty()) return false;
        if (CAPTAIN_PLAYER.equals(id)) return riderLocal; // the Host commander is "other" only on a rider
        if (!RiderProtocol.isRiderOfficerIdentity(id, null)) return false;
        if (riderLocal) {
            try {
                MultiplayerSession sess = MultiplayerSession.get();
                String localKey = RiderProtocol.ownerKeyFor(MultiplayerHelperClient.getLocalNodeId(),
                        sess == null ? "" : sess.getMyPeerId());
                if (id.equals(RiderProtocol.riderOfficerPersonId(localKey))) return false;
            } catch (RuntimeException ignored) {}
        }
        return true;
    }

    /**
     * Ensures mirrored human captains ("@player" Host, Rider officers) and mirrored pool officers
     * belong to Factions.PLAYER so vanilla coreui.Y renders every player captain name with consistent
     * bright player UI color across both Host and Guest Fleet screens.
     */
    public static void ensurePlayerCaptainFaction(PersonAPI p) {
        if (p == null) return;
        try { p.setFaction(Factions.PLAYER); } catch (RuntimeException ex) { DiagnosticLog.warn(SharedFleetMirrorController.class, "setting player captain faction", ex); }
    }

    private static PersonAPI buildOfficer(OfficerRec o) {
        try {
            PersonAPI p = Global.getFactory().createPerson();
            if (p == null) return null;
            ensurePlayerCaptainFaction(p);
            if (!o.id.isEmpty()) p.setId(o.id);
            FullName.Gender g = FullName.Gender.MALE;
            try { g = FullName.Gender.valueOf(o.gender); } catch (RuntimeException ignored) {}
            p.setName(new FullName(o.first, o.last, g));
            if (!o.portrait.isEmpty()) HumanPortraitBadgeController.setPortrait(p, o.portrait);
            if (!o.personality.isEmpty()) p.setPersonality(o.personality);
            if (!o.rankId.isEmpty()) p.setRankId(o.rankId);
            if (!o.postId.isEmpty()) p.setPostId(o.postId);
            if (!o.aiCoreId.isEmpty()) p.setAICoreId(o.aiCoreId);
            if (p.getStats() != null) {
                p.getStats().setLevel(Math.max(1, o.level));
                if (o.xp > 0L) { try { p.getStats().setXP(o.xp); } catch (RuntimeException ignored) {} }
                for (String sk : o.skills) {
                    int eq = sk.indexOf('=');
                    if (eq <= 0) continue;
                    try { p.getStats().setSkillLevel(sk.substring(0, eq), com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(sk.substring(eq + 1))); }
                    catch (RuntimeException ignored) {}
                }
            }
            return p;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void updateOfficerInPlace(PersonAPI p, OfficerRec o) {
        if (p == null || o == null) return;
        try {
            ensurePlayerCaptainFaction(p);
            FullName.Gender g = FullName.Gender.MALE;
            try { g = FullName.Gender.valueOf(o.gender); } catch (RuntimeException ignored) {}
            p.setName(new FullName(o.first, o.last, g));
            if (!o.portrait.isEmpty()) HumanPortraitBadgeController.setPortrait(p, o.portrait);
            if (!o.personality.isEmpty()) p.setPersonality(o.personality);
            if (!o.rankId.isEmpty()) p.setRankId(o.rankId);
            if (!o.postId.isEmpty()) p.setPostId(o.postId);
            if (!o.aiCoreId.isEmpty()) p.setAICoreId(o.aiCoreId);
            if (p.getStats() != null) {
                p.getStats().setLevel(Math.max(1, o.level));
                if (o.xp >= 0L) { try { p.getStats().setXP(o.xp); } catch (RuntimeException ignored) {} }
                for (String sk : o.skills) {
                    int eq = sk.indexOf('=');
                    if (eq > 0) {
                        p.getStats().setSkillLevel(sk.substring(0, eq),
                                com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(sk.substring(eq + 1)));
                    }
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** Updates an existing FleetMemberAPI's variant, name, CR, hull, mothball, and suspend-repairs in place. */
    private static boolean updateShipInPlace(FleetMemberAPI target, FleetMemberAPI built, ShipRec r) {
        if (target == null || built == null || built.getVariant() == null) return false;
        try {
            if (r.name != null && !r.name.isEmpty()) target.setShipName(r.name);
            target.setVariant(built.getVariant(), false, true);
            if (target.getStatus() != null && built.getStatus() != null) {
                target.getStatus().setHullFraction(built.getStatus().getHullFraction());
            }
            if (target.getRepairTracker() != null && built.getRepairTracker() != null) {
                target.getRepairTracker().setMothballed(built.getRepairTracker().isMothballed());
                target.getRepairTracker().setSuspendRepairs(built.getRepairTracker().isSuspendRepairs());
                target.getRepairTracker().setCrashMothballed(built.getRepairTracker().isCrashMothballed());
                target.getRepairTracker().setCR(built.getRepairTracker().getBaseCR());
            }
            target.updateStats();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Reorders non-fighter fleet members in fd to match wantOrder without disturbing anything when already ordered. */
    static void reorderFleetMembers(FleetDataAPI fd, List<String> wantOrder) {
        if (fd == null || wantOrder == null || wantOrder.size() < 2) return;
        try {
            List<FleetMemberAPI> current = fd.getMembersListCopy();
            Map<String, FleetMemberAPI> byId = new LinkedHashMap<String, FleetMemberAPI>();
            List<String> curIds = new ArrayList<String>();
            for (FleetMemberAPI m : current) {
                if (m == null || m.isFighterWing() || m.getId() == null) continue;
                byId.put(m.getId(), m);
                curIds.add(m.getId());
            }
            List<FleetMemberAPI> ordered = new ArrayList<FleetMemberAPI>();
            Set<String> placed = new LinkedHashSet<String>();
            for (String id : wantOrder) {
                FleetMemberAPI m = byId.get(id);
                if (m != null && placed.add(id)) ordered.add(m);
            }
            for (FleetMemberAPI m : current) {
                if (m == null || m.isFighterWing() || m.getId() == null) continue;
                if (placed.add(m.getId())) ordered.add(m);
            }
            if (ordered.size() != curIds.size()) return;
            boolean alreadyOrdered = true;
            for (int i = 0; i < ordered.size(); i++) {
                if (!ordered.get(i).getId().equals(curIds.get(i))) { alreadyOrdered = false; break; }
            }
            if (alreadyOrdered) return;
            try {
                for (FleetMemberAPI m : ordered) fd.removeFleetMember(m);
                for (FleetMemberAPI m : ordered) fd.addFleetMember(m);
            } catch (RuntimeException e) {
                int missing = 0;
                try {
                    for (FleetMemberAPI m : ordered) {
                        try {
                            if (containsMember(fd, m)) fd.removeFleetMember(m);
                        } catch (RuntimeException removeError) {
                            warnMirror("reorder-remove", "Multiplayer: could not clear a ship while restoring fleet order | error=" + removeError);
                        }
                    }
                    for (FleetMemberAPI m : current) {
                        if (m == null || !ordered.contains(m)) continue;
                        try {
                            if (!containsMember(fd, m)) fd.addFleetMember(m);
                        } catch (RuntimeException addError) {
                            warnMirror("reorder-add", "Multiplayer: could not restore a ship to the fleet | error=" + addError);
                        }
                    }
                    // Retry once for any ship still missing, independently of the others.
                    for (FleetMemberAPI m : ordered) {
                        try {
                            if (!containsMember(fd, m)) fd.addFleetMember(m);
                        } catch (RuntimeException retryError) {
                            warnMirror("reorder-retry", "Multiplayer: retrying ship restoration failed | error=" + retryError);
                        }
                        if (!containsMember(fd, m)) missing++;
                    }
                } catch (RuntimeException rollbackError) {
                    missing = -1;
                    warnMirror("reorder-rollback", "Multiplayer: fleet order rollback failed | error=" + rollbackError);
                }
                warnMirror("reorder", "Multiplayer: fleet reorder failed; restored previous order where possible | missingShips="
                        + missing + " error=" + e);
            }
        } catch (RuntimeException e) {
            warnMirror("reorder-prepare", "Multiplayer: fleet reorder skipped | error=" + e);
        }
    }

    private static boolean containsMember(FleetDataAPI fd, FleetMemberAPI member) {
        for (FleetMemberAPI m : fd.getMembersListCopy()) {
            if (m == member) return true;
        }
        return false;
    }

    private static final Map<String, Long> mirrorWarningTimes = new java.util.HashMap<String, Long>();

    private static synchronized void warnMirror(String key, String message) {
        long now = System.currentTimeMillis();
        Long last = mirrorWarningTimes.get(key);
        if (last == null || now - last.longValue() >= 30000L || now < last.longValue()) {
            mirrorWarningTimes.put(key, Long.valueOf(now));
            log.warn(message);
        }
    }

    /** Fix 8: ship ids of all active riders, for the Fleet-screen Mothball/Scuttle button guard. */
    Set<String> activeRiderShipIdsForGuard(MultiplayerSession session) {
        return collectActiveRiderShipIds(session, session != null && session.isHostSide());
    }

    /** Fix 8: the Host flagship id from the rider's last mirror snapshot ("" when unknown). */
    String riderBaselineFlagshipId() {
        Snapshot m;
        synchronized (this) { m = riderMirror; }
        return m == null || m.flagshipId == null ? "" : m.flagshipId.trim();
    }

    private Set<String> collectActiveRiderShipIds(MultiplayerSession session, boolean isHostSide) {
        Set<String> ids = new LinkedHashSet<String>();
        if (isHostSide) {
            ids.addAll(RiderFleetController.get().getHostRiderShipToPeer().keySet());
        } else {
            String mine = RiderFleetController.get().getLocalRiderShipId();
            if (mine != null && !mine.isEmpty()) ids.add(mine);
            if (session != null) {
                for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                    if (rp != null && RiderProtocol.isRiderPeer(rp.riderOf)
                            && rp.riderShipId != null && !rp.riderShipId.isEmpty()) {
                        ids.add(rp.riderShipId);
                    }
                }
            }
        }
        return ids;
    }

    /**
     * Enforces the human-piloted ship guardrails for Rider edits (mothballing and scuttling):
     * Riders may mothball or scuttle AI-officered and uncrewed ships normally, but NEVER their own
     * actively piloted ship or any ship actively piloted by the Host or another Rider.
     */
    private String enforceRiderHumanShipGuardrails(SectorAPI sector, MultiplayerSession session,
                                                   CampaignFleetAPI fleet, Snapshot edited, Snapshot baseline,
                                                   boolean isHostSide, String editingPeerId) {
        if (edited == null) return "";
        Snapshot mirrorSnap;
        synchronized (this) { mirrorSnap = riderMirror; }
        String fleetFlagId = (isHostSide && fleet != null && fleet.getFlagship() != null
                && fleet.getFlagship().getId() != null) ? fleet.getFlagship().getId() : "";
        String hostFlagId = SharedFleetProtocol.resolveHostFlagshipId(
                isHostSide ? null : mirrorSnap, baseline, isHostSide, fleetFlagId);
        Set<String> activeRiders = collectActiveRiderShipIds(session, isHostSide);
        Map<String, String> riderShipToOfficer = new LinkedHashMap<String, String>();
        if (baseline != null && baseline.ships != null) {
            for (ShipRec br : baseline.ships) {
                if (br != null && br.shipId != null && !br.shipId.isEmpty()
                        && RiderProtocol.isRiderOfficerIdentity(br.captainId, null)) {
                    riderShipToOfficer.put(br.shipId, br.captainId);
                }
            }
        }

        String editingOldShip = "";
        Set<String> otherRiderShips = new LinkedHashSet<String>(activeRiders);
        if (isHostSide) {
            for (Map.Entry<String, String> en : RiderFleetController.get().getHostRiderShipToPeer().entrySet()) {
                if (editingPeerId != null && editingPeerId.equals(en.getValue())) {
                    editingOldShip = en.getKey();
                    otherRiderShips.remove(en.getKey());
                }
            }
        } else {
            editingOldShip = RiderFleetController.get().getLocalRiderShipId();
            otherRiderShips.remove(editingOldShip);
        }

        // Rider switching piloted ship from the Fleet screen (Make Flagship or moving own officer portrait).
        String acceptedSwitch = "";
        boolean blockedSwitch = false;
        String wantedSwitch = isHostSide
                ? (edited.requestedRiderShipId == null ? "" : edited.requestedRiderShipId.trim())
                : SharedFleetProtocol.detectRiderShipSwitch(edited, editingOldShip, riderShipToOfficer.get(editingOldShip));
        Set<String> validFleetShipIds = new LinkedHashSet<String>();
        if (baseline != null && baseline.ships != null) {
            for (ShipRec br : baseline.ships) {
                if (br != null && br.shipId != null && !br.shipId.isEmpty()) validFleetShipIds.add(br.shipId);
            }
        }
        if (validFleetShipIds.isEmpty() && edited.ships != null) {
            for (ShipRec er : edited.ships) {
                if (er != null && er.shipId != null && !er.shipId.isEmpty()) validFleetShipIds.add(er.shipId);
            }
        }
        if (!wantedSwitch.isEmpty() && !wantedSwitch.equals(editingOldShip)) {
            if (SharedFleetProtocol.isRiderShipSwitchAllowed(wantedSwitch, hostFlagId, otherRiderShips, validFleetShipIds)) {
                acceptedSwitch = wantedSwitch;
                edited.requestedRiderShipId = acceptedSwitch;
                if (!isHostSide) {
                    RiderFleetController.get().setLocalRiderShipId(acceptedSwitch);
                }
            } else {
                blockedSwitch = true;
                edited.requestedRiderShipId = "";
                if (isHostSide) {
                    log.info("Multiplayer: blocked rider ship switch to human-piloted ship " + wantedSwitch);
                } else {
                    notice(sector, SharedFleetProtocol.switchHumanPilotedNotice());
                }
            }
        } else if (!isHostSide) {
            edited.requestedRiderShipId = "";
        }

        // Rider Fleet-screen edits (Make Flagship, moving officer portraits) must never overwrite the
        // Host's flagship: the shared fleet's flagship always stays the Host's.
        if (!hostFlagId.isEmpty()) {
            edited.flagshipId = hostFlagId;
            for (ShipRec r : edited.ships) {
                if (r != null) r.flagship = hostFlagId.equals(r.shipId);
            }
        }

        List<String> clearedMothballs = SharedFleetProtocol.stripDisallowedRiderMothballs(edited, baseline, hostFlagId, activeRiders);
        List<String> restoredScuttles = SharedFleetProtocol.restoreDisallowedRiderScuttles(edited, baseline, hostFlagId, activeRiders);
        List<String> protectedCaptains = SharedFleetProtocol.protectHumanCaptains(
                edited, baseline, hostFlagId, riderShipToOfficer, editingOldShip, acceptedSwitch);
        String editingOwnOff = riderShipToOfficer.get(editingOldShip);
        List<String> protectedOfficers = SharedFleetProtocol.protectHumanOfficers(edited, baseline, editingOwnOff);
        if (!clearedMothballs.isEmpty()) {
            if (isHostSide) {
                log.info("Multiplayer: blocked rider mothball on human-piloted ship(s) " + clearedMothballs);
            } else {
                notice(sector, SharedFleetProtocol.mothballHumanPilotedNotice());
            }
        }
        if (!restoredScuttles.isEmpty()) {
            if (isHostSide) {
                log.info("Multiplayer: blocked rider scuttle on human-piloted ship(s) " + restoredScuttles);
            } else {
                notice(sector, SharedFleetProtocol.scuttleHumanPilotedNotice());
            }
        }
        if (!protectedCaptains.isEmpty() || !protectedOfficers.isEmpty()) {
            if (isHostSide) {
                log.info("Multiplayer: protected human captain/officer slot(s) ships=" + protectedCaptains
                        + " officers=" + protectedOfficers);
            } else if (!blockedSwitch) {
                notice(sector, SharedFleetProtocol.captainReassignBlockedNotice());
            }
        }
        if (!isHostSide && fleet != null && (!clearedMothballs.isEmpty() || !restoredScuttles.isEmpty()
                || blockedSwitch || !protectedCaptains.isEmpty() || !protectedOfficers.isEmpty())) {
            apply(fleet, edited, true);
            refreshOpenCoreTab(sector);
        }
        return acceptedSwitch;
    }

    private static FleetMemberAPI buildShip(ShipRec r) {
        ShipDesign d = ShipDesign.decodeVariantField(r.fit, r.hullId, r.name);
        d.shipId = r.shipId;
        FleetMemberAPI m = PlayerGoods.createShipFromDesign(d);
        if (m != null && !r.shipId.isEmpty()) {
            try { m.setId(r.shipId); } catch (RuntimeException ignored) {}
        }
        return m;
    }

    /** Applies a snapshot onto a fleet: ships (ids preserved), officers, captains, cargo, resources, credits. */
    static void apply(CampaignFleetAPI fleet, Snapshot s, boolean riderLocal) {
        if (fleet == null || s == null || fleet.getFleetData() == null) return;
        FleetDataAPI fd = fleet.getFleetData();
        PersonAPI player = null;
        try { player = Global.getSector().getPlayerPerson(); } catch (RuntimeException ignored) {}

        // Ships: keep members whose id is still present, rebuild changed fits, add missing, remove gone.
        Map<String, FleetMemberAPI> existing = new LinkedHashMap<String, FleetMemberAPI>();
        for (FleetMemberAPI m : new ArrayList<FleetMemberAPI>(fd.getMembersListCopy())) {
            if (m == null || m.isFighterWing()) continue;
            existing.put(m.getId(), m);
        }
        // Preserve existing non-pool captains (Host commander mirror and rider officers) so we reuse
        // them cleanly across sync ticks instead of recreating PersonAPI objects every second.
        Map<String, PersonAPI> existingNonPool = new LinkedHashMap<String, PersonAPI>();
        for (FleetMemberAPI m : existing.values()) {
            try {
                PersonAPI cap = m.getCaptain();
                if (cap != null && !cap.isDefault() && !cap.isPlayer()
                        && SharedFleetProtocol.isNonPoolCaptainId(cap.getId())) {
                    existingNonPool.put(cap.getId(), cap);
                }
            } catch (RuntimeException ignored) {}
        }

        Set<String> wanted = new LinkedHashSet<String>();
        List<String> wantOrder = new ArrayList<String>();
        Map<String, FleetMemberAPI> byId = new LinkedHashMap<String, FleetMemberAPI>();
        for (ShipRec r : s.ships) {
            wanted.add(r.shipId);
            wantOrder.add(r.shipId);
            FleetMemberAPI m = existing.get(r.shipId);
            boolean same = false;
            if (m != null) {
                try {
                    ShipDesign cur = PlayerGoods.captureShipDesign(m);
                    same = cur != null && r.fit.equals(cur.encodeVariantField())
                            && (m.getShipName() == null ? "" : m.getShipName()).equals(r.name);
                } catch (RuntimeException ignored) {}
            }
            if (m != null && same) {
                byId.put(r.shipId, m);
                continue;
            }
            FleetMemberAPI built = buildShip(r);
            if (built == null) {
                if (m != null) byId.put(r.shipId, m);
                continue;
            }
            // Update in-place when the hull matches (refit, rename, mothball/suspend-repairs toggle)
            // so the ship keeps its exact slot in the fleet roster instead of jumping to the bottom.
            if (m != null && m.getHullId() != null && m.getHullId().equals(r.hullId)
                    && updateShipInPlace(m, built, r)) {
                byId.put(r.shipId, m);
                continue;
            }
            // Add the replacement BEFORE removing the old member so cargo capacity never dips for a
            // moment (a transient dip tripped vanilla's over-capacity warning on the Host).
            fd.addFleetMember(built);
            if (m != null) {
                try { m.setCaptain(null); } catch (RuntimeException ignored) {}
                fd.removeFleetMember(m);
            }
            try { fd.syncIfNeeded(); fleet.forceSync(); } catch (RuntimeException ignored) {}
            byId.put(r.shipId, built);
        }
        for (Map.Entry<String, FleetMemberAPI> en : existing.entrySet()) {
            if (!wanted.contains(en.getKey())) {
                try { en.getValue().setCaptain(null); } catch (RuntimeException ignored) {}
                fd.removeFleetMember(en.getValue());
            }
        }
        reorderFleetMembers(fd, wantOrder);

        // Officers (hired pool officers go into fd.addOfficer; non-pool captains such as the Host
        // commander "@player" and cap-exempt rider officers are kept in the lookup map only so they
        // never count toward officer cap or monthly payroll).
        Map<String, PersonAPI> officers = new LinkedHashMap<String, PersonAPI>();
        try {
            Map<String, PersonAPI> have = new LinkedHashMap<String, PersonAPI>();
            for (OfficerDataAPI od : fd.getOfficersCopy()) {
                if (od != null && od.getPerson() != null) have.put(od.getPerson().getId(), od.getPerson());
            }
            Set<String> wantPoolOfficers = new LinkedHashSet<String>();
            for (OfficerRec o : s.officers) {
                if (SharedFleetProtocol.isNonPoolCaptainId(o.id)) {
                    PersonAPI p = existingNonPool.get(o.id);
                    if (p == null) {
                        p = buildOfficer(o);
                    } else {
                        updateOfficerInPlace(p, o);
                    }
                    if (p != null) {
                        if (RiderProtocol.isRiderOfficerIdentity(o.id, null)) {
                            try {
                                com.fs.starfarer.api.campaign.rules.MemoryAPI mem = p.getMemoryWithoutUpdate();
                                if (mem != null) {
                                    String node = o.id.substring(RiderProtocol.RIDER_OFFICER_ID_PREFIX.length());
                                    mem.set(RiderProtocol.MEM_RIDER_OFFICER_NODE, node.isEmpty() ? "rider" : node);
                                }
                            } catch (RuntimeException ignored) {}
                        }
                        officers.put(o.id, p);
                    }
                    continue;
                }
                wantPoolOfficers.add(o.id);
                PersonAPI p = have.get(o.id);
                if (p == null) {
                    p = buildOfficer(o);
                    if (p != null) fd.addOfficer(p);
                } else {
                    updateOfficerInPlace(p, o);
                }
                if (p != null) officers.put(o.id, p);
            }
            for (Map.Entry<String, PersonAPI> en : have.entrySet()) {
                PersonAPI hp = en.getValue();
                boolean eligible = hp != null && SharedFleetProtocol.isOfficerPoolEligible(
                        en.getKey(), hp.isPlayer(), RiderOfficerController.isRiderOfficer(hp));
                if (!eligible || !wantPoolOfficers.contains(en.getKey())) {
                    fd.removeOfficer(hp);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: shared fleet officer mirror failed", e);
        }

        // Set flagship FIRST (vanilla FleetData.setFlagship assigns sector.getPlayerPerson() to the
        // new flagship), then apply exact captains so the Host's flagship on a rider shows the Host's
        // mirrored portrait rather than "Host (You)" and every rider ship shows its rider officer.
        FleetMemberAPI flag = null;
        for (ShipRec r : s.ships) {
            FleetMemberAPI m = byId.get(r.shipId);
            if (m == null) continue;
            if (!r.ownerTag.isEmpty()) {
                try { RiderFleetController.tagRiderOwner(fleet, m, r.ownerTag); } catch (RuntimeException ignored) {}
            }
            if (r.flagship || (!s.flagshipId.isEmpty() && s.flagshipId.equals(r.shipId))) flag = m;
        }
        if (flag != null && !riderLocal) {
            try { fd.setFlagship(flag); } catch (RuntimeException ignored) {}
        } else if (riderLocal) {
            // Rider pilots their assigned ship: keep it as the local flagship when present.
            String assigned = RiderFleetController.get().getLocalRiderShipId();
            FleetMemberAPI mine = assigned.isEmpty() ? null : byId.get(assigned);
            try {
                if (mine != null) fd.setFlagship(mine);
                else if (flag != null) fd.setFlagship(flag);
            } catch (RuntimeException ignored) {}
        }

        // Mirrored other human players: "<Name> (Player)", no rank prefix.
        // On a Ride-Along client, mark mirrored Host and other-player captains unremovable using
        // vanilla Misc.setUnremovable ($captain_unremovable) so the Fleet Select Captain UI blocks
        // pulling another human player out of their ship at selection time. On the Host, keep
        // rider officers removable so the Host retains full authority to reassign riders' ships.
        String localOffId = riderLocal ? localRiderOfficerId() : "";
        for (Map.Entry<String, PersonAPI> en : officers.entrySet()) {
            boolean mirroredHuman = isMirroredHumanOfficerId(en.getKey(), riderLocal);
            if (mirroredHuman) labelMirroredHumanOfficer(en.getValue());
            boolean lockCaptain = SharedFleetProtocol.shouldLockMirroredCaptain(en.getKey(), riderLocal, localOffId);
            try { Misc.setUnremovable(en.getValue(), lockCaptain); } catch (RuntimeException e) { log.debug("Multiplayer: Misc.setUnremovable skipped: " + e.getMessage()); }
            HumanPortraitBadgeController.markMirrored(en.getKey(), en.getValue(), riderLocal);
        }

        // Captains: synchronize the fleet first so vanilla cannot reset restored captains afterwards.
        try { fd.syncIfNeeded(); } catch (RuntimeException ignored) {}
        applyCaptains(fd, byId, officers, s, riderLocal, player);

        // Cargo.
        CargoAPI cargo = fleet.getCargo();
        if (cargo != null) {
            List<CargoStackAPI> previousStacks = new ArrayList<CargoStackAPI>();
            List<Float> previousSizes = new ArrayList<Float>();
            List<FleetMemberAPI> previousMothballed = new ArrayList<FleetMemberAPI>();
            FleetDataAPI moth = null;
            boolean mutated = false;
            boolean creditsChanged = false;
            float previousCredits = 0f;
            try {
                // Decode and validate the incoming cargo before removing anything.
                List<Entry> incoming = new ArrayList<Entry>();
                List<CargoItemType> incomingTypes = new ArrayList<CargoItemType>();
                List<Object> incomingData = new ArrayList<Object>();
                for (Entry en : SharedFleetProtocol.decodeItems(s.items).entries) {
                    if (en.kind != 'i') continue;
                    if ("SPECIAL".equals(en.type)) {
                        incomingTypes.add(CargoItemType.SPECIAL);
                        incomingData.add(new SpecialItemData(en.id, en.data));
                    } else {
                        incomingTypes.add(CargoItemType.valueOf(en.type));
                        incomingData.add(en.id);
                    }
                    incoming.add(en);
                }
                moth = cargo.getMothballedShips();
                List<FleetMemberAPI> incomingMothballed = new ArrayList<FleetMemberAPI>();
                if (moth != null) {
                    for (ShipRec r : s.mothballed) {
                        FleetMemberAPI m = buildShip(r);
                        if (m != null) incomingMothballed.add(m);
                    }
                    for (FleetMemberAPI m : moth.getMembersListCopy()) {
                        if (m != null) previousMothballed.add(m);
                    }
                }
                for (CargoStackAPI st : cargo.getStacksCopy()) {
                    if (st == null) continue;
                    if (st.isCommodityStack() && PlayerTradeSubmarketPlugin.CASH_COMMODITY_ID.equals(st.getCommodityId())) continue;
                    previousStacks.add(st);
                    previousSizes.add(Float.valueOf(st.getSize()));
                }
                previousCredits = cargo.getCredits().get();

                mutated = true;
                for (CargoStackAPI st : previousStacks) cargo.removeStack(st);
                for (int i = 0; i < incoming.size(); i++) {
                    cargo.addItems(incomingTypes.get(i), incomingData.get(i), (float) incoming.get(i).count);
                }
                cargo.addCommodity(Commodities.SUPPLIES, s.supplies);
                cargo.addCommodity(Commodities.FUEL, s.fuel);
                cargo.addCommodity(Commodities.CREW, s.crew);
                cargo.addCommodity(Commodities.MARINES, s.marines);
                creditsChanged = true;
                cargo.getCredits().set(s.credits);
                if (moth != null) {
                    for (FleetMemberAPI m : new ArrayList<FleetMemberAPI>(moth.getMembersListCopy())) moth.removeFleetMember(m);
                    for (FleetMemberAPI m : incomingMothballed) moth.addFleetMember(m);
                }
            } catch (RuntimeException e) {
                boolean restored = true;
                if (mutated) {
                    try {
                        for (CargoStackAPI st : new ArrayList<CargoStackAPI>(cargo.getStacksCopy())) {
                            if (st == null) continue;
                            if (st.isCommodityStack() && PlayerTradeSubmarketPlugin.CASH_COMMODITY_ID.equals(st.getCommodityId())) continue;
                            cargo.removeStack(st);
                        }
                    } catch (RuntimeException rollbackError) {
                        restored = false;
                    }
                    for (int i = 0; i < previousStacks.size(); i++) {
                        try {
                            CargoStackAPI st = previousStacks.get(i);
                            cargo.addItems(st.getType(), st.getData(), previousSizes.get(i).floatValue());
                        } catch (RuntimeException rollbackError) {
                            restored = false;
                        }
                    }
                    if (creditsChanged) {
                        try { cargo.getCredits().set(previousCredits); }
                        catch (RuntimeException rollbackError) { restored = false; }
                    }
                    if (moth != null) {
                        try {
                            for (FleetMemberAPI m : new ArrayList<FleetMemberAPI>(moth.getMembersListCopy())) {
                                if (!previousMothballed.contains(m)) moth.removeFleetMember(m);
                            }
                            for (FleetMemberAPI m : previousMothballed) {
                                if (!containsMember(moth, m)) moth.addFleetMember(m);
                            }
                        } catch (RuntimeException rollbackError) {
                            restored = false;
                        }
                    }
                }
                warnMirror("cargo", "Multiplayer: shared fleet cargo mirror failed | "
                        + (!mutated ? "cargo unchanged" : restored ? "previous cargo restored" : "cargo rollback incomplete")
                        + " error=" + e);
            }
        }

        // Shared Story Points & Bonus XP.
        if (player != null && player.getStats() != null) {
            try {
                if (riderLocal) {
                    synchronized (SharedFleetMirrorController.get()) {
                        if (!SharedFleetMirrorController.get().hasSavedPreRideStoryPoints) {
                            SharedFleetMirrorController.get().savedPreRideStoryPoints = Math.max(0, player.getStats().getStoryPoints());
                            SharedFleetMirrorController.get().savedPreRideBonusXp = Math.max(0L, player.getStats().getBonusXp());
                            SharedFleetMirrorController.get().hasSavedPreRideStoryPoints = true;
                        }
                    }
                }
                player.getStats().setStoryPoints(Math.max(0, s.storyPoints));
                player.getStats().setBonusXp(Math.max(0L, s.bonusXp));
            } catch (RuntimeException ignored) {}
        }
    }

    private static boolean isLocalRiderCaptain(ShipRec r) {
        if (r == null || r.captainId == null || r.captainId.isEmpty()) return false;
        if (isLocalRiderOfficerId(r.captainId)) return true;
        if (!RiderProtocol.isRiderOfficerIdentity(r.captainId, null)) return false;
        try {
            String assigned = RiderFleetController.get().getLocalRiderShipId();
            if (assigned.isEmpty() || !assigned.equals(r.shipId)) return false;
            MultiplayerSession sess = MultiplayerSession.get();
            String peer = sess == null ? "" : sess.getMyPeerId();
            // Older assignments identify the rider by the connection's peer id.
            if (!peer.isEmpty() && r.captainId.equals(RiderProtocol.riderOfficerPersonId(peer))) return true;
        } catch (RuntimeException ex) {
            log.debug("Multiplayer: could not resolve local rider captain", ex);
        }
        return false;
    }

    private static void applyCaptains(FleetDataAPI fd, Map<String, FleetMemberAPI> byId,
                                      Map<String, PersonAPI> officers, Snapshot s,
                                      boolean riderLocal, PersonAPI player) {
        for (ShipRec r : s.ships) {
            FleetMemberAPI m = byId.get(r.shipId);
            if (m == null) continue;
            try {
                if (CAPTAIN_PLAYER.equals(r.captainId)) {
                    if (!riderLocal && player != null) {
                        if (m.getCaptain() != player) m.setCaptain(player);
                    } else if (riderLocal) {
                        PersonAPI hostCmd = officers.get(CAPTAIN_PLAYER);
                        if (hostCmd != null) {
                            if (m.getCaptain() != hostCmd) m.setCaptain(hostCmd);
                        } else {
                            PersonAPI cap = m.getCaptain();
                            if (cap != null && cap.isPlayer()) m.setCaptain(null);
                        }
                    }
                } else if (riderLocal && isLocalRiderCaptain(r) && player != null) {
                    if (m.getCaptain() != player) m.setCaptain(player);
                } else if (r.captainId == null || r.captainId.isEmpty()) {
                    String assignedNow = riderLocal ? RiderFleetController.get().getLocalRiderShipId() : "";
                    if (riderLocal && !assignedNow.isEmpty() && assignedNow.equals(r.shipId) && player != null) {
                        if (m.getCaptain() != player) m.setCaptain(player);
                    } else {
                        PersonAPI cap = m.getCaptain();
                        if (cap != null && !cap.isDefault()) m.setCaptain(null);
                    }
                } else {
                    PersonAPI p = officers.get(r.captainId);
                    if (p == null) p = findFleetCaptain(fd, r.captainId);
                    if (p != null) {
                        if (m.getCaptain() != p) m.setCaptain(p);
                    } else {
                        log.warn("Multiplayer: shared fleet captain could not be resolved | ship=" + r.shipId
                                + " captain=" + r.captainId);
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("Multiplayer: shared fleet captain restore failed | ship=" + r.shipId
                        + " captain=" + r.captainId, ex);
            }
        }
    }

    private static PersonAPI findFleetCaptain(FleetDataAPI fd, String id) {
        if (fd == null || id == null || id.isEmpty()) return null;
        for (OfficerDataAPI od : fd.getOfficersCopy()) {
            if (od != null && od.getPerson() != null && id.equals(od.getPerson().getId())) return od.getPerson();
        }
        for (FleetMemberAPI m : fd.getMembersListCopy()) {
            if (m == null) continue;
            PersonAPI cap = m.getCaptain();
            if (cap != null && !cap.isDefault() && !cap.isPlayer() && id.equals(cap.getId())) return cap;
        }
        return null;
    }

    /** Restores captains from the latest validated Host snapshot after a rider assignment or rejoin. */
    void restoreRiderCaptains(CampaignFleetAPI fleet) {
        if (fleet == null || fleet.getFleetData() == null) return;
        Snapshot s;
        synchronized (this) {
            if (localHoldsLock || tradeLockWanted || !pendingMarketTxIds.isEmpty()
                    || !stashedForBattle.isEmpty()) return;
            s = riderMirror;
        }
        if (s == null) return;
        try {
            FleetDataAPI fd = fleet.getFleetData();
            Map<String, FleetMemberAPI> byId = new LinkedHashMap<String, FleetMemberAPI>();
            for (FleetMemberAPI m : fd.getMembersListCopy()) {
                if (m != null && !m.isFighterWing()) byId.put(m.getId(), m);
            }
            String assigned = RiderFleetController.get().getLocalRiderShipId();
            FleetMemberAPI mine = assigned.isEmpty() ? null : byId.get(assigned);
            if (mine != null && fleet.getFlagship() != mine) {
                fd.setFlagship(mine);
            }
            Map<String, PersonAPI> officers = new LinkedHashMap<String, PersonAPI>();
            for (OfficerRec o : s.officers) {
                if (o == null || o.id == null || o.id.isEmpty()) continue;
                PersonAPI p = findFleetCaptain(fd, o.id);
                if (p == null) {
                    p = buildOfficer(o);
                    if (p != null) {
                        if (!SharedFleetProtocol.isNonPoolCaptainId(o.id)) fd.addOfficer(p);
                        if (isMirroredHumanOfficerId(o.id, true)) labelMirroredHumanOfficer(p);
                        try {
                            Misc.setUnremovable(p, SharedFleetProtocol.shouldLockMirroredCaptain(
                                    o.id, true, localRiderOfficerId()));
                        } catch (RuntimeException ex) {
                            log.debug("Multiplayer: could not lock restored mirrored captain", ex);
                        }
                        HumanPortraitBadgeController.markMirrored(o.id, p, true);
                    }
                }
                if (p != null) officers.put(o.id, p);
            }
            PersonAPI player = null;
            try { player = Global.getSector().getPlayerPerson(); } catch (RuntimeException ex) {
                log.debug("Multiplayer: could not resolve local player while restoring captains", ex);
            }
            applyCaptains(fd, byId, officers, s, true, player);
        } catch (RuntimeException ex) {
            log.warn("Multiplayer: could not restore rider captains after assignment", ex);
        }
    }

    /** Validates an incoming shared-fleet snapshot before any fleet state is changed. */
    static String validateIncomingSnapshot(String encoded, Snapshot s) {
        if (encoded == null || encoded.isEmpty() || s == null) return "empty snapshot";
        if (!encoded.equals("H") && !encoded.startsWith("H\u001f")) return "missing snapshot header";
        try {
            Set<String> shipIds = new LinkedHashSet<String>();
            Set<String> officerIds = new LinkedHashSet<String>();
            Set<String> assignedCaptains = new LinkedHashSet<String>();
            for (OfficerRec o : s.officers) {
                if (o == null || o.id == null || o.id.isEmpty()) return "officer without an id";
                if (!officerIds.add(o.id)) return "duplicate officer " + o.id;
            }
            for (ShipRec r : s.ships) {
                if (r == null || r.shipId == null || r.shipId.isEmpty()) return "ship without an id";
                if (!shipIds.add(r.shipId)) return "duplicate ship " + r.shipId;
                String err = PlayerGoods.validateSharedShipDesign(r.fit, r.hullId);
                if (!err.isEmpty()) return "ship " + r.shipId + ": " + err;
                String cap = r.captainId == null ? "" : r.captainId;
                if (!cap.isEmpty()) {
                    if (!officerIds.contains(cap)) return "ship " + r.shipId + ": unknown captain " + cap;
                    if (!assignedCaptains.add(cap)) return "captain assigned to multiple ships: " + cap;
                }
                if (CAPTAIN_PLAYER.equals(cap) && !s.flagshipId.isEmpty() && !s.flagshipId.equals(r.shipId))
                    return "Host commander assigned outside the Host flagship";
                if (!s.flagshipId.isEmpty() && s.flagshipId.equals(r.shipId)
                        && RiderProtocol.isRiderOfficerIdentity(cap, null))
                    return "rider assigned to the Host flagship";
            }
            for (ShipRec r : s.mothballed) {
                if (r == null || r.shipId == null || r.shipId.isEmpty()) return "mothballed ship without an id";
                if (!shipIds.add(r.shipId)) return "duplicate ship " + r.shipId;
                String err = PlayerGoods.validateSharedShipDesign(r.fit, r.hullId);
                if (!err.isEmpty()) return "mothballed ship " + r.shipId + ": " + err;
            }
            if (!s.flagshipId.isEmpty()) {
                boolean found = false;
                for (ShipRec r : s.ships) if (s.flagshipId.equals(r.shipId)) found = true;
                if (!found) return "flagship is not in the fleet";
            }
            return "";
        } catch (RuntimeException ex) {
            return "invalid snapshot (" + ex.getClass().getSimpleName() + ")";
        }
    }

    /** Rejects a rider edit that introduces or impersonates a human captain. */
    static String validateRiderHumanCaptains(Snapshot edited, Snapshot hostNow, String editingPeer,
                                             String editingOfficerId, String editingShipId) {
        if (edited == null || hostNow == null) return "missing snapshot";
        Set<String> knownHumans = new LinkedHashSet<String>();
        Map<String, String> hostCaptains = new LinkedHashMap<String, String>();
        for (OfficerRec o : hostNow.officers) {
            if (o != null && SharedFleetProtocol.isNonPoolCaptainId(o.id)) knownHumans.add(o.id);
        }
        for (ShipRec r : hostNow.ships) {
            hostCaptains.put(r.shipId, r.captainId);
            if (SharedFleetProtocol.isNonPoolCaptainId(r.captainId)) knownHumans.add(r.captainId);
        }
        for (OfficerRec o : edited.officers) {
            if (o != null && SharedFleetProtocol.isNonPoolCaptainId(o.id) && !knownHumans.contains(o.id))
                return "unknown human officer " + o.id;
        }
        String requested = edited.requestedRiderShipId == null ? "" : edited.requestedRiderShipId.trim();
        for (ShipRec r : edited.ships) {
            String cap = r.captainId == null ? "" : r.captainId;
            if (!SharedFleetProtocol.isNonPoolCaptainId(cap)) continue;
            if (cap.equals(hostCaptains.get(r.shipId))) continue;
            boolean ownSwitch = editingOfficerId != null && !editingOfficerId.isEmpty()
                    && cap.equals(editingOfficerId) && !requested.isEmpty() && requested.equals(r.shipId)
                    && !requested.equals(hostNow.flagshipId) && hostCaptains.containsKey(requested);
            if (ownSwitch) {
                String targetCaptain = hostCaptains.get(requested);
                if (!SharedFleetProtocol.isNonPoolCaptainId(targetCaptain)) continue;
            }
            return "unauthorized human captain " + cap + " on ship " + r.shipId;
        }
        return "";
    }

    private boolean rejectInvalidHostEdit(SectorAPI sector, MultiplayerSession session, String from,
                                          String encoded, Snapshot edited) {
        String err = validateIncomingSnapshot(encoded, edited);
        if (err.isEmpty()) {
            CampaignFleetAPI pf = sector.getPlayerFleet();
            Snapshot hostNow = pf == null ? null : capture(pf, seq, false);
            String ship = RiderFleetController.get().getAssignedShipForPeer(from);
            String officer = RiderProtocol.riderOfficerPersonId(
                    RiderProtocol.ownerKeyFor(session.getPeerNodeId(from), from));
            err = validateRiderHumanCaptains(edited, hostNow, from, officer, ship);
        }
        if (err.isEmpty()) return false;
        log.warn("Multiplayer [SECURITY]: rejected shared fleet edit from peer=" + from + " | " + err);
        broadcastSnapshot(sector, session, true);
        return true;
    }

    /** Rider: pin local resources to the latest Host snapshot unless the rider holds the lock. */
    private void pinRiderResources(CampaignFleetAPI pf) {
        Snapshot snap;
        boolean holds;
        synchronized (this) { snap = riderMirror; holds = localHoldsLock; }
        if (snap == null || pf == null || pf.getCargo() == null || holds) return;
        CargoAPI c = pf.getCargo();
        try {
            SharedFleetProtocol.Resources local = new SharedFleetProtocol.Resources(
                    c.getSupplies(), c.getFuel(), Math.round(c.getCredits().get()), c.getCrew(), c.getMarines());
            if (!SharedFleetProtocol.pinResources(local, snap, holds)) return;
            c.getCredits().set(local.credits);
            setCommodity(c, Commodities.SUPPLIES, c.getSupplies(), local.supplies);
            setCommodity(c, Commodities.FUEL, c.getFuel(), local.fuel);
            setCommodity(c, Commodities.CREW, c.getCrew(), local.crew);
            setCommodity(c, Commodities.MARINES, c.getMarines(), local.marines);
            try {
                PersonAPI pp = Global.getSector() == null ? null : Global.getSector().getPlayerPerson();
                if (pp != null && pp.getStats() != null) {
                    if (pp.getStats().getStoryPoints() != Math.max(0, snap.storyPoints)) {
                        pp.getStats().setStoryPoints(Math.max(0, snap.storyPoints));
                    }
                    if (pp.getStats().getBonusXp() != Math.max(0L, snap.bonusXp)) {
                        pp.getStats().setBonusXp(Math.max(0L, snap.bonusXp));
                    }
                }
            } catch (RuntimeException ignored) {}
            pinCorrections++;
            long now = System.currentTimeMillis();
            if (now - lastPinLogMs > 60000L) {
                lastPinLogMs = now;
                log.info("Multiplayer: rider mirror resources pinned to Host snapshot | seq=" + snap.seq
                        + " corrections=" + pinCorrections);
                pinCorrections = 0;
            }
        } catch (RuntimeException ignored) {}
    }

    private static void setCommodity(CargoAPI c, String id, float cur, float want) {
        if (Math.abs(cur - want) < 0.0001f) return;
        if (cur > 0f) c.removeCommodity(id, cur);
        if (want > 0f) c.addCommodity(id, want);
    }

    // ------------------------------------------------------------------ tick

    public void advance(SectorAPI sector) {
        if (sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        List<MultiplayerMessage> msgs;
        synchronized (this) {
            msgs = new ArrayList<MultiplayerMessage>(inbox);
            inbox.clear();
        }
        boolean host = session.isHostSide();
        boolean rider = !host && RiderFleetController.get().isLocalRider();
        boolean spectator = !host && !rider && session.isLocalSpectator();
        if (!session.isLinked() && !session.isHosting()) {
            if (lastHostSnapshot != null || riderMirror != null || lock.isHeld()) reset();
            try { FleetScreenButtonGuard.get().advance(sector, session, this); } catch (Throwable ignored) {}
            return;
        }
        for (MultiplayerMessage m : msgs) handle(sector, session, m, host, rider, spectator);
        if (host) advanceHost(sector, session);
        else if (rider) advanceRider(sector, session);

        try {
            FleetScreenButtonGuard.get().advance(sector, session, this);
        } catch (Throwable ignored) {}
    }

    /** Called by RiderFleetController with drained rider-queue messages it does not own. */
    public void enqueue(MultiplayerMessage m) {
        if (m == null) return;
        synchronized (this) { inbox.add(m); }
    }

    /** Pure: true when Host should send read-only or Ride-Along SHARED_FLEET_SYNC snapshots to this peer. */
    public static boolean shouldMirrorToPeer(MultiplayerSession.RemotePeer rp) {
        return rp != null && (RiderProtocol.isRiderPeer(rp.riderOf) || rp.spectator);
    }

    /** Pure: true when at least one connected peer (Rider or read-only Spectator) should receive SHARED_FLEET_SYNC. */
    public static boolean hasMirrorReceivers(java.util.Collection<MultiplayerSession.RemotePeer> peers) {
        if (peers == null) return false;
        for (MultiplayerSession.RemotePeer rp : peers) {
            if (shouldMirrorToPeer(rp)) return true;
        }
        return false;
    }

    private boolean hasRiders(MultiplayerSession session) {
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && RiderProtocol.isRiderPeer(rp.riderOf)) return true;
        }
        return false;
    }

    private boolean hasMirrorReceivers(MultiplayerSession session) {
        return session != null && hasMirrorReceivers(session.getRemotePeers());
    }

    private boolean hasNewMirrorReceiver(MultiplayerSession session) {
        if (session == null) return false;
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (shouldMirrorToPeer(rp) && rp.id != null && !lastBroadcastMirrorPeers.contains(rp.id)) {
                return true;
            }
        }
        return false;
    }

    private void advanceHost(SectorAPI sector, MultiplayerSession session) {
        CampaignFleetAPI fleet = sector.getPlayerFleet();
        if (fleet == null) return;
        // Auto-release when the holder is no longer connected.
        String holder = lock.holderPeerId();
        if (!holder.isEmpty() && !SharedFleetProtocol.HOST_PEER_ID.equals(holder)) {
            boolean live = false;
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp != null && holder.equals(rp.id)) { live = true; break; }
            }
            if (!live) onPeerDisconnected(holder);
        }
        boolean riders = hasRiders(session);
        boolean mirrorReceivers = riders || hasMirrorReceivers(session);
        manageLocalEditor(sector, session, true, riders);
        enforceHostBlockedByRiderLock(sector, session);
        if (!mirrorReceivers) {
            if (!lastBroadcastMirrorPeers.isEmpty()) lastBroadcastMirrorPeers.clear();
            return;
        }
        long now = System.currentTimeMillis();
        boolean newReceiver = hasNewMirrorReceiver(session);
        boolean hostLiveEditing;
        synchronized (this) { hostLiveEditing = localHoldsLock; }
        long interval = (hostLiveEditing && managedTabOpen(sector) && !isLiveEditBlockedByModal(sector))
                ? LIVE_PUSH_INTERVAL_MS : HOST_SYNC_INTERVAL_MS;
        if (!newReceiver && now - lastHostSyncMs < interval) return;
        lastHostSyncMs = now;
        // While a rider edits, the Host's copy is not authoritative for that editor's screen; still keep
        // riders and read-only Spectators up to date, and the editor ignores syncs while holding the lock.
        broadcastSnapshot(sector, session, newReceiver);
    }


    /**
     * Denied-Host case: while a rider holds the single-editor lock, the Host's local edits (Fleet, Cargo,
     * Officers, Refit, or anything else) are reverted to the snapshot captured when the rider acquired the
     * lock, so the Host cannot clobber the rider's edit before SHARED_FLEET_EDIT_PUSH lands.
     */
    private void enforceHostBlockedByRiderLock(SectorAPI sector, MultiplayerSession session) {
        if (!SharedFleetProtocol.hostBlockedByRiderLock(lock)) {
            riderEditBaseline = null;
            hostDeniedNoticeShown = false;
            hostWasOnBlockedScreen = false;
            knownPodIdsBeforeDenied.clear();
            knownPodIdsCaptured = false;
            return;
        }
        CampaignFleetAPI fleet = sector.getPlayerFleet();
        if (fleet == null) return;
        if (riderEditBaseline == null) riderEditBaseline = capture(fleet, seq);
        if (!knownPodIdsCaptured) snapshotKnownPods(fleet);
        String tab = "";
        try {
            CoreUITabId t = sector.getCampaignUI() == null ? null : sector.getCampaignUI().getCurrentCoreTab();
            tab = t == null ? "" : t.name();
        } catch (RuntimeException ignored) {}
        boolean editingScreen = SharedFleetProtocol.isManagedCoreTab(tab) || "REFIT".equals(tab);
        if (editingScreen) {
            if (!hostDeniedNoticeShown) {
                hostDeniedNoticeShown = true;
                notice(sector, SharedFleetProtocol.hostLockedByRiderNotice(lock.holderName()));
                log.info("Multiplayer: shared fleet Host edit blocked | holder=" + lock.holderPeerId() + " tab=" + tab);
            }
            // Actively close the denied screen so the Host cannot confirm Eject or mutate shared cargo/fleet.
            closeDeniedCoreTab(sector);
        }
        // Only re-arm the notice when the Host leaves the blocked screen. Passive campaign upkeep ticks
        // (fuel, supplies, CR) while the Host is outside the fleet screens must not re-show it.
        if (!editingScreen && hostWasOnBlockedScreen) hostDeniedNoticeShown = false;
        hostWasOnBlockedScreen = editingScreen;
        // Defense-in-depth: purge any unauthorized cargo_pods spawned while Host is lock-denied.
        purgeUnauthorizedCargoPods(fleet);
        try {
            Snapshot curSnap = capture(fleet, riderEditBaseline.seq);
            String now = SharedFleetProtocol.encodeSnapshot(curSnap);
            String base = SharedFleetProtocol.encodeSnapshot(riderEditBaseline);
            if (!now.equals(base) && !onlyPassiveUpkeepChanged(curSnap, riderEditBaseline)) {
                apply(fleet, riderEditBaseline, false);
                // Passive upkeep changes outside the fleet screens are reverted silently.
                if (editingScreen && !hostDeniedNoticeShown) {
                    hostDeniedNoticeShown = true;
                    notice(sector, SharedFleetProtocol.hostLockedByRiderNotice(lock.holderName()));
                }
                long t = System.currentTimeMillis();
                if (t - lastHostRevertLogMs > 5000L) {
                    lastHostRevertLogMs = t;
                    log.info("Multiplayer: shared fleet Host change reverted while rider edits | holder=" + lock.holderPeerId());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: shared fleet Host revert failed", e);
        }
    }

    /**
     * True when two snapshots differ only by passive campaign upkeep drift (supplies, fuel, crew,
     * marines, and per-ship CR / hull wear), which is not a Host edit and must not be reverted.
     */
    static boolean onlyPassiveUpkeepChanged(Snapshot now, Snapshot base) {
        if (now == null || base == null) return false;
        try {
            String a = SharedFleetProtocol.encodeSnapshot(withoutPassiveUpkeep(now));
            String b = SharedFleetProtocol.encodeSnapshot(withoutPassiveUpkeep(base));
            return a.equals(b);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static Snapshot withoutPassiveUpkeep(Snapshot src) {
        Snapshot s = SharedFleetProtocol.decodeSnapshot(SharedFleetProtocol.encodeSnapshot(src));
        s.seq = 0L;
        s.supplies = 0f;
        s.fuel = 0f;
        s.crew = 0;
        s.marines = 0;
        List<ShipRec> all = new ArrayList<ShipRec>(s.ships);
        all.addAll(s.mothballed);
        for (ShipRec r : all) {
            if (r == null || r.fit == null || r.fit.isEmpty()) continue;
            ShipDesign d = ShipDesign.decodeVariantField(r.fit, r.hullId, r.name);
            if (d == null) continue;
            d.cr = 0f;
            d.hullFraction = 1f;
            r.fit = d.encodeVariantField();
        }
        return s;
    }

    /** Publishes an accepted shared Market trade to every rider and read-only Spectator immediately. */
    void syncSharedFleetAfterMarketTrade(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null || !session.isHostSide() || !hasMirrorReceivers(session)) return;
        if (SharedFleetProtocol.hostBlockedByRiderLock(lock)) return;
        broadcastSnapshot(sector, session, false);
        lastHostSyncMs = System.currentTimeMillis();
    }

    private String lastDeferredBroadcastErr = "";

    private void broadcastSnapshot(SectorAPI sector, MultiplayerSession session, boolean force) {
        CampaignFleetAPI fleet = sector.getPlayerFleet();
        if (fleet == null) return;
        RiderFleetController.get().reconcileHostFlagshipRiderConflict(sector, session, fleet);
        RiderOfficerController.get().restoreHostCaptains(session, fleet);
        Map<String, String> assignments = new LinkedHashMap<String, String>(
                RiderFleetController.get().getHostRiderShipToPeer());
        if (!assignments.equals(lastBroadcastRiderAssignments)) {
            lastBroadcastRiderAssignments = assignments;
            force = true;
        }
        Snapshot s = capture(fleet, seq + 1);
        String enc = SharedFleetProtocol.encodeSnapshot(s);
        String selfErr = validateIncomingSnapshot(enc, s);
        if (!selfErr.isEmpty()) {
            if (!selfErr.equals(lastDeferredBroadcastErr)) {
                lastDeferredBroadcastErr = selfErr;
                log.info("Multiplayer: deferred shared fleet sync | reason=" + selfErr);
            }
            return;
        }
        lastDeferredBroadcastErr = "";
        // Compare everything after the sequence number so an unchanged fleet is not re-sent.
        int first = enc.indexOf(SharedFleetProtocol_SEP);
        int second = first < 0 ? -1 : enc.indexOf(SharedFleetProtocol_SEP, first + 1);
        String body = second < 0 ? enc : enc.substring(second + 1);
        synchronized (this) {
            if (!force && body.equals(lastHostEncoded)) return;
            lastHostEncoded = body;
            seq++;
            s.seq = seq;
            lastHostSnapshot = s;
        }
        enc = SharedFleetProtocol.encodeSnapshot(s);
        int sentRiders = 0;
        int sentSpectators = 0;
        Set<String> currentReceivers = new LinkedHashSet<String>();
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (!shouldMirrorToPeer(rp)) continue;
            session.send(SharedFleetProtocol.syncMessage(s, rp.id));
            if (rp.id != null) currentReceivers.add(rp.id);
            if (rp.spectator) sentSpectators++;
            else sentRiders++;
        }
        lastBroadcastMirrorPeers = currentReceivers;
        if (sentRiders > 0 || sentSpectators > 0) {
            log.info("Multiplayer: shared fleet sync | seq=" + s.seq + " ships=" + s.shipCount()
                    + " officers=" + s.officers.size() + " credits=" + s.credits
                    + " riders=" + sentRiders + " spectators=" + sentSpectators);
        }
    }

    // separator between header fields is not needed; compare body after seq by stripping the seq field.
    private static final char SharedFleetProtocol_SEP = '\u001f';
    private long lastRejectedResyncReqMs = 0L;

    /** Pure: true when a rejected snapshot should trigger a rate-limited resync request to the Host. */
    public static boolean shouldRequestResyncAfterReject(long nowMs, long lastReqMs, long cooldownMs) {
        return lastReqMs <= 0L || nowMs < lastReqMs || (nowMs - lastReqMs) >= cooldownMs;
    }

    private void requestResyncAfterReject(MultiplayerSession session, String err) {
        if (session == null || !session.isLinked() || session.isHostSide()) return;
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (!shouldRequestResyncAfterReject(now, lastRejectedResyncReqMs, 2000L)) return;
            lastRejectedResyncReqMs = now;
        }
        session.send(SharedFleetProtocol.resyncRequestMessage(session.getLocalPeerId(), err));
    }

    private void advanceRider(SectorAPI sector, MultiplayerSession session) {
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null) return;
        manageLocalEditor(sector, session, false, true);
        boolean open = managedTabOpen(sector);
        boolean market = open && isRiderSharedMarket(sector);
        boolean holds;
        boolean tradeWants;
        boolean hasPendingMarketTx;
        long now = System.currentTimeMillis();
        synchronized (this) {
            if (!pendingMarketTxIds.isEmpty() && now > pendingMarketTxUntilMs) {
                pendingMarketTxIds.clear();
            }
            holds = localHoldsLock;
            tradeWants = tradeLockWanted;
            hasPendingMarketTx = !pendingMarketTxIds.isEmpty();
        }
        boolean denied;
        synchronized (this) { denied = deniedWhileOpen; }
        purgeRiderDeniedPods(sector);
        if (open && denied && !market) {
            closeDeniedCoreTab(sector);
            purgeUnauthorizedCargoPods(pf);
            return;
        }
        if (market) {
            // Live Market Trade: stream confirmed buy/sell/storage deltas through Host's AtomicMarketTradeArbitrator.
            if (!denied) pollRiderLiveMarketTrade(sector, session, pf);
            return;
        }
        if (!hasPendingMarketTx && SharedFleetProtocol.shouldPinRiderResources(open, tradeWants, holds)) {
            pinRiderResources(pf);
        }
        if (!holds && !tradeWants && !hasPendingMarketTx && now - lastRiderCaptainRestoreMs >= HOST_SYNC_INTERVAL_MS) {
            lastRiderCaptainRestoreMs = now;
            restoreRiderCaptains(pf);
        }
        // Live-stream concurrent Fleet/Refit/Cargo/Officers edits while the tab stays open.
        if (open && holds) {
            maybeStreamRiderLiveEdit(sector, session, pf);
        }
        purgeRiderDeniedPods(sector);
        if (knownPodIdsCaptured && !riderDeniedPodGuard && !riderPendingPodBaseline) {
            knownPodIdsBeforeDenied.clear();
            knownPodIdsCaptured = false;
        }
    }

    private static final String MARKET_KEY_SEP = "\u0000";

    private static String encodeMarketCargoKey(CargoStackAPI st) {
        if (st == null || st.getSize() <= 0f) return null;
        if (st.isCommodityStack() && st.getCommodityId() != null && !st.getCommodityId().isEmpty()) {
            return SharedScreenSyncProtocol.MarketTradeTxReq.ITEM_TYPE_RESOURCES
                    + MARKET_KEY_SEP + st.getCommodityId() + MARKET_KEY_SEP;
        }
        if (st.isWeaponStack() && st.getWeaponSpecIfWeapon() != null && st.getWeaponSpecIfWeapon().getWeaponId() != null) {
            return SharedScreenSyncProtocol.MarketTradeTxReq.ITEM_TYPE_WEAPONS
                    + MARKET_KEY_SEP + st.getWeaponSpecIfWeapon().getWeaponId() + MARKET_KEY_SEP;
        }
        if (st.isFighterWingStack() && st.getFighterWingSpecIfWing() != null && st.getFighterWingSpecIfWing().getId() != null) {
            return SharedScreenSyncProtocol.MarketTradeTxReq.ITEM_TYPE_FIGHTER_CHIP
                    + MARKET_KEY_SEP + st.getFighterWingSpecIfWing().getId() + MARKET_KEY_SEP;
        }
        if (st.isSpecialStack()) {
            SpecialItemData sd = st.getSpecialDataIfSpecial();
            if (sd != null && sd.getId() != null && !sd.getId().isEmpty()) {
                String data = sd.getData() == null ? "" : sd.getData();
                return SharedScreenSyncProtocol.MarketTradeTxReq.ITEM_TYPE_SPECIAL
                        + MARKET_KEY_SEP + sd.getId() + MARKET_KEY_SEP + data;
            }
        }
        return null;
    }

    private static Map<String, Integer> captureMarketCargoMap(CampaignFleetAPI pf) {
        Map<String, Integer> out = new LinkedHashMap<String, Integer>();
        if (pf == null || pf.getCargo() == null) return out;
        CargoAPI c = pf.getCargo();
        for (CargoStackAPI st : c.getStacksCopy()) {
            String key = encodeMarketCargoKey(st);
            if (key == null) continue;
            int q = Math.round(st.getSize());
            if (q <= 0) continue;
            out.put(key, (out.containsKey(key) ? out.get(key) : 0) + q);
        }
        return out;
    }

    private final Set<String> knownMarketPodIds = new LinkedHashSet<String>();
    private boolean knownMarketPodsCaptured = false;

    private synchronized void resetRiderMarketBaseline(CampaignFleetAPI pf) {
        riderMarketBaseline.clear();
        riderMarketBaseline.putAll(captureMarketCargoMap(pf));
        riderMarketBaselineCredits = (pf != null && pf.getCargo() != null && pf.getCargo().getCredits() != null)
                ? (long) pf.getCargo().getCredits().get() : 0L;
        riderMarketBaselineValid = pf != null;
        snapshotKnownMarketPods(pf);
    }

    private void snapshotKnownMarketPods(CampaignFleetAPI pf) {
        knownMarketPodIds.clear();
        knownMarketPodsCaptured = false;
        if (pf == null || pf.getContainingLocation() == null) return;
        try {
            for (CustomCampaignEntityAPI e : pf.getContainingLocation().getCustomEntities()) {
                if (e != null && e.getId() != null && Entities.CARGO_PODS.equals(e.getCustomEntityType())) {
                    knownMarketPodIds.add(e.getId());
                }
            }
            knownMarketPodsCaptured = true;
        } catch (RuntimeException e) { log.debug("Multiplayer: snapshotKnownMarketPods skipped: " + e.getMessage()); }
    }

    private boolean hasNewLocalCargoPodInMarket(CampaignFleetAPI pf) {
        if (!knownMarketPodsCaptured || pf == null || pf.getContainingLocation() == null) return false;
        try {
            for (CustomCampaignEntityAPI e : pf.getContainingLocation().getCustomEntities()) {
                if (e != null && e.getId() != null && Entities.CARGO_PODS.equals(e.getCustomEntityType())
                        && !knownMarketPodIds.contains(e.getId())) {
                    return true;
                }
            }
        } catch (RuntimeException e) { log.debug("Multiplayer: hasNewLocalCargoPodInMarket skipped: " + e.getMessage()); }
        return false;
    }

    /**
     * Handles a confirmed vanilla PlayerMarketTransaction on a Rider across ALL submarkets
     * (open, black, military, storage, or modded) and ALL CargoItemType stacks + ships generically.
     */
    void onRiderConfirmedMarketTransaction(SectorAPI sector, MultiplayerSession session,
            com.fs.starfarer.api.campaign.PlayerMarketTransaction tx) {
        if (sector == null || session == null || tx == null) return;
        com.fs.starfarer.api.campaign.econ.MarketAPI market = tx.getMarket();
        SubmarketAPI sub = tx.getSubmarket();
        if (market == null || sub == null) return;
        String marketId = market.getId() == null ? "" : market.getId();
        String submarketId = sub.getSpecId() == null ? "" : sub.getSpecId();
        if (marketId.isEmpty() || submarketId.isEmpty()) return;

        boolean isFree = "storage".equalsIgnoreCase(submarketId)
                || (sub.getPlugin() != null && sub.getPlugin().isFreeTransfer());
        long nowMs = System.currentTimeMillis();
        long txCreditVal = Math.abs(Math.round(tx.getCreditValue()));

        List<SharedScreenSyncProtocol.MarketTradeTxReq> reqs = new ArrayList<SharedScreenSyncProtocol.MarketTradeTxReq>();
        int totalItems = 0;
        if (tx.getBought() != null) {
            for (CargoStackAPI st : tx.getBought().getStacksCopy()) {
                if (st != null && st.getSize() > 0f) totalItems += Math.max(1, Math.round(st.getSize()));
            }
        }
        if (tx.getSold() != null) {
            for (CargoStackAPI st : tx.getSold().getStacksCopy()) {
                if (st != null && st.getSize() > 0f) totalItems += Math.max(1, Math.round(st.getSize()));
            }
        }
        if (tx.getShipsBought() != null) totalItems += tx.getShipsBought().size();
        if (tx.getShipsSold() != null) totalItems += tx.getShipsSold().size();
        long fallbackUnit = (!isFree && totalItems > 0) ? (txCreditVal / totalItems) : 0L;

        if (tx.getBought() != null) {
            collectRiderTxCargoReqs(session, marketId, submarketId, sub, isFree, true,
                    tx.getBought(), fallbackUnit, nowMs, reqs);
        }
        if (tx.getSold() != null) {
            collectRiderTxCargoReqs(session, marketId, submarketId, sub, isFree, false,
                    tx.getSold(), fallbackUnit, nowMs, reqs);
        }
        if (tx.getShipsBought() != null) {
            for (com.fs.starfarer.api.campaign.PlayerMarketTransaction.ShipSaleInfo info : tx.getShipsBought()) {
                if (info == null || info.getMember() == null) continue;
                FleetMemberAPI m = info.getMember();
                String hullId = m.getHullId() == null ? "" : m.getHullId();
                if (hullId.isEmpty()) continue;
                long price = isFree ? 0L : Math.max(0L, Math.round(info.getPrice()));
                reqs.add(buildRiderMarketReq(session, marketId, submarketId,
                        isFree ? SharedScreenSyncProtocol.TradeOp.STORAGE_OUT : SharedScreenSyncProtocol.TradeOp.BUY,
                        SharedScreenSyncProtocol.MarketTradeTxReq.ITEM_TYPE_SHIP, hullId,
                        m.getId() == null ? "" : m.getId(), 1, price, nowMs));
            }
        }
        if (tx.getShipsSold() != null) {
            for (com.fs.starfarer.api.campaign.PlayerMarketTransaction.ShipSaleInfo info : tx.getShipsSold()) {
                if (info == null || info.getMember() == null) continue;
                FleetMemberAPI m = info.getMember();
                String hullId = m.getHullId() == null ? "" : m.getHullId();
                if (hullId.isEmpty()) continue;
                long price = isFree ? 0L : Math.max(0L, Math.round(info.getPrice()));
                reqs.add(buildRiderMarketReq(session, marketId, submarketId,
                        isFree ? SharedScreenSyncProtocol.TradeOp.STORAGE_IN : SharedScreenSyncProtocol.TradeOp.SELL,
                        SharedScreenSyncProtocol.MarketTradeTxReq.ITEM_TYPE_SHIP, hullId,
                        m.getId() == null ? "" : m.getId(), 1, price, nowMs));
            }
        }

        for (SharedScreenSyncProtocol.MarketTradeTxReq req : reqs) {
            SharedScreenSyncController.get().submitRiderMarketTrade(session, req);
            log.info("Multiplayer: rider confirmed market tx submitted | txId=" + req.txId + " op=" + req.op
                    + " type=" + req.itemType + " item=" + req.itemId
                    + (req.itemData.isEmpty() ? "" : "/" + req.itemData)
                    + " qty=" + req.qty + " unitPrice=" + req.unitPrice
                    + " market=" + marketId + "/" + submarketId);
        }
        if (sector.getPlayerFleet() != null) {
            resetRiderMarketBaseline(sector.getPlayerFleet());
        }
    }

    private void collectRiderTxCargoReqs(MultiplayerSession session, String marketId, String submarketId,
            SubmarketAPI sub, boolean isFree, boolean bought, CargoAPI deltaCargo, long fallbackUnit, long nowMs,
            List<SharedScreenSyncProtocol.MarketTradeTxReq> out) {
        SharedScreenSyncProtocol.TradeOp op;
        if (isFree) {
            op = bought ? SharedScreenSyncProtocol.TradeOp.STORAGE_OUT : SharedScreenSyncProtocol.TradeOp.STORAGE_IN;
        } else {
            op = bought ? SharedScreenSyncProtocol.TradeOp.BUY : SharedScreenSyncProtocol.TradeOp.SELL;
        }
        for (CargoStackAPI st : deltaCargo.getStacksCopy()) {
            String key = encodeMarketCargoKey(st);
            if (key == null) continue;
            int qty = Math.round(st.getSize());
            if (qty <= 0) continue;
            String[] parts = key.split(MARKET_KEY_SEP, -1);
            String itemType = parts.length > 0 ? parts[0] : SharedScreenSyncProtocol.MarketTradeTxReq.ITEM_TYPE_RESOURCES;
            String itemId = parts.length > 1 ? parts[1] : "";
            String itemData = parts.length > 2 ? parts[2] : "";
            if (itemId.isEmpty()) continue;
            long unitPrice = 0L;
            if (!isFree) {
                if (SharedScreenSyncProtocol.MarketTradeTxReq.ITEM_TYPE_RESOURCES.equals(itemType)) {
                    unitPrice = computeLiveUnitPrice(sub, itemId, bought, fallbackUnit);
                } else {
                    float base = st.getBaseValuePerUnit();
                    float tariff = sub != null ? Math.max(0f, sub.getTariff()) : 0f;
                    if (base > 0f) {
                        unitPrice = bought ? Math.max(1L, Math.round(base * (1f + tariff)))
                                : Math.max(1L, Math.round(base * Math.max(0f, 1f - tariff)));
                    } else {
                        unitPrice = fallbackUnit;
                    }
                }
            }
            out.add(buildRiderMarketReq(session, marketId, submarketId, op, itemType, itemId, itemData, qty, unitPrice, nowMs));
        }
    }

    private SharedScreenSyncProtocol.MarketTradeTxReq buildRiderMarketReq(MultiplayerSession session,
            String marketId, String submarketId, SharedScreenSyncProtocol.TradeOp op,
            String itemType, String itemId, String itemData, int qty, long unitPrice, long nowMs) {
        String txId;
        synchronized (this) {
            txId = "mtx_" + session.getMyPeerId() + "_" + (++marketTxSeq);
            pendingMarketTxIds.add(txId);
            pendingMarketTxUntilMs = nowMs + 3000L;
        }
        int clampedUnitPrice = (int) Math.max(0L, Math.min(Integer.MAX_VALUE, unitPrice));
        return new SharedScreenSyncProtocol.MarketTradeTxReq(
                txId, marketId, submarketId, op, itemType, itemId, itemData, qty, clampedUnitPrice, true);
    }

    /**
     * Detects live Rider buy/sell/storage transactions on the real Starsector Market Trade screen
     * (including programmatic edits) and submits them through {@link SharedScreenSyncController#submitRiderMarketTrade}.
     */
    private void pollRiderLiveMarketTrade(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI pf) {
        if (sector == null || session == null || pf == null || pf.getCargo() == null) return;
        if (isLiveEditBlockedByModal(sector)) return;
        synchronized (this) {
            if (!riderMarketBaselineValid) {
                resetRiderMarketBaseline(pf);
                return;
            }
        }
        Map<String, Integer> nowMap = captureMarketCargoMap(pf);
        long nowCredits = pf.getCargo().getCredits() != null ? (long) pf.getCargo().getCredits().get() : 0L;
        Map<String, Integer> baseMap;
        long baseCredits;
        synchronized (this) {
            baseMap = new LinkedHashMap<String, Integer>(riderMarketBaseline);
            baseCredits = riderMarketBaselineCredits;
        }

        Set<String> allIds = new LinkedHashSet<String>();
        allIds.addAll(baseMap.keySet());
        allIds.addAll(nowMap.keySet());
        Map<String, Integer> deltas = new LinkedHashMap<String, Integer>();
        for (String id : allIds) {
            int b = baseMap.containsKey(id) ? baseMap.get(id) : 0;
            int n = nowMap.containsKey(id) ? nowMap.get(id) : 0;
            if (n != b) deltas.put(id, n - b);
        }
        if (deltas.isEmpty()) return;

        // If the Rider dragged items outside the Cargo/Market UI to Jettison them (spawning a new cargo_pods
        // entity in space), stream the fleet cargo drop + container sync directly instead of misclassifying
        // the jettison as a market SELL or STORAGE_IN transaction.
        if (hasNewLocalCargoPodInMarket(pf)) {
            maybeStreamRiderLiveEdit(sector, session, pf);
            SpaceEntitiesSyncController.get().pollContainersNow(sector, session);
            resetRiderMarketBaseline(pf);
            return;
        }

        CampaignUIAPI ui = sector.getCampaignUI();
        SubmarketAPI activeSub = VanillaScreenRefreshBridge.getActiveSubmarket(ui);
        String marketId = (activeSub != null && activeSub.getMarket() != null && activeSub.getMarket().getId() != null)
                ? activeSub.getMarket().getId()
                : SharedScreenSyncController.get().getScreenGuard().getHostMarketId();
        String submarketId = (activeSub != null && activeSub.getSpecId() != null)
                ? activeSub.getSpecId()
                : SharedScreenSyncController.get().getScreenGuard().getHostSubmarketId();
        if ((marketId == null || marketId.isEmpty()) && ui != null && ui.getCurrentInteractionDialog() != null
                && ui.getCurrentInteractionDialog().getPlugin() instanceof RiderMirroredDialogPlugin) {
            SharedScreenSyncProtocol.DialogSnapshot ds =
                    ((RiderMirroredDialogPlugin) ui.getCurrentInteractionDialog().getPlugin()).getCurrentSnapshot();
            if (ds != null && ds.hasMarket()) {
                marketId = ds.marketId;
                if (submarketId == null || submarketId.isEmpty()) {
                    submarketId = !ds.activeSubmarketId.isEmpty() ? ds.activeSubmarketId : "open_market";
                }
            }
        }
        if (marketId == null || marketId.isEmpty()) return;
        if (submarketId == null || submarketId.isEmpty()) submarketId = "open_market";

        boolean isStorage = "storage".equalsIgnoreCase(submarketId)
                || (activeSub != null && activeSub.getPlugin() != null && activeSub.getPlugin().isFreeTransfer());
        long creditDelta = nowCredits - baseCredits;
        int totalAbsUnits = 0;
        for (int d : deltas.values()) totalAbsUnits += Math.abs(d);
        long fallbackUnitPrice = (totalAbsUnits > 0 && !isStorage) ? Math.abs(creditDelta) / totalAbsUnits : 0L;

        long nowMs = System.currentTimeMillis();
        for (Map.Entry<String, Integer> en : deltas.entrySet()) {
            String[] parts = en.getKey().split(MARKET_KEY_SEP, -1);
            String itemType = parts.length > 0 ? parts[0] : SharedScreenSyncProtocol.MarketTradeTxReq.ITEM_TYPE_RESOURCES;
            String itemId = parts.length > 1 ? parts[1] : en.getKey();
            String itemData = parts.length > 2 ? parts[2] : "";
            int delta = en.getValue();
            int qty = Math.abs(delta);
            SharedScreenSyncProtocol.TradeOp op;
            if (isStorage) {
                op = delta > 0 ? SharedScreenSyncProtocol.TradeOp.STORAGE_OUT
                        : SharedScreenSyncProtocol.TradeOp.STORAGE_IN;
            } else {
                op = delta > 0 ? SharedScreenSyncProtocol.TradeOp.BUY
                        : SharedScreenSyncProtocol.TradeOp.SELL;
            }
            long unitPrice = 0L;
            if (!isStorage) {
                unitPrice = SharedScreenSyncProtocol.MarketTradeTxReq.ITEM_TYPE_RESOURCES.equals(itemType)
                        ? computeLiveUnitPrice(activeSub, itemId, op == SharedScreenSyncProtocol.TradeOp.BUY, fallbackUnitPrice)
                        : fallbackUnitPrice;
            }
            SharedScreenSyncProtocol.MarketTradeTxReq req = buildRiderMarketReq(
                    session, marketId, submarketId, op, itemType, itemId, itemData, qty, unitPrice, nowMs);
            SharedScreenSyncController.get().submitRiderMarketTrade(session, req);
            log.info("Multiplayer: rider live market trade submitted | txId=" + req.txId + " op=" + op
                    + " type=" + itemType + " item=" + itemId + (itemData.isEmpty() ? "" : "/" + itemData)
                    + " qty=" + qty + " unitPrice=" + unitPrice + " market=" + marketId + "/" + submarketId);
        }
        resetRiderMarketBaseline(pf);
    }

    private static long computeLiveUnitPrice(SubmarketAPI sub, String itemId, boolean buying, long fallback) {
        if (sub != null && sub.getMarket() != null && itemId != null && !itemId.isEmpty()) {
            try {
                float tariff = Math.max(0f, sub.getTariff());
                if (buying) {
                    float base = sub.getMarket().getSupplyPrice(itemId, 1, true);
                    if (base > 0f) return Math.max(1L, Math.round(base * (1f + tariff)));
                } else {
                    float base = sub.getMarket().getDemandPrice(itemId, 1, true);
                    if (base > 0f) return Math.max(1L, Math.round(base * Math.max(0f, 1f - tariff)));
                }
            } catch (RuntimeException e) { log.debug("Multiplayer: live market unit price fallback: " + e.getMessage()); }
        }
        return Math.max(0L, fallback);
    }

    /** Called by SharedScreenSyncController when the Host ACKs or rejects a Rider market trade. */
    void onRiderMarketTradeAck(SectorAPI sector, SharedScreenSyncProtocol.MarketTradeTxResult res) {
        if (res == null) return;
        synchronized (this) {
            pendingMarketTxIds.remove(res.txId);
        }
        CampaignFleetAPI pf = sector == null ? null : sector.getPlayerFleet();
        if (res.accepted) {
            if (pf != null) resetRiderMarketBaseline(pf);
            log.info("Multiplayer: rider live market trade accepted | txId=" + res.txId
                    + " qty=" + res.appliedQty + " credits=" + res.newCredits);
        } else {
            Snapshot snap;
            synchronized (this) { snap = riderMirror; }
            if (pf != null && snap != null) {
                apply(pf, snap, true);
                resetRiderMarketBaseline(pf);
            }
            if (sector != null && res.reason != null && !res.reason.isEmpty()) {
                notice(sector, res.reason);
            }
            log.info("Multiplayer: rider live market trade rejected | txId=" + res.txId + " reason=" + res.reason);
        }
    }

    /** Purges unauthorized rider pods even when the denied screen closed before or after the pod appeared. */
    void purgeRiderDeniedPods(SectorAPI sector) {
        if (!riderDeniedPodGuard || sector == null) return;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null) return;
        synchronized (this) {
            if (localHoldsLock) return;
        }
        LocationAPI loc = pf.getContainingLocation();
        if (loc == null) return;
        if (riderPodGuardLocation != null && riderPodGuardLocation != loc) {
            // Existing pods in a newly entered location were not created by this rider's denied edit.
            snapshotKnownPods(pf);
            riderPodGuardLocation = loc;
            return;
        }
        if (!knownPodIdsCaptured) snapshotKnownPods(pf);
        riderPodGuardLocation = loc;
        purgeUnauthorizedCargoPods(pf);
    }

    /** A pod received through the world-entity sync is authoritative and must not be purged as a local edit. */
    void noteSyncedCargoPod(String id) {
        if (id != null && knownPodIdsCaptured) knownPodIdsBeforeDenied.add(id);
    }

    void purgeBeforeContainerSync(SectorAPI sector, MultiplayerSession session) {
        if (sector == null || session == null) return;
        if (!session.isHostSide() && RiderFleetController.get().isLocalRider()) {
            purgeRiderDeniedPods(sector);
        }
    }

    /** True when the local Ride-Along player holds the shared-fleet edit lock or is in the Host's shared market view. */
    boolean canLocalRiderSyncContainers(SectorAPI sector) {
        if (localHoldsLock()) return true;
        return isRiderSharedMarket(sector);
    }

    private static boolean isRiderSharedMarket(SectorAPI sector) {
        try {
            if (sector == null) return false;
            MultiplayerSession session = MultiplayerSession.get();
            if (session != null && session.isHostSide()) return false;
            return SharedScreenSyncController.get().isActiveRiderSharedMarket(sector.getCampaignUI());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void maybeStreamRiderLiveEdit(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI pf) {
        boolean modalOpen = isLiveEditBlockedByModal(sector);
        long now = System.currentTimeMillis();
        Snapshot edited = capture(pf, 0L, true);
        String normBody = normalizedBody(edited);
        String prevBody;
        Snapshot baseSnap;
        long lastPush;
        synchronized (this) {
            if (riderConcurrentBaseline == null && riderMirror != null) {
                riderConcurrentBaseline = riderMirror;
            }
            if (lastLivePushedBody.isEmpty() && riderConcurrentBaseline != null) {
                lastLivePushedBody = normalizedBody(riderConcurrentBaseline);
            }
            prevBody = lastLivePushedBody;
            baseSnap = riderConcurrentBaseline != null ? riderConcurrentBaseline : riderMirror;
            lastPush = lastLivePushMs;
        }
        boolean changed = !normBody.isEmpty() && !normBody.equals(prevBody);
        if (!changed && baseSnap != null) {
            // Also detect direct Cargo supply/fuel/crew/marine ejects while on the paused Cargo screen.
            changed = Math.abs(edited.supplies - baseSnap.supplies) >= 0.5f
                    || Math.abs(edited.fuel - baseSnap.fuel) >= 0.5f
                    || edited.crew != baseSnap.crew
                    || edited.marines != baseSnap.marines;
        }
        if (!SharedFleetProtocol.shouldStreamLiveEdit(true, true, modalOpen, now, lastPush, LIVE_PUSH_INTERVAL_MS, changed)) {
            return;
        }
        String me = session.getMyPeerId();
        enforceRiderHumanShipGuardrails(sector, session, pf, edited, baseSnap, false, me);
        String cleanNormBody = normalizedBody(capture(pf, 0L, true));
        boolean resourceDiff = baseSnap != null
                && (Math.abs(edited.supplies - baseSnap.supplies) >= 0.5f
                || Math.abs(edited.fuel - baseSnap.fuel) >= 0.5f
                || edited.crew != baseSnap.crew
                || edited.marines != baseSnap.marines);
        if (cleanNormBody.equals(prevBody) && !resourceDiff) {
            // Disallowed local edit (e.g., attempting to move another player's captain) was reverted cleanly
            // in one step; do not send a no-op push or re-trigger a sync fight loop.
            synchronized (this) {
                lastLivePushedBody = cleanNormBody;
                lastLivePushMs = now;
            }
            return;
        }
        long tok;
        long bSeq;
        long eSeq;
        synchronized (this) {
            tok = localLockToken;
            bSeq = localLockBaseSeq;
            eSeq = ++localEditSeq;
            lastLivePushedBody = cleanNormBody;
            riderConcurrentBaseline = edited;
            lastLivePushMs = now;
        }
        MultiplayerMessage push = new MultiplayerMessage(SharedFleetProtocol.SHARED_FLEET_EDIT_PUSH)
                .put("to", SharedFleetProtocol.HOST_PEER_ID)
                .put("peer", me)
                .put("live", true)
                .put("concurrent", true)
                .put("token", tok)
                .put("editSeq", eSeq)
                .put("baseSeq", bSeq)
                .put("snap", SharedFleetProtocol.encodeSnapshot(edited));
        if (baseSnap != null) {
            push.put("baseSnap", SharedFleetProtocol.encodeSnapshot(baseSnap));
        }
        session.send(push);
        // Flush any newly confirmed ejected cargo pods immediately so they spawn on the Host right away.
        SpaceEntitiesSyncController.get().pollContainersNow(sector, session);
        log.info("Multiplayer: shared fleet live edit streamed | peer=" + me + " editSeq=" + eSeq);
    }

    private static String normalizedBody(Snapshot s) {
        if (s == null) return "";
        try {
            return SharedFleetProtocol.encodeSnapshot(withoutPassiveUpkeep(s));
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static void closeDeniedCoreTab(SectorAPI sector) {
        if (sector == null || isRiderSharedMarket(sector)) return;
        VanillaScreenRefreshBridge.closeDeniedCoreUI(sector.getCampaignUI());
    }

    private void snapshotKnownPods(CampaignFleetAPI fleet) {
        knownPodIdsBeforeDenied.clear();
        knownPodIdsCaptured = true;
        if (fleet == null || fleet.getContainingLocation() == null) return;
        try {
            for (CustomCampaignEntityAPI e : fleet.getContainingLocation().getCustomEntities()) {
                if (e != null && e.getId() != null && Entities.CARGO_PODS.equals(e.getCustomEntityType())) {
                    knownPodIdsBeforeDenied.add(e.getId());
                }
            }
        } catch (RuntimeException e) {
            log.debug("Multiplayer: could not snapshot existing cargo_pods: " + e.getMessage());
        }
    }

    private void purgeUnauthorizedCargoPods(CampaignFleetAPI fleet) {
        if (!knownPodIdsCaptured || fleet == null || fleet.getContainingLocation() == null) return;
        try {
            LocationAPI loc = fleet.getContainingLocation();
            List<CustomCampaignEntityAPI> toRemove = new ArrayList<CustomCampaignEntityAPI>();
            for (CustomCampaignEntityAPI e : loc.getCustomEntities()) {
                if (e != null && e.getId() != null && Entities.CARGO_PODS.equals(e.getCustomEntityType())
                        && !knownPodIdsBeforeDenied.contains(e.getId())) {
                    toRemove.add(e);
                }
            }
            for (CustomCampaignEntityAPI e : toRemove) {
                loc.removeEntity(e);
                log.warn("Multiplayer: purged unauthorized cargo_pods spawned while lock-denied | id=" + e.getId());
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to purge unauthorized cargo_pods while lock-denied", e);
        }
    }

    private static boolean managedTabOpen(SectorAPI sector) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null) return false;
            CoreUITabId tab = ui.getCurrentCoreTab();
            return tab != null && SharedFleetProtocol.isManagedCoreTab(tab.name());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean isEjectOrConfirmModalOpen(SectorAPI sector) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            return ui != null && ui.isShowingDialog() && ui.getCurrentInteractionDialog() == null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The editor itself and vanilla help pop-ups do not prevent the lock holder from streaming edits. */
    private static boolean isLiveEditBlockedByModal(SectorAPI sector) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null && managedTabOpen(sector)) {
                return VanillaScreenRefreshBridge.isConfirmationDialogOverCore(ui);
            }
        } catch (RuntimeException e) {
            log.debug("Multiplayer: could not check editor dialog: " + e.getMessage());
            return false;
        }
        return isEjectOrConfirmModalOpen(sector);
    }

    /** Detects opening/closing of F Fleet, I Cargo, O Officers (FLEET/CARGO core tabs) and drives the lock. */
    private void manageLocalEditor(SectorAPI sector, MultiplayerSession session, boolean host, boolean active) {
        boolean open = managedTabOpen(sector) || (managedTabWasOpen && isEjectOrConfirmModalOpen(sector));
        String me = host ? SharedFleetProtocol.HOST_PEER_ID : session.getMyPeerId();
        if (open && !managedTabWasOpen) {
            managedTabWasOpen = true;
            if (!active) return;
            if (host) {
                synchronized (this) { localHoldsLock = true; deniedWhileOpen = false; }
                log.info("Multiplayer: shared fleet concurrent editor opened | holder=host");
            } else {
                CampaignFleetAPI pf = sector.getPlayerFleet();
                purgeRiderDeniedPods(sector);
                if (pf != null && !riderDeniedPodGuard && !knownPodIdsCaptured) {
                    snapshotKnownPods(pf);
                    riderPodGuardLocation = pf.getContainingLocation();
                    riderPendingPodBaseline = true;
                }
                if (isRiderSharedMarket(sector)) {
                    synchronized (this) {
                        localHoldsLock = false;
                        lockRequested = false;
                        deniedWhileOpen = false;
                    }
                    riderSharedMarketView = true;
                    riderDeniedPodGuard = false;
                    riderPendingPodBaseline = false;
                    resetRiderMarketBaseline(pf);
                    log.info("Multiplayer: rider live shared market opened | peer=" + me);
                } else {
                    Snapshot localBase = pf != null ? capture(pf, 0L, true) : riderMirror;
                    synchronized (this) {
                        localHoldsLock = true;
                        lockRequested = false;
                        deniedWhileOpen = false;
                        riderConcurrentBaseline = riderMirror != null ? riderMirror : localBase;
                        lastLivePushedBody = normalizedBody(localBase);
                        lastLivePushMs = 0L;
                    }
                    riderSharedMarketView = false;
                    riderDeniedPodGuard = false;
                    log.info("Multiplayer: shared fleet concurrent editor opened | peer=" + me);
                }
            }
        } else if (!open && managedTabWasOpen) {
            managedTabWasOpen = false;
            boolean holds;
            boolean denied;
            synchronized (this) { holds = localHoldsLock; denied = deniedWhileOpen; deniedWhileOpen = false; lockRequested = false; }
            if (!active) return;
            boolean tradeWants;
            synchronized (this) { tradeWants = tradeLockWanted; }
            if (tradeWants) return; // partner menu / trade still uses the lock; endTradeLock releases it
            if (host) {
                synchronized (this) { localHoldsLock = false; }
                broadcastSnapshot(sector, session, true);
            } else if (riderSharedMarketView) {
                pollRiderLiveMarketTrade(sector, session, sector.getPlayerFleet());
                riderSharedMarketView = false;
                synchronized (this) { riderMarketBaselineValid = false; }
            } else if (holds) {
                CampaignFleetAPI pf = sector.getPlayerFleet();
                Snapshot edited = capture(pf, 0L, true);
                Snapshot baseSnap;
                String prevPushed;
                long tok;
                long bSeq;
                long eSeq;
                synchronized (this) {
                    baseSnap = riderConcurrentBaseline != null ? riderConcurrentBaseline : riderMirror;
                    prevPushed = lastLivePushedBody;
                    tok = localLockToken;
                    bSeq = localLockBaseSeq;
                    eSeq = ++localEditSeq;
                }
                String compareBody = !prevPushed.isEmpty() ? prevPushed : normalizedBody(baseSnap);
                boolean resourceDiff = baseSnap != null
                        && (Math.abs(edited.supplies - baseSnap.supplies) >= 0.5f
                        || Math.abs(edited.fuel - baseSnap.fuel) >= 0.5f
                        || edited.crew != baseSnap.crew || edited.marines != baseSnap.marines);
                boolean changed = baseSnap == null || !normalizedBody(edited).equals(compareBody) || resourceDiff;
                if (changed) {
                    enforceRiderHumanShipGuardrails(sector, session, pf, edited, baseSnap, false, me);
                    String postGuardBody = normalizedBody(capture(pf, 0L, true));
                    if (baseSnap == null || !postGuardBody.equals(compareBody) || resourceDiff) {
                        MultiplayerMessage push = new MultiplayerMessage(SharedFleetProtocol.SHARED_FLEET_EDIT_PUSH)
                                .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", me)
                                .put("live", false)
                                .put("concurrent", true)
                                .put("token", tok)
                                .put("editSeq", eSeq)
                                .put("baseSeq", bSeq)
                                .put("snap", SharedFleetProtocol.encodeSnapshot(edited));
                        if (baseSnap != null) push.put("baseSnap", SharedFleetProtocol.encodeSnapshot(baseSnap));
                        session.send(push);
                        SpaceEntitiesSyncController.get().pollContainersNow(sector, session);
                    }
                }
                synchronized (this) {
                    localHoldsLock = false;
                    riderConcurrentBaseline = null;
                    localLockToken = 0L;
                    localLockBaseSeq = 0L;
                    localEditSeq = 0L;
                    lastLivePushedBody = "";
                    lastLivePushMs = 0L;
                }
                log.info("Multiplayer: shared fleet concurrent editor closed | peer=" + me
                        + " ships=" + edited.shipCount());
            }
        }
        if (host && open) {
            boolean denied;
            synchronized (this) { denied = deniedWhileOpen; }
            if (denied && lastHostSnapshot != null) {
                // keep notice visible once; revert host edits while denied
            }
        }
    }

    private void notice(SectorAPI sector, String text) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            MultiplayerChatUI.recordSystemNotice(text);
            if (ui != null) ui.addMessage("Multiplayer: " + text, Misc.getNegativeHighlightColor());
            lastNotice = text;
        } catch (RuntimeException ignored) {}
    }

    private void handle(SectorAPI sector, MultiplayerSession session, MultiplayerMessage m, boolean host, boolean rider) {
        handle(sector, session, m, host, rider, false);
    }

    private void handle(SectorAPI sector, MultiplayerSession session, MultiplayerMessage m, boolean host, boolean rider, boolean spectator) {
        String type = m.type;
        String from = m.get("peer", "").trim();
        if (host && SharedFleetProtocol.SHARED_FLEET_RESYNC_REQ.equals(type)) {
            log.info("Multiplayer: shared fleet resync requested | from=" + from + " reason=" + m.get("reason", ""));
            broadcastSnapshot(sector, session, true);
            return;
        }
        if (host && session.isPeerSpectator(from)) {
            log.warn("Multiplayer [SECURITY]: rejected shared-fleet mutation " + type + " from read-only Spectator peer=" + from);
            return;
        }
        if (host && SharedFleetProtocol.RIDER_TRADE_HOLD.equals(type)) {
            RiderTradeLockController.get().onRiderTradeHold(session, m);
            return;
        }
        if (host) {
            if (SharedFleetProtocol.FLEET_EDIT_LOCK_REQ.equals(type)) {
                if (from.isEmpty()) return;
                String name = session.displayNameForPeer(from);
                if (lock.request(from, name, seq)) {
                    if (riderEditBaseline == null && sector.getPlayerFleet() != null) {
                        riderEditBaseline = capture(sector.getPlayerFleet(), seq);
                    }
                    if (!knownPodIdsCaptured && sector.getPlayerFleet() != null) {
                        snapshotKnownPods(sector.getPlayerFleet());
                    }
                    session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_GRANT)
                            .put("to", from)
                            .put("token", lock.token())
                            .put("seq", lock.grantedAtSeq()));
                    log.info("Multiplayer: shared fleet lock granted | holder=" + from + " token=" + lock.token());
                } else {
                    session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_DENY).put("to", from)
                            .put("holder", lock.holderName()));
                    log.info("Multiplayer: shared fleet lock denied | requester=" + from + " holder=" + lock.holderPeerId());
                }
            } else if (SharedFleetProtocol.FLEET_EDIT_LOCK_RELEASE.equals(type)) {
                if (lock.release(from)) {
                    synchronized (this) {
                        riderEditBaseline = null;
                        knownPodIdsBeforeDenied.clear();
                        knownPodIdsCaptured = false;
                    }
                    log.info("Multiplayer: shared fleet lock released | holder=" + from);
                }
            } else if (SharedFleetProtocol.SHARED_FLEET_EDIT_PUSH.equals(type)) {
                boolean concurrentPush = m.getBool("concurrent", false);
                if (concurrentPush) {
                    boolean authorizedRider = false;
                    for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                        if (rp != null && from.equals(rp.id) && RiderProtocol.isRiderPeer(rp.riderOf)) {
                            authorizedRider = true;
                            break;
                        }
                    }
                    if (!authorizedRider) {
                        log.warn("Multiplayer: rejected concurrent shared fleet edit from unauthorized peer=" + from);
                        return;
                    }
                    Snapshot edited = SharedFleetProtocol.decodeSnapshot(m.get("snap", ""));
                    if (rejectInvalidHostEdit(sector, session, from, m.get("snap", ""), edited)) return;
                    String baseEnc = m.get("baseSnap", "");
                    Snapshot baseSnap = !baseEnc.isEmpty() ? SharedFleetProtocol.decodeSnapshot(baseEnc) : lastHostSnapshot;
                    if (!baseEnc.isEmpty()) {
                        String baseErr = validateIncomingSnapshot(baseEnc, baseSnap);
                        if (!baseErr.isEmpty()) {
                            log.warn("Multiplayer [SECURITY]: rejected shared fleet edit baseline from peer=" + from
                                    + " | " + baseErr);
                            broadcastSnapshot(sector, session, true);
                            return;
                        }
                    }
                    CampaignFleetAPI pf = sector.getPlayerFleet();
                    if (pf == null) return;
                    Snapshot hostNow = capture(pf, seq, false);
                    Snapshot merged = SharedFleetProtocol.mergeConcurrentEdit(hostNow, baseSnap, edited, false);
                    if (rejectInvalidHostEdit(sector, session, from,
                            merged == null ? "" : SharedFleetProtocol.encodeSnapshot(merged), merged)) return;
                    String switchShipId = enforceRiderHumanShipGuardrails(sector, session, pf, merged, hostNow, true, from);
                    apply(pf, merged, false);
                    if (!switchShipId.isEmpty()) {
                        if (RiderFleetController.get().reassignRiderShipOnHost(sector, session, pf, from, switchShipId)) {
                            RiderOfficerController.get().syncHostRiderOfficerNow(session, pf, from, switchShipId);
                        }
                    }
                    RiderFleetController.get().protectShelvedShipsOnHost(pf);
                    refreshOpenCoreTab(sector);
                    log.info("Multiplayer: concurrent shared fleet delta merged on Host | from=" + from
                            + " ships=" + merged.shipCount() + " credits=" + merged.credits);
                    broadcastSnapshot(sector, session, true);
                    return;
                }
                long pushToken = m.getLong("token", 0L);
                long pushEditSeq = m.getLong("editSeq", 0L);
                long pushBaseSeq = m.getLong("baseSeq", -1L);
                boolean livePush = m.getBool("live", false);
                if (!SharedFleetProtocol.acceptEditPush(lock, from, pushToken, pushEditSeq, pushBaseSeq, seq)) {
                    log.warn("Multiplayer: shared fleet edit push rejected | from=" + from
                            + " holder=" + lock.holderPeerId() + " token=" + pushToken
                            + " editSeq=" + pushEditSeq + " baseSeq=" + pushBaseSeq + " curSeq=" + seq);
                    if (!from.isEmpty()) {
                        session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_DENY)
                                .put("to", from)
                                .put("holder", lock.holderName())
                                .put("reason", "unauthorized_or_stale"));
                    }
                    // The denied holder closes its editor. Release only that holder's lock so other players
                    // are not blocked. A rejected non-holder never changes the legitimate holder's lock.
                    if (!SharedFleetProtocol.HOST_PEER_ID.equals(from) && lock.isHeldBy(from) && lock.release(from)) {
                        synchronized (this) {
                            riderEditBaseline = null;
                            knownPodIdsBeforeDenied.clear();
                            knownPodIdsCaptured = false;
                        }
                        log.info("Multiplayer: shared fleet lock released | holder=" + from + " reason=rejected_edit");
                        broadcastSnapshot(sector, session, true);
                    }
                    return;
                }
                lock.recordAppliedEditSeq(pushEditSeq);
                Snapshot s = SharedFleetProtocol.decodeSnapshot(m.get("snap", ""));
                if (rejectInvalidHostEdit(sector, session, from, m.get("snap", ""), s)) {
                    if (!livePush) {
                        lock.release(from);
                        synchronized (this) {
                            riderEditBaseline = null;
                            knownPodIdsBeforeDenied.clear();
                            knownPodIdsCaptured = false;
                        }
                    }
                    return;
                }
                Snapshot baseSnap;
                synchronized (this) {
                    baseSnap = riderEditBaseline;
                    if (!livePush) riderEditBaseline = null;
                }
                if (baseSnap == null && sector.getPlayerFleet() != null) {
                    baseSnap = capture(sector.getPlayerFleet(), seq, false);
                }
                String switchShipId = enforceRiderHumanShipGuardrails(sector, session, sector.getPlayerFleet(), s, baseSnap, true, from);
                apply(sector.getPlayerFleet(), s, false);
                if (!switchShipId.isEmpty()) {
                    if (RiderFleetController.get().reassignRiderShipOnHost(sector, session, sector.getPlayerFleet(), from, switchShipId)) {
                        RiderOfficerController.get().syncHostRiderOfficerNow(session, sector.getPlayerFleet(), from, switchShipId);
                    }
                }
                // Shelved Host ships are never part of a rider's edit: put back any that the edit removed or moved.
                RiderFleetController.get().protectShelvedShipsOnHost(sector.getPlayerFleet());
                log.info("Multiplayer: shared fleet edit applied on Host | from=" + from + " live=" + livePush
                        + " ships=" + s.shipCount() + " credits=" + s.credits);
                if (livePush) {
                    // Keep the lock held while the rider's screen remains open, and refresh Host's baseline immediately.
                    if (sector.getPlayerFleet() != null) {
                        synchronized (this) { riderEditBaseline = capture(sector.getPlayerFleet(), seq); }
                        snapshotKnownPods(sector.getPlayerFleet());
                    }
                    broadcastSnapshot(sector, session, true);
                } else {
                    lock.release(from);
                    synchronized (this) {
                        knownPodIdsBeforeDenied.clear();
                        knownPodIdsCaptured = false;
                    }
                    broadcastSnapshot(sector, session, true);
                }
            }
        } else if (rider) {
            if (SharedFleetProtocol.SHARED_FLEET_SYNC.equals(type)) {
                String riderHost = RiderFleetController.get().getLocalRiderOf();
                if (riderHost == null || riderHost.isEmpty()) riderHost = MultiplayerSession.HOST_PEER_ID;
                Snapshot s = SharedFleetProtocol.decodeSnapshot(m.get("snap", ""));
                String err = (!from.isEmpty() && !from.equals(riderHost) && !MultiplayerSession.HOST_PEER_ID.equals(from))
                        ? "snapshot sender is not the Host"
                        : validateIncomingSnapshot(m.get("snap", ""), s);
                if (err.isEmpty()) {
                    String assigned = RiderFleetController.get().getLocalRiderShipId();
                    for (ShipRec r : s.ships) {
                        if (!assigned.isEmpty() && assigned.equals(r.shipId)
                                && RiderProtocol.isRiderOfficerIdentity(r.captainId, null)
                                && !isLocalRiderCaptain(r)) {
                            err = "another rider is assigned to this player's ship";
                            break;
                        }
                    }
                }
                if (!err.isEmpty()) {
                    log.warn("Multiplayer [SECURITY]: rejected shared fleet snapshot from peer=" + from + " | " + err);
                    requestResyncAfterReject(session, err);
                    return;
                }
                boolean hasPendingMarket;
                boolean holds;
                boolean tradeWants;
                Snapshot prevBase;
                String prevPushed;
                synchronized (this) {
                    riderMirror = s;
                    hasPendingMarket = !pendingMarketTxIds.isEmpty() && System.currentTimeMillis() < pendingMarketTxUntilMs;
                    holds = localHoldsLock;
                    tradeWants = tradeLockWanted;
                    prevBase = riderConcurrentBaseline;
                    prevPushed = lastLivePushedBody;
                }
                if (tradeWants || hasPendingMarket) return;
                CampaignFleetAPI pf = sector.getPlayerFleet();
                if (pf == null) return;
                Snapshot toApply = s;
                boolean concurrentOpen = holds && managedTabOpen(sector) && !isRiderSharedMarket(sector);
                if (concurrentOpen) {
                    Snapshot localNow = capture(pf, 0L, true);
                    String compareBody = !prevPushed.isEmpty() ? prevPushed : normalizedBody(prevBase);
                    if (prevBase != null && !normalizedBody(localNow).equals(compareBody)) {
                        toApply = SharedFleetProtocol.mergeConcurrentEdit(s, prevBase, localNow, false);
                    }
                }
                apply(pf, toApply, true);
                if (concurrentOpen) {
                    Snapshot postApply = capture(pf, 0L, true);
                    synchronized (this) {
                        riderConcurrentBaseline = s;
                        lastLivePushedBody = normalizedBody(postApply);
                    }
                }
                if (isRiderSharedMarket(sector)) {
                    resetRiderMarketBaseline(pf);
                }
                RiderFleetController.get().reapplyRiderModifiers();
                refreshOpenCoreTab(sector);
                log.info("Multiplayer: rider mirror applied | seq=" + s.seq + " ships=" + s.shipCount()
                        + " officers=" + s.officers.size() + " credits=" + s.credits);
            } else if (SharedFleetProtocol.FLEET_EDIT_LOCK_GRANT.equals(type)) {
                long grantedToken = m.getLong("token", 0L);
                long grantedSeq = m.getLong("seq", 0L);
                synchronized (this) {
                    localHoldsLock = true;
                    lockRequested = false;
                    deniedWhileOpen = false;
                    tradeLockPending = false;
                    localLockToken = grantedToken;
                    localLockBaseSeq = grantedSeq;
                    localEditSeq = 0L;
                    CampaignFleetAPI grantPf = sector.getPlayerFleet();
                    Snapshot grantBase = grantPf != null ? capture(grantPf, 0L, true) : riderMirror;
                    lastLivePushedBody = grantBase == null ? "" : normalizedBody(grantBase);
                    lastLivePushMs = 0L;
                }
                // Remove anything created before this grant, then allow the new editor to eject cargo.
                boolean wasDenied = riderDeniedPodGuard;
                if (wasDenied) {
                    synchronized (this) { localHoldsLock = false; }
                    purgeRiderDeniedPods(sector);
                    synchronized (this) { localHoldsLock = true; }
                }
                riderDeniedPodGuard = false;
                riderPendingPodBaseline = false;
                riderSharedMarketView = false;
                knownPodIdsBeforeDenied.clear();
                knownPodIdsCaptured = false;
                riderPodGuardLocation = null;
                log.info("Multiplayer: shared fleet lock granted to local rider | token=" + grantedToken + " seq=" + grantedSeq);
                boolean tradeWants;
                synchronized (this) { tradeWants = tradeLockWanted; }
                if (!managedTabOpen(sector) && !tradeWants) {
                    // Screen already closed: push nothing, release.
                    session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_RELEASE)
                            .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", session.getMyPeerId()));
                    synchronized (this) { localHoldsLock = false; }
                }
            } else if (SharedFleetProtocol.FLEET_EDIT_LOCK_DENY.equals(type)) {
                boolean tabOpen = managedTabOpen(sector);
                synchronized (this) {
                    localHoldsLock = false;
                    lockRequested = false;
                    deniedWhileOpen = tabOpen;
                    localLockToken = 0L;
                    localLockBaseSeq = 0L;
                    localEditSeq = 0L;
                    lastLivePushedBody = "";
                    if (tradeLockPending || tradeLockWanted) tradeLockDenied = true;
                    tradeLockPending = false;
                }
                tradeLockHolderNameSeen = m.get("holder", "");
                if (tabOpen || riderPendingPodBaseline || riderDeniedPodGuard) {
                    CampaignFleetAPI pf = sector.getPlayerFleet();
                    if (pf != null && !knownPodIdsCaptured) {
                        snapshotKnownPods(pf);
                        riderPodGuardLocation = pf.getContainingLocation();
                    }
                    riderDeniedPodGuard = pf != null;
                    riderPendingPodBaseline = false;
                    purgeRiderDeniedPods(sector);
                }
                if (tabOpen) closeDeniedCoreTab(sector);
                if (!isRiderSharedMarket(sector)) {
                    notice(sector, SharedFleetProtocol.lockedByNotice(m.get("holder", "")));
                }
                log.info("Multiplayer: shared fleet lock denied to local rider | holder=" + m.get("holder", ""));
            }
        } else if (spectator) {
            if (SharedFleetProtocol.SHARED_FLEET_SYNC.equals(type)) {
                Snapshot s = SharedFleetProtocol.decodeSnapshot(m.get("snap", ""));
                String err = (!from.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(from))
                        ? "snapshot sender is not the Host"
                        : validateIncomingSnapshot(m.get("snap", ""), s);
                if (!err.isEmpty()) {
                    log.warn("Multiplayer [SECURITY]: rejected shared fleet snapshot on Spectator from peer=" + from + " | " + err);
                    requestResyncAfterReject(session, err);
                    return;
                }
                synchronized (this) {
                    riderMirror = s;
                }
                CampaignFleetAPI pf = sector.getPlayerFleet();
                if (pf == null) return;
                apply(pf, s, true);
                refreshOpenCoreTab(sector);
                log.info("Multiplayer: spectator mirror applied | seq=" + s.seq + " ships=" + s.shipCount()
                        + " officers=" + s.officers.size() + " credits=" + s.credits);
            }
        }
    }

    private static void refreshOpenCoreTab(SectorAPI sector) {
        if (sector == null || sector.getCampaignUI() == null) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        CoreUITabId tab = ui.getCurrentCoreTab();
        if (tab == null) return;
        if (tab == CoreUITabId.FLEET) {
            VanillaScreenRefreshBridge.refreshOpenSurface(ui, SharedScreenSyncProtocol.Surface.FLEET);
        } else if (tab == CoreUITabId.REFIT) {
            VanillaScreenRefreshBridge.refreshOpenSurface(ui, SharedScreenSyncProtocol.Surface.REFIT);
        } else if (tab == CoreUITabId.CARGO) {
            SharedScreenSyncProtocol.Surface surf = VanillaScreenRefreshBridge.getActiveSubmarket(ui) != null
                    ? SharedScreenSyncProtocol.Surface.MARKET_TRADE
                    : SharedScreenSyncProtocol.Surface.CARGO;
            VanillaScreenRefreshBridge.refreshOpenSurface(ui, surf);
        }
    }
}
