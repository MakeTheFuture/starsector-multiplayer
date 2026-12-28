package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.CargoAPI.CargoItemType;
import com.fs.starfarer.api.campaign.CargoStackAPI;
import com.fs.starfarer.api.campaign.FleetDataAPI;
import com.fs.starfarer.api.campaign.PlayerMarketTransaction;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SpecialItemData;
import com.fs.starfarer.api.campaign.SubmarketPlugin;
import com.fs.starfarer.api.campaign.econ.MarketAPI;
import com.fs.starfarer.api.campaign.econ.SubmarketAPI;
import com.fs.starfarer.api.combat.ShipHullSpecAPI;
import com.fs.starfarer.api.combat.ShipVariantAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.fleet.FleetMemberType;
import com.fs.starfarer.api.fleet.RepairTrackerAPI;
import com.fs.starfarer.api.impl.campaign.submarkets.BaseSubmarketPlugin;
import com.fs.starfarer.api.impl.campaign.submarkets.StoragePlugin;
import com.fs.starfarer.api.loading.VariantSource;
import com.fs.starfarer.api.loading.WeaponGroupSpec;
import com.fs.starfarer.api.loading.WeaponGroupType;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.CargoDelta;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.MarketTxEvent;
import com.makethefuture.multiplayer.net.MarketEconomyProtocol.ShipDelta;
import com.makethefuture.multiplayer.net.MarketStockProtocol;
import com.makethefuture.multiplayer.net.MarketStockProtocol.Snapshot;
import com.makethefuture.multiplayer.net.MultiplayerMessage;

/**
 * Host-authoritative stock for shared trade submarkets. Storage, colony vaults and
 * player-to-player trade submarkets retain their separate synchronization paths.
 */
final class MarketStockSync {
    private static final Logger log = Global.getLogger(MarketStockSync.class);
    private static final int MAX_TRACKED_MARKETS = 64;
    private static final float POLL_S = 1.0f;

    private long revision;
    private float timer;
    private final Set<String> tracked = new LinkedHashSet<String>();
    private final Set<String> queuedRequests = new LinkedHashSet<String>();
    private final Map<String, String> hostContent = new LinkedHashMap<String, String>();
    private final Map<String, Long> hostAcks = new LinkedHashMap<String, Long>();
    private final Map<String, Snapshot> guestSnapshots = new LinkedHashMap<String, Snapshot>();
    private final Map<String, Long> guestPending = new LinkedHashMap<String, Long>();
    private final MarketStockProtocol.Assembler assembler = new MarketStockProtocol.Assembler();
    private long lastWarning;

    void reset() {
        // Revisions remain increasing across reconnects within this game process.
        timer = 0f;
        tracked.clear();
        queuedRequests.clear();
        hostContent.clear();
        hostAcks.clear();
        guestSnapshots.clear();
        guestPending.clear();
        assembler.clear();
    }

    static boolean isShared(SectorAPI sector, MarketAPI market, SubmarketAPI sub) {
        if (sector == null || sector.getEconomy() == null || market == null || sub == null) return false;
        if (!MarketStockProtocol.validId(market.getId()) || !MarketStockProtocol.validId(sub.getSpecId())) return false;
        if (sector.getEconomy().getMarket(market.getId()) != market) return false;
        if (market.getSubmarket(sub.getSpecId()) != sub) return false;
        if (MarketEconomyProtocol.isPrivateSubmarket(sub.getSpecId())) return false;
        SubmarketPlugin p = sub.getPlugin();
        return !(p instanceof StoragePlugin) && (p == null || !p.isFreeTransfer());
    }

    static boolean isShared(SectorAPI sector, String marketId, String submarketId) {
        if (sector == null || sector.getEconomy() == null || marketId == null || submarketId == null) return false;
        MarketAPI m = sector.getEconomy().getMarket(marketId);
        return m != null && isShared(sector, m, m.getSubmarket(submarketId));
    }

    /** Legacy world-state stock messages remain only for shared colony vaults and other free-transfer storage. */
    static boolean excludesLegacy(SectorAPI sector, MarketAPI market, SubmarketAPI sub) {
        if (isShared(sector, market, sub)) return true;
        return isPrivateStorage(market, sub);
    }

    static boolean excludesLegacy(SectorAPI sector, String marketId, String submarketId) {
        if (sector == null || sector.getEconomy() == null || marketId == null || submarketId == null) return false;
        MarketAPI m = sector.getEconomy().getMarket(marketId);
        return m != null && excludesLegacy(sector, m, m.getSubmarket(submarketId));
    }

