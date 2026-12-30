package com.makethefuture.multiplayer;

import com.makethefuture.multiplayer.net.ContactsAndWorldProtocol;
import com.makethefuture.multiplayer.net.FactionRepProtocol;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.ModSyncProtocol;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.MultiplayerProtocol;
import com.makethefuture.multiplayer.net.PlayerFactionProtocol;
import com.makethefuture.multiplayer.net.RegionAuthorityModel;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.SharedFleetProtocol;
import com.makethefuture.multiplayer.net.SharedLootProtocol;
import com.makethefuture.multiplayer.net.SharedScreenSyncProtocol;
import com.makethefuture.multiplayer.net.WorldStateProtocol;

/**
 * Centralized, pure authority policy for Multiplayer session routing and combat/campaign ownership.
 * Consolidates guest authentication, Host-only packet guards, world/region/clock authority,
 * mid-session profile locking, ground-raid pre-stamp ordering, and battle authority checks.
 */
public final class SessionAuthorityPolicy {
    private SessionAuthorityPolicy() {}

    /** True only after a peer has completed HELLO authentication on the Host. */
    public static boolean isAuthenticatedGuest(boolean greeted) {
        return greeted;
    }

    /** True only when the joiner has completed HELLO_ACK and is actively linked. */
    public static boolean isLinkedJoiner(MultiplayerSession.State state) {
        return state == MultiplayerSession.State.LINKED;
    }

    /**
     * 1.1.0 security: Strict default-deny allowlist for packets a read-only Spectator peer may send to Host.
     * Spectators have ZERO gameplay mutation rights: only handshake/keepalive/disconnect, non-mutating chat,
     * and read-only mod-sync messages are permitted. Every fleet, cargo, market trade, dialogue vote,
     * combat claim/order/damage/PvP, shared loot, mission, or world packet is rejected server-side.
     */
    public static boolean isSpectatorAllowedHostMessage(String type) {
        if (type == null || type.isEmpty()) return false;
        return MultiplayerProtocol.HELLO.equals(type)
                || MultiplayerProtocol.PING.equals(type)
                || MultiplayerProtocol.PONG.equals(type)
                || MultiplayerProtocol.BYE.equals(type)
                || MultiplayerProtocol.CHAT.equals(type)
                || ModSyncProtocol.isModSyncMessage(type)
                || ContactsAndWorldProtocol.COMM_DIR_RESYNC_REQUEST.equals(type);
    }

    /** 1.1.0 security: True when Host must drop packet {@code type} because the sender is a read-only Spectator. */
    public static boolean isSpectatorMutationBlocked(boolean senderIsSpectator, String type) {
        return senderIsSpectator && !isSpectatorAllowedHostMessage(type);
    }

    /** 1.1.0 security: True when the local client is allowed to mutate campaign/market/planet state. */
    public static boolean canLocalPlayerMutateWorld(boolean isLinked, boolean isLocalSpectator) {
        return !isLinked || !isLocalSpectator;
    }

    /** 1.1.0 security: Active economy player count for shared colony income split: the local player plus remote players running their own fleet, excluding Spectators and Ride-Along Riders. */
    public static int countActiveEconomyPlayers(int nonSpectatorRemotePeers) {
        return Math.max(1, nonSpectatorRemotePeers + 1);
    }

    /** Player-facing read-only notice shown when a Spectator attempts a blocked trade or mutation. */
    public static String spectatorReadOnlyNotice() {
        return "Spectator Mode is read-only.";
    }

    /** Security: captain identity is locked on join/reconnect; reject mid-session PLAYER_PROFILE packets from either side. */
    public static boolean isMidSessionProfileChangeRejected(String type) {
        return PlayerProfileConfig.MESSAGE.equals(type);
    }

    /** Ground-raid packets must validate the supplied peer field before the generic router stamps peer=from.id. */
    public static boolean isGroundRaidPreStampRequired(MultiplayerMessage m) {
        return m != null && GroundRaidVfxSync.isRaid(m);
    }

