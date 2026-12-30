package com.makethefuture.multiplayer.net;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.makethefuture.multiplayer.net.TradeProtocol.Bundle;

/**
 * Pure-Java protocol, snapshot codec, and fleet-wide single-editor lock rules for the mirrored
 * rider playerFleet (RIDE_IN_HOST_FLEET_DESIGN.md Sections 2, 3 and 13).
 *
 * Zero Starsector API dependencies so every rule is tested directly in MirroredRiderFleetTest.
 *
 * Vanilla note: CoreUITabId has no OFFICERS value. Pressing O (CORE_OFFICERS) opens the Officers
 * sub-panel inside the Fleet core tab, so the managed screens F Fleet, I Cargo and O Officers are
 * exactly the core tabs FLEET and CARGO (also reached from the bottom-bar buttons and the help
 * pop-up "Open Fleet / Cargo" button).
 */
public final class SharedFleetProtocol {
    /** Rider -> Host: asks for the fleet-wide single-editor lock. */
    public static final String FLEET_EDIT_LOCK_REQ = "FLEET_EDIT_LOCK_REQ";
    /** Host -> requester: lock granted. */
    public static final String FLEET_EDIT_LOCK_GRANT = "FLEET_EDIT_LOCK_GRANT";
    /** Host -> requester: lock denied because another player holds it ("holder" = holder name). */
    public static final String FLEET_EDIT_LOCK_DENY = "FLEET_EDIT_LOCK_DENY";
    /** Rider -> Host: editor closed the managed screen, lock released. */
    public static final String FLEET_EDIT_LOCK_RELEASE = "FLEET_EDIT_LOCK_RELEASE";
    /** Host -> riders: authoritative shared fleet snapshot. */
    public static final String SHARED_FLEET_SYNC = "SHARED_FLEET_SYNC";
    /** Rider editor -> Host: edited shared fleet snapshot pushed back on close. */
    public static final String SHARED_FLEET_EDIT_PUSH = "SHARED_FLEET_EDIT_PUSH";
    /** Rider -> Host: the rider's trade with an Own Fleet player started ("active"=1) or ended ("active"=0). */
    public static final String RIDER_TRADE_HOLD = "RIDER_TRADE_HOLD";
    /** Rider/Spectator -> Host: asks the Host to reconcile and re-broadcast a valid shared fleet snapshot. */
    public static final String SHARED_FLEET_RESYNC_REQ = "SHARED_FLEET_RESYNC_REQ";

    public static final String HOST_PEER_ID = "host";

    private SharedFleetProtocol() {}

    public static boolean isSharedFleetMessage(String type) {
        return FLEET_EDIT_LOCK_REQ.equals(type) || FLEET_EDIT_LOCK_GRANT.equals(type)
                || FLEET_EDIT_LOCK_DENY.equals(type) || FLEET_EDIT_LOCK_RELEASE.equals(type)
                || SHARED_FLEET_SYNC.equals(type) || SHARED_FLEET_EDIT_PUSH.equals(type)
                || RIDER_TRADE_HOLD.equals(type) || SHARED_FLEET_RESYNC_REQ.equals(type);
    }

    /** Builds a Rider/Spectator -> Host resync request after a rejected snapshot so guests never freeze silently. */
    public static MultiplayerMessage resyncRequestMessage(String fromPeer, String reason) {
        return new MultiplayerMessage(SHARED_FLEET_RESYNC_REQ)
                .put("to", HOST_PEER_ID)
                .put("from", fromPeer == null ? "" : fromPeer)
                .put("reason", reason == null ? "" : reason);
    }

    /** Player-facing notice shown to the Host while a rider holds the fleet edit lock. */
    public static String hostLockedByRiderNotice(String riderName) {
        String n = riderName == null || riderName.trim().isEmpty() ? "Another player" : riderName.trim();
        return n + " is currently managing the fleet.";
    }

    /** Pure: the Host must not change the shared fleet while a rider (not the Host) holds the lock. */
    public static boolean hostBlockedByRiderLock(EditLock lock) {
        return lock != null && lock.isHeld() && !lock.isHeldBy(HOST_PEER_ID);
    }

    /** True for the core tab names FLEET and CARGO (Officers is a sub-panel of FLEET). */
    public static boolean isManagedCoreTab(String coreTabName) {
        return "FLEET".equals(coreTabName) || "CARGO".equals(coreTabName) || "REFIT".equals(coreTabName);
    }

    /** Player-facing notice shown when another player holds the fleet edit lock. */
    public static String lockedByNotice(String holderName) {
        String n = holderName == null || holderName.trim().isEmpty() ? "Another player" : holderName.trim();
        return n + " is currently managing the fleet \u2014 try again in a moment.";
    }

    /** Plain-language shared-rights notice for the Host when a player starts riding in the Host's fleet. */
    public static String hostSharedRightsNotice(String riderName) {
        String n = riderName == null || riderName.trim().isEmpty() ? "This player" : riderName.trim();
        return n + " now shares your fleet's credits, cargo, and fleet management.";
    }

    /** On-screen notice on the Host while a rider trades with an Own Fleet player. */
    public static String riderTradeHoldNotice(String riderName, String partnerName) {
        String r = riderName == null || riderName.trim().isEmpty() ? "Another player" : riderName.trim();
        String p = partnerName == null || partnerName.trim().isEmpty() ? "another player" : partnerName.trim();
        return r + " is trading with " + p + " \u2014 holding fleet position.";
    }

    /**
     * Fleet chat summary of a trade a rider completed with an Own Fleet player.
     * localResult is the rider's own "Trade complete. You gave X and received Y." result.
     */
    public static String riderTradeChatSummary(String riderName, String partnerName, String localResult) {
        String r = riderName == null || riderName.trim().isEmpty() ? "A player riding in the fleet" : riderName.trim();
        String p = partnerName == null || partnerName.trim().isEmpty() ? "another player" : partnerName.trim();
        String ex = localResult == null ? "" : localResult.trim();
        if (ex.startsWith("Trade complete.")) ex = ex.substring("Trade complete.".length()).trim();
        ex = ex.replace("You gave ", r + " gave ").replace("You received ", r + " received ");
        if (ex.startsWith("You ")) ex = r + ex.substring("You".length());
        String out = r + " traded with " + p + " using the shared fleet.";
        if (!ex.isEmpty()) out += " " + ex;
        return out;
    }

    /** Pure: a trade may start only when the single-editor lock is free or held by the local player. */
    public static boolean tradeAllowedByLock(String holderPeerId, String me) {
        if (holderPeerId == null || holderPeerId.trim().isEmpty()) return true;
        return me != null && holderPeerId.trim().equals(me.trim());
    }

    /**
     * Pure: may a rider left-click this stand-in fleet to open the partner menu?
     * Only Own Fleet players' stand-ins qualify: never a rider (riders have no stand-in) and never the
     * Host the rider rides with (they share one fleet, so there is nothing to trade).
     */
    public static boolean riderMayOpenPartnerMenu(String targetPeerId, String targetRiderOf, String hostPeerId) {
        if (targetPeerId == null || targetPeerId.trim().isEmpty()) return false;
        if (targetRiderOf != null && !targetRiderOf.trim().isEmpty()) return false;
        String host = hostPeerId == null || hostPeerId.trim().isEmpty() ? HOST_PEER_ID : hostPeerId.trim();
        return !targetPeerId.trim().equals(host);
    }