    private static boolean isPrivateStorage(MarketAPI market, SubmarketAPI sub) {
        if (market == null || sub == null) return false;
        boolean storage = MarketEconomyProtocol.isPrivateSubmarket(sub.getSpecId())
                || sub.getPlugin() instanceof StoragePlugin;
        if (!storage) return false;
        return !MarketEconomyProtocol.isSharedVaultSubmarket(sub.getSpecId(), market.isPlayerOwned());
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private void warn(String message, RuntimeException e) {
        long now = System.currentTimeMillis();
        if (now - lastWarning >= 5000L) {
            lastWarning = now;
            log.warn("Multiplayer [SECURITY]: " + message + (e == null ? "" : ": " + e.getMessage()));
        }
    }

    private void track(String marketId) {
        tracked.remove(marketId);
        tracked.add(marketId);
        while (tracked.size() > MAX_TRACKED_MARKETS) {
            Iterator<String> it = tracked.iterator();
            String old = it.next();
            it.remove();
            String prefix = old.length() + ":" + old;
            hostContent.keySet().removeIf(k -> k.startsWith(prefix));
            guestSnapshots.keySet().removeIf(k -> k.startsWith(prefix));
        }
    }

    void opened(SectorAPI sector, MultiplayerSession session, MarketAPI market) {
        if (sector == null || market == null || sector.getEconomy() == null) return;
        if (sector.getEconomy().getMarket(market.getId()) != market) return;
        boolean any = false;
        List<SubmarketAPI> subs = market.getSubmarketsCopy();
        if (subs == null) return;
        for (SubmarketAPI sub : subs) {
            if (isShared(sector, market, sub)) { any = true; break; }
        }
        if (!any) return;
        if (session.isHostSide()) {
            track(market.getId());
            for (SubmarketAPI sub : subs) {
                if (isShared(sector, market, sub) && sub.getCargoNullOk() != null) {
                    publish(sector, session, market, sub, null, false);
                }
            }
        } else {
            track(market.getId());
            restoreCached(sector, market);
            if (!session.isLocalSpectator()) queuedRequests.add(market.getId());
        }
    }

    void submarketUpdated(SectorAPI sector, MultiplayerSession session, SubmarketAPI sub) {
        if (sub == null) return;
        MarketAPI market = sub.getMarket();
        if (!isShared(sector, market, sub)) return;
        if (session.isHostSide()) {
            track(market.getId());
            if (sub.getCargoNullOk() != null) publish(sector, session, market, sub, null, false);
        } else {
            track(market.getId());
            restoreCached(sector, market, sub);
            if (!session.isLocalSpectator()) queuedRequests.add(market.getId());
        }
    }

    void advance(float amount, SectorAPI sector, MultiplayerSession session) {
        if (!session.isHostSide() && !queuedRequests.isEmpty()) {
            for (String mid : queuedRequests) {
                session.sendMarketEconomy(new MultiplayerMessage(MarketStockProtocol.REQUEST).put("mid", mid));
            }
            queuedRequests.clear();
        }
        timer += amount > 0f ? amount : 0.016f;
        if (timer < POLL_S) return;
        timer = 0f;
        for (String mid : new ArrayList<String>(tracked)) {
            MarketAPI m = sector.getEconomy() == null ? null : sector.getEconomy().getMarket(mid);
            if (m == null || m.getSubmarketsCopy() == null) continue;
            for (SubmarketAPI sub : m.getSubmarketsCopy()) {
                if (!isShared(sector, m, sub)) continue;
                try {
                    if (session.isHostSide()) {
                        if (sub.getCargoNullOk() != null) publish(sector, session, m, sub, null, false);
                    } else if (restoreCached(sector, m, sub)) {
                        refresh(sector);
                    }
                } catch (RuntimeException e) {
                    warn("could not reconcile market stock for " + mid, e);
                }
            }
        }
    }

    void newPeer(SectorAPI sector, MultiplayerSession session) {
        if (!session.isHostSide()) return;
        for (String mid : new ArrayList<String>(tracked)) {
            MarketAPI m = sector.getEconomy() == null ? null : sector.getEconomy().getMarket(mid);
            if (m == null || m.getSubmarketsCopy() == null) continue;
            for (SubmarketAPI sub : m.getSubmarketsCopy()) {
                if (isShared(sector, m, sub) && sub.getCargoNullOk() != null) {
                    publish(sector, session, m, sub, null, true);
                }
            }
        }
    }

    void changed(SectorAPI sector, MultiplayerSession session, String marketId, String submarketId) {
        if (session == null || !session.isLinked() || !session.isHostSide()) return;
        if (!isShared(sector, marketId, submarketId)) return;
        MarketAPI m = sector.getEconomy().getMarket(marketId);
        track(marketId);
        publish(sector, session, m, m.getSubmarket(submarketId), null, true);
    }

    void handle(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg) {
        try {
            if (MarketStockProtocol.REQUEST.equals(msg.type)) {
                if (!session.isHostSide()) throw new IllegalArgumentException("stock request received by guest");
                String peer = msg.get("peer", "");
                if (peer.isEmpty() || session.isPeerSpectator(peer)) {
                    throw new IllegalArgumentException("unauthorized stock request");
                }
                String mid = msg.get("mid", "");
                if (!MarketStockProtocol.validId(mid) || sector.getEconomy() == null) {
                    throw new IllegalArgumentException("invalid stock request");
                }
                MarketAPI m = sector.getEconomy().getMarket(mid);
                if (m == null || m.getSubmarketsCopy() == null) {
                    throw new IllegalArgumentException("unknown market");
                }
                track(mid);
                for (SubmarketAPI sub : m.getSubmarketsCopy()) {
                    if (!isShared(sector, m, sub)) continue;
                    if (sub.getPlugin() != null) sub.getPlugin().updateCargoPrePlayerInteraction();
                    if (sub.getCargoNullOk() == null) sub.getCargo();
                    if (sub.getCargoNullOk() == null) continue;
                    Snapshot s = capture(m, sub);
                    String k = MarketStockProtocol.key(mid, sub.getSpecId());
                    boolean changed = !s.content().equals(hostContent.get(k));
                    // Broadcast changed Host stock; otherwise answer only the requesting player.
                    sendSnapshot(session, s, changed ? null : peer);
                    hostContent.put(k, s.content());
                    if (!changed) {
                        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                            if (rp != null && rp.spectator) sendSnapshot(session, s, rp.id);
                        }
                    }
                }
            } else if (MarketStockProtocol.SNAPSHOT.equals(msg.type)) {
                if (session.isHostSide()) throw new IllegalArgumentException("guest cannot publish stock");
                if (!isShared(sector, msg.get("mid"), msg.get("smid"))) {
                    assembler.discard(msg);
                    throw new IllegalArgumentException("snapshot targets a non-shared submarket");
                }
                Snapshot s = assembler.accept(msg);
                if (s == null) return;
                String k = MarketStockProtocol.key(s.marketId, s.submarketId);
                MarketAPI m = sector.getEconomy().getMarket(s.marketId);
                SubmarketAPI sub = m.getSubmarket(s.submarketId);
                Long pending = guestPending.get(k);
                if (pending != null) {
                    if (s.ack(session.getMyPeerId()) < pending.longValue()) return;
                    guestPending.remove(k);
                }
                apply(m, sub, s);
                track(m.getId());
                guestSnapshots.put(k, s);
                refresh(sector);
            }
        } catch (RuntimeException e) {
            warn("rejected market stock message " + msg.type, e);
        }
    }