    /** 1.1.0 security (CRITICAL #2): True for Rider/SharedFleet packets that ONLY the Host may send. */
    public static boolean isHostOnlyRiderMessage(String type) {
        return RiderProtocol.RIDER_ASSIGN.equals(type)
                || RiderProtocol.RIDER_REJOIN_STATUS.equals(type)
                || RiderProtocol.RIDER_JOIN_DECISION.equals(type)
                || RiderProtocol.FLEET_WARNING_POPUP.equals(type)
                || SharedFleetProtocol.SHARED_FLEET_SYNC.equals(type)
                || SharedFleetProtocol.FLEET_EDIT_LOCK_GRANT.equals(type)
                || SharedFleetProtocol.FLEET_EDIT_LOCK_DENY.equals(type);
    }

    /** 1.1.0 security (HIGH #8): True for authoritative world-snapshot packets that non-authority guests may not inject. */
    public static boolean isHostOnlyCampaignMessage(String type) {
        return FactionRepProtocol.REP_SNAPSHOT.equals(type)
                || WorldStateProtocol.MARKET_STATE.equals(type)
                || WorldStateProtocol.STOCK_SYNC.equals(type)
                || WorldStateProtocol.CRISIS_SYNC.equals(type)
                || ContactsAndWorldProtocol.COMM_DIR_SYNC.equals(type)
                || ContactsAndWorldProtocol.PERSON_REL_SYNC.equals(type)
                || ContactsAndWorldProtocol.WORLD_MGR_SYNC.equals(type)
                || ContactsAndWorldProtocol.CRISIS_SYNC.equals(type)
                || PlayerFactionProtocol.AI_REP_SYNC.equals(type)
                || PlayerFactionProtocol.ADMIN_POOL_SYNC.equals(type);
    }

    /** True for SharedScreen packets that ONLY the Host may send. */
    public static boolean isHostOnlySharedScreenMessage(String type) {
        return SharedScreenSyncProtocol.isHostOnlySharedScreenMessage(type);
    }

    /** True for SharedLoot packets that ONLY the Host may send. */
    public static boolean isHostOnlySharedLootMessage(String type) {
        return SharedLootProtocol.isHostOnlyMessage(type);
    }

    /** True when the local player currently holds world/campaign broadcast authority. */
    public static boolean isWorldAuthority(boolean isHostSide, String myPeerId, String worldAuthorityPeerId) {
        if (isHostSide) {
            return worldAuthorityPeerId == null || MultiplayerSession.HOST_PEER_ID.equals(worldAuthorityPeerId);
        }
        return myPeerId != null && !myPeerId.isEmpty() && myPeerId.equals(worldAuthorityPeerId);
    }

    /** True when peerId is the current world authority. */
    public static boolean isPeerWorldAuthority(String peerId, String worldAuthorityPeerId) {
        return peerId != null && !peerId.isEmpty() && peerId.equals(worldAuthorityPeerId);
    }

    /** True when peerId is allowed to send campaign message type (drops Host-only snapshots from non-authority peers). */
    public static boolean canPeerSendCampaignMessage(String type, String peerId, String worldAuthorityPeerId) {
        if (ContactsAndWorldProtocol.PERSON_REL_SYNC.equals(type)) {
            return MultiplayerSession.HOST_PEER_ID.equals(peerId);
        }
        if (!isHostOnlyCampaignMessage(type)) return true;
        return isPeerWorldAuthority(peerId, worldAuthorityPeerId);
    }

    /** True when peerId is allowed to send MISSION_OWNER_LEFT (world authority only). */
    public static boolean canPeerSendMissionOwnerLeft(String peerId, String worldAuthorityPeerId) {
        return isPeerWorldAuthority(peerId, worldAuthorityPeerId);
    }

    /** True when the local player is the global campaign clock authority. */
    public static boolean isClockAuthority(RegionAuthorityModel.Snapshot snap, String me, boolean worldAuthority) {
        return MultiplayerSession.HOST_PEER_ID.equals(me);
    }