    /**
     * Pure: should the rider's local resources be pinned to the Host mirror this frame?
     * Never pin while the rider holds the single-editor lock for a managed screen OR an active trade/partner menu,
     * otherwise traded credits/supplies/fuel/crew would be overwritten before being pushed back to the Host.
     */
    public static boolean shouldPinRiderResources(boolean managedTabOpen, boolean tradeLockWanted, boolean localHoldsLock) {
        return !((managedTabOpen || tradeLockWanted) && localHoldsLock);
    }

    /**
     * Pure: true for captain ids carried in Snapshot.officers for visual/stats mirroring that must
     * NEVER be added to FleetDataAPI.addOfficer (so they stay off officer cap and monthly payroll):
     * the Host commander ("@player") and cap-exempt rider officers ("mp_rider_officer_*").
     */
    /**
     * Pure: true when a mirrored captain should be locked with vanilla Misc.setUnremovable ($captain_unremovable).
     * - On a Ride-Along client (riderLocal=true): lock the Host ("@player") and every other human Rider's
     *   mirrored officer so the Fleet Select Captain UI blocks pulling another player out of their ship at
     *   selection time, while leaving the local Rider's own officer and regular AI officers unlocked.
     * - On the Host (riderLocal=false): NEVER lock Rider officers so the Host retains full authority to
     *   reassign any Ride-Along player's ship in the Host's own fleet.
     */
    public static boolean shouldLockMirroredCaptain(String officerId, boolean riderLocal, String localRiderOfficerId) {
        if (!riderLocal || officerId == null || officerId.trim().isEmpty()) return false;
        String id = officerId.trim();
        if ("@player".equals(id)) return true;
        if (RiderProtocol.isRiderOfficerIdentity(id, null)) {
            String mine = localRiderOfficerId == null ? "" : localRiderOfficerId.trim();
            return mine.isEmpty() || !mine.equals(id);
        }
        return false;
    }

    /**
     * Pure: true when the Host is permitted to reassign a peer's ship in the shared Host fleet.
     * Only active Ride-Along peers share the Host's fleet; Own-Fleet guests have completely isolated fleets
     * and can never have their ships reassigned by the Host.
     */
    public static boolean canHostReassignPeerShip(String targetPeerId, String targetRiderOf, String hostPeerId) {
        if (targetPeerId == null || targetPeerId.trim().isEmpty()) return false;
        String host = hostPeerId == null || hostPeerId.trim().isEmpty() ? HOST_PEER_ID : hostPeerId.trim();
        if (targetPeerId.trim().equals(host)) return false;
        return RiderProtocol.isRiderPeer(targetRiderOf);
    }

    public static boolean isNonPoolCaptainId(String officerId) {
        if (officerId == null || officerId.trim().isEmpty()) return false;
        String id = officerId.trim();
        return "@player".equals(id) || RiderProtocol.isRiderOfficerIdentity(id, null);
    }

    /**
     * Pure: true only for regular hired AI officers that belong in FleetDataAPI.getOfficersCopy().
     * Host commander ("@player"), any isPlayer() person, and cap-exempt Rider officers are NEVER
     * eligible for a Guest's officer pool.
     */
    public static boolean isOfficerPoolEligible(String officerId, boolean isPlayer, boolean isRiderOfficer) {
        if (isPlayer || isRiderOfficer) return false;
        if (officerId == null || officerId.trim().isEmpty()) return true;
        return !isNonPoolCaptainId(officerId);
    }

    /**
     * Pure: true when shipId is currently piloted by a human player (the Host's flagship or any
     * active rider's assigned ship).
     */
    public static boolean isHumanPilotedShip(String shipId, String hostFlagshipId, java.util.Set<String> activeRiderShipIds) {
        if (shipId == null || shipId.trim().isEmpty()) return false;
        String id = shipId.trim();
        if (hostFlagshipId != null && !hostFlagshipId.trim().isEmpty() && id.equals(hostFlagshipId.trim())) return true;
        return activeRiderShipIds != null && activeRiderShipIds.contains(id);
    }

    /**
     * Pure: riders can mothball any ship in the shared fleet vanilla-style (including AI-officered
     * and uncrewed ships), EXCEPT their own actively piloted ship and any ship actively piloted by
     * another human player (the Host or another rider).
     */
    public static boolean isMothballAllowedForRider(String shipId, String hostFlagshipId, java.util.Set<String> activeRiderShipIds) {
        return !isHumanPilotedShip(shipId, hostFlagshipId, activeRiderShipIds);
    }

    /** Player-facing notice shown if a rider attempts to mothball a human-piloted ship. */
    public static String mothballHumanPilotedNotice() {
        return "You can't mothball a ship currently piloted by a player.";
    }

    /**
     * Pure: clears mothballed=true on any human-piloted ship inside a rider's edit snapshot.
     * AI-officered and uncrewed ships keep their mothballed state untouched.
     * Returns the list of shipIds whose disallowed mothball was cleared.
     */
    public static List<String> stripDisallowedRiderMothballs(Snapshot edited, String hostFlagshipId,
                                                            java.util.Set<String> activeRiderShipIds) {
        return stripDisallowedRiderMothballs(edited, null, hostFlagshipId, activeRiderShipIds);
    }

    /**
     * As above, and when a disallowed mothball is cleared, restores the ship's CR, suspend-repairs and
     * crash-mothball state from the matching ship in {@code baseline} (vanilla mothballing zeroes CR,
     * so simply un-mothballing would otherwise leave the ship at 0% CR).
     */
    public static List<String> stripDisallowedRiderMothballs(Snapshot edited, Snapshot baseline, String hostFlagshipId,
                                                            java.util.Set<String> activeRiderShipIds) {
        List<String> cleared = new ArrayList<String>();
        if (edited == null || edited.ships == null) return cleared;
        for (ShipRec r : edited.ships) {
            if (r == null || r.shipId == null || r.shipId.isEmpty()) continue;
            if (!isHumanPilotedShip(r.shipId, hostFlagshipId, activeRiderShipIds)) continue;
            if (r.fit == null || r.fit.isEmpty()) continue;
            com.makethefuture.multiplayer.net.TradeProtocol.ShipDesign d =
                    com.makethefuture.multiplayer.net.TradeProtocol.ShipDesign.decodeVariantField(r.fit, r.hullId, r.name);
            if (d != null && d.mothballed) {
                d.mothballed = false;
                com.makethefuture.multiplayer.net.TradeProtocol.ShipDesign b = baselineDesign(baseline, r.shipId);
                if (b != null) {
                    d.cr = b.cr;
                    d.suspendRepairs = b.suspendRepairs;
                    d.crashMothballed = b.crashMothballed;
                }
                r.fit = d.encodeVariantField();
                cleared.add(r.shipId);
            }
        }
        return cleared;
    }