    private void publish(SectorAPI sector, MultiplayerSession session, MarketAPI m, SubmarketAPI sub,
                         String target, boolean force) {
        try {
            if (!isShared(sector, m, sub) || sub.getCargoNullOk() == null) return;
            Snapshot s = capture(m, sub);
            String k = MarketStockProtocol.key(m.getId(), sub.getSpecId());
            String content = s.content();
            if (!force && content.equals(hostContent.get(k))) return;
            sendSnapshot(session, s, target);
            hostContent.put(k, content);
        } catch (RuntimeException e) {
            warn("could not publish market stock for " + m.getId(), e);
        }
    }

    private void sendSnapshot(MultiplayerSession session, Snapshot s, String target) {
        s.revision = ++revision;
        s.acks = MarketStockProtocol.encodeAcks(hostAcks);
        List<MultiplayerMessage> chunks = MarketStockProtocol.chunk(s);
        for (MultiplayerMessage c : chunks) {
            if (target == null) session.sendMarketEconomy(c);
            else session.sendTo(target, c);
        }
    }

    private boolean restoreCached(SectorAPI sector, MarketAPI m) {
        boolean changed = false;
        for (SubmarketAPI sub : m.getSubmarketsCopy()) {
            if (isShared(sector, m, sub)) changed |= restoreCached(sector, m, sub);
        }
        return changed;
    }

    private boolean restoreCached(SectorAPI sector, MarketAPI m, SubmarketAPI sub) {
        String k = MarketStockProtocol.key(m.getId(), sub.getSpecId());
        Snapshot s = guestSnapshots.get(k);
        if (s == null || guestPending.containsKey(k)) return false;
        try {
            if (sub.getCargoNullOk() != null && capture(m, sub).content().equals(s.content())) return false;
            apply(m, sub, s);
            return true;
        } catch (RuntimeException e) {
            warn("could not restore Host market stock for " + m.getId(), e);
            return false;
        }
    }

    private static void refresh(SectorAPI sector) {
        if (sector.getCampaignUI() != null) {
            VanillaScreenRefreshBridge.refreshOpenSurface(sector.getCampaignUI(),
                    com.makethefuture.multiplayer.net.SharedScreenSyncProtocol.Surface.MARKET_TRADE);
        }
    }

    // ------------------------------------------------------------------ capture

