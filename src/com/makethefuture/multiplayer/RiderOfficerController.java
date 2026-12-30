package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol.RiderOfficerSync;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI.SkillLevelAPI;
import com.fs.starfarer.api.characters.OfficerDataAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.characters.SkillSpecAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;

/**
 * Rider Officer Character Model (Ride in Host's Fleet, design Section 13).
 *
 * Each rider is represented on the Host as a vanilla PersonAPI captain of their assigned ship.
 * The captain is assigned with FleetMemberAPI.setCaptain only and is never added with
 * FleetDataAPI.addOfficer, so it is absent from getOfficersCopy(): vanilla counts the officer cap
 * and charges monthly officer payroll only from that list.
 *
 * Only the rider's personal combat skills (SkillSpecAPI.isCombatOfficerSkill) are copied.
 * Fleet-wide campaign skills stay driven by the Host's commander.
 */
public final class RiderOfficerController {
    private static final Logger log = Global.getLogger(RiderOfficerController.class);
    private static final RiderOfficerController INSTANCE = new RiderOfficerController();

    public static RiderOfficerController get() { return INSTANCE; }

    /** Host: latest officer payload per rider peer. */
    private final Map<String, RiderOfficerSync> hostSyncByPeer = new LinkedHashMap<String, RiderOfficerSync>();
    /** Host: rider officer person per rider peer. */
    private final Map<String, PersonAPI> hostOfficerByPeer = new LinkedHashMap<String, PersonAPI>();
    /** Host: ship id the rider officer is currently captain of. */
    private final Map<String, String> hostOfficerShipByPeer = new LinkedHashMap<String, String>();
    /** Host: captain displaced when the rider officer was assigned (null means default captain). */
    private final Map<String, PersonAPI> hostPreviousCaptainByPeer = new LinkedHashMap<String, PersonAPI>();
    private final Set<String> hostPreviousCaptured = new LinkedHashSet<String>();

    /** Guest: last fingerprint sent, and character tab tracking. */
    private String guestLastFingerprint = null;
    private boolean guestWasCharacterTab = false;
    private boolean guestWasRider = false;

    private RiderOfficerController() {}

    public synchronized void reset() {
        hostSyncByPeer.clear();
        hostOfficerByPeer.clear();
        hostOfficerShipByPeer.clear();
        hostPreviousCaptainByPeer.clear();
        hostPreviousCaptured.clear();
        guestLastFingerprint = null;
        guestWasCharacterTab = false;
        guestWasRider = false;
    }

    // ------------------------------------------------------------------ tick