    private static com.makethefuture.multiplayer.net.TradeProtocol.ShipDesign baselineDesign(Snapshot baseline, String shipId) {
        if (baseline == null || shipId == null) return null;
        List<ShipRec> all = new ArrayList<ShipRec>();
        if (baseline.ships != null) all.addAll(baseline.ships);
        if (baseline.mothballed != null) all.addAll(baseline.mothballed);
        for (ShipRec b : all) {
            if (b == null || !shipId.equals(b.shipId) || b.fit == null || b.fit.isEmpty()) continue;
            return com.makethefuture.multiplayer.net.TradeProtocol.ShipDesign.decodeVariantField(b.fit, b.hullId, b.name);
        }
        return null;
    }

    /**
     * Pure: riders can scuttle other fleet ships vanilla-style (including AI-officered and uncrewed
     * ships), EXCEPT their own actively piloted ship and any ship actively piloted by another human
     * player (the Host flagship or another rider's actively piloted ship).
     */
    public static boolean isScuttleAllowedForRider(String shipId, String hostFlagshipId, java.util.Set<String> activeRiderShipIds) {
        return !isHumanPilotedShip(shipId, hostFlagshipId, activeRiderShipIds);
    }

    /** Player-facing notice shown if a rider attempts to scuttle a human-piloted ship. */
    public static String scuttleHumanPilotedNotice() {
        return "You can't scuttle a ship currently piloted by a player.";
    }

    /**
     * Pure: restores any human-piloted ship that was removed/scuttled from a rider's edit snapshot
     * compared to the authoritative baseline snapshot. Preserves the baseline roster index when
     * reinserting. AI-officered and uncrewed ship removals are allowed untouched.
     * Returns the list of shipIds that were restored.
     */
    public static List<String> restoreDisallowedRiderScuttles(Snapshot edited, Snapshot baseline,
                                                              String hostFlagshipId,
                                                              java.util.Set<String> activeRiderShipIds) {
        List<String> restored = new ArrayList<String>();
        if (edited == null || baseline == null || baseline.ships == null) return restored;
        java.util.Set<String> present = new java.util.LinkedHashSet<String>();
        for (ShipRec r : edited.ships) {
            if (r != null && r.shipId != null && !r.shipId.isEmpty()) present.add(r.shipId);
        }
        for (int i = 0; i < baseline.ships.size(); i++) {
            ShipRec orig = baseline.ships.get(i);
            if (orig == null || orig.shipId == null || orig.shipId.isEmpty()) continue;
            if (!isHumanPilotedShip(orig.shipId, hostFlagshipId, activeRiderShipIds)) continue;
            if (present.contains(orig.shipId)) continue;
            ShipRec copy = new ShipRec();
            copy.shipId = orig.shipId;
            copy.hullId = orig.hullId;
            copy.name = orig.name;
            copy.fit = orig.fit;
            copy.captainId = orig.captainId;
            copy.flagship = orig.flagship;
            copy.ownerTag = orig.ownerTag;
            int insertAt = Math.min(i, edited.ships.size());
            edited.ships.add(insertAt, copy);
            present.add(orig.shipId);
            restored.add(orig.shipId);
        }
        return restored;
    }

    /**
     * Pure: a rider holding the fleet edit lock may switch their piloted ship from the Fleet screen
     * to any fleet ship EXCEPT the Host's flagship or a ship currently piloted by another human rider.
     */
    public static boolean isRiderShipSwitchAllowed(String targetShipId, String hostFlagshipId,
                                                   java.util.Set<String> otherRiderShipIds) {
        if (targetShipId == null || targetShipId.trim().isEmpty()) return false;
        String id = targetShipId.trim();
        if (hostFlagshipId != null && !hostFlagshipId.trim().isEmpty() && id.equals(hostFlagshipId.trim())) return false;
        return otherRiderShipIds == null || !otherRiderShipIds.contains(id);
    }

    /** Player-facing notice shown if a rider tries to switch onto another human player's ship. */
    public static String switchHumanPilotedNotice() {
        return "You can't switch to a ship currently piloted by another player.";
    }

    /**
     * Pure: validates a rider ship switch against Host flagship, other human riders' ships,
     * AND the authoritative set of valid fleet ship IDs (blocking forged/non-existent ship IDs).
     */
    public static boolean isRiderShipSwitchAllowed(String targetShipId, String hostFlagshipId,
                                                   java.util.Set<String> otherRiderShipIds,
                                                   java.util.Set<String> validFleetShipIds) {
        if (!isRiderShipSwitchAllowed(targetShipId, hostFlagshipId, otherRiderShipIds)) return false;
        if (validFleetShipIds != null && !validFleetShipIds.isEmpty()) {
            return validFleetShipIds.contains(targetShipId.trim());
        }
        return true;
    }

    /** Player-facing notice shown if a rider tries to reassign another player's ship or captain. */
    public static String captainReassignBlockedNotice() {
        return "You can't reassign a ship or captain controlled by another player.";
    }

    /**
     * Pure: detects whether a rider's Fleet-screen edit requested switching their piloted ship
     * (either by moving their own rider officer portrait onto another ship or by clicking Make Flagship).
     * Returns the target shipId, or "" when the rider stayed on their current ship.
     */
    public static String detectRiderShipSwitch(Snapshot edited, String currentRiderShipId, String riderOfficerId) {
        if (edited == null) return "";
        String cur = currentRiderShipId == null ? "" : currentRiderShipId.trim();
        String off = riderOfficerId == null ? "" : riderOfficerId.trim();
        if (!off.isEmpty() && edited.ships != null) {
            for (ShipRec r : edited.ships) {
                if (r == null || r.shipId == null || r.shipId.isEmpty()) continue;
                if (off.equals(r.captainId) && !r.shipId.equals(cur)) {
                    return r.shipId;
                }
            }
        }
        String flag = edited.flagshipId == null ? "" : edited.flagshipId.trim();
        if (!flag.isEmpty() && !flag.equals(cur)) {
            return flag;
        }
        return "";
    }

    /**
     * Pure: protects human-piloted ships' captain slots from being overwritten by vanilla
     * "Auto-assign officers" or accidental unassignment in a rider's edit push.
     * - The Host's flagship always keeps "@player".
     * - Every active rider ship keeps its rider officer id (except the editing rider's old ship if
     *   they are making a valid ship switch to acceptedSwitchShipId).
     * Returns the list of shipIds whose human captain slot was restored.
     */
    /**
     * Pure: resolves the Host's authoritative flagship shipId for rider guardrail checks.
     * On a Rider, a locally captured baseline has the Rider's own piloted ship as flagshipId
     * (because apply() sets the Rider's assigned ship as the local flagship), so the Host's
     * authoritative mirror snapshot or the ship commanded by "@player" must take precedence
     * over baseline.flagshipId.
     */
    public static String resolveHostFlagshipId(Snapshot authoritativeMirror, Snapshot baseline,
                                               boolean isHostSide, String fleetFlagshipId) {
        if (!isHostSide) {
            if (authoritativeMirror != null && authoritativeMirror.flagshipId != null
                    && !authoritativeMirror.flagshipId.isEmpty()) {
                return authoritativeMirror.flagshipId;
            }
            String fromMirror = findShipByCaptain(authoritativeMirror, "@player");
            if (!fromMirror.isEmpty()) return fromMirror;
            String fromBase = findShipByCaptain(baseline, "@player");
            if (!fromBase.isEmpty()) return fromBase;
            if (baseline != null && baseline.flagshipId != null && !baseline.flagshipId.isEmpty()) {
                return baseline.flagshipId;
            }
            return "";
        }
        if (baseline != null && baseline.flagshipId != null && !baseline.flagshipId.isEmpty()) {
            return baseline.flagshipId;
        }
        return fleetFlagshipId == null ? "" : fleetFlagshipId;
    }