    static Snapshot capture(MarketAPI m, SubmarketAPI sub) {
        Snapshot s = new Snapshot();
        s.marketId = m.getId();
        s.submarketId = sub.getSpecId();
        CargoAPI cargo = sub.getCargoNullOk();
        if (cargo == null) return s;
        Map<String, String[]> items = new LinkedHashMap<String, String[]>();
        List<CargoStackAPI> stacks = cargo.getStacksCopy();
        if (stacks != null) {
            for (CargoStackAPI st : stacks) {
                if (st == null || st.isNull() || st.getType() == null || st.getType() == CargoItemType.NULL) continue;
                float q = st.getSize();
                if (q == 0f) continue;
                String type = st.getType().name();
                String id;
                String data = "";
                if (st.getType() == CargoItemType.SPECIAL) {
                    SpecialItemData sp = st.getSpecialDataIfSpecial();
                    if (sp == null) throw new IllegalArgumentException("special item has no data");
                    id = sp.getId();
                    data = nz(sp.getData());
                } else if (st.getType() == CargoItemType.RESOURCES) {
                    id = st.getCommodityId();
                } else {
                    id = st.getData() instanceof String ? (String) st.getData() : null;
                }
                if (id == null || id.isEmpty()) throw new IllegalArgumentException("cargo stack has no item id");
                String k = MarketStockProtocol.encode(type, id, data);
                String[] prev = items.get(k);
                if (prev == null) {
                    items.put(k, new String[] {"I", type, id, data, Float.toString(q)});
                } else {
                    prev[4] = Float.toString(com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(prev[4]) + q);
                }
            }
        }
        s.entries.addAll(items.values());
        FleetDataAPI ships = cargo.getMothballedShips();
        if (ships != null && ships.getMembersListCopy() != null) {
            for (FleetMemberAPI fm : ships.getMembersListCopy()) {
                if (fm != null) captureShip(fm, s.entries);
            }
        }
        if (sub.getPlugin() instanceof BaseSubmarketPlugin) {
            BaseSubmarketPlugin p = (BaseSubmarketPlugin) sub.getPlugin();
            s.cargoTimer = Math.max(0f, p.getSinceLastCargoUpdate());
            s.shipTimer = Math.max(0f, p.getSinceSWUpdate());
        }
        return s;
    }

    static void captureShip(FleetMemberAPI fm, List<String[]> out) {
        ShipVariantAPI v = fm.getVariant();
        if (v == null) throw new IllegalArgumentException("market ship has no variant");
        String hull = nz(fm.getHullId());
        if (hull.isEmpty() && v.getHullSpec() != null) hull = nz(v.getHullSpec().getHullId());
        String variant = nz(v.getHullVariantId());
        if (variant.isEmpty()) variant = hull + "_Hull";
        float hullFraction = fm.getStatus() == null ? 1f : fm.getStatus().getHullFraction();
        RepairTrackerAPI r = fm.getRepairTracker();
        float cr = r == null ? 0f : r.getBaseCR();
        int flags = 0;
        if (r != null) {
            if (r.isMothballed()) flags |= 1;
            if (r.isSuspendRepairs()) flags |= 2;
            if (r.isCrashMothballed()) flags |= 4;
        }
        out.add(new String[] {"S", fm.isFighterWing() ? "FIGHTER_WING" : "SHIP", nz(fm.getId()), hull, variant,
                nz(fm.getShipName()), Float.toString(hullFraction), Float.toString(cr), Integer.toString(flags),
                Integer.toString(v.getNumFluxVents()), Integer.toString(v.getNumFluxCapacitors())});
        if (v.getFittedWeaponSlots() != null) {
            for (String slot : v.getFittedWeaponSlots()) {
                String w = v.getWeaponId(slot);
                if (w != null && !w.isEmpty()) out.add(new String[] {"C", "W", slot, w});
            }
        }
        Set<String> smods = new LinkedHashSet<String>();
        if (v.getSMods() != null) smods.addAll(v.getSMods());
        if (v.getSModdedBuiltIns() != null) smods.addAll(v.getSModdedBuiltIns());
        Set<String> perma = new LinkedHashSet<String>();
        if (v.getPermaMods() != null) perma.addAll(v.getPermaMods());
        for (String h : smods) out.add(new String[] {"C", "S", h, ""});
        for (String h : perma) if (!smods.contains(h)) out.add(new String[] {"C", "P", h, ""});
        if (v.getNonBuiltInHullmods() != null) {
            for (String h : v.getNonBuiltInHullmods()) {
                if (!smods.contains(h) && !perma.contains(h)) out.add(new String[] {"C", "R", h, ""});
            }
        }
        if (v.getNonBuiltInWings() != null) {
            List<String> wings = v.getNonBuiltInWings();
            for (int i = 0; i < wings.size(); i++) out.add(new String[] {"C", "F", Integer.toString(i), nz(wings.get(i))});
        }
        if (v.getWeaponGroups() != null) {
            for (WeaponGroupSpec g : v.getWeaponGroups()) {
                if (g == null || g.getSlots() == null || g.getSlots().isEmpty()) continue;
                String kind = (g.getType() == WeaponGroupType.ALTERNATING ? "A" : "M")
                        + (g.isAutofireOnByDefault() ? "F" : "M");
                out.add(new String[] {"C", "G", kind, String.join(",", g.getSlots())});
            }
        }
        if (v.getModuleSlots() != null) {
            for (String slot : v.getModuleSlots()) {
                ShipVariantAPI module = v.getModuleVariant(slot);
                if (module != null && module.getHullVariantId() != null) {
                    out.add(new String[] {"C", "M", slot, module.getHullVariantId()});
                }
            }
        }
    }

