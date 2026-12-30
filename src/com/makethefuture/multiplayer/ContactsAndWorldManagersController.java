package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.ContactsAndWorldProtocol;
import com.makethefuture.multiplayer.net.ContactsAndWorldProtocol.CommPerson;
import com.makethefuture.multiplayer.net.ContactsAndWorldProtocol.ContactRecord;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.fs.starfarer.api.EveryFrameScript;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CommDirectoryAPI;
import com.fs.starfarer.api.campaign.CommDirectoryEntryAPI;
import com.fs.starfarer.api.campaign.PersonImportance;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.OptionPanelAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.StarSystemAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;
import com.fs.starfarer.api.campaign.econ.EconomyAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.impl.campaign.intel.PersonBountyIntel;
import com.fs.starfarer.api.impl.campaign.intel.SystemBountyIntel;
import com.fs.starfarer.api.impl.campaign.intel.bar.PortsideBarData;
import com.fs.starfarer.api.impl.campaign.intel.bar.PortsideBarEvent;
import com.fs.starfarer.api.impl.campaign.intel.bases.LuddicPathBaseIntel;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.intel.bases.PirateBaseIntel;
import com.fs.starfarer.api.impl.campaign.intel.contacts.ContactIntel;
import com.fs.starfarer.api.impl.campaign.intel.events.EventFactor;
import com.fs.starfarer.api.impl.campaign.intel.events.HostileActivityEventIntel;

/**
 * 0.9.0: Synchronizes:
 *  1. Station CommDirectories, Contacts, Quest Givers & Hireable Officer/Admin pools (prevents double-hire & missing quest contacts).
 *  2. Bar Events (syncs claimed/active bar events per market so offers don't diverge or double-claim).
 *  3. Colony Crises (Host-authoritative HostileActivityEventIntel progress & stage).
 *  4. Host-Authoritative World Managers (Bounties, Pirate Bases, Luddic Path Bases; suppresses duplicate
 *     client-side spawner scripts while linked as non-Host and restores them cleanly on disconnect/save).
 */
public final class ContactsAndWorldManagersController {
    private static final Logger log = Global.getLogger(ContactsAndWorldManagersController.class);
    private static final ContactsAndWorldManagersController INSTANCE = new ContactsAndWorldManagersController();
    public static ContactsAndWorldManagersController get() { return INSTANCE; }

    private static final float POLL_INTERVAL_S = 2.0f;

    /** Script class simple names suppressed on non-Host clients so Host is the single world spawner. */
    private static final Set<String> HOST_ONLY_MANAGER_SCRIPTS = new LinkedHashSet<String>();
    static {
        HOST_ONLY_MANAGER_SCRIPTS.add("WarSimScript");
        HOST_ONLY_MANAGER_SCRIPTS.add("PirateBaseManager");
        HOST_ONLY_MANAGER_SCRIPTS.add("PlayerRelatedPirateBaseManager");
        HOST_ONLY_MANAGER_SCRIPTS.add("LuddicPathBaseManager");
        HOST_ONLY_MANAGER_SCRIPTS.add("PersonBountyManager");
        HOST_ONLY_MANAGER_SCRIPTS.add("SystemBountyManager");
        HOST_ONLY_MANAGER_SCRIPTS.add("CommerceBountyManager");
        HOST_ONLY_MANAGER_SCRIPTS.add("HostileActivityManager");
        HOST_ONLY_MANAGER_SCRIPTS.add("PunitiveExpeditionManager");
        HOST_ONLY_MANAGER_SCRIPTS.add("DisposableHostileActivityFleetManager");
        HOST_ONLY_MANAGER_SCRIPTS.add("PersonalFleetHoracioCaden");
        HOST_ONLY_MANAGER_SCRIPTS.add("PersonalFleetOxanaHyder");
    }

    private boolean wasLinked = false;
    private boolean saving = false;
    private float pollTimer = 0f;
    private long seq = 0L;
    private final Map<String, String> pendingCommDirResync = new LinkedHashMap<String, String>();
    private final Map<String, Long> receivedCommDir = new LinkedHashMap<String, Long>();
    private long receivedCommDirSeq = 0L;
    private final Map<String, String> lastCommDirSig = new LinkedHashMap<String, String>();
    private final Set<String> claimedBarEvents = new LinkedHashSet<String>();
    private final Map<String, String> claimedBarEventBy = new LinkedHashMap<String, String>();
    private final Set<String> lastSeenBarEventIds = new LinkedHashSet<String>();
    private final Map<String, String> lastBarOfferListSig = new LinkedHashMap<String, String>();
    private String lastContactsSig = "";
    private String lastCrisisSig = "";
    private final Map<String, Float> lastPersonRel = new LinkedHashMap<String, Float>();
    private final Map<String, String> syncedWorldManagers = new LinkedHashMap<String, String>();
    private final List<EveryFrameScript> suppressedClientScripts = new ArrayList<EveryFrameScript>();

    private ContactsAndWorldManagersController() {}

    public void beforeSave() {
        saving = true;
        restoreSuppressedScripts(Global.getSector());
    }

    public void afterSave() {
        saving = false;
    }

    void queueCommDirResync(String marketId, String requester) {
        synchronized (pendingCommDirResync) {
            if (pendingCommDirResync.size() < 64 || pendingCommDirResync.containsKey(marketId)) {
                pendingCommDirResync.put(marketId, requester);
            }
        }
    }

    long requestCommDirResync(String marketId) {
        long before = commDirRevision(marketId);
        MultiplayerSession session = MultiplayerSession.get();
        session.sendTo(MultiplayerSession.HOST_PEER_ID,
                ContactsAndWorldProtocol.buildCommDirResyncRequest(session.getLocalPeerId(), marketId));
        return before;
    }

    long commDirRevision(String marketId) {
        Long rev = receivedCommDir.get(marketId);
        return rev == null ? 0L : rev.longValue();
    }