    private static String findShipByCaptain(Snapshot snap, String captainId) {
        if (snap == null || snap.ships == null || captainId == null || captainId.isEmpty()) return "";
        for (ShipRec r : snap.ships) {
            if (r != null && r.shipId != null && !r.shipId.isEmpty() && captainId.equals(r.captainId)) {
                return r.shipId;
            }
        }
        return "";
    }

    public static List<String> protectHumanCaptains(Snapshot edited, Snapshot baseline, String hostFlagshipId,
                                                    java.util.Map<String, String> activeRiderShipToOfficerId,
                                                    String editingRiderOldShipId, String acceptedSwitchShipId) {
        List<String> protectedIds = new ArrayList<String>();
        if (edited == null || edited.ships == null) return protectedIds;
        String hFlag = hostFlagshipId == null ? "" : hostFlagshipId.trim();
        String oldShip = editingRiderOldShipId == null ? "" : editingRiderOldShipId.trim();
        String newShip = acceptedSwitchShipId == null ? "" : acceptedSwitchShipId.trim();
        boolean switching = !newShip.isEmpty() && !newShip.equals(oldShip);
        java.util.Map<String, String> baselineCaptains = new java.util.LinkedHashMap<String, String>();
        if (baseline != null && baseline.ships != null) {
            for (ShipRec b : baseline.ships) {
                if (b != null && b.shipId != null && !b.shipId.isEmpty()) {
                    baselineCaptains.put(b.shipId, b.captainId == null ? "" : b.captainId);
                }
            }
        }
        // Collect all non-editing human captain IDs that must NEVER appear on a non-assigned ship.
        String editingOwnOfficer = activeRiderShipToOfficerId == null ? null : activeRiderShipToOfficerId.get(oldShip);
        if ((editingOwnOfficer == null || editingOwnOfficer.isEmpty()) && !oldShip.isEmpty()) {
            String bc = baselineCaptains.get(oldShip);
            if (RiderProtocol.isRiderOfficerIdentity(bc, null)) editingOwnOfficer = bc;
        }
        java.util.Set<String> lockedOtherHumanOfficers = new java.util.LinkedHashSet<String>();
        if (activeRiderShipToOfficerId != null) {
            for (java.util.Map.Entry<String, String> en : activeRiderShipToOfficerId.entrySet()) {
                if (en.getValue() != null && !en.getValue().isEmpty()
                        && !en.getValue().equals(editingOwnOfficer)) {
                    lockedOtherHumanOfficers.add(en.getValue());
                }
            }
        }
        for (String bc : baselineCaptains.values()) {
            if (RiderProtocol.isRiderOfficerIdentity(bc, null) && !bc.equals(editingOwnOfficer)) {
                lockedOtherHumanOfficers.add(bc);
            }
        }

        for (ShipRec r : edited.ships) {
            if (r == null || r.shipId == null || r.shipId.isEmpty()) continue;
            if (!hFlag.isEmpty() && hFlag.equals(r.shipId)) {
                if (!"@player".equals(r.captainId)) {
                    r.captainId = "@player";
                    protectedIds.add(r.shipId);
                }
                continue;
            }
            String expectedRiderOff = activeRiderShipToOfficerId == null ? null : activeRiderShipToOfficerId.get(r.shipId);
            if ((expectedRiderOff == null || expectedRiderOff.isEmpty()) && baselineCaptains.containsKey(r.shipId)) {
                String bc = baselineCaptains.get(r.shipId);
                if (RiderProtocol.isRiderOfficerIdentity(bc, null)) expectedRiderOff = bc;
            }
            if (expectedRiderOff != null && !expectedRiderOff.isEmpty()) {
                if (switching && r.shipId.equals(oldShip)) {
                    // Rider switched away from oldShip: clear any stale copy of their own rider officer on oldShip.
                    if (expectedRiderOff.equals(r.captainId)) r.captainId = "";
                    continue;
                }
                if (!expectedRiderOff.equals(r.captainId)) {
                    r.captainId = expectedRiderOff;
                    protectedIds.add(r.shipId);
                }
                continue;
            }
            // Non-human-assigned destination ship: NEVER allow a Rider edit to drop the Host ("@player")
            // or another Rider's officer onto this ship (prevents duplicate-captain UI/CR/salary fight loops).
            if ("@player".equals(r.captainId) || lockedOtherHumanOfficers.contains(r.captainId)) {
                String prev = baselineCaptains.get(r.shipId);
                if (prev == null || "@player".equals(prev) || lockedOtherHumanOfficers.contains(prev)) {
                    prev = "";
                }
                r.captainId = prev;
                protectedIds.add(r.shipId);
            }
        }
        return protectedIds;
    }

    /**
     * Pure: protects non-pool human player OfficerRec entries ("@player" and other Riders' officers)
     * in a Rider's edit snapshot from being deleted or tampered with by a malicious or glitched client.
     * Returns the list of officer IDs that were restored from baseline.
     */
    public static List<String> protectHumanOfficers(Snapshot edited, Snapshot baseline, String editingRiderOfficerId) {
        List<String> restored = new ArrayList<String>();
        if (edited == null || baseline == null || baseline.officers == null) return restored;
        String ownOff = editingRiderOfficerId == null ? "" : editingRiderOfficerId.trim();
        java.util.Map<String, OfficerRec> baseProtected = new java.util.LinkedHashMap<String, OfficerRec>();
        for (OfficerRec bo : baseline.officers) {
            if (bo == null || bo.id == null || bo.id.trim().isEmpty()) continue;
            String id = bo.id.trim();
            if ("@player".equals(id) || (RiderProtocol.isRiderOfficerIdentity(id, null) && !id.equals(ownOff))) {
                baseProtected.put(id, bo);
            }
        }
        if (baseProtected.isEmpty()) return restored;
        java.util.Map<String, Integer> editIndex = new java.util.LinkedHashMap<String, Integer>();
        for (int i = 0; i < edited.officers.size(); i++) {
            OfficerRec eo = edited.officers.get(i);
            if (eo != null && eo.id != null && !eo.id.trim().isEmpty()) {
                editIndex.put(eo.id.trim(), Integer.valueOf(i));
            }
        }
        for (java.util.Map.Entry<String, OfficerRec> en : baseProtected.entrySet()) {
            String id = en.getKey();
            OfficerRec orig = en.getValue();
            Integer idx = editIndex.get(id);
            if (idx == null) {
                edited.officers.add(copyOfficerRec(orig));
                restored.add(id);
            } else {
                OfficerRec cur = edited.officers.get(idx.intValue());
                if (!officerRecEquals(cur, orig)) {
                    edited.officers.set(idx.intValue(), copyOfficerRec(orig));
                    restored.add(id);
                }
            }
        }
        return restored;
    }