    public void advance(List<MultiplayerMessage> riderMessages) {
        SectorAPI sector = Global.getSector();
        if (sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        if (session == null) return;

        if (session.isHostSide()) {
            if (riderMessages != null) {
                for (MultiplayerMessage m : riderMessages) {
                    if (m != null && RiderProtocol.RIDER_OFFICER_SYNC.equals(m.type)) {
                        receiveOnHost(sector, session, RiderOfficerSync.fromMessage(m));
                    }
                }
            }
            CampaignFleetAPI hostFleet = sector.getPlayerFleet();
            if (hostFleet != null) {
                boolean fleetTabOpen = isFleetTabOpen(sector);
                if (fleetTabOpen) {
                    detectHostReassignmentOnFleetScreen(sector, session, hostFleet);
                }
                applyAssignedOfficersOnHost(session, hostFleet);
                if (shouldExposeRiderInHostPicker(true, fleetTabOpen)) {
                    syncHostPickerPool(hostFleet.getFleetData(), collectHostRiderOfficers(session, hostFleet), true);
                } else {
                    sweepOfficerPoolOnHost(hostFleet);
                }
            }
        } else if (session.isLinked()) {
            advanceGuest(sector, session);
        } else {
            guestLastFingerprint = null;
            guestWasCharacterTab = false;
            guestWasRider = false;
        }
    }

    // ------------------------------------------------------------------ guest

    void requestGuestOfficerResync() {
        guestLastFingerprint = null;
    }

    private void advanceGuest(SectorAPI sector, MultiplayerSession session) {
        RiderFleetController riders = RiderFleetController.get();
        boolean rider = riders.isLocalRider();
        if (!rider) {
            if (guestWasRider) {
                guestLastFingerprint = null;
                guestWasCharacterTab = false;
                guestWasRider = false;
            }
            return;
        }
        boolean joined = !guestWasRider;
        guestWasRider = true;

        boolean characterTab = false;
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            characterTab = ui != null && ui.getCurrentCoreTab() == CoreUITabId.CHARACTER;
        } catch (RuntimeException ignored) {}
        boolean closedCharacter = guestWasCharacterTab && !characterTab;
        guestWasCharacterTab = characterTab;
        // While the character screen is open, wait for close so partial edits are not streamed.
        if (characterTab) return;

        RiderOfficerSync snap = captureLocalCharacter(sector, session);
        if (snap == null) return;
        String fp = snap.fingerprint();
        boolean changed = guestLastFingerprint == null || !guestLastFingerprint.equals(fp);
        if (joined || closedCharacter || changed) {
            String host = riders.getLocalRiderOf();
            if (host == null || host.isEmpty()) host = MultiplayerSession.HOST_PEER_ID;
            session.send(snap.toMessage(host));
            guestLastFingerprint = fp;
            String reason = joined ? "join" : (closedCharacter ? "character-closed" : "changed");
            log.info("Multiplayer: rider officer sync sent (" + reason + ") level=" + snap.level
                    + " combatSkills=" + snap.combatSkills.size());
        }
    }

    private RiderOfficerSync captureLocalCharacter(SectorAPI sector, MultiplayerSession session) {
        try {
            PersonAPI p = sector.getPlayerPerson();
            if (p == null) return null;
            RiderOfficerSync s = new RiderOfficerSync();
            s.riderPeerId = session.localPeerId();
            // Prefer the rider's canonical multiplayer callsign over the downloaded Host save's player name.
            String mpName = session.myDisplayName();
            if (mpName != null && !mpName.trim().isEmpty()) {
                s.displayName = mpName.trim();
            } else {
                s.displayName = p.getNameString() == null ? "" : p.getNameString();
            }
            s.portraitId = HumanPortraitBadgeController.originalPath(p) == null ? "" : HumanPortraitBadgeController.originalPath(p);
            try {
                s.personality = p.getPersonalityAPI() == null || p.getPersonalityAPI().getId() == null
                        ? "" : p.getPersonalityAPI().getId();
            } catch (RuntimeException ignored) {}
            MutableCharacterStatsAPI stats = p.getStats();
            if (stats != null) {
                s.level = Math.max(0, stats.getLevel());
                List<SkillLevelAPI> skills = stats.getSkillsCopy();
                if (skills != null) {
                    for (SkillLevelAPI sl : skills) {
                        if (sl == null || sl.getSkill() == null) continue;
                        SkillSpecAPI spec = sl.getSkill();
                        boolean combat = false;
                        try { combat = spec.isCombatOfficerSkill(); } catch (RuntimeException ignored) {}
                        if (RiderProtocol.isPersonalCombatSkill(true, combat, sl.getLevel())) {
                            s.combatSkills.put(spec.getId(), Float.valueOf(sl.getLevel()));
                        }
                    }
                }
            }
            return s;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to capture rider character for officer sync", e);
            return null;
        }
    }

    // ------------------------------------------------------------------ host