    public void resetAll() {
        receivedCommDir.clear();
        synchronized (pendingCommDirResync) {
            pendingCommDirResync.clear();
        }
        restoreSuppressedScripts(Global.getSector());
        wasLinked = false;
        saving = false;
        pollTimer = 0f;
        lastCommDirSig.clear();
        claimedBarEvents.clear();
        claimedBarEventBy.clear();
        lastSeenBarEventIds.clear();
        lastBarOfferListSig.clear();
        lastContactsSig = "";
        lastCrisisSig = "";
        lastPersonRel.clear();
        syncedWorldManagers.clear();
    }

    public void triggerSnapshotForNewPeer() {
        lastCommDirSig.clear();
        lastBarOfferListSig.clear();
        lastContactsSig = "";
        lastCrisisSig = "";
        lastPersonRel.clear();
        syncedWorldManagers.clear();
        pollTimer = POLL_INTERVAL_S;
    }

    public Set<String> getClaimedBarEvents() {
        return Collections.unmodifiableSet(claimedBarEvents);
    }

    public Map<String, String> getSyncedWorldManagers() {
        return Collections.unmodifiableMap(syncedWorldManagers);
    }

    public void advance(float amount, MultiplayerSession session) {
        if (saving || session == null) return;
        SectorAPI sector = Global.getSector();
        if (sector == null) return;

        boolean linked = session.isLinked();
        if (!linked) {
            session.drainContactsWorldUpdates();
            if (wasLinked) resetAll();
            return;
        }
        if (!wasLinked) {
            wasLinked = true;
            pollTimer = POLL_INTERVAL_S;
        }

        // Suppress duplicate client-side spawner scripts on non-Host peers
        if (!session.isHostSide()) {
            suppressClientOnlyManagers(sector);
        } else {
            restoreSuppressedScripts(sector);
        }

        String localId = session.getLocalPeerId();
        for (MultiplayerMessage msg : session.drainContactsWorldUpdates()) {
            if (msg == null || localId.equals(msg.get("origin", ""))) continue;
            if (ContactsAndWorldProtocol.COMM_DIR_SYNC.equals(msg.type)) {
                String marketId = msg.get("mid", "");
                if (applyCommDir(sector, marketId, ContactsAndWorldProtocol.decodeCommDirMsg(msg))) {
                    receivedCommDir.put(marketId, Long.valueOf(++receivedCommDirSeq));
                }
            } else if (ContactsAndWorldProtocol.BAR_EVENT_SYNC.equals(msg.type)) {
                applyBarEvent(sector, msg.get("mid", ""), msg.get("eid", ""), msg.getBool("cl", false),
                        msg.get("by", ""), ContactsAndWorldProtocol.decodeBarActiveIds(msg));
            } else if (ContactsAndWorldProtocol.CRISIS_SYNC.equals(msg.type)) {
                applyCrisis(sector, msg.getInt("prog", 0), msg.getInt("max", 600), msg.get("st", ""),
                        msg.getBool("act", false), msg.get("causes", ""));
            } else if (ContactsAndWorldProtocol.WORLD_MGR_SYNC.equals(msg.type)) {
                applyWorldMgrEntry(sector, msg);
            } else if (ContactsAndWorldProtocol.CONTACT_SYNC.equals(msg.type)) {
                applyContacts(sector, session, msg.get("origin", ""), msg.get("byName", ""),
                        ContactsAndWorldProtocol.decodeContactMsg(msg));
            } else if (ContactsAndWorldProtocol.PERSON_REL_SYNC.equals(msg.type)) {
                applyPersonRelSync(sector, session, msg);
            }
        }

        if (session.isHostSide()) {
            Map<String, String> requests;
            synchronized (pendingCommDirResync) {
                requests = new LinkedHashMap<String, String>(pendingCommDirResync);
                pendingCommDirResync.clear();
            }
            for (Map.Entry<String, String> request : requests.entrySet()) {
                try {
                    EconomyAPI econ = sector.getEconomy();
                    MarketAPI market = findCommDirMarket(sector, request.getKey());
                    if (market == null || market.getCommDirectory() == null) continue;
                    session.sendTo(request.getValue(), ContactsAndWorldProtocol.buildCommDirMsg(
                            session.getLocalPeerId(), ++seq, market.getId(), captureCommDir(market)));
                } catch (RuntimeException ex) {
                    log.warn("Multiplayer: Comm Directory resync failed | market=" + request.getKey() + " | " + ex);
                }
            }
        }

        // Live graying: if a teammate claimed a bar encounter while our bar dialog is open, disable it live.
        applyLiveBarGraying(sector);

        float dt = amount > 0f ? Math.min(amount, 0.5f) : 0.05f;
        pollTimer += dt;
        if (pollTimer < POLL_INTERVAL_S) return;
        pollTimer = 0f;

        if (!SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator())) {
            return;
        }