    // ------------------------------------------------------------------ apply

    private static Object itemData(SettingsAPI st, String type, String id, String data) {
        boolean known;
        if ("RESOURCES".equals(type)) known = st.getCommoditySpec(id) != null;
        else if ("WEAPONS".equals(type)) known = st.getWeaponSpec(id) != null;
        else if ("FIGHTER_CHIP".equals(type)) known = st.getFighterWingSpec(id) != null;
        else if ("SPECIAL".equals(type)) known = st.getSpecialItemSpec(id) != null;
        else known = false;
        if (!known) throw new IllegalArgumentException("unknown market item " + id);
        return "SPECIAL".equals(type) ? new SpecialItemData(id, data.isEmpty() ? null : data) : id;
    }

    private static List<FleetMemberAPI> buildShips(List<String[]> entries, List<FleetMemberAPI> existing) {
        List<FleetMemberAPI> out = new ArrayList<FleetMemberAPI>();
        Map<String, FleetMemberAPI> reusable = new LinkedHashMap<String, FleetMemberAPI>();
        if (existing != null) {
            for (FleetMemberAPI fm : existing) {
                if (fm != null && fm.getId() != null && !fm.getId().isEmpty()) reusable.put(fm.getId(), fm);
            }
        }
        for (int i = 0; i < entries.size();) {
            String[] e = entries.get(i);
            if (!"S".equals(e[0])) { i++; continue; }
            int end = i + 1;
            while (end < entries.size() && "C".equals(entries.get(end)[0])) end++;
            List<String[]> part = entries.subList(i, end);
            FleetMemberAPI old = reusable.remove(e[2]);
            boolean same = false;
            if (old != null) {
                List<String[]> captured = new ArrayList<String[]>();
                captureShip(old, captured);
                same = encoded(captured).equals(encoded(part));
            }
            out.add(same ? old : createShip(part));
            i = end;
        }
        return out;
    }

    private static String encoded(List<String[]> entries) {
        StringBuilder b = new StringBuilder();
        for (String[] e : entries) b.append(MarketStockProtocol.encode(e)).append(';');
        return b.toString();
    }

    private static FleetMemberAPI createShip(List<String[]> part) {
        SettingsAPI st = Global.getSettings();
        String[] e = part.get(0);
        FleetMemberAPI fm;
        if ("FIGHTER_WING".equals(e[1])) {
            if (st.getFighterWingSpec(e[4]) == null) throw new IllegalArgumentException("unknown fighter wing");
            fm = Global.getFactory().createFleetMember(FleetMemberType.FIGHTER_WING, e[4]);
        } else {
            ShipHullSpecAPI hull = st.getHullSpec(e[3]);
            if (hull == null) throw new IllegalArgumentException("unknown ship hull " + e[3]);
            ShipVariantAPI v = st.createEmptyVariant(e[4], hull);
            if (v == null) throw new IllegalArgumentException("could not create ship variant");
            v.setSource(VariantSource.REFIT);
            for (int i = 1; i < part.size(); i++) {
                String[] c = part.get(i);
                switch (c[1]) {
                    case "W":
                        if (v.getSlot(c[2]) == null || st.getWeaponSpec(c[3]) == null) {
                            throw new IllegalArgumentException("unknown ship weapon or slot");
                        }
                        v.addWeapon(c[2], c[3]);
                        break;
                    case "S": case "P": case "R":
                        if (st.getHullModSpec(c[2]) == null) throw new IllegalArgumentException("unknown hullmod");
                        if ("R".equals(c[1])) v.addMod(c[2]);
                        else v.addPermaMod(c[2], "S".equals(c[1]));
                        break;
                    case "F":
                        if (!c[3].isEmpty()) {
                            if (st.getFighterWingSpec(c[3]) == null) throw new IllegalArgumentException("unknown fighter wing");
                            v.setWingId(Integer.parseInt(c[2]), c[3]);
                        }
                        break;
                    case "G": {
                        WeaponGroupSpec g = new WeaponGroupSpec(c[2].charAt(0) == 'A'
                                ? WeaponGroupType.ALTERNATING : WeaponGroupType.LINKED);
                        g.setAutofireOnByDefault(c[2].charAt(1) == 'F');
                        for (String slot : c[3].split(",")) {
                            if (v.getSlot(slot) == null) throw new IllegalArgumentException("unknown weapon group slot");
                            g.addSlot(slot);
                        }
                        if (v.getWeaponGroups() != null) v.addWeaponGroup(g);
                        break;
                    }
                    case "M":
                        if (!st.doesVariantExist(c[3])) throw new IllegalArgumentException("unknown ship module");
                        v.setModuleVariant(c[2], st.getVariant(c[3]).clone());
                        break;
                    default:
                        throw new IllegalArgumentException("unknown ship component");
                }
            }
            v.setNumFluxVents(Integer.parseInt(e[9]));
            v.setNumFluxCapacitors(Integer.parseInt(e[10]));
            fm = Global.getFactory().createFleetMember(FleetMemberType.SHIP, v);
        }
        if (fm == null) throw new IllegalArgumentException("could not create market ship");
        if (!e[2].isEmpty()) fm.setId(e[2]);
        if (!e[5].isEmpty()) fm.setShipName(e[5]);
        if (fm.getStatus() != null) fm.getStatus().setHullFraction(com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(e[6]));
        RepairTrackerAPI r = fm.getRepairTracker();
        if (r != null) {
            int flags = Integer.parseInt(e[8]);
            r.setMothballed((flags & 1) != 0);
            r.setSuspendRepairs((flags & 2) != 0);
            r.setCrashMothballed((flags & 4) != 0);
            r.setCR(com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(e[7]));
        }
        return fm;
    }