    /** True when peerId is authorized to broadcast CLOCK_SYNC. */
    public static boolean isPeerClockAuthority(String peerId, RegionAuthorityModel.Snapshot snap,
                                               String worldAuthorityPeerId) {
        return MultiplayerSession.HOST_PEER_ID.equals(peerId);
    }

    /** Pure: does locId name the location covered by region rs? */
    public static boolean locationMatchesRegion(String locId, RegionAuthorityModel.RegionState rs) {
        if (locId == null || rs == null) return false;
        if (RegionAuthorityModel.HYPERSPACE_LOC.equals(locId)) {
            return rs.regionId != null && rs.regionId.startsWith(RegionAuthorityModel.HYP_PREFIX);
        }
        return locId.equals(rs.locationId) || (RegionAuthorityModel.SYS_PREFIX + locId).equals(rs.regionId);
    }

    /** Pure: true when local peer {@code me} holds region/system authority for {@code locId}. */
    public static boolean isRegionAuthorityForLocation(RegionAuthorityModel.Snapshot snap, String me, String locId,
                                                       boolean worldAuthority) {
        if (snap == null || snap.regions.isEmpty()) return worldAuthority;
        if (me == null || me.isEmpty()) return false;
        if (locId != null && !locId.isEmpty() && !RegionAuthorityModel.HYPERSPACE_LOC.equals(locId)) {
            RegionAuthorityModel.RegionState rs = snap.regionForSystem(locId);
            if (rs != null) return me.equals(rs.authorityPeerId);
        }
        RegionAuthorityModel.RegionState mine = snap.regionOfPeer(me);
        // Never claim authority for a different location from our own region's authority.
        if (locId == null || locId.isEmpty()) {
            if (mine != null) return me.equals(mine.authorityPeerId);
            return worldAuthority;
        }
        if (mine != null && locationMatchesRegion(locId, mine)) return me.equals(mine.authorityPeerId);
        // Location not in the region table (nobody there): only the world authority owns it.
        return worldAuthority;
    }

    /** Pure: true when peerId is authorized to broadcast region-scoped sync message m. */
    public static boolean isPeerAuthorizedForRegionMessage(String peerId, MultiplayerMessage m,
                                                           RegionAuthorityModel.Snapshot snap,
                                                           String worldAuthorityPeerId) {
        if (peerId == null || peerId.isEmpty()) return false;
        if (snap == null || snap.regions.isEmpty()) return peerId.equals(worldAuthorityPeerId);
        String reg = m == null ? "" : m.get("reg", "");
        String loc = m == null ? "" : m.get("loc", "");
        if (!reg.isEmpty()) {
            RegionAuthorityModel.RegionState rs = snap.regions.get(reg);
            if (!loc.isEmpty()) {
                boolean matches;
                if (rs != null) {
                    matches = locationMatchesRegion(loc, rs);
                } else if (RegionAuthorityModel.HYPERSPACE_LOC.equals(loc)) {
                    matches = reg.startsWith(RegionAuthorityModel.HYP_PREFIX);
                } else {
                    matches = reg.equals(RegionAuthorityModel.SYS_PREFIX + loc);
                }
                if (!matches) return false;
            }
            if (rs != null) return peerId.equals(rs.authorityPeerId);
        }
        if (!loc.isEmpty() && !RegionAuthorityModel.HYPERSPACE_LOC.equals(loc)) {
            RegionAuthorityModel.RegionState rs = snap.regionForSystem(loc);
            if (rs != null) return peerId.equals(rs.authorityPeerId);
        }
        return snap.isPeerAnyRegionAuthority(peerId);
    }

    /** Pure: true when localPeerId is the active battle authority. */
    public static boolean isBattleAuthority(String localPeerId, String battleAuthorityPeerId) {
        return localPeerId != null && !localPeerId.isEmpty() && localPeerId.equals(battleAuthorityPeerId);
    }

