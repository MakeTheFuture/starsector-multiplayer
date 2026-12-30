package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.PlayerFactionProtocol;
import com.makethefuture.multiplayer.net.PlayerFactionProtocol.FreelanceAdmin;
import com.makethefuture.multiplayer.net.PlayerFactionProtocol.PlayerFactionSnapshot;
import com.makethefuture.multiplayer.net.PlayerFactionProtocol.ProdItem;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CharacterDataAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.FactionAPI;
import com.fs.starfarer.api.campaign.FactionDoctrineAPI;
import com.fs.starfarer.api.campaign.FactionProductionAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.characters.AdminData;
import com.fs.starfarer.api.characters.FullName;
import com.fs.starfarer.api.characters.MutableCharacterStatsAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.characters.SkillSpecAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.impl.campaign.ids.Factions;
import com.fs.starfarer.api.impl.campaign.intel.FactionCommissionIntel;
import com.fs.starfarer.api.loading.FighterWingSpecAPI;
import com.fs.starfarer.api.loading.HullModSpecAPI;
import com.fs.starfarer.api.loading.IndustrySpecAPI;
import com.fs.starfarer.api.loading.WeaponSpecAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * 0.10.0: Synchronizes:
 *  - Player Faction blueprints & learned hullmods (filtering out personal skill-granted hullmods),
 *    with plain-English faction-wide unlock notifications & chat logs
 *  - Priority ships, weapons, fighters & hullmods + Doctrine + Faction identity overrides (name, flag, crest)
 *  - Custom Production queue (ordering player pays locally; finished goods deliver to shared colony vault)
 *  - Faction Commissions (any player can accept/resign; each player receives their own monthly stipend)
 *  - Freelance Administrator pool (getCharacterData().getAdmins(), deduped by person ID)
 *  - Host-authoritative N x N AI-to-AI faction diplomacy matrix
 */
public final class PlayerFactionSyncController {
    private static final Logger log = Global.getLogger(PlayerFactionSyncController.class);
    private static final PlayerFactionSyncController INSTANCE = new PlayerFactionSyncController();
    public static PlayerFactionSyncController get() { return INSTANCE; }

    private static final float POLL_INTERVAL_S = 2.0f;

    private boolean wasLinked = false;
    private boolean saving = false;
    private float pollTimer = 0f;
    private long seq = 0L;
    private String lastPfSig = "";
    private String lastCommissionFactionId = null;
    private String lastAdminPoolSig = "";
    private Set<String> cachedSkillHullMods = null;
    private final Map<String, Float> lastAiReps = new LinkedHashMap<String, Float>();

    private PlayerFactionSyncController() {}

    public void beforeSave() { saving = true; }
    public void afterSave() { saving = false; }

    public void resetAll() {
        wasLinked = false;
        saving = false;
        pollTimer = 0f;
        lastPfSig = "";
        lastCommissionFactionId = null;
        lastAdminPoolSig = "";
        lastAiReps.clear();
    }

    public void triggerSnapshotForNewPeer() {
        lastPfSig = "";
        lastCommissionFactionId = null;
        lastAdminPoolSig = "";
        lastAiReps.clear();
        pollTimer = POLL_INTERVAL_S;
    }

    /** Dynamically collects all hullmod IDs unlocked by player skills (zero hardcoded vanilla IDs). */
    public Set<String> getSkillUnlockedHullMods() {
        if (cachedSkillHullMods != null) return cachedSkillHullMods;
        Set<String> set = new LinkedHashSet<String>();
        try {
            if (Global.getSettings() != null && Global.getSettings().getSkillIds() != null) {
                for (String skillId : Global.getSettings().getSkillIds()) {
                    SkillSpecAPI spec = Global.getSettings().getSkillSpec(skillId);
                    if (spec != null && spec.getAllHullmodUnlocks() != null) {
                        set.addAll(spec.getAllHullmodUnlocks());
                    }
                }
            }
        } catch (RuntimeException ignored) {}
        cachedSkillHullMods = set;
        return cachedSkillHullMods;
    }