    private static void apply(MarketAPI m, SubmarketAPI sub, Snapshot s) {
        SettingsAPI st = Global.getSettings();
        if (st == null) throw new IllegalArgumentException("game settings unavailable");
        List<Object> data = new ArrayList<Object>();
        List<String[]> items = new ArrayList<String[]>();
        for (String[] e : s.entries) {
            if ("I".equals(e[0])) {
                data.add(itemData(st, e[1], e[2], e[3]));
                items.add(e);
            }
        }
        CargoAPI current = sub.getCargoNullOk();
        List<FleetMemberAPI> existing = current == null || current.getMothballedShips() == null
                ? new ArrayList<FleetMemberAPI>() : current.getMothballedShips().getMembersListCopy();
        // Build and validate every ship before changing the live submarket.
        List<FleetMemberAPI> ships = buildShips(s.entries, existing);
        CargoAPI cargo = current != null ? current : sub.getCargo();
        if (cargo == null) throw new IllegalArgumentException("submarket cargo unavailable");
        if (cargo.getMothballedShips() == null && !ships.isEmpty()) {
            cargo.initMothballedShips(m.getFactionId());
            if (cargo.getMothballedShips() == null) throw new IllegalArgumentException("submarket ship storage unavailable");
        }
        cargo.clear();
        for (int i = 0; i < items.size(); i++) {
            cargo.addItems(CargoItemType.valueOf(items.get(i)[1]), data.get(i), com.makethefuture.multiplayer.net.WireCodec.parseFiniteFloat(items.get(i)[4]));
        }
        FleetDataAPI fleet = cargo.getMothballedShips();
        if (fleet != null) {
            for (FleetMemberAPI fm : new ArrayList<FleetMemberAPI>(fleet.getMembersListCopy())) fleet.removeFleetMember(fm);
            for (FleetMemberAPI fm : ships) fleet.addFleetMember(fm);
        }
        if (sub.getPlugin() instanceof BaseSubmarketPlugin) {
            BaseSubmarketPlugin p = (BaseSubmarketPlugin) sub.getPlugin();
            p.setSinceLastCargoUpdate(s.cargoTimer);
            p.setSinceSWUpdate(s.shipTimer);
        }
    }

    // ------------------------------------------------------------------ transactions

    void localTransaction(SectorAPI sector, MultiplayerSession session, PlayerMarketTransaction tx, MarketTxEvent ev) {
        MarketAPI m = tx.getMarket();
        SubmarketAPI sub = tx.getSubmarket();
        if (session.isHostSide()) {
            track(m.getId());
            publish(sector, session, m, sub, null, true);
            return;
        }
        MultiplayerMessage msg = MarketEconomyProtocol.buildMarketTx(ev);
        msg.put("bought", encodeCargo(ev.boughtCargo));
        msg.put("sold", encodeCargo(ev.soldCargo));
        List<String> boughtIds = new ArrayList<String>();
        if (tx.getShipsBought() != null) {
            for (PlayerMarketTransaction.ShipSaleInfo info : tx.getShipsBought()) {
                if (info != null && info.getMember() != null) boughtIds.add(nz(info.getMember().getId()));
            }
        }
        List<String> encodedIds = new ArrayList<String>();
        for (String id : boughtIds) encodedIds.add(MarketStockProtocol.encode(id));
        msg.put("sboughtIds", String.join(";", encodedIds));
        List<String> sold = new ArrayList<String>();
        if (tx.getShipsSold() != null) {
            for (PlayerMarketTransaction.ShipSaleInfo info : tx.getShipsSold()) {
                if (info != null && info.getMember() != null) {
                    List<String[]> captured = new ArrayList<String[]>();
                    captureShip(info.getMember(), captured);
                    for (String[] e : captured) sold.add(MarketStockProtocol.encode(e));
                }
            }
        }
        msg.put("ssoldFull", String.join(";", sold));
        guestPending.put(MarketStockProtocol.key(m.getId(), sub.getSpecId()), Long.valueOf(ev.seq));
        session.sendMarketEconomy(msg);
    }