    /** Pure: true only when a CB_SHIPS packet comes from the battle authority (never another non-authority joiner). */
    public static boolean isAuthorityShipPacket(boolean localIsAuthority, String fromPeer, String authorityPeerId) {
        if (localIsAuthority) return false;
        if (authorityPeerId != null && !authorityPeerId.isEmpty()) {
            return authorityPeerId.equals(fromPeer);
        }
        return fromPeer == null || fromPeer.isEmpty();
    }

    /**
     * Pure (M5.2): enforces battle-authority sender requirements before any combat state mutation.
     * Rejects forged CB_PARTICIPANTS, CB_AUTH_HANDOFF, CB_DP_BUDGET, CB_ENEMY, CB_MAP, and CB_END
     * sent by non-authoritative guests.
     */
    public static boolean canSendCombatMessage(String type, String senderPeerId, String battleAuthorityPeerId,
                                               String inviterPeerId, boolean senderIsHost, boolean claimedVictory) {
        if (type == null || type.isEmpty()) return false;
        String sender = senderPeerId == null ? "" : senderPeerId.trim();
        String effAuth = (battleAuthorityPeerId != null && !battleAuthorityPeerId.isEmpty())
                ? battleAuthorityPeerId.trim()
                : (inviterPeerId == null ? "" : inviterPeerId.trim());
        boolean isHost = senderIsHost || MultiplayerSession.HOST_PEER_ID.equals(sender);
        boolean fromAuth = !effAuth.isEmpty() && effAuth.equals(sender);
        boolean noAuthYet = effAuth.isEmpty();

        if (CombatProtocol.CB_PARTICIPANTS.equals(type) || CombatProtocol.CB_AUTH_HANDOFF.equals(type)) {
            if (sender.isEmpty()) return true;
            if (noAuthYet) return isHost;
            return fromAuth || isHost;
        }
        if (CombatProtocol.CB_DP_BUDGET.equals(type)
                || CombatProtocol.CB_ENEMY.equals(type)
                || CombatProtocol.CB_MAP.equals(type)) {
            if (sender.isEmpty()) return true;
            if (noAuthYet) return isHost;
            return fromAuth;
        }
        if (CombatProtocol.CB_END.equals(type)) {
            if (claimedVictory) {
                return fromAuth;
            }
            if (sender.isEmpty()) return true;
            if (noAuthYet) return isHost;
            return fromAuth;
        }
        return true;
    }

    /** Pure (M5.2): only battle authority or Host may mark a battle finished via CB_LEAVE(why=over). */
    public static boolean canMarkBattleFinishedOnLeave(String senderPeerId, String battleAuthorityPeerId,
                                                       String inviterPeerId, boolean senderIsHost) {
        String sender = senderPeerId == null ? "" : senderPeerId.trim();
        String effAuth = (battleAuthorityPeerId != null && !battleAuthorityPeerId.isEmpty())
                ? battleAuthorityPeerId.trim()
                : (inviterPeerId == null ? "" : inviterPeerId.trim());
        if (sender.isEmpty()) return true;
        boolean isHost = senderIsHost || MultiplayerSession.HOST_PEER_ID.equals(sender);
        if (effAuth.isEmpty()) return isHost;
        return effAuth.equals(sender) || isHost;
    }