    public void advance(float amount, MultiplayerSession session) {
        if (saving || session == null) return;
        SectorAPI sector = Global.getSector();
        if (sector == null) return;

        boolean linked = session.isLinked();
        if (!linked) {
            session.drainPlayerFactionUpdates();
            if (wasLinked) resetAll();
            return;
        }

        if (!wasLinked) {
            wasLinked = true;
            pollTimer = POLL_INTERVAL_S;
            // Seed current commission without broadcasting a spurious join change
            String curComm = Misc.getCommissionFactionId();
            lastCommissionFactionId = curComm == null ? "" : curComm;
        }

        String localId = session.getLocalPeerId();
        for (MultiplayerMessage msg : session.drainPlayerFactionUpdates()) {
            if (msg == null) continue;
            if (localId.equals(msg.get("origin", ""))) continue;
            if (PlayerFactionProtocol.PF_SYNC.equals(msg.type)) {
                applyPlayerFaction(sector, session, PlayerFactionProtocol.decodePlayerFactionMsg(msg));
            } else if (PlayerFactionProtocol.AI_REP_SYNC.equals(msg.type)) {
                applyAiReps(sector, PlayerFactionProtocol.decodeAiRepMsg(msg));
            } else if (PlayerFactionProtocol.COMMISSION_SYNC.equals(msg.type)) {
                applyCommission(sector, session, msg.get("fid", ""), msg.get("fname", ""), msg.get("by", ""));
            } else if (PlayerFactionProtocol.ADMIN_POOL_SYNC.equals(msg.type)) {
                applyAdminPool(sector, PlayerFactionProtocol.decodeAdminPoolMsg(msg));
            }
        }

        if (!SessionAuthorityPolicy.canLocalPlayerMutateWorld(true, session.isLocalSpectator())) return;

        float dt = amount > 0f ? Math.min(amount, 0.5f) : 0.05f;
        pollTimer += dt;
        if (pollTimer < POLL_INTERVAL_S) return;
        pollTimer = 0f;

        String myName = MultiplayerSession.localPlayerDisplayName();

        // 1. Player Faction Blueprints (monotonic union, skill hullmods filtered), Priority, Doctrine, Identity, Custom Production
        try {
            PlayerFactionSnapshot snap = capturePlayerFaction(sector);
            if (snap != null) {
                snap.byName = myName;
                String sig = snap.signature();
                if (!sig.equals(lastPfSig)) {
                    lastPfSig = sig;
                    session.send(PlayerFactionProtocol.buildPlayerFactionMsg(localId, ++seq, snap));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error syncing player faction state", e);
        }

        // 2. Faction Commission (any player may accept/resign; each player keeps their own stipend)
        try {
            String curComm = Misc.getCommissionFactionId();
            if (curComm == null) curComm = "";
            if (lastCommissionFactionId != null && !curComm.equals(lastCommissionFactionId)) {
                String oldComm = lastCommissionFactionId;
                lastCommissionFactionId = curComm;
                String fname = "";
                if (!curComm.isEmpty() && sector.getFaction(curComm) != null) {
                    fname = sector.getFaction(curComm).getDisplayName();
                } else if (!oldComm.isEmpty() && sector.getFaction(oldComm) != null) {
                    fname = sector.getFaction(oldComm).getDisplayName();
                }
                session.send(PlayerFactionProtocol.buildCommissionMsg(localId, ++seq, curComm, fname, myName));
                String line = curComm.isEmpty()
                        ? (myName + " resigned the " + (fname.isEmpty() ? "faction" : fname) + " commission.")
                        : (myName + " accepted a commission with " + (fname.isEmpty() ? curComm : fname) + ".");
                session.addSystemChatLine(line);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error syncing faction commission", e);
        }

        // 3. Freelance Administrator Pool (getCharacterData().getAdmins(), deduped by person ID)
        try {
            List<FreelanceAdmin> admins = captureAdminPool(sector);
            String sig = adminPoolSignature(admins);
            if (!sig.equals(lastAdminPoolSig)) {
                boolean hadPrev = !lastAdminPoolSig.isEmpty();
                lastAdminPoolSig = sig;
                session.send(PlayerFactionProtocol.buildAdminPoolMsg(localId, ++seq, admins));
                // If an admin was just hired locally, immediately sync the current market's CommDirectory
                if (hadPrev && sector.getPlayerFleet() != null) {
                    MarketAPI nearby = Misc.findNearestLocalMarket(sector.getPlayerFleet(), 600f, null);
                    if (nearby != null) {
                        ContactsAndWorldManagersController.get().syncMarketCommDirNow(nearby, session);
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error syncing freelance admin pool", e);
        }

        // 4. Host-authoritative AI-to-AI Faction Diplomacy Matrix (wars, hostilities, peace)
        if (session.isHostSide()) {
            try {
                Map<String, Float> cur = captureAiReps(sector);
                Map<String, Float> diffs = new LinkedHashMap<String, Float>();
                for (Map.Entry<String, Float> e : cur.entrySet()) {
                    Float prev = lastAiReps.get(e.getKey());
                    if (prev == null || Math.abs(prev.floatValue() - e.getValue().floatValue()) >= 0.005f) {
                        diffs.put(e.getKey(), e.getValue());
                        lastAiReps.put(e.getKey(), e.getValue());
                    }
                }
                if (!diffs.isEmpty()) {
                    session.send(PlayerFactionProtocol.buildAiRepMsg(localId, ++seq, diffs));
                }
            } catch (RuntimeException e) {
                log.warn("Multiplayer: error syncing AI-to-AI faction diplomacy", e);
            }
        }
    }

    private PlayerFactionSnapshot capturePlayerFaction(SectorAPI sector) {
        FactionAPI pf = sector.getPlayerFaction();
        if (pf == null) return null;
        PlayerFactionSnapshot s = new PlayerFactionSnapshot();
        if (pf.getKnownShips() != null) s.knownShips.addAll(pf.getKnownShips());
        if (pf.getKnownWeapons() != null) s.knownWeapons.addAll(pf.getKnownWeapons());
        if (pf.getKnownFighters() != null) s.knownFighters.addAll(pf.getKnownFighters());
        // Faction availability includes personal skill unlocks, which must not leak onto teammates.
        if (pf.getKnownHullMods() != null) {
            s.knownHullMods.addAll(PlayerFactionProtocol.filterSyncableHullMods(pf.getKnownHullMods(), getSkillUnlockedHullMods()));
        }
        // Character data stores permanently learned hullmods separately from skill unlocks.
        // Share these even when the same hullmod (such as Heavy Armor) can also be unlocked by a skill.
        CharacterDataAPI character = sector.getCharacterData();
        if (character != null && character.getHullMods() != null) {
            s.knownHullMods.addAll(PlayerFactionProtocol.filterSyncableHullMods(
                    character.getHullMods(), Collections.<String>emptySet()));
        }
        if (pf.getKnownIndustries() != null) s.knownIndustries.addAll(pf.getKnownIndustries());
        if (pf.getPriorityShips() != null) s.priorityShips.addAll(pf.getPriorityShips());
        if (pf.getPriorityWeapons() != null) s.priorityWeapons.addAll(pf.getPriorityWeapons());
        if (pf.getPriorityFighters() != null) s.priorityFighters.addAll(pf.getPriorityFighters());
        if (pf.getPriorityHullMods() != null) s.priorityHullMods.addAll(pf.getPriorityHullMods());

        // Faction Identity Overrides (name, flag, crest)
        s.displayNameOverride = pf.getDisplayNameOverride() == null ? "" : pf.getDisplayNameOverride();
        s.displayNameWithArticleOverride = pf.getDisplayNameWithArticleOverride() == null ? "" : pf.getDisplayNameWithArticleOverride();
        s.factionLogoOverride = pf.getFactionLogoOverride() == null ? "" : pf.getFactionLogoOverride();
        s.factionCrestOverride = pf.getFactionCrestOverride() == null ? "" : pf.getFactionCrestOverride();

        FactionDoctrineAPI doc = pf.getDoctrine();
        if (doc != null) {
            s.warships = doc.getWarships();
            s.carriers = doc.getCarriers();
            s.phaseShips = doc.getPhaseShips();
            s.officerQuality = doc.getOfficerQuality();
            s.shipQuality = doc.getShipQuality();
            s.numShips = doc.getNumShips();
            s.shipSize = doc.getShipSize();
            s.aggression = doc.getAggression();
            s.fleets = doc.getFleets();
        }

        FactionProductionAPI prod = pf.getProduction();
        if (prod != null) {
            MarketAPI gp = prod.getGatheringPoint();
            s.gatheringMarketId = (gp != null && gp.getId() != null) ? gp.getId() : "";
            s.accruedProduction = prod.getAccruedProduction();
            if (prod.getCurrent() != null) {
                for (FactionProductionAPI.ItemInProductionAPI item : prod.getCurrent()) {
                    if (item == null || item.getSpecId() == null || item.getQuantity() <= 0) continue;
                    String type = item.getType() == null ? "SHIP" : item.getType().name();
                    s.productionQueue.add(new ProdItem(type, item.getSpecId(), item.getQuantity()));
                }
            }
        }
        return s;
    }

    private void applyPlayerFaction(SectorAPI sector, MultiplayerSession session, PlayerFactionSnapshot s) {
        if (sector == null || s == null) return;
        FactionAPI pf = sector.getPlayerFaction();
        if (pf == null) return;
        try {
            boolean notifyUnlocks = !lastPfSig.isEmpty(); // suppress spam on initial link snapshot
            String actor = s.byName == null ? "" : s.byName;

            // Monotonic blueprint union (neither player ever loses a learned blueprint!)
            for (String id : s.knownShips) {
                if (!pf.knowsShip(id)) {
                    pf.addKnownShip(id, true);
                    if (notifyUnlocks) notifyBlueprintUnlock(sector, session, actor, resolveShipName(id), false);
                }
            }
            for (String id : s.knownWeapons) {
                if (!pf.knowsWeapon(id)) {
                    pf.addKnownWeapon(id, true);
                    if (notifyUnlocks) notifyBlueprintUnlock(sector, session, actor, resolveWeaponName(id), false);
                }
            }
            for (String id : s.knownFighters) {
                if (!pf.knowsFighter(id)) {
                    pf.addKnownFighter(id, true);
                    if (notifyUnlocks) notifyBlueprintUnlock(sector, session, actor, resolveFighterName(id), false);
                }
            }
            // Senders already exclude skill-only unlocks; retain permanently learned hullmods
            // that overlap with skill unlocks.
            CharacterDataAPI cd = sector.getCharacterData();
            Set<String> safeHullMods = PlayerFactionProtocol.filterSyncableHullMods(
                    s.knownHullMods, Collections.<String>emptySet());
            List<String> learnedHullMods = new ArrayList<String>();
            for (String id : safeHullMods) {
                boolean newlyLearned = false;
                if (!pf.knowsHullMod(id)) {
                    pf.addKnownHullMod(id);
                    newlyLearned = true;
                }
                if (cd != null) {
                    // knowsHullMod() also returns true for personal skill unlocks. Persist the
                    // shared unlock so it remains available if the receiver removes that skill.
                    Set<String> stored = cd.getHullMods();
                    boolean missing = stored != null ? !stored.contains(id) : !cd.knowsHullMod(id);
                    if (missing) {
                        cd.addHullMod(id);
                        newlyLearned = true;
                    }
                }
                if (newlyLearned) {
                    learnedHullMods.add(id);
                    if (notifyUnlocks) notifyBlueprintUnlock(sector, session, actor, resolveHullModName(id), true);
                }
            }
            if (!learnedHullMods.isEmpty()) {
                log.info("Multiplayer: received learned hullmods from " + actor + ": " + learnedHullMods);
                try {
                    CampaignUIAPI ui = sector.getCampaignUI();
                    if (ui != null && ui.getCurrentCoreTab() == CoreUITabId.REFIT
                            && !VanillaScreenRefreshBridge.refreshOpenSurface(ui, SharedScreenSyncProtocol.Surface.REFIT)) {
                        log.warn("Multiplayer: could not refresh open Refit screen after receiving learned hullmods");
                    }
                } catch (RuntimeException e) {
                    log.warn("Multiplayer: error refreshing Refit screen after receiving learned hullmods", e);
                }
            }
            for (String id : s.knownIndustries) {
                if (!pf.knowsIndustry(id)) {
                    pf.addKnownIndustry(id);
                    if (notifyUnlocks) notifyBlueprintUnlock(sector, session, actor, resolveIndustryName(id), false);
                }
            }

            // Priority sets (ships, weapons, fighters, hullmods)
            syncPriorityShips(pf, s.priorityShips);
            syncPriorityWeapons(pf, s.priorityWeapons);
            syncPriorityFighters(pf, s.priorityFighters);
            syncPriorityHullMods(pf, s.priorityHullMods);

            // Faction Identity Overrides (name, flag, crest)
            if (!s.displayNameOverride.isEmpty() && !s.displayNameOverride.equals(pf.getDisplayNameOverride())) {
                pf.setDisplayNameOverride(s.displayNameOverride);
            }
            if (!s.displayNameWithArticleOverride.isEmpty() && !s.displayNameWithArticleOverride.equals(pf.getDisplayNameWithArticleOverride())) {
                pf.setDisplayNameWithArticleOverride(s.displayNameWithArticleOverride);
            }
            if (!s.factionLogoOverride.isEmpty() && !s.factionLogoOverride.equals(pf.getFactionLogoOverride())) {
                pf.setFactionLogoOverride(s.factionLogoOverride);
            }
            if (!s.factionCrestOverride.isEmpty() && !s.factionCrestOverride.equals(pf.getFactionCrestOverride())) {
                pf.setFactionCrestOverride(s.factionCrestOverride);
            }

            // Doctrine
            FactionDoctrineAPI doc = pf.getDoctrine();
            if (doc != null) {
                doc.setWarships(s.warships);
                doc.setCarriers(s.carriers);
                doc.setPhaseShips(s.phaseShips);
                doc.setOfficerQuality(s.officerQuality);
                doc.setShipQuality(s.shipQuality);
                doc.setNumShips(s.numShips);
                doc.setShipSize(s.shipSize);
                doc.setAggression(s.aggression);
                doc.setFleets(s.fleets);
            }

            // Custom Production queue (ordering player paid locally; mirror queue without charging remote players)
            FactionProductionAPI prod = pf.getProduction();
            if (prod != null) {
                if (!s.gatheringMarketId.isEmpty() && sector.getEconomy() != null) {
                    MarketAPI gp = sector.getEconomy().getMarket(s.gatheringMarketId);
                    if (gp != null) prod.setGatheringPoint(gp);
                }
                prod.setAccruedProduction(s.accruedProduction);
                prod.clear();
                for (ProdItem item : s.productionQueue) {
                    try {
                        FactionProductionAPI.ProductionItemType t = FactionProductionAPI.ProductionItemType.valueOf(item.type);
                        prod.addItem(t, item.specId, item.qty);
                    } catch (RuntimeException ignored) {}
                }
            }

            PlayerFactionSnapshot after = capturePlayerFaction(sector);
            if (after != null) lastPfSig = after.signature();
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying player faction snapshot", e);
        }
    }

    private static void notifyBlueprintUnlock(SectorAPI sector, MultiplayerSession session,
                                              String playerName, String itemName, boolean hullmod) {
        String line = PlayerFactionProtocol.formatBlueprintUnlockMessage(playerName, itemName, hullmod);
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        MultiplayerChatUI.recordSystemNotice(line);
        if (ui != null) ui.addMessage(line, Misc.getPositiveHighlightColor());
        if (session != null) session.addSystemChatLine(line);
    }

    private void applyCommission(SectorAPI sector, MultiplayerSession session,
                                 String targetFactionId, String factionName, String byName) {
        try {
            String curComm = Misc.getCommissionFactionId();
            if (curComm == null) curComm = "";
            String want = targetFactionId == null ? "" : targetFactionId;
            if (curComm.equals(want)) return;

            // End existing commission if different
            if (!curComm.isEmpty()) {
                FactionCommissionIntel existing = Misc.getCommissionIntel();
                if (existing != null) {
                    existing.endMission();
                }
            }
            // Accept new commission (each player runs their own FactionCommissionIntel -> per-player stipend!)
            if (!want.isEmpty()) {
                FactionAPI f = sector.getFaction(want);
                if (f != null) {
                    FactionCommissionIntel intel = new FactionCommissionIntel(f);
                    intel.missionAccepted();
                }
            }
            lastCommissionFactionId = want;
            String who = (byName == null || byName.trim().isEmpty()) ? "A player" : byName.trim();
            String fname = (factionName == null || factionName.trim().isEmpty()) ? want : factionName.trim();
            String line = want.isEmpty()
                    ? (who + " resigned the " + (fname.isEmpty() ? "faction" : fname) + " commission.")
                    : (who + " accepted a commission with " + fname + ".");
            CampaignUIAPI ui = sector.getCampaignUI();
            MultiplayerChatUI.recordSystemNotice(line);
            if (ui != null) ui.addMessage(line, Misc.getHighlightColor());
            if (session != null) session.addSystemChatLine(line);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying faction commission sync", e);
        }
    }

    private static List<FreelanceAdmin> captureAdminPool(SectorAPI sector) {
        List<FreelanceAdmin> out = new ArrayList<FreelanceAdmin>();
        CharacterDataAPI cd = sector == null ? null : sector.getCharacterData();
        if (cd == null || cd.getAdmins() == null) return out;
        Set<String> seen = new LinkedHashSet<String>();
        for (AdminData ad : cd.getAdmins()) {
            if (ad == null || ad.getPerson() == null) continue;
            PersonAPI p = ad.getPerson();
            if (p.isPlayer() || p.getId() == null || p.getId().isEmpty()) continue;
            if (!seen.add(p.getId())) continue;
            FreelanceAdmin fa = new FreelanceAdmin();
            fa.id = p.getId();
            if (p.getName() != null) {
                fa.firstName = p.getName().getFirst() == null ? "" : p.getName().getFirst();
                fa.lastName = p.getName().getLast() == null ? "" : p.getName().getLast();
            }
            fa.portrait = HumanPortraitBadgeController.originalPath(p) == null ? "" : HumanPortraitBadgeController.originalPath(p);
            fa.marketId = (ad.getMarket() != null && ad.getMarket().getId() != null) ? ad.getMarket().getId() : "";
            if (p.getStats() != null && p.getStats().getSkillsCopy() != null) {
                Map<String, Integer> skillsMap = new LinkedHashMap<String, Integer>();
                for (MutableCharacterStatsAPI.SkillLevelAPI sl : p.getStats().getSkillsCopy()) {
                    if (sl != null && sl.getSkill() != null && sl.getLevel() > 0f) {
                        skillsMap.put(sl.getSkill().getId(), Integer.valueOf((int) sl.getLevel()));
                    }
                }
                fa.skills = PlayerFactionProtocol.encodeAdminSkills(skillsMap);
            }
            out.add(fa);
        }
        return out;
    }

    private void applyAdminPool(SectorAPI sector, List<FreelanceAdmin> desired) {
        CharacterDataAPI cd = sector == null ? null : sector.getCharacterData();
        if (cd == null || cd.getAdmins() == null || desired == null) return;
        try {
            Map<String, FreelanceAdmin> wantById = new LinkedHashMap<String, FreelanceAdmin>();
            for (FreelanceAdmin fa : desired) {
                if (fa != null && !fa.id.isEmpty()) wantById.put(fa.id, fa);
            }
            Map<String, AdminData> existingById = new LinkedHashMap<String, AdminData>();
            for (AdminData ad : new ArrayList<AdminData>(cd.getAdmins())) {
                if (ad == null || ad.getPerson() == null || ad.getPerson().getId() == null) continue;
                String id = ad.getPerson().getId();
                if (!wantById.containsKey(id)) {
                    cd.removeAdmin(ad.getPerson());
                } else {
                    existingById.put(id, ad);
                }
            }
            for (FreelanceAdmin fa : wantById.values()) {
                AdminData existing = existingById.get(fa.id);
                PersonAPI p = existing != null ? existing.getPerson() : Global.getFactory().createPerson();
                if (existing == null) p.setId(fa.id);
                p.setName(new FullName(fa.firstName, fa.lastName, FullName.Gender.ANY));
                if (!fa.portrait.isEmpty()) p.setPortraitSprite(HumanPortraitBadgeController.unwrapOriginalPath(fa.portrait));
                if (!fa.skills.isEmpty() && p.getStats() != null) {
                    for (Map.Entry<String, Float> sk : PlayerFactionProtocol.decodeAdminSkills(fa.skills).entrySet()) {
                        p.getStats().setSkillLevel(sk.getKey(), sk.getValue().floatValue());
                    }
                }
                if (existing == null) {
                    cd.addAdmin(p);
                }
            }
            lastAdminPoolSig = adminPoolSignature(captureAdminPool(sector));
        } catch (RuntimeException e) {
            log.warn("Multiplayer: error applying freelance admin pool", e);
        }
    }

    private static String adminPoolSignature(List<FreelanceAdmin> list) {
        StringBuilder sb = new StringBuilder();
        for (FreelanceAdmin a : list) {
            if (sb.length() > 0) sb.append('#');
            sb.append(a.signature());
        }
        return sb.toString();
    }

    private static void syncPriorityShips(FactionAPI pf, Set<String> want) {
        Set<String> cur = pf.getPriorityShips();
        if (cur == null || want == null) return;
        for (String id : new ArrayList<String>(cur)) if (!want.contains(id)) pf.removePriorityShip(id);
        for (String id : want) if (!cur.contains(id)) pf.addPriorityShip(id);
    }

    private static void syncPriorityWeapons(FactionAPI pf, Set<String> want) {
        Set<String> cur = pf.getPriorityWeapons();
        if (cur == null || want == null) return;
        for (String id : new ArrayList<String>(cur)) if (!want.contains(id)) pf.removePriorityWeapon(id);
        for (String id : want) if (!cur.contains(id)) pf.addPriorityWeapon(id);
    }

    private static void syncPriorityFighters(FactionAPI pf, Set<String> want) {
        Set<String> cur = pf.getPriorityFighters();
        if (cur == null || want == null) return;
        for (String id : new ArrayList<String>(cur)) if (!want.contains(id)) pf.removePriorityFighter(id);
        for (String id : want) if (!cur.contains(id)) pf.addPriorityFighter(id);
    }

    private static void syncPriorityHullMods(FactionAPI pf, Set<String> want) {
        Set<String> cur = pf.getPriorityHullMods();
        if (cur == null || want == null) return;
        for (String id : new ArrayList<String>(cur)) if (!want.contains(id)) pf.removePriorityHullMod(id);
        for (String id : want) if (!cur.contains(id)) pf.addPriorityHullMod(id);
    }

    private static String resolveShipName(String id) {
        try { ShipHullSpecAPI s = Global.getSettings().getHullSpec(id); return s != null ? s.getHullName() : id; } catch (RuntimeException e) { return id; }
    }
    private static String resolveWeaponName(String id) {
        try { WeaponSpecAPI s = Global.getSettings().getWeaponSpec(id); return s != null ? s.getWeaponName() : id; } catch (RuntimeException e) { return id; }
    }
    private static String resolveFighterName(String id) {
        try { FighterWingSpecAPI s = Global.getSettings().getFighterWingSpec(id); return s != null ? s.getWingName() : id; } catch (RuntimeException e) { return id; }
    }
    private static String resolveHullModName(String id) {
        try { HullModSpecAPI s = Global.getSettings().getHullModSpec(id); return s != null ? s.getDisplayName() : id; } catch (RuntimeException e) { return id; }
    }
    private static String resolveIndustryName(String id) {
        try { IndustrySpecAPI s = Global.getSettings().getIndustrySpec(id); return s != null ? s.getName() : id; } catch (RuntimeException e) { return id; }
    }

    private static Map<String, Float> captureAiReps(SectorAPI sector) {
        Map<String, Float> out = new LinkedHashMap<String, Float>();
        List<FactionAPI> factions = sector.getAllFactions();
        if (factions == null) return out;
        List<String> ids = new ArrayList<String>();
        for (FactionAPI f : factions) {
            if (f == null || f.getId() == null) continue;
            if (Factions.PLAYER.equals(f.getId()) || Factions.NEUTRAL.equals(f.getId())) continue;
            ids.add(f.getId());
        }
        Collections.sort(ids);
        for (int i = 0; i < ids.size(); i++) {
            FactionAPI f1 = sector.getFaction(ids.get(i));
            if (f1 == null) continue;
            for (int j = i + 1; j < ids.size(); j++) {
                String id2 = ids.get(j);
                float rel = f1.getRelationship(id2);
                out.put(ids.get(i) + ">" + id2, Float.valueOf(rel));
            }
        }
        return out;
    }

    private void applyAiReps(SectorAPI sector, Map<String, Float> pairs) {
        if (sector == null || pairs == null) return;
        for (Map.Entry<String, Float> e : pairs.entrySet()) {
            int sep = e.getKey().indexOf('>');
            if (sep <= 0) continue;
            String id1 = e.getKey().substring(0, sep);
            String id2 = e.getKey().substring(sep + 1);
            FactionAPI f1 = sector.getFaction(id1);
            if (f1 == null) continue;
            float target = e.getValue().floatValue();
            if (Math.abs(f1.getRelationship(id2) - target) >= 0.005f) {
                f1.setRelationship(id2, target);
            }
            lastAiReps.put(e.getKey(), e.getValue());
        }
    }
}