        pollCommDirectories(sector, session, localId);
        pollContacts(sector, session, localId);
        pollBarEvents(sector, session, localId);
        if (session.isHostSide()) {
            pollPersonReputations(sector, session, localId);
            pollColonyCrises(sector, session, localId);
            pollHostWorldManagers(sector, session, localId);
        }
    }

    /** Immediately broadcasts a market's CommDirectory (e.g. when a HubMission adds a temporary quest contact). */
    public void syncMarketCommDirNow(MarketAPI market, MultiplayerSession session) {
        if (market == null || session == null || !session.isLinked() || !canSendCommDir(session)) return;
        List<CommPerson> list = captureCommDir(market);
        String sig = signatureOf(list);
        lastCommDirSig.put(market.getId(), sig);
        session.send(ContactsAndWorldProtocol.buildCommDirMsg(session.getLocalPeerId(), ++seq, market.getId(), list));
    }

    /** The Host server and its delegated world authority may publish communication directories. */
    private static boolean canSendCommDir(MultiplayerSession session) {
        return session.isHostSide() || SessionAuthorityPolicy.canPeerSendCampaignMessage(
                ContactsAndWorldProtocol.COMM_DIR_SYNC, session.getLocalPeerId(), session.getWorldAuthorityPeerId());
    }

    private static MarketAPI activeDialogMarket(SectorAPI sector) {
        CampaignUIAPI ui = sector.getCampaignUI();
        InteractionDialogAPI dialog = ui == null ? null : ui.getCurrentInteractionDialog();
        SectorEntityToken target = dialog == null ? null : dialog.getInteractionTarget();
        MarketAPI market = target == null ? null : target.getMarket();
        return market != null && !market.isPlanetConditionMarketOnly() ? market : null;
    }

    /** Some stations, including Galatia Academy, have Comm Directories on markets outside the economy. */
    static MarketAPI findCommDirMarket(SectorAPI sector, String marketId) {
        if (sector == null || marketId == null || marketId.isEmpty()) return null;
        EconomyAPI econ = sector.getEconomy();
        MarketAPI market = econ == null ? null : econ.getMarket(marketId);
        if (market != null) return market;
        MarketAPI active = activeDialogMarket(sector);
        if (active != null && marketId.equals(active.getId())) return active;
        List<com.fs.starfarer.api.campaign.LocationAPI> locations = sector.getAllLocations();
        if (locations != null) {
            for (com.fs.starfarer.api.campaign.LocationAPI location : locations) {
                if (location == null) continue;
                for (SectorEntityToken entity : location.getAllEntities()) {
                    if (entity == null || entity instanceof com.fs.starfarer.api.campaign.CampaignFleetAPI) continue;
                    MarketAPI candidate = entity.getMarket();
                    if (candidate != null && !candidate.isPlanetConditionMarketOnly()
                            && marketId.equals(candidate.getId()) && candidate.getCommDirectory() != null) {
                        return candidate;
                    }
                }
            }
        }
        return null;
    }


    private void pollCommDirectories(SectorAPI sector, MultiplayerSession session, String localId) {
        if (!canSendCommDir(session)) return;
        try {
            EconomyAPI econ = sector.getEconomy();
            if (econ == null) return;
            List<MarketAPI> markets = new ArrayList<MarketAPI>(econ.getMarketsCopy());
            MarketAPI active = activeDialogMarket(sector);
            boolean includeActive = active != null && active.getId() != null && !active.getId().isEmpty()
                    && econ.getMarket(active.getId()) == null;
            if (includeActive) markets.add(active);
            for (MarketAPI m : markets) {
                if (m == null || (m.isHidden() && !(includeActive && m == active)) || m.getCommDirectory() == null) continue;
                List<CommPerson> list = captureCommDir(m);
                String sig = signatureOf(list);
                if (!sig.equals(lastCommDirSig.get(m.getId()))) {
                    lastCommDirSig.put(m.getId(), sig);
                    session.send(ContactsAndWorldProtocol.buildCommDirMsg(localId, ++seq, m.getId(), list));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling CommDirectories", e);
        }
    }

    private static List<CommPerson> captureCommDir(MarketAPI m) {
        List<CommPerson> out = new ArrayList<CommPerson>();
        CommDirectoryAPI dir = m.getCommDirectory();
        if (dir == null) return out;
        for (CommDirectoryEntryAPI entry : dir.getEntriesCopy()) {
            if (entry == null || !(entry.getEntryData() instanceof PersonAPI)) continue;
            PersonAPI p = (PersonAPI) entry.getEntryData();
            if (p.getId() == null || p.getId().isEmpty()) continue;
            CommPerson cp = new CommPerson();
            cp.id = p.getId();
            if (p.getName() != null) {
                cp.firstName = p.getName().getFirst() == null ? "" : p.getName().getFirst();
                cp.lastName = p.getName().getLast() == null ? "" : p.getName().getLast();
            }
            cp.rankId = p.getRankId() == null ? "" : p.getRankId();
            cp.postId = p.getPostId() == null ? "" : p.getPostId();
            cp.factionId = (p.getFaction() != null && p.getFaction().getId() != null) ? p.getFaction().getId() : "";
            cp.portrait = HumanPortraitBadgeController.originalPath(p) == null ? "" : HumanPortraitBadgeController.originalPath(p);
            cp.importance = p.getImportance() == null ? "" : p.getImportance().name();
            cp.hidden = entry.isHidden();
            cp.relToPlayer = p.getRelToPlayer() != null ? p.getRelToPlayer().getRel() : 0f;
            if (p.getTags() != null && !p.getTags().isEmpty()) {
                List<String> tlist = new ArrayList<String>(p.getTags());
                Collections.sort(tlist);
                cp.tags = ContactsAndWorldProtocol.encodeTags(tlist);
            }
            if (p.getStats() != null && p.getStats().getSkillsCopy() != null) {
                Map<String, Integer> skillsMap = new LinkedHashMap<String, Integer>();
                for (MutableCharacterStatsAPI.SkillLevelAPI sl : p.getStats().getSkillsCopy()) {
                    if (sl != null && sl.getSkill() != null && sl.getLevel() > 0f) {
                        skillsMap.put(sl.getSkill().getId(), Integer.valueOf((int) sl.getLevel()));
                    }
                }
                cp.skills = ContactsAndWorldProtocol.encodeSkills(skillsMap);
            }
            out.add(cp);
        }
        return out;
    }

    private boolean applyCommDir(SectorAPI sector, String marketId, List<CommPerson> desired) {
        if (sector == null || marketId == null || marketId.isEmpty() || sector.getEconomy() == null) return false;
        MarketAPI m = findCommDirMarket(sector, marketId);
        if (m == null || m.getCommDirectory() == null) return false;
        CommDirectoryAPI dir = m.getCommDirectory();
        try {
            Map<String, CommPerson> want = new LinkedHashMap<String, CommPerson>();
            for (CommPerson cp : desired) want.put(cp.id, cp);

            // Remove entries no longer in the authoritative/updated CommDirectory (e.g. hired officer/admin or completed contact)
            for (CommDirectoryEntryAPI entry : new ArrayList<CommDirectoryEntryAPI>(dir.getEntriesCopy())) {
                if (entry == null || !(entry.getEntryData() instanceof PersonAPI)) continue;
                PersonAPI p = (PersonAPI) entry.getEntryData();
                if (p.getId() != null && !want.containsKey(p.getId())) {
                    dir.removePerson(p);
                }
            }

            // Add or update desired entries
            for (CommPerson cp : want.values()) {
                CommDirectoryEntryAPI existing = dir.getEntryForPerson(cp.id);
                PersonAPI p = (existing != null && existing.getEntryData() instanceof PersonAPI)
                        ? (PersonAPI) existing.getEntryData()
                        : Global.getFactory().createPerson();
                p.setId(cp.id);
                p.setName(new FullName(cp.firstName, cp.lastName, FullName.Gender.ANY));
                if (!cp.rankId.isEmpty()) p.setRankId(cp.rankId);
                if (!cp.postId.isEmpty()) p.setPostId(cp.postId);
                if (!cp.factionId.isEmpty()) p.setFaction(cp.factionId);
                if (!cp.portrait.isEmpty()) p.setPortraitSprite(HumanPortraitBadgeController.unwrapOriginalPath(cp.portrait));
                if (!cp.importance.isEmpty()) {
                    try { p.setImportance(PersonImportance.valueOf(cp.importance)); } catch (RuntimeException ignored) {}
                }
                if (cp.hasValidRel && ContactsAndWorldProtocol.isValidPersonRel(cp.relToPlayer)
                        && p.getRelToPlayer() != null
                        && Math.abs(p.getRelToPlayer().getRel() - cp.relToPlayer) >= 0.0005f) {
                    p.getRelToPlayer().setRel(cp.relToPlayer);
                }
                for (String t : ContactsAndWorldProtocol.decodeTags(cp.tags)) {
                    p.addTag(t);
                }
                if (!cp.skills.isEmpty() && p.getStats() != null) {
                    for (Map.Entry<String, Float> sk : ContactsAndWorldProtocol.decodeSkills(cp.skills).entrySet()) {
                        p.getStats().setSkillLevel(sk.getKey(), sk.getValue().floatValue());
                    }
                }
                if (existing == null) {
                    dir.addPerson(p);
                    existing = dir.getEntryForPerson(cp.id);
                }
                if (existing != null) existing.setHidden(cp.hidden);
            }
            lastCommDirSig.put(marketId, signatureOf(captureCommDir(m)));
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying CommDirectory for " + marketId, e);
            return false;
        }
    }

    private void pollContacts(SectorAPI sector, MultiplayerSession session, String localId) {
        try {
            List<ContactRecord> list = captureContacts(sector);
            StringBuilder sb = new StringBuilder();
            for (ContactRecord c : list) {
                if (sb.length() > 0) sb.append('#');
                sb.append(c.signature());
            }
            String sig = sb.toString();
            if (!sig.equals(lastContactsSig)) {
                lastContactsSig = sig;
                session.send(ContactsAndWorldProtocol.buildContactMsg(
                        localId, ++seq, MultiplayerSession.localPlayerDisplayName(), list));
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling ContactIntel", e);
        }
    }

    private static List<ContactRecord> captureContacts(SectorAPI sector) {
        List<ContactRecord> out = new ArrayList<ContactRecord>();
        IntelManagerAPI im = sector == null ? null : sector.getIntelManager();
        if (im == null) return out;
        for (IntelInfoPlugin info : im.getIntel(ContactIntel.class)) {
            if (!(info instanceof ContactIntel)) continue;
            ContactIntel ci = (ContactIntel) info;
            PersonAPI p = ci.getPerson();
            if (p == null || p.getId() == null || p.getId().isEmpty()) continue;
            ContactRecord rec = new ContactRecord();
            rec.personId = p.getId();
            if (p.getName() != null) {
                rec.firstName = p.getName().getFirst() == null ? "" : p.getName().getFirst();
                rec.lastName = p.getName().getLast() == null ? "" : p.getName().getLast();
            }
            rec.rankId = p.getRankId() == null ? "" : p.getRankId();
            rec.postId = p.getPostId() == null ? "" : p.getPostId();
            rec.factionId = (p.getFaction() != null && p.getFaction().getId() != null) ? p.getFaction().getId() : "";
            rec.portrait = HumanPortraitBadgeController.originalPath(p) == null ? "" : HumanPortraitBadgeController.originalPath(p);
            rec.importance = p.getImportance() == null ? "" : p.getImportance().name();
            rec.relToPlayer = p.getRelToPlayer() != null ? p.getRelToPlayer().getRel() : 0f;
            if (p.getTags() != null && !p.getTags().isEmpty()) {
                List<String> tlist = new ArrayList<String>(p.getTags());
                Collections.sort(tlist);
                rec.tags = ContactsAndWorldProtocol.encodeTags(tlist);
            }
            SectorEntityToken loc = ci.getMapLocation(null);
            if (loc != null && loc.getMarket() != null && loc.getMarket().getId() != null) {
                rec.marketId = loc.getMarket().getId();
            }
            rec.state = ci.getState() == null ? "POTENTIAL" : ci.getState().name();
            out.add(rec);
        }
        return out;
    }

    private void pollPersonReputations(SectorAPI sector, MultiplayerSession session, String localId) {
        if (sector == null || session == null || !session.isHostSide()) return;
        try {
            Map<String, Float> current = collectAllPersonReputations(sector);
            Map<String, Float> changed = new LinkedHashMap<String, Float>();
            if (lastPersonRel.isEmpty()) {
                changed.putAll(current);
            } else {
                for (Map.Entry<String, Float> e : current.entrySet()) {
                    Float prev = lastPersonRel.get(e.getKey());
                    if (prev == null || Math.abs(e.getValue().floatValue() - prev.floatValue()) >= 0.0005f) {
                        changed.put(e.getKey(), e.getValue());
                    }
                }
            }
            lastPersonRel.clear();
            lastPersonRel.putAll(current);
            if (!changed.isEmpty()) {
                session.send(ContactsAndWorldProtocol.buildPersonRelSyncMsg(localId, ++seq, changed));
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error polling personal NPC reputations", e);
        }
    }

    private static Map<String, Float> collectAllPersonReputations(SectorAPI sector) {
        Map<String, Float> out = new LinkedHashMap<String, Float>();
        if (sector == null) return out;
        if (sector.getImportantPeople() != null && sector.getImportantPeople().getPeopleCopy() != null) {
            for (com.fs.starfarer.api.characters.ImportantPeopleAPI.PersonDataAPI pd : sector.getImportantPeople().getPeopleCopy()) {
                if (pd == null) continue;
                recordPersonRel(out, pd.getPerson());
            }
        }
        if (sector.getEconomy() != null && sector.getEconomy().getMarketsCopy() != null) {
            for (MarketAPI m : sector.getEconomy().getMarketsCopy()) {
                if (m == null || m.getCommDirectory() == null) continue;
                for (CommDirectoryEntryAPI entry : m.getCommDirectory().getEntriesCopy()) {
                    if (entry != null && entry.getEntryData() instanceof PersonAPI) {
                        recordPersonRel(out, (PersonAPI) entry.getEntryData());
                    }
                }
            }
        }
        if (sector.getIntelManager() != null) {
            for (IntelInfoPlugin info : sector.getIntelManager().getIntel(ContactIntel.class)) {
                if (info instanceof ContactIntel) {
                    recordPersonRel(out, ((ContactIntel) info).getPerson());
                }
            }
        }
        return out;
    }

    private static void recordPersonRel(Map<String, Float> out, PersonAPI p) {
        if (p == null || p.getId() == null || p.getId().trim().isEmpty() || p.getRelToPlayer() == null) return;
        float rel = p.getRelToPlayer().getRel();
        if (ContactsAndWorldProtocol.isValidPersonRel(rel)) {
            out.put(p.getId().trim(), Float.valueOf(rel));
        }
    }

    private void applyPersonRelSync(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg) {
        if (sector == null || session == null || msg == null) return;
        if (session.isHostSide()) {
            log.warn("Multiplayer [SECURITY]: Host rejected incoming PERSON_REL_SYNC from peer " + msg.get("origin", ""));
            return;
        }
        String origin = msg.get("origin", "");
        if (!MultiplayerSession.HOST_PEER_ID.equals(origin)) {
            log.warn("Multiplayer [SECURITY]: rejected PERSON_REL_SYNC from non-Host origin " + origin);
            return;
        }
        Map<String, Float> incoming = ContactsAndWorldProtocol.decodePersonRelSyncMsg(msg);
        if (incoming.isEmpty()) return;
        for (Map.Entry<String, Float> e : incoming.entrySet()) {
            String pid = e.getKey();
            Float rel = e.getValue();
            if (pid == null || pid.isEmpty() || rel == null || !ContactsAndWorldProtocol.isValidPersonRel(rel.floatValue())) {
                continue;
            }
            PersonAPI local = findLocalPersonById(sector, pid);
            if (local != null && local.getRelToPlayer() != null) {
                local.getRelToPlayer().setRel(rel.floatValue());
            }
        }
    }

    private static PersonAPI findLocalPersonById(SectorAPI sector, String personId) {
        if (sector == null || personId == null || personId.isEmpty()) return null;
        if (sector.getImportantPeople() != null) {
            PersonAPI p = sector.getImportantPeople().getPerson(personId);
            if (p != null) return p;
        }
        if (sector.getEconomy() != null && sector.getEconomy().getMarketsCopy() != null) {
            for (MarketAPI m : sector.getEconomy().getMarketsCopy()) {
                if (m == null || m.getCommDirectory() == null) continue;
                CommDirectoryEntryAPI entry = m.getCommDirectory().getEntryForPerson(personId);
                if (entry != null && entry.getEntryData() instanceof PersonAPI) {
                    return (PersonAPI) entry.getEntryData();
                }
            }
        }
        if (sector.getIntelManager() != null) {
            for (IntelInfoPlugin info : sector.getIntelManager().getIntel(ContactIntel.class)) {
                if (info instanceof ContactIntel) {
                    PersonAPI p = ((ContactIntel) info).getPerson();
                    if (p != null && personId.equals(p.getId())) return p;
                }
            }
        }
        return null;
    }

    private void applyContacts(SectorAPI sector, MultiplayerSession session, String origin, String byName, List<ContactRecord> incoming) {
        boolean allowRelMutation = session != null && !session.isHostSide()
                && MultiplayerSession.HOST_PEER_ID.equals(origin);
        if (sector == null || incoming == null || sector.getIntelManager() == null) return;
        IntelManagerAPI im = sector.getIntelManager();
        EconomyAPI econ = sector.getEconomy();
        try {
            Map<String, ContactIntel> existingById = new LinkedHashMap<String, ContactIntel>();
            for (IntelInfoPlugin info : im.getIntel(ContactIntel.class)) {
                if (info instanceof ContactIntel) {
                    ContactIntel ci = (ContactIntel) info;
                    if (ci.getPerson() != null && ci.getPerson().getId() != null) {
                        existingById.put(ci.getPerson().getId(), ci);
                    }
                }
            }
            for (ContactRecord rec : incoming) {
                if (rec == null || rec.personId.isEmpty()) continue;
                ContactIntel.ContactState targetState = ContactIntel.ContactState.POTENTIAL;
                try {
                    if (!rec.state.isEmpty()) targetState = ContactIntel.ContactState.valueOf(rec.state);
                } catch (RuntimeException ignored) {}

                MarketAPI market = (econ != null && !rec.marketId.isEmpty()) ? econ.getMarket(rec.marketId) : null;
                ContactIntel ci = existingById.get(rec.personId);
                boolean isNew = false;
                if (ci == null) {
                    if (targetState == ContactIntel.ContactState.LOST_CONTACT
                            || targetState == ContactIntel.ContactState.LOST_CONTACT_DECIV) {
                        continue;
                    }
                    PersonAPI p = findPersonInMarket(market, rec.personId);
                    if (p == null) {
                        p = Global.getFactory().createPerson();
                        p.setId(rec.personId);
                    }
                    applyPersonMeta(p, rec, allowRelMutation);
                    if (market != null) {
                        ci = new ContactIntel(p, market);
                        ci.setState(targetState);
                        ci.ensureIsAddedToMarket();
                        im.addIntel(ci, true);
                        isNew = true;
                    }
                } else {
                    PersonAPI p = ci.getPerson();
                    if (p != null) applyPersonMeta(p, rec, allowRelMutation);
                    ContactIntel.ContactState prevState = ci.getState();
                    if (prevState != targetState) {
                        ci.setState(targetState);
                        if (targetState == ContactIntel.ContactState.NON_PRIORITY
                                && prevState == ContactIntel.ContactState.POTENTIAL
                                && session != null && !byName.isEmpty()) {
                            session.addSystemChatLine(byName + " developed contact " + rec.displayName() + ".");
                        }
                    }
                }
                if (isNew && targetState != ContactIntel.ContactState.POTENTIAL && session != null && !byName.isEmpty()) {
                    session.addSystemChatLine(byName + " shared contact " + rec.displayName() + ".");
                }
            }
            // Re-capture signature so we never echo back
            List<ContactRecord> after = captureContacts(sector);
            StringBuilder sb = new StringBuilder();
            for (ContactRecord c : after) {
                if (sb.length() > 0) sb.append('#');
                sb.append(c.signature());
            }
            lastContactsSig = sb.toString();
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying ContactIntel sync", e);
        }
    }

    private static PersonAPI findPersonInMarket(MarketAPI market, String personId) {
        if (market == null || market.getCommDirectory() == null || personId == null) return null;
        CommDirectoryEntryAPI entry = market.getCommDirectory().getEntryForPerson(personId);
        if (entry != null && entry.getEntryData() instanceof PersonAPI) {
            return (PersonAPI) entry.getEntryData();
        }
        return null;
    }

    private static void applyPersonMeta(PersonAPI p, ContactRecord rec, boolean allowRelMutation) {
        p.setName(new FullName(rec.firstName, rec.lastName, FullName.Gender.ANY));
        if (!rec.rankId.isEmpty()) p.setRankId(rec.rankId);
        if (!rec.postId.isEmpty()) p.setPostId(rec.postId);
        if (!rec.factionId.isEmpty()) p.setFaction(rec.factionId);
        if (!rec.portrait.isEmpty()) p.setPortraitSprite(HumanPortraitBadgeController.unwrapOriginalPath(rec.portrait));
        if (!rec.importance.isEmpty()) {
            try { p.setImportance(PersonImportance.valueOf(rec.importance)); } catch (RuntimeException ignored) {}
        }
        if (allowRelMutation && rec.hasValidRel && ContactsAndWorldProtocol.isValidPersonRel(rec.relToPlayer)
                && p.getRelToPlayer() != null
                && Math.abs(p.getRelToPlayer().getRel() - rec.relToPlayer) >= 0.0005f) {
            p.getRelToPlayer().setRel(rec.relToPlayer);
        }
        for (String t : ContactsAndWorldProtocol.decodeTags(rec.tags)) {
            p.addTag(t);
        }
    }

    private void pollBarEvents(SectorAPI sector, MultiplayerSession session, String localId) {
        try {
            PortsideBarData bar = PortsideBarData.getInstance();
            if (bar == null || bar.getEvents() == null) return;
            Set<String> cur = new LinkedHashSet<String>();
            List<String> curList = new ArrayList<String>();
            for (PortsideBarEvent ev : bar.getEvents()) {
                if (ev != null && ev.getBarEventId() != null) {
                    cur.add(ev.getBarEventId());
                    curList.add(ev.getBarEventId());
                }
            }
            String myName = MultiplayerSession.localPlayerDisplayName();
            // Any event that disappeared locally was claimed/finished -> broadcast claimed=true + who claimed it!
            for (String prevId : new ArrayList<String>(lastSeenBarEventIds)) {
                if (!cur.contains(prevId) && !claimedBarEvents.contains(prevId)) {
                    markBarEventClaimed("", prevId, session);
                }
            }
            // Host also broadcasts authoritative per-market active bar event list so all players see the exact same bar encounters
            if (session.isHostSide() && sector != null && sector.getEconomy() != null) {
                Collections.sort(curList);
                StringBuilder allSig = new StringBuilder();
                for (String id : curList) {
                    if (allSig.length() > 0) allSig.append(',');
                    allSig.append(id);
                }
                String sigStr = allSig.toString();
                if (!sigStr.equals(lastBarOfferListSig.get("_global"))) {
                    lastBarOfferListSig.put("_global", sigStr);
                    session.send(ContactsAndWorldProtocol.buildBarEventMsg(localId, ++seq, "", "", false, "", curList));
                }
            }
            lastSeenBarEventIds.clear();
            lastSeenBarEventIds.addAll(cur);
        } catch (RuntimeException ignored) {}
    }

    private void applyBarEvent(SectorAPI sector, String marketId, String eventId, boolean claimed,
                               String claimedByName, List<String> activeEventIds) {
        if (claimed && eventId != null && !eventId.isEmpty()) {
            claimedBarEvents.add(eventId);
            String who = (claimedByName == null || claimedByName.trim().isEmpty()) ? "another player" : claimedByName.trim();
            claimedBarEventBy.put(eventId, who);
            removeBarEventById(eventId);
            applyLiveBarGraying(sector);
        }
        // Reconcile active bar event list from Host so everyone sees the same encounter pool
        if (activeEventIds != null && !activeEventIds.isEmpty()) {
            Set<String> allowed = new LinkedHashSet<String>(activeEventIds);
            try {
                PortsideBarData bar = PortsideBarData.getInstance();
                if (bar != null && bar.getEvents() != null) {
                    for (PortsideBarEvent ev : new ArrayList<PortsideBarEvent>(bar.getEvents())) {
                        if (ev == null || ev.getBarEventId() == null) continue;
                        if (!allowed.contains(ev.getBarEventId()) && claimedBarEvents.contains(ev.getBarEventId())) {
                            bar.removeEvent(ev);
                        }
                    }
                }
            } catch (RuntimeException ignored) {}
        }
    }

    /**
     * Live graying: if a teammate claims a bar offer while another player has the bar dialog open,
     * disable that option in-place via OptionPanelAPI.setEnabled(optionData, false) with a tooltip
     * naming who took it.
     */
    private void applyLiveBarGraying(SectorAPI sector) {
        if (sector == null || claimedBarEventBy.isEmpty()) return;
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null || !ui.isShowingDialog()) return;
            InteractionDialogAPI dialog = ui.getCurrentInteractionDialog();
            if (dialog == null) return;
            OptionPanelAPI opts = dialog.getOptionPanel();
            if (opts == null) return;
            List<?> saved = opts.getSavedOptionList();
            if (saved == null || saved.isEmpty()) return;
            for (Object optData : saved) {
                if (optData == null) continue;
                String matchedId = null;
                if (optData instanceof PortsideBarEvent) {
                    matchedId = ((PortsideBarEvent) optData).getBarEventId();
                } else {
                    String s = String.valueOf(optData);
                    if (claimedBarEventBy.containsKey(s)) matchedId = s;
                }
                if (matchedId != null && claimedBarEventBy.containsKey(matchedId)) {
                    String taker = claimedBarEventBy.get(matchedId);
                    opts.setEnabled(optData, false);
                    opts.setTooltip(optData, ContactsAndWorldProtocol.claimedBarTooltip(taker));
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** Public helper for tests or bar interactions to claim a bar event explicitly. */
    public void markBarEventClaimed(String marketId, String eventId, MultiplayerSession session) {
        if (eventId == null || eventId.isEmpty()) return;
        String myName = MultiplayerSession.localPlayerDisplayName();
        claimedBarEvents.add(eventId);
        claimedBarEventBy.put(eventId, myName);
        removeBarEventById(eventId);
        if (session != null && session.isLinked()) {
            session.send(ContactsAndWorldProtocol.buildBarEventMsg(session.getLocalPeerId(), ++seq, marketId, eventId, true, myName, null));
        }
    }

    private void pollColonyCrises(SectorAPI sector, MultiplayerSession session, String localId) {
        try {
            HostileActivityEventIntel ha = HostileActivityEventIntel.get();
            int prog = ha != null ? ha.getProgress() : 0;
            int maxP = ha != null ? ha.getMaxProgress() : 600;
            boolean active = ha != null && !ha.isEnding() && !ha.isEnded();
            String stage = active ? ("stage_" + (prog / 100)) : "none";
            StringBuilder causes = new StringBuilder();
            if (ha != null && ha.getFactors() != null) {
                for (EventFactor f : ha.getFactors()) {
                    if (f == null) continue;
                    if (causes.length() > 0) causes.append(';');
                    causes.append(f.getClass().getSimpleName()).append('=').append(f.getProgress(ha));
                }
            }
            String causesStr = causes.toString();
            String sig = prog + "|" + maxP + "|" + stage + "|" + active + "|" + causesStr;
            if (!sig.equals(lastCrisisSig)) {
                lastCrisisSig = sig;
                session.send(ContactsAndWorldProtocol.buildCrisisMsg(localId, ++seq, prog, maxP, stage, active, causesStr));
            }
        } catch (RuntimeException ignored) {}
    }

    private void applyCrisis(SectorAPI sector, int progress, int maxProgress, String stage, boolean active, String causes) {
        try {
            HostileActivityEventIntel ha = HostileActivityEventIntel.get();
            if (active) {
                if (ha == null) {
                    ha = new HostileActivityEventIntel();
                }
                if (ha.getProgress() != progress) {
                    ha.setProgress(progress);
                }
                try { ha.redoSetupIfNeeded(); } catch (RuntimeException ignored) {}
            } else if (ha != null && !ha.isEnding() && !ha.isEnded()) {
                ha.endImmediately();
            }
            lastCrisisSig = progress + "|" + maxProgress + "|" + stage + "|" + active + "|" + (causes == null ? "" : causes);
        } catch (RuntimeException ignored) {}
    }

    private void pollHostWorldManagers(SectorAPI sector, MultiplayerSession session, String localId) {
        try {
            IntelManagerAPI im = sector.getIntelManager();
            if (im == null) return;
            Set<String> seenKeys = new LinkedHashSet<String>();
            for (IntelInfoPlugin info : im.getIntel()) {
                if (info == null || info.isEnding() || info.isEnded()) continue;
                String kind = null;
                String key = null;
                String locId = "";
                String title = info.getSmallDescriptionTitle() == null ? "" : info.getSmallDescriptionTitle();
                int tier = 0;
                long payout = 0L;
                if (info instanceof PersonBountyIntel) {
                    PersonBountyIntel b = (PersonBountyIntel) info;
                    kind = "bounty";
                    key = "pb_" + (b.getPerson() != null && b.getPerson().getId() != null ? b.getPerson().getId() : Math.abs(title.hashCode()));
                    if (b.getMapLocation(null) != null && b.getMapLocation(null).getContainingLocation() != null) {
                        locId = LocalFleetState.locationId(b.getMapLocation(null).getContainingLocation());
                    }
                    payout = Math.round(b.getBountyCredits());
                } else if (info instanceof SystemBountyIntel) {
                    SystemBountyIntel b = (SystemBountyIntel) info;
                    kind = "bounty";
                    key = "sb_" + Math.abs(title.hashCode());
                    if (b.getLocation() != null) locId = LocalFleetState.locationId(b.getLocation());
                } else if (info instanceof PirateBaseIntel) {
                    PirateBaseIntel pb = (PirateBaseIntel) info;
                    kind = "pirate_base";
                    key = pb.getMarket() != null ? pb.getMarket().getId() : ("pir_" + Math.abs(title.hashCode()));
                    if (pb.getSystem() != null) locId = LocalFleetState.locationId(pb.getSystem());
                    tier = pb.getTier() != null ? pb.getTier().ordinal() : 0;
                } else if (info instanceof LuddicPathBaseIntel) {
                    LuddicPathBaseIntel lp = (LuddicPathBaseIntel) info;
                    kind = "pather_base";
                    key = lp.getMarket() != null ? lp.getMarket().getId() : ("lp_" + Math.abs(title.hashCode()));
                    if (lp.getSystem() != null) locId = LocalFleetState.locationId(lp.getSystem());
                }
                if (kind == null || key == null) continue;
                seenKeys.add(key);
                String sig = ContactsAndWorldProtocol.encodeWorldMgrSig(kind, locId, tier, payout, true);
                if (!sig.equals(syncedWorldManagers.get(key))) {
                    syncedWorldManagers.put(key, sig);
                    session.send(ContactsAndWorldProtocol.buildWorldMgrMsg(localId, ++seq, kind, key, locId, title, tier, payout, true));
                }
            }
            // Detect ended bases/bounties on Host and notify clients to clean them up
            for (Map.Entry<String, String> e : new ArrayList<Map.Entry<String, String>>(syncedWorldManagers.entrySet())) {
                if (!seenKeys.contains(e.getKey()) && e.getValue().endsWith("|1")) {
                    List<String> parts = ContactsAndWorldProtocol.decodeWorldMgrSig(e.getValue());
                    String kind = parts.size() > 0 ? parts.get(0) : "";
                    String locId = parts.size() > 1 ? parts.get(1) : "";
                    syncedWorldManagers.put(e.getKey(), ContactsAndWorldProtocol.encodeWorldMgrSig(kind, locId, 0, 0L, false));
                    session.send(ContactsAndWorldProtocol.buildWorldMgrMsg(localId, ++seq, kind, e.getKey(), locId, "", 0, 0L, false));
                }
            }
        } catch (RuntimeException ignored) {}
    }

    private void applyWorldMgrEntry(SectorAPI sector, MultiplayerMessage msg) {
        String key = msg.get("id", "");
        if (key.isEmpty()) return;
        String kind = msg.get("k", "");
        String locId = msg.get("loc", "");
        int tier = msg.getInt("tier", 0);
        long payout = msg.getLong("pay", 0L);
        boolean active = msg.getBool("act", true);
        String sig = ContactsAndWorldProtocol.encodeWorldMgrSig(kind, locId, tier, payout, active);
        syncedWorldManagers.put(key, sig);

        if (sector == null || locId.isEmpty()) return;
        StarSystemAPI sys = findStarSystem(sector, locId);
        if (sys == null) return;
        IntelManagerAPI im = sector.getIntelManager();
        try {
            if ("pirate_base".equals(kind)) {
                PirateBaseIntel existing = PirateBaseIntel.getIntelFor(sys);
                if (active && existing == null) {
                    PirateBaseIntel.PirateBaseTier[] tiers = PirateBaseIntel.PirateBaseTier.values();
                    PirateBaseIntel.PirateBaseTier t = tiers[Math.max(0, Math.min(tier, tiers.length - 1))];
                    PirateBaseIntel created = new PirateBaseIntel(sys, Factions.PIRATES, t);
                    if (im != null && !im.hasIntel(created)) im.addIntel(created, true);
                } else if (!active && existing != null && !existing.isEnding() && !existing.isEnded()) {
                    existing.endImmediately();
                }
            } else if ("pather_base".equals(kind)) {
                LuddicPathBaseIntel existing = LuddicPathBaseIntel.getIntelFor(sys);
                if (active && existing == null) {
                    LuddicPathBaseIntel created = new LuddicPathBaseIntel(sys, Factions.LUDDIC_PATH);
                    if (im != null && !im.hasIntel(created)) im.addIntel(created, true);
                } else if (!active && existing != null && !existing.isEnding() && !existing.isEnded()) {
                    existing.endImmediately();
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying world manager entry " + kind + " at " + locId, e);
        }
    }

    private static StarSystemAPI findStarSystem(SectorAPI sector, String locId) {
        if (sector == null || locId == null || locId.isEmpty()) return null;
        for (StarSystemAPI sys : sector.getStarSystems()) {
            if (sys != null && locId.equals(sys.getId())) return sys;
        }
        return null;
    }

    private void suppressClientOnlyManagers(SectorAPI sector) {
        if (sector == null) return;
        try {
            List<EveryFrameScript> scripts = new ArrayList<EveryFrameScript>(sector.getScripts());
            for (EveryFrameScript s : scripts) {
                if (s == null) continue;
                String cls = s.getClass().getSimpleName();
                if (HOST_ONLY_MANAGER_SCRIPTS.contains(cls) || cls.startsWith("SDF")) {
                    sector.removeScript(s);
                    suppressedClientScripts.add(s);
                }
            }
        } catch (RuntimeException ignored) {}
    }

    private void restoreSuppressedScripts(SectorAPI sector) {
        if (suppressedClientScripts.isEmpty()) return;
        if (sector != null) {
            for (EveryFrameScript s : suppressedClientScripts) {
                try {
                    if (!sector.hasScript(s.getClass())) sector.addScript(s);
                } catch (RuntimeException ignored) {}
            }
        }
        suppressedClientScripts.clear();
    }

    private static void removeBarEventById(String eventId) {
        try {
            PortsideBarData bar = PortsideBarData.getInstance();
            if (bar == null || bar.getEvents() == null) return;
            for (PortsideBarEvent ev : new ArrayList<PortsideBarEvent>(bar.getEvents())) {
                if (ev != null && eventId.equals(ev.getBarEventId())) {
                    bar.removeEvent(ev);
                }
            }
        } catch (RuntimeException ignored) {}
    }

    private static String signatureOf(List<CommPerson> list) {
        StringBuilder sb = new StringBuilder();
        for (CommPerson p : list) {
            if (sb.length() > 0) sb.append('#');
            sb.append(p.signature());
        }
        return sb.toString();
    }

    /** 0.10.0: Called on Host migration so the newly promoted Host resumes world managers cleanly without double-spawning. */
    private boolean guestManagersPausedOverride = false;
    public synchronized void setPausedForGuest(boolean paused) {
        this.guestManagersPausedOverride = paused;
    }
    public synchronized boolean isGuestManagersPausedOverride() { return guestManagersPausedOverride; }
}