    private void receiveOnHost(SectorAPI sector, MultiplayerSession session, RiderOfficerSync sync) {
        if (sync == null) return;
        String peer = sync.riderPeerId == null ? "" : sync.riderPeerId.trim();
        if (peer.isEmpty()) return;
        boolean isRider = false;
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && peer.equals(rp.id) && RiderProtocol.isRiderPeer(rp.riderOf)) { isRider = true; break; }
        }
        if (!isRider) {
            log.info("Multiplayer: ignored rider officer sync from non-rider peer " + peer);
            return;
        }
        // Defensive re-filter on the Host: drop anything that is not a combat-officer skill.
        Map<String, Float> filtered = new LinkedHashMap<String, Float>();
        for (Map.Entry<String, Float> e : sync.combatSkills.entrySet()) {
            boolean known = false;
            boolean combat = false;
            try {
                SkillSpecAPI spec = Global.getSettings() == null ? null : Global.getSettings().getSkillSpec(e.getKey());
                known = spec != null;
                combat = known && spec.isCombatOfficerSkill();
            } catch (RuntimeException ignored) {}
            float lvl = e.getValue() == null ? 0f : e.getValue().floatValue();
            if (RiderProtocol.isPersonalCombatSkill(known, combat, lvl)) filtered.put(e.getKey(), e.getValue());
        }
        int dropped = sync.combatSkills.size() - filtered.size();
        sync.combatSkills = filtered;
        synchronized (this) {
            hostSyncByPeer.put(peer, sync);
        }
        log.info("Multiplayer: rider officer sync received peer=" + peer + " level=" + sync.level
                + " combatSkills=" + filtered.size() + (dropped > 0 ? " droppedNonCombat=" + dropped : ""));
    }

    private void applyAssignedOfficersOnHost(MultiplayerSession session, CampaignFleetAPI hostFleet) {
        Map<String, String> assigned = RiderFleetController.get().getHostRiderShipToPeer();
        // assigned maps shipId -> peerId
        if (assigned == null) return;
        for (Map.Entry<String, String> e : assigned.entrySet()) {
            String shipId = e.getKey();
            String peer = e.getValue();
            if (peer == null || shipId == null) continue;
            MultiplayerSession.RemotePeer connected = null;
            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp != null && peer.equals(rp.id) && RiderProtocol.isRiderPeer(rp.riderOf) && !rp.spectator) {
                    connected = rp;
                    break;
                }
            }
            if (connected == null) continue;
            FleetMemberAPI member = RiderFleetController.findRiderMember(hostFleet, shipId, "");
            if (member == null || member.isFlagship() || member == hostFleet.getFlagship()) continue;
            RiderOfficerSync sync;
            synchronized (this) { sync = hostSyncByPeer.get(peer); }
            if (sync == null) {
                // A rejoining rider may not have resent its character yet. Restore the captain from
                // the Host's authenticated assignment so the first fleet snapshot is already correct.
                restoreAssignedCaptainBeforeSync(session, hostFleet, connected, member);
                continue;
            }
            applyOfficerToShip(session, hostFleet, peer, member, sync);
        }
    }

    void restoreHostCaptains(MultiplayerSession session, CampaignFleetAPI hostFleet) {
        if (session == null || hostFleet == null || !session.isHostSide()) return;
        applyAssignedOfficersOnHost(session, hostFleet);
    }

    private void restoreAssignedCaptainBeforeSync(MultiplayerSession session, CampaignFleetAPI hostFleet,
                                                  MultiplayerSession.RemotePeer rp, FleetMemberAPI member) {
        try {
            String peer = rp.id;
            String ownerKey = RiderProtocol.ownerKeyFor(session.getPeerNodeId(peer), peer);
            String wantId = RiderProtocol.riderOfficerPersonId(ownerKey);
            PersonAPI current = member.getCaptain();
            if (current != null && wantId.equals(current.getId()) && isRiderOfficer(current)) return;
            // Never take a ship from the Host commander or another rider.
            if (current != null && (current.isPlayer()
                    || (isRiderOfficer(current) && !wantId.equals(current.getId())))) {
                log.warn("Multiplayer: rider captain restore skipped conflicting captain | peer=" + peer
                        + " ship=" + member.getId());
                return;
            }
            PersonAPI officer;
            synchronized (this) { officer = hostOfficerByPeer.get(peer); }
            if (officer == null) officer = findExistingOfficer(hostFleet, ownerKey);
            if (officer != null) {
                synchronized (this) {
                    if (!hostPreviousCaptured.contains(peer)) {
                        hostPreviousCaptainByPeer.put(peer, current == null || current.isDefault() ? null : current);
                        hostPreviousCaptured.add(peer);
                    }
                    hostOfficerByPeer.put(peer, officer);
                    hostOfficerShipByPeer.put(peer, member.getId());
                }
                member.setCaptain(officer);
                removeFromOfficerPool(hostFleet.getFleetData(), officer);
                return;
            }
            RiderOfficerSync provisional = new RiderOfficerSync();
            provisional.riderPeerId = peer;
            provisional.displayName = rp.name == null ? "" : rp.name;
            provisional.level = 0;
            applyOfficerToShip(session, hostFleet, peer, member, provisional);
        } catch (RuntimeException ex) {
            log.warn("Multiplayer: could not restore rider captain before fleet sync | peer=" + rp.id, ex);
        }
    }

    /**
     * Host side: immediately moves a rider's officer onto {@code shipId} (and restores/clears the
     * previous ship's captain) so the next SHARED_FLEET_SYNC reflects the switch without a 1-tick lag.
     */
    public void syncHostRiderOfficerNow(MultiplayerSession session, CampaignFleetAPI hostFleet,
                                        String peer, String shipId) {
        if (session == null || hostFleet == null || peer == null || shipId == null || shipId.isEmpty()) return;
        FleetMemberAPI member = RiderFleetController.findRiderMember(hostFleet, shipId, "");
        if (member == null || member.isFlagship()) return;
        RiderOfficerSync sync;
        synchronized (this) { sync = hostSyncByPeer.get(peer); }
        if (sync != null) {
            applyOfficerToShip(session, hostFleet, peer, member, sync);
            return;
        }
        // Even if the rider's skill sync hasn't arrived yet, move any existing rider officer immediately.
        String ownerKey = RiderProtocol.ownerKeyFor(session.getPeerNodeId(peer), peer);
        PersonAPI officer;
        String prevShip;
        synchronized (this) {
            officer = hostOfficerByPeer.get(peer);
            prevShip = hostOfficerShipByPeer.get(peer);
        }
        if (officer == null) officer = findExistingOfficer(hostFleet, ownerKey);
        if (prevShip != null && !prevShip.equals(member.getId())) {
            FleetMemberAPI old = RiderFleetController.findRiderMember(hostFleet, prevShip, "");
            if (old != null && (old.getCaptain() == officer || isRiderOfficer(old.getCaptain()))) {
                restorePreviousCaptain(hostFleet, peer, old);
            }
        }
        if (officer != null) {
            synchronized (this) { hostOfficerShipByPeer.put(peer, member.getId()); }
            if (member.getCaptain() != officer) member.setCaptain(officer);
            removeFromOfficerPool(hostFleet.getFleetData(), officer);
        }
    }

    private void applyOfficerToShip(MultiplayerSession session, CampaignFleetAPI hostFleet, String peer,
                                    FleetMemberAPI member, RiderOfficerSync sync) {
        try {
            String ownerKey = RiderProtocol.ownerKeyFor(session.getPeerNodeId(peer), peer);
            PersonAPI officer;
            synchronized (this) { officer = hostOfficerByPeer.get(peer); }
            if (officer == null) {
                officer = findExistingOfficer(hostFleet, ownerKey);
            }
            if (officer == null) {
                officer = Global.getFactory().createPerson();
                officer.setId(RiderProtocol.riderOfficerPersonId(ownerKey));
            }
            MemoryAPI mem = officer.getMemoryWithoutUpdate();
            if (mem != null) mem.set(RiderProtocol.MEM_RIDER_OFFICER_NODE, ownerKey.isEmpty() ? peer : ownerKey);

            String prevShip;
            synchronized (this) { prevShip = hostOfficerShipByPeer.get(peer); }
            if (prevShip != null && !prevShip.equals(member.getId())) {
                FleetMemberAPI old = RiderFleetController.findRiderMember(hostFleet, prevShip, "");
                if (old != null && old.getCaptain() == officer) restorePreviousCaptain(hostFleet, peer, old);
            }

            PersonAPI current = member.getCaptain();
            boolean currentIsOfficer = current == officer || isRiderOfficer(current);
            synchronized (this) {
                if (!hostPreviousCaptured.contains(peer) || (prevShip != null && !prevShip.equals(member.getId()))) {
                    PersonAPI prev = currentIsOfficer ? null : current;
                    if (prev != null && prev.isDefault()) prev = null;
                    hostPreviousCaptainByPeer.put(peer, prev);
                    hostPreviousCaptured.add(peer);
                }
                hostOfficerByPeer.put(peer, officer);
                hostOfficerShipByPeer.put(peer, member.getId());
            }

            updateOfficerPerson(officer, sync);
            ensurePlayerFaction(officer);
            HumanPortraitBadgeController.markRider(officer);
            if (member.getCaptain() != officer) member.setCaptain(officer);

            if (prevShip == null || !prevShip.equals(member.getId())) {
                log.info("Multiplayer: rider officer assigned peer=" + peer + " ship=" + member.getId()
                        + " level=" + sync.level + " combatSkills=" + sync.combatSkills.size()
                        + " inOfficerPool=" + (hostFleet.getFleetData().getOfficerData(officer) != null));
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to apply rider officer for " + peer, e);
        }
    }

    private static void updateOfficerPerson(PersonAPI officer, RiderOfficerSync sync) {
        String name = sync.displayName == null ? "" : sync.displayName.trim();
        if (!name.isEmpty()) {
            int sp = name.indexOf(' ');
            String first = sp > 0 ? name.substring(0, sp).trim() : name;
            String last = sp > 0 ? name.substring(sp + 1).trim() : "";
            FullName.Gender g = officer.getGender() == null ? FullName.Gender.ANY : officer.getGender();
            officer.setName(new FullName(first, last, g));
        }
        if (sync.portraitId != null && !sync.portraitId.isEmpty()) {
            try { HumanPortraitBadgeController.setPortrait(officer, sync.portraitId); } catch (RuntimeException ignored) {}
        }
        if (sync.personality != null && !sync.personality.isEmpty()) {
            try { officer.setPersonality(sync.personality); } catch (RuntimeException ignored) {}
        }
        MutableCharacterStatsAPI stats = officer.getStats();
        if (stats == null) return;
        if (sync.level > 0) stats.setLevel(sync.level);
        // Clear skills that are no longer present, then apply the synced combat skills.
        List<SkillLevelAPI> existing = stats.getSkillsCopy();
        if (existing != null) {
            for (SkillLevelAPI sl : existing) {
                if (sl == null || sl.getSkill() == null || sl.getLevel() <= 0f) continue;
                if (!sync.combatSkills.containsKey(sl.getSkill().getId())) {
                    stats.setSkillLevel(sl.getSkill().getId(), 0f);
                }
            }
        }
        for (Map.Entry<String, Float> e : sync.combatSkills.entrySet()) {
            stats.setSkillLevel(e.getKey(), e.getValue().floatValue());
        }
        try { stats.refreshCharacterStatsEffects(); } catch (RuntimeException ignored) {}
        ensurePlayerFaction(officer);
        // Host side: a rider is another human player, shown as "<Name> (Player)" without "Commander".
        SharedFleetMirrorController.labelMirroredHumanOfficer(officer);
    }

    /** Sets Factions.PLAYER so vanilla coreui.Y colors the rider officer name identically to the Host commander. */
    public static void ensurePlayerFaction(PersonAPI officer) {
        if (officer == null) return;
        try { officer.setFaction(Factions.PLAYER); } catch (RuntimeException ignored) {}
    }

    /**
     * Pure: connected Ride-Along Guests are exposed in Host's FleetData officer list ONLY while
     * Host has the Fleet tab open (so vanilla CaptainPickerDialog / Select Captain lists them),
     * and swept immediately when the tab closes so officer cap, monthly payroll, and saves stay clean.
     */
    public static boolean shouldExposeRiderInHostPicker(boolean isHostSide, boolean fleetTabOpen) {
        return isHostSide && fleetTabOpen;
    }

    /**
     * Synchronizes connected rider officers into (when expose=true) or out of (when expose=false)
     * Host's FleetData officer list for vanilla Select Captain picker visibility.
     */
    public static void syncHostPickerPool(FleetDataAPI fd, java.util.Collection<PersonAPI> riderOfficers, boolean expose) {
        if (fd == null) return;
        if (!expose) {
            List<OfficerDataAPI> pool = fd.getOfficersCopy();
            if (pool != null) {
                for (OfficerDataAPI od : new ArrayList<OfficerDataAPI>(pool)) {
                    if (od == null || od.getPerson() == null) continue;
                    PersonAPI p = od.getPerson();
                    if (isRiderOfficer(p) || RiderProtocol.isRiderOfficerIdentity(p.getId(), null)) {
                        fd.removeOfficer(p);
                    }
                }
            }
            return;
        }
        if (riderOfficers == null) return;
        for (PersonAPI officer : riderOfficers) {
            if (officer == null) continue;
            ensurePlayerFaction(officer);
            OfficerDataAPI od = fd.getOfficerData(officer);
            if (od == null) {
                fd.addOfficer(officer);
                od = fd.getOfficerData(officer);
            }
            if (od != null) {
                try { od.setActivated(true); } catch (RuntimeException ignored) {}
            }
        }
    }

    private static boolean isFleetTabOpen(SectorAPI sector) {
        try {
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            return ui != null && ui.getCurrentCoreTab() == CoreUITabId.FLEET;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Host side: detects when the Host used vanilla Select Captain on the Fleet screen to move
     * a connected Ride-Along Guest onto a different non-flagship ship, and syncs RIDER_ASSIGN.
     */
    private void detectHostReassignmentOnFleetScreen(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet) {
        Map<String, PersonAPI> snapshot;
        Map<String, String> shipSnap;
        synchronized (this) {
            if (hostOfficerByPeer.isEmpty()) return;
            snapshot = new LinkedHashMap<String, PersonAPI>(hostOfficerByPeer);
            shipSnap = new LinkedHashMap<String, String>(hostOfficerShipByPeer);
        }
        List<FleetMemberAPI> members = hostFleet.getFleetData().getMembersListCopy();
        if (members == null) return;
        for (Map.Entry<String, PersonAPI> en : snapshot.entrySet()) {
            String peer = en.getKey();
            PersonAPI officer = en.getValue();
            if (peer == null || officer == null) continue;
            String expectedShip = shipSnap.get(peer);
            for (FleetMemberAPI m : members) {
                if (m == null || m.isFighterWing()) continue;
                PersonAPI cap = null;
                try { cap = m.getCaptain(); } catch (RuntimeException ignored) {}
                if (cap != officer) continue;
                if (m.isFlagship()) {
                    // Host's flagship belongs to Host: restore Host commander onto flagship.
                    try {
                        PersonAPI hostPlayer = sector.getPlayerPerson();
                        if (hostPlayer != null) m.setCaptain(hostPlayer);
                    } catch (RuntimeException ignored) {}
                    break;
                }
                String actualShip = m.getId() == null ? "" : m.getId();
                if (!actualShip.isEmpty() && !actualShip.equals(expectedShip)) {
                    if (RiderFleetController.get().reassignRiderShipOnHost(sector, session, hostFleet, peer, actualShip)) {
                        synchronized (this) {
                            hostOfficerShipByPeer.put(peer, actualShip);
                        }
                        log.info("Multiplayer: Host reassigned rider " + peer + " via Select Captain to ship=" + actualShip);
                    }
                }
                break;
            }
        }
    }

    /** Host side: collects (or creates lightweight placeholder) PersonAPI for every connected rider peer. */
    private List<PersonAPI> collectHostRiderOfficers(MultiplayerSession session, CampaignFleetAPI hostFleet) {
        List<PersonAPI> out = new ArrayList<PersonAPI>();
        if (session == null || hostFleet == null) return out;
        Map<String, String> assigned = RiderFleetController.get().getHostRiderShipToPeer();
        Map<String, String> peerToShip = new LinkedHashMap<String, String>();
        if (assigned != null) {
            for (Map.Entry<String, String> e : assigned.entrySet()) {
                if (e.getValue() != null && e.getKey() != null) peerToShip.put(e.getValue(), e.getKey());
            }
        }
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp == null || rp.id == null || rp.spectator || !RiderProtocol.isRiderPeer(rp.riderOf)) continue;
            PersonAPI officer;
            synchronized (this) { officer = hostOfficerByPeer.get(rp.id); }
            if (officer == null) {
                String ownerKey = RiderProtocol.ownerKeyFor(session.getPeerNodeId(rp.id), rp.id);
                officer = findExistingOfficer(hostFleet, ownerKey);
                if (officer == null) {
                    try {
                        officer = Global.getFactory().createPerson();
                        officer.setId(RiderProtocol.riderOfficerPersonId(ownerKey));
                        MemoryAPI mem = officer.getMemoryWithoutUpdate();
                        if (mem != null) mem.set(RiderProtocol.MEM_RIDER_OFFICER_NODE, ownerKey.isEmpty() ? rp.id : ownerKey);
                        RiderOfficerSync placeholder = new RiderOfficerSync();
                        placeholder.riderPeerId = rp.id;
                        placeholder.displayName = rp.name == null || rp.name.trim().isEmpty() ? rp.id : rp.name.trim();
                        placeholder.level = 1;
                        updateOfficerPerson(officer, placeholder);
                        synchronized (this) {
                            hostOfficerByPeer.put(rp.id, officer);
                            String sid = peerToShip.get(rp.id);
                            if (sid != null) hostOfficerShipByPeer.put(rp.id, sid);
                        }
                    } catch (RuntimeException ignored) {
                        officer = null;
                    }
                }
            }
            if (officer != null) {
                ensurePlayerFaction(officer);
                out.add(officer);
            }
        }
        return out;
    }

    static boolean isRiderOfficer(PersonAPI p) {
        if (p == null) return false;
        try {
            if (p.isDefault() || p.isPlayer()) return false;
            String node = null;
            MemoryAPI mem = p.getMemoryWithoutUpdate();
            if (mem != null && mem.contains(RiderProtocol.MEM_RIDER_OFFICER_NODE)) {
                Object v = mem.get(RiderProtocol.MEM_RIDER_OFFICER_NODE);
                node = v == null ? "" : String.valueOf(v);
                if (node.isEmpty()) node = "tagged";
            }
            return RiderProtocol.isRiderOfficerIdentity(p.getId(), node);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static PersonAPI findExistingOfficer(CampaignFleetAPI hostFleet, String ownerKey) {
        String wantId = RiderProtocol.riderOfficerPersonId(ownerKey);
        for (FleetMemberAPI m : hostFleet.getFleetData().getMembersListCopy()) {
            if (m == null || m.isFlagship()) continue;
            PersonAPI c;
            try { c = m.getCaptain(); } catch (RuntimeException e) { continue; }
            if (c != null && isRiderOfficer(c) && wantId.equals(c.getId())) return c;
        }
        return null;
    }

    private static void removeFromOfficerPool(FleetDataAPI fd, PersonAPI officer) {
        if (fd == null || officer == null) return;
        if (fd.getOfficerData(officer) != null) fd.removeOfficer(officer);
    }

    /** Defensive sweep: a tagged rider officer must never stay in the officer pool (cap + salary). */
    private void sweepOfficerPoolOnHost(CampaignFleetAPI hostFleet) {
        try {
            FleetDataAPI fd = hostFleet.getFleetData();
            List<OfficerDataAPI> pool = fd.getOfficersCopy();
            if (pool == null) return;
            for (OfficerDataAPI od : new ArrayList<OfficerDataAPI>(pool)) {
                if (od == null || od.getPerson() == null) continue;
                if (isRiderOfficer(od.getPerson())) {
                    fd.removeOfficer(od.getPerson());
                    log.info("Multiplayer: rider officer removed from officer pool (cap/salary sweep) id=" + od.getPerson().getId());
                }
            }
        } catch (RuntimeException ignored) {}
    }

    private void restorePreviousCaptain(CampaignFleetAPI hostFleet, String peer, FleetMemberAPI member) {
        PersonAPI prev;
        synchronized (this) { prev = hostPreviousCaptainByPeer.get(peer); }
        if (prev != null && hostFleet.getFleetData().getMemberWithCaptain(prev) != null
                && hostFleet.getFleetData().getMemberWithCaptain(prev) != member) {
            prev = null;
        }
        member.setCaptain(prev);
    }

    /**
     * Host: rider disconnected. Unassign the rider officer from their ship for every disconnect choice
     * (Keep, Keep & Mothball, Remove) and restore the captain that was displaced.
     */
    /** Host side: clears a rider's ship assignment when the rider becomes shipless (e.g. Host claimed flagship). */
    public synchronized void clearHostRiderShip(String peerId) {
        if (peerId == null || peerId.isEmpty()) return;
        hostOfficerShipByPeer.remove(peerId);
    }

    public void onRiderDisconnectedOnHost(SectorAPI sector, String peerId, String shipId) {
        if (sector == null || peerId == null) return;
        CampaignFleetAPI hostFleet = sector.getPlayerFleet();
        PersonAPI officer;
        String officerShip;
        synchronized (this) {
            officer = hostOfficerByPeer.remove(peerId);
            officerShip = hostOfficerShipByPeer.remove(peerId);
            hostSyncByPeer.remove(peerId);
        }
        HumanPortraitBadgeController.releasePerson(officer);
        if (hostFleet == null) return;
        try {
            List<FleetMemberAPI> members = hostFleet.getFleetData().getMembersListCopy();
            int restored = 0;
            for (FleetMemberAPI m : members) {
                if (m == null || m.isFlagship()) continue;
                PersonAPI c = m.getCaptain();
                boolean match = (officer != null && c == officer)
                        || (isRiderOfficer(c) && officer != null && officer.getId() != null && officer.getId().equals(c.getId()))
                        || (isRiderOfficer(c) && officer == null && shipId != null && shipId.equals(m.getId()));
                if (!match && officer == null && isRiderOfficer(c) && officerShip != null && officerShip.equals(m.getId())) match = true;
                if (match) {
                    restorePreviousCaptain(hostFleet, peerId, m);
                    restored++;
                }
            }
            if (officer != null) removeFromOfficerPool(hostFleet.getFleetData(), officer);
            sweepOfficerPoolOnHost(hostFleet);
            synchronized (this) {
                hostPreviousCaptainByPeer.remove(peerId);
                hostPreviousCaptured.remove(peerId);
            }
            log.info("Multiplayer: rider officer cleanup on disconnect peer=" + peerId
                    + " ship=" + (shipId == null ? "" : shipId) + " unassigned=" + restored);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: rider officer disconnect cleanup failed for " + peerId, e);
        }
    }
}