    // ------------------------------------------------------------------ lock

    /** Host-authoritative fleet-wide single-editor lock with monotonic token and revision tracking. */
    public static final class EditLock {
        private String holderPeerId = "";
        private String holderName = "";
        private long token = 0L;
        private long grantedAtSeq = 0L;
        private long lastAppliedEditSeq = 0L;

        public synchronized boolean isHeld() { return !holderPeerId.isEmpty(); }
        public synchronized String holderPeerId() { return holderPeerId; }
        public synchronized String holderName() { return holderName; }
        public synchronized long token() { return token; }
        public synchronized long grantedAtSeq() { return grantedAtSeq; }
        public synchronized long lastAppliedEditSeq() { return lastAppliedEditSeq; }
        public synchronized boolean isHeldBy(String peerId) {
            return peerId != null && !holderPeerId.isEmpty() && holderPeerId.equals(peerId);
        }

        /** Grants the lock to peerId if free or already held by peerId. Returns true when granted. */
        public synchronized boolean request(String peerId, String name) {
            return request(peerId, name, 0L);
        }

        /** Grants the lock to peerId and records the authoritative fleet seq at acquisition time. */
        public synchronized boolean request(String peerId, String name, long currentSeq) {
            if (peerId == null || peerId.trim().isEmpty()) return false;
            String p = peerId.trim();
            if (holderPeerId.isEmpty()) {
                holderPeerId = p;
                holderName = name == null ? "" : name.trim();
                token++;
                grantedAtSeq = Math.max(0L, currentSeq);
                lastAppliedEditSeq = 0L;
                return true;
            }
            if (holderPeerId.equals(p)) {
                holderName = name == null ? "" : name.trim();
                return true;
            }
            return false;
        }

        /** Advances the highest applied per-lock edit sequence number for replay protection. */
        public synchronized void recordAppliedEditSeq(long editSeq) {
            if (editSeq > lastAppliedEditSeq) lastAppliedEditSeq = editSeq;
        }

        /** Releases the lock only if peerId holds it. */
        public synchronized boolean release(String peerId) {
            if (!isHeldBy(peerId)) return false;
            holderPeerId = "";
            holderName = "";
            grantedAtSeq = 0L;
            lastAppliedEditSeq = 0L;
            return true;
        }

        /** Auto-release when the holder disconnects. */
        public synchronized boolean onPeerDisconnected(String peerId) {
            return release(peerId);
        }

        public synchronized void clear() {
            holderPeerId = "";
            holderName = "";
            grantedAtSeq = 0L;
            lastAppliedEditSeq = 0L;
        }
    }

    /**
     * Pure: an edit push is accepted only from the current lock holder, so a stale or conflicting
     * push from a player who never held (or already lost) the lock cannot overwrite the shared fleet.
     */
    public static boolean acceptEditPush(EditLock lock, String fromPeerId) {
        return lock != null && lock.isHeldBy(fromPeerId);
    }

    /**
     * Pure: Host-authoritative validation for live and final edit pushes.
     * Rejects non-holders, stale lock tokens from previous lock sessions, replayed edit sequence
     * numbers, and stale-revision pushes captured before the lock's grantedAtSeq.
     */
    public static boolean acceptEditPush(EditLock lock, String fromPeerId, long lockToken,
                                         long editSeq, long baseSeq, long currentSeq) {
        if (lock == null || !lock.isHeldBy(fromPeerId)) return false;
        if (lockToken <= 0L || lockToken != lock.token()) return false;
        if (editSeq <= 0L || editSeq <= lock.lastAppliedEditSeq()) return false;
        if (baseSeq >= 0L && lock.grantedAtSeq() > 0L && baseSeq < lock.grantedAtSeq()) return false;
        if (currentSeq > 0L && baseSeq > currentSeq) return false;
        return true;
    }

    /** Pure: true when the active lock holder should stream a live Fleet/Cargo edit while the tab stays open. */
    public static boolean shouldStreamLiveEdit(boolean tabOpen, boolean holdsLock, boolean modalOpen,
                                               long nowMs, long lastPushMs, long intervalMs, boolean changed) {
        return tabOpen && holdsLock && !modalOpen && changed && (nowMs - lastPushMs >= intervalMs);
    }

    /** Pure: true when a newly spawned local cargo_pods entity must be purged because another player holds the lock. */
    public static boolean shouldPurgeUnauthorizedPodSpawn(boolean lockHeldByOther, boolean localHoldsLock) {
        return lockHeldByOther && !localHoldsLock;
    }

