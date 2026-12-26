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
import com.fs.starfarer.api.campaign.CargoAPI.CargoItemType;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI.SkillLevelAPI;
import com.fs.starfarer.api.characters.OfficerDataAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Commodities;
import com.fs.starfarer.api.util.Misc;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.SharedFleetProtocol;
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
    private static final String CAPTAIN_PLAYER = "@player";

    private final EditLock lock = new EditLock();
    private Snapshot lastHostSnapshot = null;
    private String lastHostEncoded = "";
    private long lastHostSyncMs = 0L;
    private long seq = 0L;

    private Snapshot riderMirror = null;
    private boolean localHoldsLock = false;
    private boolean lockRequested = false;
    private boolean deniedWhileOpen = false;
    private boolean managedTabWasOpen = false;
    private String lastNotice = "";
    private long lastPinLogMs = 0L;
    private int pinCorrections = 0;

    private final List<FleetMemberAPI> stashedForBattle = new ArrayList<FleetMemberAPI>();

    /**
     * Rider combat deployment scope until combat parity lands: temporarily take every mirrored ship
     * except the assigned rider ship out of the local playerFleet before the battle starts.
     */
    public void stashMirroredShipsForRiderBattle(SectorAPI sector) {
        if (sector == null || !RiderFleetController.get().isLocalRider()) return;
        String assigned = RiderFleetController.get().getLocalRiderShipId();
        if (assigned.isEmpty()) return;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null || pf.getFleetData() == null) return;
        int n = 0;
        for (FleetMemberAPI m : new ArrayList<FleetMemberAPI>(pf.getFleetData().getMembersListCopy())) {
            if (m == null || m.isFighterWing() || assigned.equals(m.getId())) continue;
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
        stashedForBattle.clear();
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

    public synchronized void reset() {
        lock.clear();
        lastHostSnapshot = null;
        lastHostEncoded = "";
        riderMirror = null;
        localHoldsLock = false;
        lockRequested = false;
        deniedWhileOpen = false;
        managedTabWasOpen = false;
        tradeLockWanted = false;
        tradeLockDenied = false;
        tradeLockPending = false;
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
            Snapshot edited = capture(sector.getPlayerFleet(), 0L);
            session.send(new MultiplayerMessage(SharedFleetProtocol.SHARED_FLEET_EDIT_PUSH)
                    .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", me)
                    .put("snap", SharedFleetProtocol.encodeSnapshot(edited)));
            log.info("Multiplayer: rider trade result pushed to Host | peer=" + me + " ships=" + edited.shipCount()
                    + " credits=" + edited.credits);
        }
        session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_RELEASE)
                .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", me));
        synchronized (this) { localHoldsLock = false; }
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
        Snapshot s = new Snapshot();
        s.seq = seq;
        if (fleet == null) return s;
        FleetDataAPI fd = fleet.getFleetData();
        CargoAPI cargo = fleet.getCargo();
        PersonAPI player = null;
        try { player = Global.getSector().getPlayerPerson(); } catch (RuntimeException ignored) {}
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
                        s.mothballed.add(shipRec(fleet, m, player, false));
                    }
                }
            } catch (RuntimeException ignored) {}
        }
        if (fd != null) {
            try {
                for (OfficerDataAPI od : fd.getOfficersCopy()) {
                    if (od == null || od.getPerson() == null) continue;
                    PersonAPI p = od.getPerson();
                    OfficerRec o = officerRec(p);
                    s.officers.add(o);
                }
            } catch (RuntimeException ignored) {}
            FleetMemberAPI flag = fleet.getFlagship();
            if (flag != null) s.flagshipId = flag.getId() == null ? "" : flag.getId();
            for (FleetMemberAPI m : fd.getMembersListCopy()) {
                if (m == null || m.isFighterWing()) continue;
                ShipRec r = shipRec(fleet, m, player, m == flag || m.isFlagship());
                s.ships.add(r);
            }
        }
        return s;
    }

    private static ShipRec shipRec(CampaignFleetAPI fleet, FleetMemberAPI m, PersonAPI player, boolean flagship) {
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
                if (cap.isPlayer() || (player != null && cap == player)) r.captainId = CAPTAIN_PLAYER;
                else if (cap.getId() != null) r.captainId = cap.getId();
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
        try { o.portrait = p.getPortraitSprite() == null ? "" : p.getPortraitSprite(); } catch (RuntimeException ignored) {}
        try { if (p.getPersonalityAPI() != null) o.personality = p.getPersonalityAPI().getId(); } catch (RuntimeException ignored) {}
        try { o.rankId = p.getRankId() == null ? "" : p.getRankId(); } catch (RuntimeException ignored) {}
        try { o.postId = p.getPostId() == null ? "" : p.getPostId(); } catch (RuntimeException ignored) {}
        try { o.aiCoreId = p.getAICoreId() == null ? "" : p.getAICoreId(); } catch (RuntimeException ignored) {}
        try {
            o.level = p.getStats() == null ? 1 : p.getStats().getLevel();
            if (p.getStats() != null) {
                for (SkillLevelAPI sl : p.getStats().getSkillsCopy()) {
                    if (sl == null || sl.getSkill() == null || sl.getLevel() <= 0f) continue;
                    o.skills.add(sl.getSkill().getId() + "=" + sl.getLevel());
                }
            }
        } catch (RuntimeException ignored) {}
        return o;
    }

    private static PersonAPI buildOfficer(OfficerRec o) {
        try {
            PersonAPI p = Global.getFactory().createPerson();
            if (p == null) return null;
            if (!o.id.isEmpty()) p.setId(o.id);
            FullName.Gender g = FullName.Gender.MALE;
            try { g = FullName.Gender.valueOf(o.gender); } catch (RuntimeException ignored) {}
            p.setName(new FullName(o.first, o.last, g));
            if (!o.portrait.isEmpty()) p.setPortraitSprite(o.portrait);
            if (!o.personality.isEmpty()) p.setPersonality(o.personality);
            if (!o.rankId.isEmpty()) p.setRankId(o.rankId);
            if (!o.postId.isEmpty()) p.setPostId(o.postId);
            if (!o.aiCoreId.isEmpty()) p.setAICoreId(o.aiCoreId);
            if (p.getStats() != null) {
                p.getStats().setLevel(Math.max(1, o.level));
                for (String sk : o.skills) {
                    int eq = sk.indexOf('=');
                    if (eq <= 0) continue;
                    try { p.getStats().setSkillLevel(sk.substring(0, eq), com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(sk.substring(eq + 1))); }
                    catch (RuntimeException ignored) {}
                }
            }
            return p;
        } catch (RuntimeException e) {
            return null;
        }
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
        Set<String> wanted = new LinkedHashSet<String>();
        Map<String, FleetMemberAPI> byId = new LinkedHashMap<String, FleetMemberAPI>();
        for (ShipRec r : s.ships) {
            wanted.add(r.shipId);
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
            if (m != null) {
                try { m.setCaptain(null); } catch (RuntimeException ignored) {}
                fd.removeFleetMember(m);
            }
            fd.addFleetMember(built);
            byId.put(r.shipId, built);
        }
        for (Map.Entry<String, FleetMemberAPI> en : existing.entrySet()) {
            if (!wanted.contains(en.getKey())) {
                try { en.getValue().setCaptain(null); } catch (RuntimeException ignored) {}
                fd.removeFleetMember(en.getValue());
            }
        }

        // Officers.
        Map<String, PersonAPI> officers = new LinkedHashMap<String, PersonAPI>();
        try {
            Map<String, PersonAPI> have = new LinkedHashMap<String, PersonAPI>();
            for (OfficerDataAPI od : fd.getOfficersCopy()) {
                if (od != null && od.getPerson() != null) have.put(od.getPerson().getId(), od.getPerson());
            }
            Set<String> wantOfficers = new LinkedHashSet<String>();
            for (OfficerRec o : s.officers) {
                wantOfficers.add(o.id);
                PersonAPI p = have.get(o.id);
                if (p == null) {
                    p = buildOfficer(o);
                    if (p != null) fd.addOfficer(p);
                } else {
                    PersonAPI fresh = buildOfficer(o);
                    if (fresh != null && fresh.getStats() != null && p.getStats() != null) {
                        try {
                            p.getStats().setLevel(Math.max(1, o.level));
                            for (String sk : o.skills) {
                                int eq = sk.indexOf('=');
                                if (eq > 0) p.getStats().setSkillLevel(sk.substring(0, eq), com.makethefuture.multiplayer.net.MultiplayerMessage.parseFiniteFloat(sk.substring(eq + 1)));
                            }
                        } catch (RuntimeException ignored) {}
                    }
                }
                if (p != null) officers.put(o.id, p);
            }
            for (Map.Entry<String, PersonAPI> en : have.entrySet()) {
                if (!wantOfficers.contains(en.getKey())) fd.removeOfficer(en.getValue());
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: shared fleet officer mirror failed", e);
        }

        // Captains and flagship.
        FleetMemberAPI flag = null;
        for (ShipRec r : s.ships) {
            FleetMemberAPI m = byId.get(r.shipId);
            if (m == null) continue;
            try {
                if (CAPTAIN_PLAYER.equals(r.captainId)) {
                    // On a rider the local player person is the rider, not the Host commander: leave the rider's
                    // own flagship captain alone until the rider officer model lands.
                    if (!riderLocal && player != null) m.setCaptain(player);
                } else if (r.captainId.isEmpty()) {
                    PersonAPI cap = m.getCaptain();
                    if (cap != null && !cap.isDefault() && !(riderLocal && player != null && cap == player)) m.setCaptain(null);
                } else {
                    PersonAPI p = officers.get(r.captainId);
                    if (p != null) m.setCaptain(p);
                }
            } catch (RuntimeException ignored) {}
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
        try { fd.syncIfNeeded(); } catch (RuntimeException ignored) {}

        // Cargo.
        CargoAPI cargo = fleet.getCargo();
        if (cargo != null) {
            try {
                for (CargoStackAPI st : new ArrayList<CargoStackAPI>(cargo.getStacksCopy())) {
                    if (st == null) continue;
                    if (st.isCommodityStack() && PlayerTradeSubmarketPlugin.CASH_COMMODITY_ID.equals(st.getCommodityId())) continue;
                    cargo.removeStack(st);
                }
                for (Entry en : SharedFleetProtocol.decodeItems(s.items).entries) {
                    try {
                        if (en.kind != 'i') continue;
                        if ("SPECIAL".equals(en.type)) cargo.addItems(CargoItemType.SPECIAL, new SpecialItemData(en.id, en.data), (float) en.count);
                        else cargo.addItems(CargoItemType.valueOf(en.type), en.id, (float) en.count);
                    } catch (RuntimeException ignored) {}
                }
                cargo.addCommodity(Commodities.SUPPLIES, s.supplies);
                cargo.addCommodity(Commodities.FUEL, s.fuel);
                cargo.addCommodity(Commodities.CREW, s.crew);
                cargo.addCommodity(Commodities.MARINES, s.marines);
                cargo.getCredits().set(s.credits);
                FleetDataAPI moth = cargo.getMothballedShips();
                if (moth != null) {
                    for (FleetMemberAPI m : new ArrayList<FleetMemberAPI>(moth.getMembersListCopy())) moth.removeFleetMember(m);
                    for (ShipRec r : s.mothballed) {
                        FleetMemberAPI m = buildShip(r);
                        if (m != null) moth.addFleetMember(m);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Multiplayer: shared fleet cargo mirror failed", e);
            }
        }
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
        if (!session.isLinked() && !session.isHosting()) {
            if (lastHostSnapshot != null || riderMirror != null || lock.isHeld()) reset();
            return;
        }
        for (MultiplayerMessage m : msgs) handle(sector, session, m, host, rider);
        if (host) advanceHost(sector, session);
        else if (rider) advanceRider(sector, session);
    }

    /** Called by RiderFleetController with drained rider-queue messages it does not own. */
    public void enqueue(MultiplayerMessage m) {
        if (m == null) return;
        synchronized (this) { inbox.add(m); }
    }

    private boolean hasRiders(MultiplayerSession session) {
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && RiderProtocol.isRiderPeer(rp.riderOf)) return true;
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
        manageLocalEditor(sector, session, true, riders);
        enforceHostBlockedByRiderLock(sector, session);
        if (!riders) return;
        long now = System.currentTimeMillis();
        if (now - lastHostSyncMs < HOST_SYNC_INTERVAL_MS) return;
        lastHostSyncMs = now;
        // While a rider edits, the Host's copy is not authoritative for that editor's screen; still keep
        // riders who are not editing up to date, and the editor ignores syncs while holding the lock.
        broadcastSnapshot(sector, session, false);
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
            return;
        }
        CampaignFleetAPI fleet = sector.getPlayerFleet();
        if (fleet == null) return;
        if (riderEditBaseline == null) riderEditBaseline = capture(fleet, seq);
        String tab = "";
        try {
            CoreUITabId t = sector.getCampaignUI() == null ? null : sector.getCampaignUI().getCurrentCoreTab();
            tab = t == null ? "" : t.name();
        } catch (RuntimeException ignored) {}
        boolean editingScreen = SharedFleetProtocol.isManagedCoreTab(tab) || "REFIT".equals(tab);
        if (editingScreen && !hostDeniedNoticeShown) {
            hostDeniedNoticeShown = true;
            notice(sector, SharedFleetProtocol.hostLockedByRiderNotice(lock.holderName()));
            log.info("Multiplayer: shared fleet Host edit blocked | holder=" + lock.holderPeerId() + " tab=" + tab);
        }
        // Only re-arm the notice when the Host leaves the blocked screen. Passive campaign upkeep ticks
        // (fuel, supplies, CR) while the Host is outside the fleet screens must not re-show it.
        if (!editingScreen && hostWasOnBlockedScreen) hostDeniedNoticeShown = false;
        hostWasOnBlockedScreen = editingScreen;
        try {
            String now = SharedFleetProtocol.encodeSnapshot(capture(fleet, riderEditBaseline.seq));
            String base = SharedFleetProtocol.encodeSnapshot(riderEditBaseline);
            if (!now.equals(base)) {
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

    private void broadcastSnapshot(SectorAPI sector, MultiplayerSession session, boolean force) {
        CampaignFleetAPI fleet = sector.getPlayerFleet();
        if (fleet == null) return;
        Snapshot s = capture(fleet, seq + 1);
        String enc = SharedFleetProtocol.encodeSnapshot(s);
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
        int sent = 0;
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp == null || !RiderProtocol.isRiderPeer(rp.riderOf)) continue;
            session.send(SharedFleetProtocol.syncMessage(s, rp.id));
            sent++;
        }
        if (sent > 0) {
            log.info("Multiplayer: shared fleet sync | seq=" + s.seq + " ships=" + s.shipCount()
                    + " officers=" + s.officers.size() + " credits=" + s.credits + " riders=" + sent);
        }
    }

    // separator between header fields is not needed; compare body after seq by stripping the seq field.
    private static final char SharedFleetProtocol_SEP = '\u001f';

    private void advanceRider(SectorAPI sector, MultiplayerSession session) {
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null) return;
        manageLocalEditor(sector, session, false, true);
        boolean open = managedTabOpen(sector);
        boolean holds;
        boolean tradeWants;
        synchronized (this) { holds = localHoldsLock; tradeWants = tradeLockWanted; }
        if (SharedFleetProtocol.shouldPinRiderResources(open, tradeWants, holds)) pinRiderResources(pf);
        // Denied editor: keep reverting local edits so a denied screen cannot change the shared fleet.
        boolean denied;
        synchronized (this) { denied = deniedWhileOpen; }
        if (open && denied) {
            Snapshot snap;
            synchronized (this) { snap = riderMirror; }
            if (snap != null) apply(pf, snap, true);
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

    /** Detects opening/closing of F Fleet, I Cargo, O Officers (FLEET/CARGO core tabs) and drives the lock. */
    private void manageLocalEditor(SectorAPI sector, MultiplayerSession session, boolean host, boolean active) {
        boolean open = managedTabOpen(sector) || (managedTabWasOpen && isEjectOrConfirmModalOpen(sector));
        String me = host ? SharedFleetProtocol.HOST_PEER_ID : session.getMyPeerId();
        if (open && !managedTabWasOpen) {
            managedTabWasOpen = true;
            if (!active) return;
            if (host) {
                if (lock.request(me, session.myDisplayName())) {
                    synchronized (this) { localHoldsLock = true; deniedWhileOpen = false; }
                    log.info("Multiplayer: shared fleet lock acquired | holder=host");
                } else {
                    synchronized (this) { localHoldsLock = false; deniedWhileOpen = true; }
                    notice(sector, SharedFleetProtocol.lockedByNotice(lock.holderName()));
                    log.info("Multiplayer: shared fleet lock denied | requester=host holder=" + lock.holderPeerId());
                }
            } else {
                boolean alreadyHolds;
                synchronized (this) { alreadyHolds = localHoldsLock; }
                if (!alreadyHolds) {
                    synchronized (this) { localHoldsLock = false; lockRequested = true; deniedWhileOpen = false; }
                    session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_REQ)
                            .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", me));
                    log.info("Multiplayer: shared fleet lock requested | peer=" + me);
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
                if (holds && lock.release(me)) {
                    synchronized (this) { localHoldsLock = false; }
                    log.info("Multiplayer: shared fleet lock released | holder=host");
                    broadcastSnapshot(sector, session, true);
                }
                synchronized (this) { localHoldsLock = false; }
            } else if (holds) {
                Snapshot edited = capture(sector.getPlayerFleet(), 0L);
                session.send(new MultiplayerMessage(SharedFleetProtocol.SHARED_FLEET_EDIT_PUSH)
                        .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", me)
                        .put("snap", SharedFleetProtocol.encodeSnapshot(edited)));
                session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_RELEASE)
                        .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", me));
                synchronized (this) { localHoldsLock = false; }
                log.info("Multiplayer: shared fleet edit pushed and lock released | peer=" + me
                        + " ships=" + edited.shipCount());
            } else if (!denied) {
                // Closed before the grant arrived: release anyway so the Host never keeps a stale lock.
                session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_RELEASE)
                        .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", me));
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
        String type = m.type;
        String from = m.get("peer", "").trim();
        if (host && SharedFleetProtocol.RIDER_TRADE_HOLD.equals(type)) {
            RiderTradeLockController.get().onRiderTradeHold(session, m);
            return;
        }
        if (host) {
            if (SharedFleetProtocol.FLEET_EDIT_LOCK_REQ.equals(type)) {
                if (from.isEmpty()) return;
                String name = session.displayNameForPeer(from);
                if (lock.request(from, name)) {
                    if (riderEditBaseline == null && sector.getPlayerFleet() != null) {
                        riderEditBaseline = capture(sector.getPlayerFleet(), seq);
                    }
                    session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_GRANT).put("to", from));
                    log.info("Multiplayer: shared fleet lock granted | holder=" + from);
                } else {
                    session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_DENY).put("to", from)
                            .put("holder", lock.holderName()));
                    log.info("Multiplayer: shared fleet lock denied | requester=" + from + " holder=" + lock.holderPeerId());
                }
            } else if (SharedFleetProtocol.FLEET_EDIT_LOCK_RELEASE.equals(type)) {
                if (lock.release(from)) log.info("Multiplayer: shared fleet lock released | holder=" + from);
            } else if (SharedFleetProtocol.SHARED_FLEET_EDIT_PUSH.equals(type)) {
                if (!SharedFleetProtocol.acceptEditPush(lock, from)) {
                    log.info("Multiplayer: shared fleet edit push rejected | from=" + from + " holder=" + lock.holderPeerId());
                    return;
                }
                Snapshot s = SharedFleetProtocol.decodeSnapshot(m.get("snap", ""));
                apply(sector.getPlayerFleet(), s, false);
                // Shelved Host ships are never part of a rider's edit: put back any that the edit removed or moved.
                RiderFleetController.get().protectShelvedShipsOnHost(sector.getPlayerFleet());
                log.info("Multiplayer: shared fleet edit applied on Host | from=" + from + " ships=" + s.shipCount()
                        + " credits=" + s.credits);
                lock.release(from);
                broadcastSnapshot(sector, session, true);
            }
        } else if (rider) {
            if (SharedFleetProtocol.SHARED_FLEET_SYNC.equals(type)) {
                boolean holdsOrPending;
                synchronized (this) { holdsOrPending = localHoldsLock || lockRequested; }
                Snapshot s = SharedFleetProtocol.decodeSnapshot(m.get("snap", ""));
                synchronized (this) { riderMirror = s; }
                if (holdsOrPending) return; // never overwrite the editor's in-progress changes
                apply(sector.getPlayerFleet(), s, true);
                RiderFleetController.get().reapplyRiderModifiers();
                log.info("Multiplayer: rider mirror applied | seq=" + s.seq + " ships=" + s.shipCount()
                        + " officers=" + s.officers.size() + " credits=" + s.credits);
            } else if (SharedFleetProtocol.FLEET_EDIT_LOCK_GRANT.equals(type)) {
                synchronized (this) { localHoldsLock = true; lockRequested = false; deniedWhileOpen = false; tradeLockPending = false; }
                log.info("Multiplayer: shared fleet lock granted to local rider");
                boolean tradeWants;
                synchronized (this) { tradeWants = tradeLockWanted; }
                if (!managedTabOpen(sector) && !tradeWants) {
                    // Screen already closed: push nothing, release.
                    session.send(new MultiplayerMessage(SharedFleetProtocol.FLEET_EDIT_LOCK_RELEASE)
                            .put("to", SharedFleetProtocol.HOST_PEER_ID).put("peer", session.getMyPeerId()));
                    synchronized (this) { localHoldsLock = false; }
                }
            } else if (SharedFleetProtocol.FLEET_EDIT_LOCK_DENY.equals(type)) {
                synchronized (this) {
                    localHoldsLock = false; lockRequested = false; deniedWhileOpen = managedTabOpen(sector);
                    if (tradeLockPending || tradeLockWanted) tradeLockDenied = true;
                    tradeLockPending = false;
                }
                tradeLockHolderNameSeen = m.get("holder", "");
                notice(sector, SharedFleetProtocol.lockedByNotice(m.get("holder", "")));
                log.info("Multiplayer: shared fleet lock denied to local rider | holder=" + m.get("holder", ""));
            }
        }
    }
}