    private static String encodeCargo(List<CargoDelta> list) {
        List<String> out = new ArrayList<String>();
        for (CargoDelta d : list) {
            out.add(MarketStockProtocol.encode(d.type, d.id, nz(d.data), Float.toString(d.qty)));
        }
        return String.join(";", out);
    }

    private static String cargoType(String t) {
        switch (t) {
            case "R": return "RESOURCES";
            case "W": return "WEAPONS";
            case "F": return "FIGHTER_CHIP";
            case "S": return "SPECIAL";
            default: throw new IllegalArgumentException("unknown transaction item type");
        }
    }

    private static FleetMemberAPI findShip(List<FleetMemberAPI> ships, ShipDelta d, String id, Set<FleetMemberAPI> used) {
        if (id != null && !id.isEmpty()) {
            for (FleetMemberAPI fm : ships) {
                if (fm != null && !used.contains(fm) && id.equals(fm.getId())) return fm;
            }
            return null;
        }
        for (FleetMemberAPI fm : ships) {
            if (fm == null || used.contains(fm)) continue;
            String vid = fm.getVariant() == null ? "" : nz(fm.getVariant().getHullVariantId());
            if (!d.variantId.isEmpty() && d.variantId.equals(vid)) return fm;
        }
        for (FleetMemberAPI fm : ships) {
            if (fm == null || used.contains(fm)) continue;
            if (!d.hullId.isEmpty() && d.hullId.equals(fm.getHullId())) return fm;
        }
        return null;
    }