    /**
     * Pure security invariant for shared-fleet cargo ejects: for every item/commodity,
     * resultingFleetCargo + spawnedPodCargo must never exceed initialCargo (blocks 2x duplication).
     */
    public static boolean validateCargoEjectConservation(java.util.Map<String, Float> initialCargo,
                                                         java.util.Map<String, Float> resultingFleetCargo,
                                                         java.util.Map<String, Float> spawnedPodCargo) {
        if (initialCargo == null) return false;
        java.util.Set<String> keys = new java.util.LinkedHashSet<String>(initialCargo.keySet());
        if (resultingFleetCargo != null) keys.addAll(resultingFleetCargo.keySet());
        if (spawnedPodCargo != null) keys.addAll(spawnedPodCargo.keySet());
        for (String k : keys) {
            float init = initialCargo.containsKey(k) ? Math.max(0f, initialCargo.get(k)) : 0f;
            float rem = (resultingFleetCargo != null && resultingFleetCargo.containsKey(k))
                    ? Math.max(0f, resultingFleetCargo.get(k)) : 0f;
            float pod = (spawnedPodCargo != null && spawnedPodCargo.containsKey(k))
                    ? Math.max(0f, spawnedPodCargo.get(k)) : 0f;
            if (rem + pod > init + 0.01f) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ snapshot

    private static boolean shipRecEquals(ShipRec a, ShipRec b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return safeStr(a.shipId).equals(safeStr(b.shipId))
                && safeStr(a.hullId).equals(safeStr(b.hullId))
                && safeStr(a.name).equals(safeStr(b.name))
                && safeStr(a.fit).equals(safeStr(b.fit))
                && safeStr(a.captainId).equals(safeStr(b.captainId))
                && safeStr(a.ownerTag).equals(safeStr(b.ownerTag));
    }

    private static ShipRec copyShipRec(ShipRec s) {
        ShipRec c = new ShipRec();
        c.shipId = safeStr(s.shipId);
        c.hullId = safeStr(s.hullId);
        c.name = safeStr(s.name);
        c.fit = safeStr(s.fit);
        c.captainId = safeStr(s.captainId);
        c.flagship = s.flagship;
        c.ownerTag = safeStr(s.ownerTag);
        return c;
    }

    private static boolean officerRecEquals(OfficerRec a, OfficerRec b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return safeStr(a.id).equals(safeStr(b.id))
                && safeStr(a.first).equals(safeStr(b.first))
                && safeStr(a.last).equals(safeStr(b.last))
                && safeStr(a.gender).equals(safeStr(b.gender))
                && safeStr(a.portrait).equals(safeStr(b.portrait))
                && safeStr(a.personality).equals(safeStr(b.personality))
                && safeStr(a.rankId).equals(safeStr(b.rankId))
                && safeStr(a.postId).equals(safeStr(b.postId))
                && safeStr(a.aiCoreId).equals(safeStr(b.aiCoreId))
                && a.level == b.level
                && a.xp == b.xp
                && a.skills.equals(b.skills);
    }

    public static OfficerRec copyOfficerRec(OfficerRec o) {
        OfficerRec c = new OfficerRec();
        c.id = safeStr(o.id);
        c.first = safeStr(o.first);
        c.last = safeStr(o.last);
        c.gender = safeStr(o.gender);
        c.portrait = safeStr(o.portrait);
        c.personality = safeStr(o.personality);
        c.rankId = safeStr(o.rankId);
        c.postId = safeStr(o.postId);
        c.aiCoreId = safeStr(o.aiCoreId);
        c.level = o.level;
        c.xp = o.xp;
        c.skills.addAll(o.skills);
        return c;
    }

    private static String safeStr(String s) { return s == null ? "" : s; }

    /**
     * Pure 3-way Host-arbitrated delta merge for simultaneous Fleet/Refit/Cargo/Officers editing.
     * Merges only the changes between {@code riderBase} and {@code riderEdited} onto the live
     * {@code hostNow} snapshot. On same-ship or same-officer conflict (both Host and Rider modified
     * the exact same record since {@code riderBase}), first-in-wins (Host's live state wins).
     * Resources and cargo items use additive deltas clamped to >= 0, and non-market edits can
     * never mint credits ({@code allowPositiveCredits == false}) or Story Points.
     */
    public static Snapshot mergeConcurrentEdit(Snapshot hostNow, Snapshot riderBase, Snapshot riderEdited,
                                               boolean allowPositiveCredits) {
        if (hostNow == null) return riderEdited;
        if (riderEdited == null) return hostNow;
        Snapshot base = riderBase != null ? riderBase : hostNow;

        Snapshot out = new Snapshot();
        out.seq = hostNow.seq;
        out.storyPoints = hostNow.storyPoints;
        out.bonusXp = hostNow.bonusXp;
        out.flagshipId = safeStr(hostNow.flagshipId);
        out.requestedRiderShipId = safeStr(riderEdited.requestedRiderShipId);

        long dCredits = riderEdited.credits - base.credits;
        if (!allowPositiveCredits && dCredits > 0L) dCredits = 0L;
        out.credits = Math.max(0L, hostNow.credits + dCredits);

        out.supplies = Math.max(0f, hostNow.supplies + (riderEdited.supplies - base.supplies));
        out.fuel = Math.max(0f, hostNow.fuel + (riderEdited.fuel - base.fuel));
        out.crew = Math.max(0, hostNow.crew + (riderEdited.crew - base.crew));
        out.marines = Math.max(0, hostNow.marines + (riderEdited.marines - base.marines));

        // 3-way merge ships by shipId (first-in-wins on same-ship conflict; zero duplication)
        java.util.Map<String, ShipRec> baseShips = new java.util.LinkedHashMap<String, ShipRec>();
        for (ShipRec s : base.ships) if (s != null && !safeStr(s.shipId).isEmpty()) baseShips.put(s.shipId, s);
        java.util.Map<String, ShipRec> editShips = new java.util.LinkedHashMap<String, ShipRec>();
        for (ShipRec s : riderEdited.ships) if (s != null && !safeStr(s.shipId).isEmpty()) editShips.put(s.shipId, s);
        java.util.Set<String> seenShips = new java.util.LinkedHashSet<String>();
        for (ShipRec hs : hostNow.ships) {
            if (hs == null || safeStr(hs.shipId).isEmpty() || !seenShips.add(hs.shipId)) continue;
            ShipRec bs = baseShips.get(hs.shipId);
            ShipRec es = editShips.get(hs.shipId);
            if (bs != null && es == null) {
                // Rider removed this ship: only remove if Host didn't modify it concurrently.
                if (shipRecEquals(hs, bs)) continue;
                out.ships.add(copyShipRec(hs));
            } else if (bs != null && es != null && !shipRecEquals(es, bs)) {
                // Rider modified this ship: apply only if Host didn't modify the same ship concurrently.
                if (shipRecEquals(hs, bs)) {
                    ShipRec mergedShip = copyShipRec(es);
                    mergedShip.flagship = hs.flagship;
                    out.ships.add(mergedShip);
                } else {
                    out.ships.add(copyShipRec(hs));
                }
            } else {
                out.ships.add(copyShipRec(hs));
            }
        }
        // Preserve any mothballed ships from hostNow (apply rider removals only if unmodified)
        java.util.Map<String, ShipRec> baseMoth = new java.util.LinkedHashMap<String, ShipRec>();
        for (ShipRec s : base.mothballed) if (s != null && !safeStr(s.shipId).isEmpty()) baseMoth.put(s.shipId, s);
        java.util.Map<String, ShipRec> editMoth = new java.util.LinkedHashMap<String, ShipRec>();
        for (ShipRec s : riderEdited.mothballed) if (s != null && !safeStr(s.shipId).isEmpty()) editMoth.put(s.shipId, s);
        for (ShipRec hm : hostNow.mothballed) {
            if (hm == null || safeStr(hm.shipId).isEmpty()) continue;
            ShipRec bm = baseMoth.get(hm.shipId);
            ShipRec em = editMoth.get(hm.shipId);
            if (bm != null && em == null && shipRecEquals(hm, bm)) continue;
            out.mothballed.add(copyShipRec(hm));
        }

        // 3-way merge officers by id (first-in-wins on same-officer conflict; zero duplication)
        java.util.Map<String, OfficerRec> baseOff = new java.util.LinkedHashMap<String, OfficerRec>();
        for (OfficerRec o : base.officers) if (o != null && !safeStr(o.id).isEmpty()) baseOff.put(o.id, o);
        java.util.Map<String, OfficerRec> editOff = new java.util.LinkedHashMap<String, OfficerRec>();
        for (OfficerRec o : riderEdited.officers) if (o != null && !safeStr(o.id).isEmpty()) editOff.put(o.id, o);
        java.util.Set<String> seenOff = new java.util.LinkedHashSet<String>();
        for (OfficerRec ho : hostNow.officers) {
            if (ho == null || safeStr(ho.id).isEmpty() || !seenOff.add(ho.id)) continue;
            OfficerRec bo = baseOff.get(ho.id);
            OfficerRec eo = editOff.get(ho.id);
            if (isNonPoolCaptainId(ho.id)) {
                // Non-pool human player officers ("@player" and cap-exempt rider officers) are Host-authoritative.
                out.officers.add(copyOfficerRec(ho));
            } else if (bo != null && eo == null) {
                if (officerRecEquals(ho, bo)) continue;
                out.officers.add(copyOfficerRec(ho));
            } else if (bo != null && eo != null && !officerRecEquals(eo, bo)) {
                out.officers.add(officerRecEquals(ho, bo) ? copyOfficerRec(eo) : copyOfficerRec(ho));
            } else {
                out.officers.add(copyOfficerRec(ho));
            }
        }
        for (OfficerRec eo : riderEdited.officers) {
            if (eo == null || safeStr(eo.id).isEmpty() || isNonPoolCaptainId(eo.id)) continue;
            if (!baseOff.containsKey(eo.id) && seenOff.add(eo.id)) {
                out.officers.add(copyOfficerRec(eo));
            }
        }

        // 3-way merge cargo items (additive per-item delta on TradeProtocol.Bundle)
        String hItems = safeStr(hostNow.items);
        String bItems = safeStr(base.items);
        String eItems = safeStr(riderEdited.items);
        if (eItems.equals(bItems)) {
            out.items = hItems;
        } else {
            TradeProtocol.Bundle hb = TradeProtocol.decodeBundle(hItems);
            TradeProtocol.Bundle bb = TradeProtocol.decodeBundle(bItems);
            TradeProtocol.Bundle eb = TradeProtocol.decodeBundle(eItems);
            java.util.Map<String, TradeProtocol.Entry> mergedMap = new java.util.LinkedHashMap<String, TradeProtocol.Entry>();
            for (TradeProtocol.Entry en : hb.entries) {
                String k = en.canonicalKey();
                TradeProtocol.Entry ex = mergedMap.get(k);
                if (ex == null) mergedMap.put(k, new TradeProtocol.Entry(en.kind, en.type, en.id, en.data, en.count));
                else mergedMap.put(k, new TradeProtocol.Entry(ex.kind, ex.type, ex.id, ex.data, ex.count + en.count));
            }
            java.util.Map<String, Double> baseQty = new java.util.LinkedHashMap<String, Double>();
            for (TradeProtocol.Entry en : bb.entries) {
                String k = en.canonicalKey();
                baseQty.put(k, (baseQty.containsKey(k) ? baseQty.get(k) : 0.0) + en.count);
            }
            java.util.Map<String, TradeProtocol.Entry> editMap = new java.util.LinkedHashMap<String, TradeProtocol.Entry>();
            for (TradeProtocol.Entry en : eb.entries) {
                String k = en.canonicalKey();
                TradeProtocol.Entry ex = editMap.get(k);
                if (ex == null) editMap.put(k, new TradeProtocol.Entry(en.kind, en.type, en.id, en.data, en.count));
                else editMap.put(k, new TradeProtocol.Entry(ex.kind, ex.type, ex.id, ex.data, ex.count + en.count));
            }
            java.util.Set<String> allKeys = new java.util.LinkedHashSet<String>();
            allKeys.addAll(baseQty.keySet());
            allKeys.addAll(editMap.keySet());
            for (String k : allKeys) {
                double bq = baseQty.containsKey(k) ? baseQty.get(k) : 0.0;
                TradeProtocol.Entry ee = editMap.get(k);
                double eq = ee != null ? ee.count : 0.0;
                double delta = eq - bq;
                if (Math.abs(delta) < 1e-6) continue;
                TradeProtocol.Entry he = mergedMap.get(k);
                double hq = he != null ? he.count : 0.0;
                double next = Math.max(0.0, hq + delta);
                if (next <= 1e-6) {
                    mergedMap.remove(k);
                } else {
                    TradeProtocol.Entry tmpl = he != null ? he : ee;
                    if (tmpl != null) {
                        mergedMap.put(k, new TradeProtocol.Entry(tmpl.kind, tmpl.type, tmpl.id, tmpl.data, next));
                    }
                }
            }
            TradeProtocol.Bundle resBundle = new TradeProtocol.Bundle();
            resBundle.entries.addAll(mergedMap.values());
            out.items = TradeProtocol.encodeBundle(resBundle);
        }
        return out;
    }

    public static final class ShipRec {
        public String shipId = "";
        public String hullId = "";
        public String name = "";
        public String fit = "";
        /** Captain officer id, "@player" for the Host commander, or "" for none. */
        public String captainId = "";
        public boolean flagship = false;
        public String ownerTag = "";
    }

    public static final class OfficerRec {
        public String id = "";
        public String first = "";
        public String last = "";
        public String gender = "MALE";
        public String portrait = "";
        public String personality = "";
        public String rankId = "";
        public String postId = "";
        public String aiCoreId = "";
        public int level = 1;
        public long xp = 0L;
        /** "skillId=level" entries. */
        public final List<String> skills = new ArrayList<String>();
    }

    public static final class Snapshot {
        public long seq = 0L;
        public long credits = 0L;
        public float supplies = 0f;
        public float fuel = 0f;
        public int crew = 0;
        public int marines = 0;
        public int storyPoints = 0;
        public long bonusXp = 0L;
        /** Optional shipId when a rider switches piloted ship from the Fleet screen. */
        public String requestedRiderShipId = "";
        public String flagshipId = "";
        /** Cargo items other than supplies, fuel, crew and marines (TradeProtocol bundle encoding). */
        public String items = "";
        public final List<ShipRec> ships = new ArrayList<ShipRec>();
        public final List<OfficerRec> officers = new ArrayList<OfficerRec>();
        /** Mothballed ships stored in cargo. */
        public final List<ShipRec> mothballed = new ArrayList<ShipRec>();

        public int shipCount() { return ships.size(); }
    }

    private static final char RS = '\u001e';
    private static final char US = '\u001f';
    private static final char GS = '\u001d';

    private static String e(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') sb.append("\\\\");
            else if (c == RS) sb.append("\\r");
            else if (c == US) sb.append("\\u");
            else if (c == GS) sb.append("\\g");
            else sb.append(c);
        }
        return sb.toString();
    }

    private static String d(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 'r') sb.append(RS);
                else if (n == 'u') sb.append(US);
                else if (n == 'g') sb.append(GS);
                else sb.append(n);
            } else sb.append(c);
        }
        return sb.toString();
    }

    private static List<String> splitRaw(String s, char sep) {
        return WireCodec.splitBackslashRaw(s, sep);
    }

    private static void ship(StringBuilder sb, ShipRec s) {
        sb.append(RS).append("S").append(US).append(e(s.shipId)).append(US).append(e(s.hullId))
          .append(US).append(e(s.name)).append(US).append(e(s.fit)).append(US).append(e(s.captainId))
          .append(US).append(s.flagship ? "1" : "0").append(US).append(e(s.ownerTag));
    }

    public static String encodeSnapshot(Snapshot s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("H").append(US).append(s.seq).append(US).append(s.credits).append(US).append(s.supplies)
          .append(US).append(s.fuel).append(US).append(s.crew).append(US).append(s.marines)
          .append(US).append(e(s.flagshipId)).append(US).append(e(s.items))
          .append(US).append(Math.max(0, s.storyPoints)).append(US).append(Math.max(0L, s.bonusXp))
          .append(US).append(e(s.requestedRiderShipId));
        for (ShipRec r : s.ships) ship(sb, r);
        for (ShipRec r : s.mothballed) {
            sb.append(RS).append("M").append(US).append(e(r.shipId)).append(US).append(e(r.hullId))
              .append(US).append(e(r.name)).append(US).append(e(r.fit));
        }
        for (OfficerRec o : s.officers) {
            sb.append(RS).append("O").append(US).append(e(o.id)).append(US).append(e(o.first)).append(US).append(e(o.last))
              .append(US).append(e(o.gender)).append(US).append(e(o.portrait)).append(US).append(e(o.personality))
              .append(US).append(e(o.rankId)).append(US).append(e(o.postId)).append(US).append(e(o.aiCoreId))
              .append(US).append(o.level);
            StringBuilder sk = new StringBuilder();
            for (String k : o.skills) {
                if (sk.length() > 0) sk.append(GS);
                sk.append(e(k));
            }
            sb.append(US).append(sk).append(US).append(Math.max(0L, o.xp));
        }
        return sb.toString();
    }

    private static String at(List<String> f, int i) { return i < f.size() ? d(f.get(i)) : ""; }
    private static float pf(String s) { try { return WireCodec.parseFiniteFloat(s.trim()); } catch (RuntimeException e) { return 0f; } }
    private static long pl(String s) { try { return Long.parseLong(s.trim()); } catch (RuntimeException e) { return 0L; } }
    private static int pi(String s) { try { return Integer.parseInt(s.trim()); } catch (RuntimeException e) { return 0; } }

    public static Snapshot decodeSnapshot(String text) {
        Snapshot s = new Snapshot();
        if (text == null || text.isEmpty()) return s;
        for (String rec : splitRaw(text, RS)) {
            List<String> f = splitRaw(rec, US);
            if (f.isEmpty()) continue;
            String k = f.get(0);
            if ("H".equals(k)) {
                s.seq = pl(at(f, 1));
                s.credits = pl(at(f, 2));
                s.supplies = pf(at(f, 3));
                s.fuel = pf(at(f, 4));
                s.crew = pi(at(f, 5));
                s.marines = pi(at(f, 6));
                s.flagshipId = at(f, 7);
                s.items = at(f, 8);
                if (f.size() > 9) s.storyPoints = Math.max(0, pi(at(f, 9)));
                if (f.size() > 10) s.bonusXp = Math.max(0L, pl(at(f, 10)));
                if (f.size() > 11) s.requestedRiderShipId = at(f, 11);
            } else if ("S".equals(k) && f.size() >= 5) {
                ShipRec r = new ShipRec();
                r.shipId = at(f, 1); r.hullId = at(f, 2); r.name = at(f, 3); r.fit = at(f, 4);
                r.captainId = at(f, 5); r.flagship = "1".equals(at(f, 6)); r.ownerTag = at(f, 7);
                s.ships.add(r);
            } else if ("M".equals(k) && f.size() >= 5) {
                ShipRec r = new ShipRec();
                r.shipId = at(f, 1); r.hullId = at(f, 2); r.name = at(f, 3); r.fit = at(f, 4);
                s.mothballed.add(r);
            } else if ("O".equals(k) && f.size() >= 3) {
                OfficerRec o = new OfficerRec();
                o.id = at(f, 1); o.first = at(f, 2); o.last = at(f, 3); o.gender = at(f, 4);
                o.portrait = at(f, 5); o.personality = at(f, 6); o.rankId = at(f, 7); o.postId = at(f, 8);
                o.aiCoreId = at(f, 9); o.level = pi(at(f, 10));
                if (f.size() > 11 && !f.get(11).isEmpty()) {
                    for (String sk : splitRaw(f.get(11), GS)) o.skills.add(d(sk));
                }
                if (f.size() > 12) o.xp = Math.max(0L, pl(at(f, 12)));
                s.officers.add(o);
            }
        }
        return s;
    }

    public static Bundle decodeItems(String items) {
        return TradeProtocol.decodeBundle(items == null ? "" : items);
    }

    public static MultiplayerMessage syncMessage(Snapshot s, String toPeerId) {
        MultiplayerMessage m = new MultiplayerMessage(SHARED_FLEET_SYNC).put("snap", encodeSnapshot(s));
        if (toPeerId != null && !toPeerId.isEmpty()) m.put("to", toPeerId);
        return m;
    }

    // ------------------------------------------------------------------ upkeep pinning

    /** Mutable resource view used by the pure pinning rule (and mirrored by tests). */
    public static final class Resources {
        public float supplies;
        public float fuel;
        public long credits;
        public int crew;
        public int marines;
        public Resources(float supplies, float fuel, long credits, int crew, int marines) {
            this.supplies = supplies; this.fuel = fuel; this.credits = credits; this.crew = crew; this.marines = marines;
        }
    }

    /**
     * Pure: while the local rider does NOT hold the single-editor lock, pin local supplies, fuel,
     * credits, crew and marines to the latest authoritative Host snapshot. Vanilla drains crew/marine
     * supplies in LogisticsModule.advance from cargo crew counts (no stat multiplier) and charges
     * monthly crew/officer salaries in CoreScript.reportEconomyTick, so stat zeroing alone cannot
     * stop drift. While the rider holds the lock, local edits are left untouched.
     * Returns true when any value changed.
     */
    public static boolean pinResources(Resources local, Snapshot authoritative, boolean localHoldsLock) {
        if (local == null || authoritative == null || localHoldsLock) return false;
        boolean changed = false;
        if (Math.abs(local.supplies - authoritative.supplies) > 0.0001f) { local.supplies = authoritative.supplies; changed = true; }
        if (Math.abs(local.fuel - authoritative.fuel) > 0.0001f) { local.fuel = authoritative.fuel; changed = true; }
        if (local.credits != authoritative.credits) { local.credits = authoritative.credits; changed = true; }
        if (local.crew != authoritative.crew) { local.crew = authoritative.crew; changed = true; }
        if (local.marines != authoritative.marines) { local.marines = authoritative.marines; changed = true; }
        return changed;
    }

    // ------------------------------------------------------------------ HUD

    /** Shared pool values shown on rider rows of the Players HUD. */
    public static final class SharedPool {
        public final long credits;
        public final int ships;
        public final float fuelRatio;
        public final float supplies;
        public final float supplyDays;
        public SharedPool(long credits, int ships, float fuelRatio, float supplies, float supplyDays) {
            this.credits = credits; this.ships = ships; this.fuelRatio = fuelRatio;
            this.supplies = supplies; this.supplyDays = supplyDays;
        }
    }

    /**
     * Pure: picks the shared pool for rider rows. Prefers the Host row (index of the Host peer);
     * returns null when no Host row is known.
     */
    public static int hostRowIndex(List<String> peerIds, String hostPeerId) {
        if (peerIds == null) return -1;
        for (int i = 0; i < peerIds.size(); i++) {
            if (hostPeerId.equals(peerIds.get(i))) return i;
        }
        return -1;
    }

    /** Pure: combat scope for a local rider: only the assigned rider ship counts as the rider's own. */
    public static boolean riderCombatShipAllowed(boolean localRider, String assignedShipId, String memberId) {
        if (!localRider) return true;
        if (assignedShipId == null || assignedShipId.isEmpty()) return true;
        return assignedShipId.equals(memberId);
    }

    static Map<String, String> debugMap() { return new LinkedHashMap<String, String>(); }
}