    /**
     * Pure (M5.2): verifies ship ownership in CB_SHIPS before applying destruction or state mutations.
     * Battle authority may update any ship; non-authority peers may only update ships they own or pilot.
     */
    public static boolean canSenderMutateCombatShip(String senderPeerId, String battleAuthorityPeerId,
                                                    String inviterPeerId, String shipKey, int shipSide,
                                                    String effectivePilotPeerId, Collection<String> knownPeerIds) {
        if (shipKey == null || shipKey.isEmpty()) return false;
        String sender = senderPeerId == null ? "" : senderPeerId.trim();
        String effAuth = (battleAuthorityPeerId != null && !battleAuthorityPeerId.isEmpty())
                ? battleAuthorityPeerId.trim()
                : (inviterPeerId == null ? "" : inviterPeerId.trim());
        if (sender.isEmpty()) return true;
        if (!effAuth.isEmpty() && effAuth.equals(sender)) return true;
        if (LiveCombatPlugin.isNonPeerShipKey(shipKey)) return false;
        if (effectivePilotPeerId != null && !effectivePilotPeerId.isEmpty() && effectivePilotPeerId.equals(sender)) {
            return true;
        }
        String owner = LiveCombatPlugin.ownerPeerFromKey(shipKey, knownPeerIds);
        if (!owner.isEmpty()) {
            return owner.equals(sender);
        }
        if (shipSide == 1 && !effAuth.isEmpty()) return false;
        return knownPeerIds == null || knownPeerIds.isEmpty();
    }

    /**
     * Pure (M5.2 / 1.1.0): Host-relay per-battleId authority tracker.
     * Ensures Guest-started battles are authorized immediately on the Host network thread
     * (even before the Host game thread drains CB_INVITE or when the Host is not in that battle),
     * while blocking non-authority guests from forging CB_ENEMY/CB_MAP/CB_END or hijacking an
     * existing battleId with a spoofed CB_INVITE.
     */
    public static final class RelayBattleAuthorityTable {
        private static final int MAX_TRACKED_BATTLES = 32;
        private final Map<String, String> authorityByBattleId = new LinkedHashMap<>();

        public synchronized String observeAndResolveAuthority(String type, String battleId, String senderPeerId,
                                                              String localBattleId, String localAuthPeer,
                                                              String localInviterPeer) {
            String bid = battleId == null ? "" : battleId.trim();
            String sender = senderPeerId == null ? "" : senderPeerId.trim();
            String localBid = localBattleId == null ? "" : localBattleId.trim();
            String localEff = (localAuthPeer != null && !localAuthPeer.trim().isEmpty())
                    ? localAuthPeer.trim()
                    : (localInviterPeer == null ? "" : localInviterPeer.trim());

            if (!bid.isEmpty()) {
                // Never allow a guest CB_INVITE to hijack a battle the Host's own LiveCombatController already tracks.
                if (!localEff.isEmpty() && bid.equals(localBid)) {
                    authorityByBattleId.putIfAbsent(bid, localEff);
                } else if (CombatProtocol.CB_INVITE.equals(type) && !sender.isEmpty()) {
                    if (!authorityByBattleId.containsKey(bid)) {
                        while (authorityByBattleId.size() >= MAX_TRACKED_BATTLES) {
                            Iterator<String> it = authorityByBattleId.keySet().iterator();
                            if (!it.hasNext()) break;
                            it.next();
                            it.remove();
                        }
                        authorityByBattleId.put(bid, sender);
                    }
                }
                String tracked = authorityByBattleId.get(bid);
                if (tracked != null && !tracked.isEmpty()) {
                    return tracked;
                }
            }
            return localEff;
        }

        public synchronized void applyPostAuthorization(String type, String battleId, String newAuthPeerId, String leaveWhy) {
            String bid = battleId == null ? "" : battleId.trim();
            if (bid.isEmpty()) return;
            if (CombatProtocol.CB_AUTH_HANDOFF.equals(type)) {
                String next = newAuthPeerId == null ? "" : newAuthPeerId.trim();
                if (!next.isEmpty()) {
                    authorityByBattleId.put(bid, next);
                }
            } else if (CombatProtocol.CB_END.equals(type)
                    || (CombatProtocol.CB_LEAVE.equals(type) && "over".equals(leaveWhy))) {
                authorityByBattleId.remove(bid);
            }
        }

        public synchronized String getTrackedAuthority(String battleId) {
            if (battleId == null) return "";
            String v = authorityByBattleId.get(battleId.trim());
            return v == null ? "" : v;
        }

        public synchronized void clear() {
            authorityByBattleId.clear();
        }
    }
}