    void hostTransaction(SectorAPI sector, MultiplayerSession session, MultiplayerMessage msg) {
        String peer = msg.get("peer", "");
        String mid = msg.get("mid", "");
        String smid = msg.get("smid", "");
        boolean authorized = false;
        boolean fresh = false;
        try {
            if (!session.isHostSide() || peer.isEmpty() || session.isPeerSpectator(peer)
                    || !nz(session.getPeerRiderOf(peer)).isEmpty()) {
                throw new IllegalArgumentException("unauthorized market transaction");
            }
            if (!peer.equals(msg.get("origin", ""))) throw new IllegalArgumentException("spoofed transaction origin");
            authorized = true;
            long seq = MarketStockProtocol.number(msg.get("seq"), 1, Long.MAX_VALUE);
            Long prev = hostAcks.get(peer);
            if (prev != null && seq <= prev.longValue()) throw new IllegalArgumentException("replayed market transaction");
            if (prev == null && hostAcks.size() >= 64) throw new IllegalArgumentException("too many transaction peers");
            hostAcks.put(peer, Long.valueOf(seq));
            fresh = true;

            MarketTxEvent ev = MarketStockProtocol.parseTransaction(msg);
            if (!isShared(sector, mid, smid)) throw new IllegalArgumentException("transaction targets a non-shared submarket");
            MarketAPI m = sector.getEconomy().getMarket(mid);
            SubmarketAPI sub = m.getSubmarket(smid);
            CargoAPI cargo = sub.getCargoNullOk();
            if (cargo == null) throw new IllegalArgumentException("Host submarket has no stock");
            SettingsAPI st = Global.getSettings();

            Map<String, Float> removals = new LinkedHashMap<String, Float>();
            Map<String, CargoDelta> removalItems = new LinkedHashMap<String, CargoDelta>();
            for (CargoDelta d : ev.boughtCargo) {
                itemData(st, cargoType(d.type), d.id, d.data);
                String k = MarketStockProtocol.encode(d.type, d.id, d.data);
                removals.put(k, Float.valueOf(removals.getOrDefault(k, Float.valueOf(0f)).floatValue() + d.qty));
                removalItems.put(k, d);
            }
            for (Map.Entry<String, Float> e : removals.entrySet()) {
                CargoDelta d = removalItems.get(e.getKey());
                String type = cargoType(d.type);
                float available = cargo.getQuantity(CargoItemType.valueOf(type), itemData(st, type, d.id, d.data));
                if (e.getValue().floatValue() > available) throw new IllegalArgumentException("purchase exceeds Host stock");
            }
            for (CargoDelta d : ev.soldCargo) {
                String type = cargoType(d.type);
                float available = cargo.getQuantity(CargoItemType.valueOf(type), itemData(st, type, d.id, d.data));
                if (available + d.qty > MarketStockProtocol.MAX_QUANTITY) {
                    throw new IllegalArgumentException("sale exceeds market stock limit");
                }
            }

            FleetDataAPI fleet = cargo.getMothballedShips();
            List<FleetMemberAPI> current = fleet == null ? new ArrayList<FleetMemberAPI>() : fleet.getMembersListCopy();
            List<String> ids = new ArrayList<String>();
            if (msg.get("sboughtIds") != null && !msg.get("sboughtIds").isEmpty()) {
                String raw = msg.get("sboughtIds");
                if (raw.length() > 32768) throw new IllegalArgumentException("ship list too large");
                for (String rec : raw.split(";", -1)) {
                    String[] f = MarketStockProtocol.decode(rec);
                    if (f.length != 1 || !MarketStockProtocol.text(f[0], 160)) {
                        throw new IllegalArgumentException("invalid purchased ship id");
                    }
                    ids.add(f[0]);
                }
                if (ids.size() != ev.shipsBought.size()) throw new IllegalArgumentException("purchased ship list mismatch");
            }
            Set<FleetMemberAPI> used = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<FleetMemberAPI, Boolean>());
            List<FleetMemberAPI> remove = new ArrayList<FleetMemberAPI>();
            for (int i = 0; i < ev.shipsBought.size(); i++) {
                FleetMemberAPI fm = findShip(current, ev.shipsBought.get(i), ids.isEmpty() ? null : ids.get(i), used);
                if (fm == null) throw new IllegalArgumentException("purchased ship is not in Host stock");
                used.add(fm);
                remove.add(fm);
            }

            List<FleetMemberAPI> add = new ArrayList<FleetMemberAPI>();
            String full = msg.get("ssoldFull", "");
            if (!full.isEmpty()) {
                if (full.length() > 32768) throw new IllegalArgumentException("sold ship list too large");
                List<String[]> entries = new ArrayList<String[]>();
                Set<String> seen = new HashSet<String>();
                for (String rec : full.split(";", -1)) {
                    if (entries.size() >= MarketStockProtocol.MAX_ENTRIES) throw new IllegalArgumentException("too many ship entries");
                    String[] e = MarketStockProtocol.decode(rec);
                    MarketStockProtocol.validateEntry(e, entries, seen);
                    entries.add(e);
                }
                add.addAll(buildShips(entries, null));
                if (add.size() != ev.shipsSold.size()) throw new IllegalArgumentException("sold ship list mismatch");
                for (int i = 0; i < add.size(); i++) {
                    ShipDelta d = ev.shipsSold.get(i);
                    if (!d.hullId.isEmpty() && !d.hullId.equals(add.get(i).getHullId())) {
                        throw new IllegalArgumentException("sold ship hull mismatch");
                    }
                }
            } else {
                for (ShipDelta d : ev.shipsSold) {
                    String id = !d.variantId.isEmpty() && st.doesVariantExist(d.variantId) ? d.variantId : null;
                    FleetMemberAPI fm;
                    if (id != null) {
                        fm = Global.getFactory().createFleetMember(FleetMemberType.SHIP, id);
                    } else {
                        ShipHullSpecAPI hull = d.hullId.isEmpty() ? null : st.getHullSpec(d.hullId);
                        if (hull == null) throw new IllegalArgumentException("unknown sold ship");
                        fm = Global.getFactory().createFleetMember(FleetMemberType.SHIP,
                                st.createEmptyVariant(d.hullId + "_Hull", hull));
                    }
                    if (fm == null) throw new IllegalArgumentException("could not create sold ship");
                    add.add(fm);
                }
            }
            if (current.size() - remove.size() + add.size() > MarketStockProtocol.MAX_SHIPS) {
                throw new IllegalArgumentException("too many ships in market");
            }
            if (fleet == null && !add.isEmpty()) {
                cargo.initMothballedShips(m.getFactionId());
                fleet = cargo.getMothballedShips();
                if (fleet == null) throw new IllegalArgumentException("submarket ship storage unavailable");
            }

            for (CargoDelta d : ev.boughtCargo) {
                String type = cargoType(d.type);
                cargo.removeItems(CargoItemType.valueOf(type), itemData(st, type, d.id, d.data), d.qty);
            }
            for (CargoDelta d : ev.soldCargo) {
                String type = cargoType(d.type);
                cargo.addItems(CargoItemType.valueOf(type), itemData(st, type, d.id, d.data), d.qty);
            }
            for (FleetMemberAPI fm : remove) fleet.removeFleetMember(fm);
            for (FleetMemberAPI fm : add) fleet.addFleetMember(fm);
            track(mid);
            publish(sector, session, m, sub, null, true);
        } catch (RuntimeException e) {
            warn("rejected guest market transaction from " + peer, e);
            if (authorized && fresh && isShared(sector, mid, smid)) {
                MarketAPI m = sector.getEconomy().getMarket(mid);
                publish(sector, session, m, m.getSubmarket(smid), peer, true);
            }
        }
    }
}
