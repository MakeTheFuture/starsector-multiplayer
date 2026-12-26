[... earlier output omitted: 1300 lines, 67509 characters dropped from the start ...]
                m.getStats().getMinCrewMod().modifyMult(MOD_ID, 0f);
            }
        } catch (RuntimeException ignored) {}
    }

    private void clearLocalRiderModifiers(SectorAPI sector) {
        releaseRiderNoEngaging("no longer riding");
        try {
            CampaignFleetAPI pf = sector == null ? null : sector.getPlayerFleet();
            if (pf == null) return;
            pf.setHidden(false);
            if (pf.getStats() != null) {
                pf.getStats().getDetectedRangeMod().unmodify(MOD_ID);
                pf.getStats().getSensorProfileMod().unmodify(MOD_ID);
                pf.getStats().getFuelUseNormalMult().unmodify(MOD_ID);
                pf.getStats().getFuelUseHyperMult().unmodify(MOD_ID);
            }
            for (FleetMemberAPI m : pf.getFleetData().getMembersListCopy()) {
                if (m == null || m.getStats() == null) continue;
                m.getStats().getSuppliesPerMonth().unmodify(MOD_ID);
                m.getStats().getFuelUseMod().unmodify(MOD_ID);
                m.getStats().getMinCrewMod().unmodify(MOD_ID);
            }
        } catch (RuntimeException ignored) {}
    }

    private void lockGuestFleetToHost(SectorAPI sector, CampaignFleetAPI pf, MultiplayerMessage hostState,
                                      CampaignFleetAPI hostStandIn) {
        try {
            String hostLocId = hostState.get("loc", "");
            LocationAPI hostLoc = PartnerFleetController.resolveLocation(sector, hostLocId);
            float hx = hostState.getFloat("x", 0f);
            float hy = hostState.getFloat("y", 0f);
            float hvx = hostState.getFloat("vx", 0f);
            float hvy = hostState.getFloat("vy", 0f);
            float hfacing = hostState.getFloat("facing", pf.getFacing());

            if (hostLoc != null && pf.getContainingLocation() != hostLoc) {
                LocationAPI cur = pf.getContainingLocation();
                if (cur != null) cur.removeEntity(pf);
                hostLoc.addEntity(pf);
                sector.setCurrentLocation(hostLoc);
            }
            // Prefer the Host's smoothly interpolated stand-in fleet coordinates when in the same location.
            if (hostStandIn != null && hostStandIn.isAlive()
                    && hostStandIn.getContainingLocation() == pf.getContainingLocation()
                    && hostStandIn.getLocation() != null) {
                hx = hostStandIn.getLocation().x;
                hy = hostStandIn.getLocation().y;
                hfacing = hostStandIn.getFacing();
                if (hostStandIn.getVelocity() != null) {
                    hvx = hostStandIn.getVelocity().x;
                    hvy = hostStandIn.getVelocity().y;
                }
            }
            pf.clearAssignments();
            pf.setLocation(hx, hy);
            pf.setVelocity(hvx, hvy);
            pf.setFacing(hfacing);
            pf.setMoveDestination(hx, hy);
        } catch (RuntimeException ignored) {}
    }

    private void enforceGuestOwnershipAndSyncRefit(CampaignFleetAPI pf, MultiplayerSession session) {
        try {
            String myShipId = getLocalRiderShipId();
            if (myShipId.isEmpty()) return;
            List<FleetMemberAPI> members = pf.getFleetData().getMembersListCopy();
            FleetMemberAPI riderShip = null;
            for (FleetMemberAPI m : members) {
                if (m == null || m.isFighterWing()) continue;
                if (RiderProtocol.canGuestModifyShip(true, myShipId, m.getId())) {
                    riderShip = m;
                }
            }
            // The rider's local fleet is a mirror of the Host's shared fleet, so other Host ships stay.
            // Only the assigned rider ship is watched for refit changes.
            // If the rider ship was somehow sold/removed in a market UI, restore it from the last known fit.
            if (riderShip == null && !localRiderLastFit.isEmpty()) {
                ShipDesign d = ShipDesign.decodeVariantField(localRiderLastFit, localRiderHullId, localRiderShipName);
                d.shipId = myShipId;
                riderShip = PlayerGoods.createShipFromDesign(d);
                if (riderShip != null) {
                    riderShip.setId(myShipId);
                    pf.getFleetData().addFleetMember(riderShip);
                    riderShip.setFlagship(true);
                }
                return;
            }
            if (riderShip == null) return;

            ShipDesign current = PlayerGoods.captureShipDesign(riderShip);
            String encoded = current.encodeVariantField();
            String curName = riderShip.getShipName() == null ? "" : riderShip.getShipName();
            if (!encoded.equals(localRiderLastFit) || !curName.equals(localRiderShipName)) {
                localRiderLastFit = encoded;
                localRiderShipName = curName;
                RiderRefit refit = new RiderRefit();
                refit.riderPeerId = session.getMyPeerId();
                refit.shipId = myShipId;
                refit.shipName = curName;
                refit.fit = encoded;
                session.send(refit.toMessage(getLocalRiderOf()));
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: rider refit sync error", e);
        }
    }

    /** Guest side: sends post-battle hull, CR, destruction/disabled state, and refit back to the Host. */
    public void sendPostBattleResult(SectorAPI sector, String battleId) {
        if (!isLocalRider() || sector == null) return;
        MultiplayerSession session = MultiplayerSession.get();
        if (!session.isLinked()) return;
        String shipId = getLocalRiderShipId();
        if (shipId.isEmpty()) return;

        CampaignFleetAPI pf = sector.getPlayerFleet();
        FleetMemberAPI m = findRiderMember(pf, shipId, "");
        RiderCombatResult res = new RiderCombatResult();
        res.battleId = battleId == null ? "" : battleId;
        res.riderPeerId = session.getMyPeerId();
        res.shipId = shipId;
        if (m == null) {
            res.destroyed = true;
            res.hullFrac = 0f;
            res.cr = 0f;
        } else {
            float hf = m.getStatus() == null ? 1f : m.getStatus().getHullFraction();
            float cr = m.getRepairTracker() == null ? 0.7f : m.getRepairTracker().getCR();
            res.hullFrac = Math.max(0f, Math.min(1f, hf));
            res.cr = Math.max(0f, Math.min(1f, cr));
            res.disabled = (hf <= 0.001f);
            res.destroyed = false;
            try {
                res.fit = PlayerGoods.captureShipDesign(m).encodeVariantField();
            } catch (RuntimeException ignored) {}
        }
        session.send(res.toMessage(getLocalRiderOf()));
    }

    // ------------------------------------------------------------------ incoming messages

    private void handleMessage(SectorAPI sector, MultiplayerSession session, MultiplayerMessage m) {
        if (m == null) return;
        String to = m.get("to", "").trim();
        String me = session == null ? "" : session.localPeerId();
        if (!to.isEmpty() && !me.isEmpty() && !to.equals(me)) return;
        if (com.makethefuture.multiplayer.net.SharedFleetProtocol.isSharedFleetMessage(m.type)) {
            SharedFleetMirrorController.get().enqueue(m);
            return;
        }
        if (RiderProtocol.RIDER_ASSIGN.equals(m.type)) {
            if (!session.isHostSide()) {
                RiderAssignment a = RiderAssignment.fromMessage(m);
                if (a != null && !a.riderPeerId.isEmpty() && !me.isEmpty() && !a.riderPeerId.equals(me)) return;
                applyAssignmentOnGuest(sector, a);
            }
        } else if (RiderProtocol.RIDER_REFIT.equals(m.type)) {
            if (session.isHostSide()) {
                applyRefitOnHost(sector, RiderRefit.fromMessage(m));
            }
        } else if (RiderProtocol.RIDER_COMBAT_RESULT.equals(m.type)) {
            if (session.isHostSide()) {
                applyCombatResultOnHost(sector, RiderCombatResult.fromMessage(m));
            }
        } else if (RiderProtocol.RIDER_REJOIN_CHECK.equals(m.type)) {
            if (session.isHostSide()) {
                answerRejoinCheckOnHost(sector, session, RiderProtocol.RiderRejoinCheck.fromMessage(m));
            }
        } else if (RiderProtocol.RIDER_REJOIN_CHOICE.equals(m.type)) {
            if (session.isHostSide()) {
                receiveRejoinChoiceOnHost(sector, session, RiderProtocol.RiderRejoinChoice.fromMessage(m));
            }
        } else if (RiderProtocol.RIDER_JOIN_DECISION.equals(m.type)) {
            if (!session.isHostSide()) {
                receiveJoinDecisionOnGuest(sector, session, m);
            }
        } else if (RiderProtocol.FLEET_WARNING_POPUP.equals(m.type)) {
            if (!session.isHostSide()) {
                FleetWarningPopupController.get().receiveOnRider(m);
            }
        }
    }

    /**
     * Host side: answers a rider guest's RIDER_REJOIN_CHECK with RIDER_REJOIN_STATUS for the ship
     * remembered under that guest's stable owner key (nodeId from HELLO, else its peerId).
     */
    private void answerRejoinCheckOnHost(SectorAPI sector, MultiplayerSession session, RiderProtocol.RiderRejoinCheck chk) {
        if (chk == null || session == null) return;
        String peerId = chk.riderPeerId == null ? "" : chk.riderPeerId.trim();
        if (peerId.isEmpty()) return;
        CampaignFleetAPI hostFleet = sector == null ? null : sector.getPlayerFleet();
        String ownerKey = ownerKeyForPeer(session, peerId);
        if (ownerKey.isEmpty()) ownerKey = peerId;
        RememberedShipStatus st;
        synchronized (this) {
            st = rejoinSnapshots.get(peerId);
        }
        if (st == null) {
            // No snapshot yet (check arrived before the first Host campaign tick): nothing has been
            // assigned to this connection yet, so the live history is the remembered state.
            st = checkRememberedShipOnHost(hostFleet, ownerKey);
            synchronized (this) {
                rejoinSnapshots.put(peerId, st);
                rejoinSnapshotOwners.put(peerId, ownerKey);
            }
        }
        RiderProtocol.RiderRejoinStatus reply = new RiderProtocol.RiderRejoinStatus();
        reply.riderPeerId = peerId;
        reply.ownerKey = ownerKey;
        reply.ship = st;
        session.send(reply.toMessage(peerId));
        log.info("Multiplayer: RIDER_REJOIN_CHECK from " + peerId + " owner=" + ownerKey + " -> RIDER_REJOIN_STATUS " + st);
    }

    private static boolean myShipIdEquals(FleetMemberAPI m, String id) {
        return m.getId() != null && m.getId().equals(id);
    }

    private void applyAssignmentOnGuest(SectorAPI sector, RiderAssignment a) {
        if (a == null || a.shipId.isEmpty()) return;
        CampaignFleetAPI pf = sector.getPlayerFleet();
        if (pf == null) return;
        try {
            ShipDesign d = ShipDesign.decodeVariantField(a.fit, a.hullId, a.shipName);
            d.shipId = a.shipId;
            FleetMemberAPI ship = PlayerGoods.createShipFromDesign(d);
            if (ship == null) return;
            ship.setId(a.shipId);
            if (ship.getStatus() != null) ship.getStatus().setHullFraction(a.hullFrac);
            if (ship.getRepairTracker() != null) ship.getRepairTracker().setCR(a.cr);

            // Mirrored playerFleet: keep the mirrored Host ships and make sure the assigned rider ship is present.
            FleetMemberAPI present = null;
            for (FleetMemberAPI old : new ArrayList<FleetMemberAPI>(pf.getFleetData().getMembersListCopy())) {
                if (old != null && myShipIdEquals(old, a.shipId)) present = old;
            }
            if (present == null) {
                pf.getFleetData().addFleetMember(ship);
                present = ship;
            }
            present.setFlagship(true);

            synchronized (this) {
                localRiderActive = true;
                localRiderOf = a.hostPeerId.isEmpty() ? MultiplayerSession.HOST_PEER_ID : a.hostPeerId;
                localRiderShipId = a.shipId;
                localRiderShipName = ship.getShipName() == null ? a.shipName : ship.getShipName();
                localRiderHullId = a.hullId;
                localRiderLastFit = PlayerGoods.captureShipDesign(ship).encodeVariantField();
                localAssignmentApplied = true;
            }
            applyLocalRiderModifiers(pf);
            GuestFleetController.get().markReadyExternal();

            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui != null) {
                MultiplayerChatUI.recordSystemNotice("Riding in Host's fleet aboard " + localRiderShipName + ".");
                ui.addMessage("Multiplayer: Riding in Host's fleet aboard " + localRiderShipName + ".",
                        Misc.getPositiveHighlightColor());
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to apply rider assignment on guest", e);
        }
    }

    /** Host side: applies a validated refit from a rider guest onto the real FleetMemberAPI. */
    public boolean applyRefitOnHost(SectorAPI sector, RiderRefit refit) {
        if (sector == null || refit == null || refit.shipId.isEmpty() || refit.fit.isEmpty()) return false;
        CampaignFleetAPI hostFleet = sector.getPlayerFleet();
        if (hostFleet == null) return false;
        // Ownership isolation: verify this peer actually owns this rider ship.
        String assignedId = getAssignedShipForPeer(refit.riderPeerId);
        if (!RiderProtocol.canGuestModifyShip(true, assignedId, refit.shipId)) {
            log.warn("Multiplayer: blocked unauthorized rider refit from " + refit.riderPeerId + " for ship " + refit.shipId);
            return false;
        }
        String ownerKey = ownerKeyForPeer(MultiplayerSession.get(), refit.riderPeerId);
        FleetMemberAPI target = findRiderMember(hostFleet, refit.shipId, ownerKey);
        if (target == null) return false;

        try {
            ShipDesign d = ShipDesign.decodeVariantField(refit.fit, target.getHullId(), refit.shipName);
            FleetMemberAPI rebuilt = PlayerGoods.createShipFromDesign(d);
            if (rebuilt == null || rebuilt.getVariant() == null) return false;
            ShipVariantAPI v = rebuilt.getVariant().clone();
            target.setVariant(v, false, true);
            if (refit.shipName != null && !refit.shipName.trim().isEmpty()) {
                target.setShipName(refit.shipName.trim());
            }
            // Refit replaces the variant, so re-tag with the stable owner key.
            tagRiderOwner(hostFleet, target, ownerKey);
            recordRiderShipAlive(hostFleet, ownerKey, target);
            target.updateStats();
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to apply rider refit on Host", e);
            return false;
        }
    }

    /** Host side: writes post-battle hull, CR, destruction/disabled state, and refit onto the real FleetMemberAPI. */
    public boolean applyCombatResultOnHost(SectorAPI sector, RiderCombatResult res) {
        if (sector == null || res == null || res.shipId.isEmpty()) return false;
        CampaignFleetAPI hostFleet = sector.getPlayerFleet();
        if (hostFleet == null) return false;
        String assignedId = getAssignedShipForPeer(res.riderPeerId);
        if (!assignedId.isEmpty() && !RiderProtocol.canGuestModifyShip(true, assignedId, res.shipId)) {
            return false;
        }
        FleetMemberAPI target = findRiderMember(hostFleet, res.shipId,
                ownerKeyForPeer(MultiplayerSession.get(), res.riderPeerId));
        if (target == null) return false;

        try {
            if (res.destroyed) {
                String lostKey = ownerKeyForPeer(MultiplayerSession.get(), res.riderPeerId);
                String tagged = getRiderOwner(hostFleet, target);
                if (!tagged.isEmpty()) lostKey = tagged;
                markRiderHistory(hostFleet, lostKey, RiderProtocol.REMEMBERED_DESTROYED, target);
                clearRiderOwner(hostFleet, target);
                hostFleet.getFleetData().removeFleetMember(target);
                return true;
            }
            if (res.fit != null && !res.fit.isEmpty()) {
                RiderRefit rf = new RiderRefit();
                rf.riderPeerId = res.riderPeerId;
                rf.shipId = res.shipId;
                rf.shipName = target.getShipName();
                rf.fit = res.fit;
                applyRefitOnHost(sector, rf);
            }
            if (target.getStatus() != null) {
                if (res.disabled) {
                    target.getStatus().disable();
                } else {
                    target.getStatus().setHullFraction(res.hullFrac);
                }
            }
            if (target.getRepairTracker() != null) {
                target.getRepairTracker().setCR(res.cr);
            }
            target.updateStats();
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to apply rider combat result on Host", e);
            return false;
        }
    }

    private static int hullSizeRank(ShipAPI.HullSize hs) {
        if (hs == ShipAPI.HullSize.FRIGATE) return 1;
        if (hs == ShipAPI.HullSize.DESTROYER) return 2;
        if (hs == ShipAPI.HullSize.CRUISER) return 3;
        if (hs == ShipAPI.HullSize.CAPITAL_SHIP) return 4;
        return 2;
    }

    // ------------------------------------------------------------------ Host join approval & 30-ship shelving

    /** Host side: one rider request waiting for the Host's approval. */
    static final class PendingJoinRequest {
        String peerId = "";
        String riderName = "";
        /** first_join, rejoin, import, host_assign, or fresh. */
        String request = RiderProtocol.JOIN_REQUEST_FIRST;
        String ships = "";
        boolean rejoinPath = false;
    }

    private final Map<String, PendingJoinRequest> pendingJoinRequests = new LinkedHashMap<String, PendingJoinRequest>();
    /** Host side: riders the Host declined, held until they send a new choice. */
    private final Set<String> declinedJoinPeers = new LinkedHashSet<String>();
    private final List<String> approvalQueue = new ArrayList<String>();
    private RiderHostApprovalDialogPlugin activeApprovalDialog = null;
    private String activeApprovalPeer = "";
    /** Host side: decision made in the dialog, applied on the next Host tick. */
    private String decidedApprovalPeer = "";
    private boolean decidedApprovalApproved = false;
    private List<String> decidedApprovalShelve = new ArrayList<String>();
    /** Host side: shelve picks chosen by the Host for the request currently being executed. */

    /** Guest side: the Host declined this rider's request; offer the ship options again. */
    private boolean guestDeclinedPending = false;
    private boolean guestWaitingForApproval = false;
    /**
     * When true, rider requests wait for an explicit Host decision even when there is no campaign UI
     * (used by unit tests). Otherwise, with no campaign UI (headless protocol tests), requests are auto-approved.
     */
    public static volatile boolean requireApprovalWithoutUi = false;

    static boolean hostApprovalInteractive() {
        if (requireApprovalWithoutUi) return true;
        try {
            SectorAPI sector = Global.getSector();
            return sector != null && sector.getCampaignUI() != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static int fleetShipCap() {
        try {
            int cap = Global.getSettings().getMaxShipsInFleet();
            if (cap > 0) return cap;
        } catch (RuntimeException ignored) {}
        return RiderProtocol.FLEET_SHIP_CAP;
    }

    private void queueJoinApprovalOnHost(MultiplayerSession session, CampaignFleetAPI hostFleet,
                                         MultiplayerSession.RemotePeer rp, String request, String ships,
                                         boolean rejoinPath) {
        if (rp == null || rp.id == null) return;
        synchronized (this) {
            if (pendingJoinRequests.containsKey(rp.id)) return;
            PendingJoinRequest p = new PendingJoinRequest();
            p.peerId = rp.id;
            p.riderName = rp.name == null ? "" : rp.name;
            p.request = request == null || request.isEmpty() ? RiderProtocol.JOIN_REQUEST_FIRST : request;
            p.ships = ships == null ? "" : ships;
            p.rejoinPath = rejoinPath;
            pendingJoinRequests.put(rp.id, p);
            approvalQueue.add(rp.id);
            declinedJoinPeers.remove(rp.id);
        }
        log.info("Multiplayer: rider join request from " + rp.id + " '" + RiderProtocol.riderDisplayName(rp.name)
                + "' request=" + request + " awaiting Host approval (fleet " + countFleetShips(hostFleet) + "/"
                + fleetShipCap() + ")");
        if (!hostApprovalInteractive()) {
            PendingJoinRequest p;
            synchronized (this) {
                p = pendingJoinRequests.remove(rp.id);
                approvalQueue.remove(rp.id);
            }
            if (p == null) return;
            SectorAPI sector = null;
            try { sector = Global.getSector(); } catch (RuntimeException ignored) {}
            log.info("Multiplayer: rider join request from " + rp.id + " auto-approved (no campaign UI)");
            approveJoinRequestOnHost(sector, session, hostFleet, rp, p, new ArrayList<String>(), true);
        }
    }

    /** Called by the approval dialog. Stored and applied on the next Host campaign tick. */
    public synchronized void onHostApprovalDecision(String peerId, boolean approved, List<String> shelvePicks) {
        decidedApprovalPeer = peerId == null ? "" : peerId;
        decidedApprovalApproved = approved;
        decidedApprovalShelve = shelvePicks == null ? new ArrayList<String>() : new ArrayList<String>(shelvePicks);
    }

    private int incomingShipCount(PendingJoinRequest p) {
        if (RiderProtocol.REJOIN_CHOICE_FRESH.equals(p.request)) return 1;
        if (RiderProtocol.REJOIN_CHOICE_IMPORT.equals(p.request)) {
            GuestFleetController.FleetRecord rec = GuestFleetController.parse(p.ships);
            return rec == null ? 0 : rec.ships.size();
        }
        return 0;
    }

    /** Host ships that may be shelved: not the flagship, not a fighter wing, not piloted or owned by a connected rider. */
    private List<FleetMemberAPI> shelvableHostShips(MultiplayerSession session, CampaignFleetAPI hostFleet) {
        List<FleetMemberAPI> out = new ArrayList<FleetMemberAPI>();
        Set<String> riderShips;
        synchronized (this) { riderShips = new LinkedHashSet<String>(hostRiderShips.values()); }
        try {
            for (FleetMemberAPI m : hostFleet.getFleetData().getMembersListCopy()) {
                if (m == null || m.isFighterWing() || m.isFlagship()) continue;
                if (riderShips.contains(m.getId())) continue;
                String owner = getRiderOwner(hostFleet, m);
                // Never shelve a ship tagged for a rider, connected or remembered for a returning rider.
                if (!owner.isEmpty()) continue;
                out.add(m);
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    private RiderHostApprovalDialogPlugin.Request buildApprovalView(MultiplayerSession session, CampaignFleetAPI hostFleet,
                                                                    PendingJoinRequest p) {
        RiderHostApprovalDialogPlugin.Request v = new RiderHostApprovalDialogPlugin.Request();
        v.peerId = p.peerId;
        v.riderName = p.riderName;
        v.cap = fleetShipCap();
        v.fleetShips = countFleetShips(hostFleet);
        String shipName = "";
        String pref = "";
        List<String> imported = new ArrayList<String>();
        MultiplayerSession.RemotePeer rp = findPeer(session, p.peerId);
        if (RiderProtocol.REJOIN_CHOICE_IMPORT.equals(p.request)) {
            GuestFleetController.FleetRecord rec = GuestFleetController.parse(p.ships);
            if (rec != null) {
                for (GuestFleetController.ShipRecord sr : rec.ships) {
                    if (sr == null) continue;
                    String n = sr.name == null || sr.name.trim().isEmpty() ? sr.hull : sr.name;
                    imported.add(n == null ? "" : n);
                }
            }
        } else if (RiderProtocol.REJOIN_CHOICE_REJOIN.equals(p.request)) {
            RememberedShipStatus st;
            synchronized (this) { st = rejoinSnapshots.get(p.peerId); }
            if (st != null) shipName = st.shipName == null ? "" : st.shipName;
        } else if (!RiderProtocol.REJOIN_CHOICE_FRESH.equals(p.request)) {
            pref = rp == null || rp.riderShipId == null ? "" : rp.riderShipId;
            FleetMemberAPI predicted = predictHostAssignedShip(session, hostFleet, rp);
            if (predicted != null) shipName = safeName(predicted);
        }
        v.requestedShip = RiderProtocol.describeRequestedShip(p.request, shipName, imported, pref);
        int incoming = incomingShipCount(p);
        v.shelveNeeded = RiderProtocol.shipsToShelve(v.fleetShips, incoming, v.cap);
        if (v.shelveNeeded > 0) {
            for (FleetMemberAPI m : shelvableHostShips(session, hostFleet)) {
                v.shelveCandidates.add(new RiderHostApprovalDialogPlugin.ShelveCandidate(m.getId(), safeName(m)));
            }
        }
        return v;
    }

    private static MultiplayerSession.RemotePeer findPeer(MultiplayerSession session, String peerId) {
        if (session == null || peerId == null) return null;
        for (MultiplayerSession.RemotePeer p : session.getRemotePeers()) {
            if (p != null && peerId.equals(p.id)) return p;
        }
        return null;
    }

    /** Host side: the ship assignRiderShipOnHost would pick, without changing anything. */
    private FleetMemberAPI predictHostAssignedShip(MultiplayerSession session, CampaignFleetAPI hostFleet,
                                                   MultiplayerSession.RemotePeer rp) {
        if (rp == null || hostFleet == null) return null;
        try {
            String ownerKey = ownerKeyForPeer(session, rp);
            FleetMemberAPI chosen = findRiderMember(hostFleet, rp.riderShipId, ownerKey);
            if (chosen != null && isPilotedByOtherRider(session, rp.id, chosen.getId())) chosen = null;
            if (chosen != null && !chosen.isFlagship()) return chosen;
            List<ShipCandidate> candidates = new ArrayList<ShipCandidate>();
            for (FleetMemberAPI m : hostFleet.getFleetData().getMembersListCopy()) {
                if (m == null || m.isFighterWing()) continue;
                String sizeName = "";
                int rank = 2;
                ShipAPI.HullSize hs = m.getHullSpec() == null ? null : m.getHullSpec().getHullSize();
                if (hs != null) { sizeName = hs.name(); rank = hullSizeRank(hs); }
                candidates.add(new ShipCandidate(m.getId(), m.getHullId(), m.getShipName(), sizeName, rank,
                        m.isFlagship(), m.isMothballed()));
            }
            Set<String> assigned;
            synchronized (this) { assigned = new LinkedHashSet<String>(hostRiderShips.values()); }
            ShipCandidate pick = RiderProtocol.pickRiderShip(candidates, assigned, rp.riderShipId);
            return pick == null ? null : findRiderMember(hostFleet, pick.id, "");
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Host side: show queued approval dialogs, apply decisions, drop requests from riders who left. */
    private void advanceJoinApprovalOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet) {
        Set<String> live = new LinkedHashSet<String>();
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && RiderProtocol.isRiderPeer(rp.riderOf)) live.add(rp.id);
        }
        synchronized (this) {
            for (String gone : new ArrayList<String>(pendingJoinRequests.keySet())) {
                if (!live.contains(gone)) {
                    pendingJoinRequests.remove(gone);
                    approvalQueue.remove(gone);
                    log.info("Multiplayer: rider join request from " + gone + " dropped (left before the Host decided)");
                }
            }
            declinedJoinPeers.retainAll(live);
        }

        String dPeer;
        boolean dApproved;
        List<String> dShelve;
        synchronized (this) {
            dPeer = decidedApprovalPeer;
            dApproved = decidedApprovalApproved;
            dShelve = decidedApprovalShelve;
            decidedApprovalPeer = "";
        }
        if (dPeer != null && !dPeer.isEmpty()) {
            PendingJoinRequest p;
            synchronized (this) { p = pendingJoinRequests.remove(dPeer); approvalQueue.remove(dPeer); }
            activeApprovalDialog = null;
            activeApprovalPeer = "";
            MultiplayerSession.RemotePeer rp = findPeer(session, dPeer);
            if (p != null && rp != null) {
                if (dApproved) {
                    approveJoinRequestOnHost(sector, session, hostFleet, rp, p, dShelve);
                } else {
                    declineJoinRequestOnHost(sector, session, rp, p);
                }
            }
        }

        if (activeApprovalDialog != null) {
            CampaignUIAPI ui = sector.getCampaignUI();
            InteractionDialogAPI cur = ui == null ? null : ui.getCurrentInteractionDialog();
            boolean stillOpen = cur != null && cur.getPlugin() == activeApprovalDialog;
            if (!stillOpen) {
                if (!activeApprovalDialog.wasDecided()) {
                    synchronized (this) {
                        if (pendingJoinRequests.containsKey(activeApprovalPeer) && !approvalQueue.contains(activeApprovalPeer)) {
                            approvalQueue.add(0, activeApprovalPeer);
                        }
                    }
                    log.info("Multiplayer: rider join approval dialog for " + activeApprovalPeer
                            + " closed without a decision, will ask again");
                }
                activeApprovalDialog = null;
                activeApprovalPeer = "";
            }
            return;
        }
        if (activeDisconnectDialog != null) return;
        String next = null;
        synchronized (this) {
            while (!approvalQueue.isEmpty() && next == null) {
                String id = approvalQueue.remove(0);
                if (pendingJoinRequests.containsKey(id)) next = id;
            }
        }
        if (next == null) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null || ui.isShowingDialog() || ui.isShowingMenu() || sector.isInNewGameAdvance()) {
            synchronized (this) { approvalQueue.add(0, next); }
            return;
        }
        PendingJoinRequest p;
        synchronized (this) { p = pendingJoinRequests.get(next); }
        if (p == null) return;
        RiderHostApprovalDialogPlugin d = new RiderHostApprovalDialogPlugin(buildApprovalView(session, hostFleet, p));
        if (ui.showInteractionDialog(d, hostFleet)) {
            activeApprovalDialog = d;
            activeApprovalPeer = next;
            RiderProtocol.RiderJoinDecision waiting = new RiderProtocol.RiderJoinDecision();
            waiting.riderPeerId = next;
            waiting.status = RiderProtocol.JOIN_STATUS_WAITING;
            session.send(waiting.toMessage());
            log.info("Multiplayer: rider join approval dialog shown for " + next + " request=" + p.request
                    + " ship='" + d.getRequest().requestedShip + "' shelveNeeded=" + d.getRequest().shelveNeeded);
        } else {
            synchronized (this) { approvalQueue.add(0, next); }
        }
    }

    private void approveJoinRequestOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet,
                                          MultiplayerSession.RemotePeer rp, PendingJoinRequest p, List<String> shelvePicks) {
        approveJoinRequestOnHost(sector, session, hostFleet, rp, p, shelvePicks, false);
    }

    private void approveJoinRequestOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet,
                                          MultiplayerSession.RemotePeer rp, PendingJoinRequest p, List<String> shelvePicks,
                                          boolean autoApproved) {
        int incoming = incomingShipCount(p);
        int need = RiderProtocol.shipsToShelve(countFleetShips(hostFleet), incoming, fleetShipCap());
        List<String> shelved = new ArrayList<String>();
        if (need > 0) {
            List<FleetMemberAPI> eligible = shelvableHostShips(session, hostFleet);
            List<FleetMemberAPI> chosen = new ArrayList<FleetMemberAPI>();
            if (shelvePicks != null) {
                for (String id : shelvePicks) {
                    for (FleetMemberAPI m : eligible) {
                        if (m.getId() != null && m.getId().equals(id) && !chosen.contains(m)) chosen.add(m);
                    }
                }
            }
            for (FleetMemberAPI m : eligible) {
                if (chosen.size() >= need) break;
                if (!chosen.contains(m)) chosen.add(m);
            }
            if (chosen.size() < need) {
                log.info("Multiplayer: rider join approval for " + rp.id + " cannot make room: need to shelve " + need
                        + " ship(s) but only " + chosen.size() + " can be shelved; declining");
                if (!autoApproved) {
                    declineJoinRequestOnHost(sector, session, rp, p);
                    return;
                }
                // Headless auto-approval keeps the earlier behavior: add what fits, fall back to Host assignment.
                need = 0;
            }
            for (int i = 0; i < need; i++) {
                if (shelveHostShip(hostFleet, chosen.get(i), rp.id)) shelved.add(safeName(chosen.get(i)));
            }
            if (shelved.size() < need && !autoApproved) {
                log.info("Multiplayer: rider join approval for " + rp.id + " shelving failed; declining");
                declineJoinRequestOnHost(sector, session, rp, p);
                return;
            }
        }
        if (p.rejoinPath) {
            RiderProtocol.RiderRejoinChoice c = new RiderProtocol.RiderRejoinChoice();
            c.riderPeerId = rp.id;
            c.choice = p.request;
            c.ships = p.ships;
            synchronized (this) { approvedRejoinExecutions.add(rp.id); }
            executeRejoinChoiceOnHost(sector, session, hostFleet, rp, c, false);
            synchronized (this) { approvedRejoinExecutions.remove(rp.id); }
        } else {
            assignRiderShipOnHost(sector, session, hostFleet, rp);
        }
        String assigned;
        synchronized (this) { assigned = hostRiderShips.get(rp.id); }
        RiderProtocol.RiderJoinDecision dec = new RiderProtocol.RiderJoinDecision();
        dec.riderPeerId = rp.id;
        boolean assignedOk = assigned != null && !assigned.isEmpty();
        dec.status = assignedOk ? RiderProtocol.JOIN_STATUS_APPROVED : RiderProtocol.JOIN_STATUS_DECLINED;
        session.send(dec.toMessage());
        log.info("Multiplayer: rider join request from " + rp.id + " approved by Host request=" + p.request
                + " assigned=" + (assigned == null ? "" : assigned)
                + (shelved.isEmpty() ? "" : " shelved=" + shelved)
                + " (fleet " + countFleetShips(hostFleet) + "/" + fleetShipCap() + ")");
        if (!shelved.isEmpty()) {
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            StringBuilder sb = new StringBuilder("Shelved ");
            for (int i = 0; i < shelved.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(shelved.get(i));
            }
            sb.append(" to make room. Shelved ships come back when a slot opens or the rider leaves.");
            MultiplayerChatUI.recordSystemNotice(sb.toString());
            if (ui != null) ui.addMessage("Multiplayer: " + sb, Misc.getHighlightColor());
        }
    }

    private void declineJoinRequestOnHost(SectorAPI sector, MultiplayerSession session, MultiplayerSession.RemotePeer rp,
                                          PendingJoinRequest p) {
        synchronized (this) { declinedJoinPeers.add(rp.id); }
        RiderProtocol.RiderJoinDecision dec = new RiderProtocol.RiderJoinDecision();
        dec.riderPeerId = rp.id;
        dec.status = RiderProtocol.JOIN_STATUS_DECLINED;
        session.send(dec.toMessage());
        log.info("Multiplayer: rider join request from " + rp.id + " declined by Host request=" + p.request);
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        String note = "You declined " + RiderProtocol.riderDisplayName(rp.name) + "'s request to ride in your fleet.";
        MultiplayerChatUI.recordSystemNotice(note);
        if (ui != null) ui.addMessage("Multiplayer: " + note, Misc.getHighlightColor());
    }


    /**
     * Host side: safety net right before rider ships are added. If the fleet filled up between the approval
     * dialog and execution, shelve eligible Host ships so the incoming ships still fit under the cap.
     */
    private void makeRoomForRiderShipsOnHost(MultiplayerSession session, CampaignFleetAPI hostFleet,
                                             MultiplayerSession.RemotePeer rp, int incoming) {
        int need = RiderProtocol.shipsToShelve(countFleetShips(hostFleet), incoming, fleetShipCap());
        if (need <= 0) return;
        List<FleetMemberAPI> eligible = shelvableHostShips(session, hostFleet);
        int done = 0;
        for (FleetMemberAPI m : eligible) {
            if (done >= need) break;
            if (shelveHostShip(hostFleet, m, rp.id)) done++;
        }
        if (done < need) {
            log.info("Multiplayer: could not shelve enough Host ships for rider " + rp.id + " (needed " + need
                    + ", shelved " + done + "); ships that do not fit are not added");
        }
    }


    // ---- shelved ship backup in Host fleet memory, so a rider edit push can never lose a shelved ship

    static final String MEM_SHELVED_BACKUP = "$mp_riderShelvedBackup";
    /** Host side: live shelved ship objects, so a wiped stored ship is put back exactly (fit, captain, CR). */
    private final Map<String, FleetMemberAPI> shelvedLive = new LinkedHashMap<String, FleetMemberAPI>();

    @SuppressWarnings("unchecked")
    static LinkedHashMap<String, String> readShelvedBackup(CampaignFleetAPI hostFleet) {
        LinkedHashMap<String, String> out = new LinkedHashMap<String, String>();
        try {
            Object o = hostFleet.getMemoryWithoutUpdate().get(MEM_SHELVED_BACKUP);
            if (o instanceof Map) {
                for (Map.Entry<Object, Object> e : ((Map<Object, Object>) o).entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    static void writeShelvedBackup(CampaignFleetAPI hostFleet, Map<String, String> backup) {
        try {
            if (backup == null || backup.isEmpty()) hostFleet.getMemoryWithoutUpdate().unset(MEM_SHELVED_BACKUP);
            else hostFleet.getMemoryWithoutUpdate().set(MEM_SHELVED_BACKUP, new LinkedHashMap<String, String>(backup));
        } catch (RuntimeException ignored) {}
    }

    static void saveShelvedBackup(CampaignFleetAPI hostFleet, FleetMemberAPI m) {
        try {
            ShipDesign d = PlayerGoods.captureShipDesign(m);
            String hull = m.getHullId() == null ? "" : m.getHullId();
            String name = m.getShipName() == null ? "" : m.getShipName();
            String fit = d == null ? "" : d.encodeVariantField();
            LinkedHashMap<String, String> b = readShelvedBackup(hostFleet);
            b.put(m.getId(), hull + "\n" + name + "\n" + fit);
            writeShelvedBackup(hostFleet, b);
        } catch (RuntimeException ignored) {}
    }

    /**
     * Host side: called after a rider's shared fleet edit is applied on the Host. Any shelved ship that the
     * edit removed from storage (or moved back into the fleet while it is still shelved) is put back into
     * storage, rebuilt from the Host fleet memory backup if the stored ship itself is gone.
     */
    public void protectShelvedShipsOnHost(CampaignFleetAPI hostFleet) {
        if (hostFleet == null || hostFleet.getFleetData() == null) return;
        List<String> ids = readShelvedIds(hostFleet);
        if (ids.isEmpty()) return;
        try {
            CargoAPI cargo = hostFleet.getCargo();
            if (cargo == null) return;
            if (cargo.getMothballedShips() == null) {
                cargo.initMothballedShips(com.fs.starfarer.api.impl.campaign.ids.Factions.PLAYER);
            }
            com.fs.starfarer.api.campaign.FleetDataAPI store = cargo.getMothballedShips();
            if (store == null) return;
            LinkedHashMap<String, String> backup = readShelvedBackup(hostFleet);
            for (String id : ids) {
                FleetMemberAPI inStore = null;
                for (FleetMemberAPI m : store.getMembersListCopy()) {
                    if (m != null && id.equals(m.getId())) { inStore = m; break; }
                }
                FleetMemberAPI inFleet = null;
                for (FleetMemberAPI m : hostFleet.getFleetData().getMembersListCopy()) {
                    if (m != null && id.equals(m.getId())) { inFleet = m; break; }
                }
                if (inFleet != null && !inFleet.isFlagship()) {
                    hostFleet.getFleetData().removeFleetMember(inFleet);
                    if (inStore == null) store.addFleetMember(inFleet);
                    log.info("Multiplayer: shelved Host ship " + id + " was moved back into the fleet by a shared edit, returned to shelved storage");
                    continue;
                }
                if (inStore != null) continue;
                FleetMemberAPI live = shelvedLive.get(id);
                if (live != null) {
                    store.addFleetMember(live);
                    log.info("Multiplayer: shelved Host ship " + id + " was removed by a shared fleet edit, returned to shelved storage");
                    continue;
                }
                String rec = backup.get(id);
                if (rec == null) {
                    log.warn("Multiplayer: shelved Host ship " + id + " is missing from storage and has no backup");
                    continue;
                }
                String[] parts = rec.split("\\n", -1);
                String hull = parts.length > 0 ? parts[0] : "";
                String name = parts.length > 1 ? parts[1] : "";
                String fit = parts.length > 2 ? parts[2] : "";
                ShipDesign d = ShipDesign.decodeVariantField(fit, hull, name);
                d.shipId = id;
                FleetMemberAPI rebuilt = PlayerGoods.createShipFromDesign(d);
                if (rebuilt == null) continue;
                rebuilt.setId(id);
                store.addFleetMember(rebuilt);
                log.info("Multiplayer: shelved Host ship " + id + " '" + name + "' was removed by a shared fleet edit, restored to shelved storage from backup");
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: protecting shelved Host ships failed", e);
        }
    }

    // ---- shelving storage: shelved Host ships live in the fleet cargo's stored-ships list, ids kept in fleet memory

    @SuppressWarnings("unchecked")
    static List<String> readShelvedIds(CampaignFleetAPI hostFleet) {
        List<String> out = new ArrayList<String>();
        try {
            Object o = hostFleet.getMemoryWithoutUpdate().get(RiderProtocol.MEM_SHELVED_SHIPS);
            if (o instanceof List) {
                for (Object x : (List<Object>) o) if (x != null) out.add(String.valueOf(x));
            }
        } catch (RuntimeException ignored) {}
        return out;
    }

    static void writeShelvedIds(CampaignFleetAPI hostFleet, List<String> ids) {
        try {
            if (ids == null || ids.isEmpty()) hostFleet.getMemoryWithoutUpdate().unset(RiderProtocol.MEM_SHELVED_SHIPS);
            else hostFleet.getMemoryWithoutUpdate().set(RiderProtocol.MEM_SHELVED_SHIPS, new ArrayList<String>(ids));
        } catch (RuntimeException ignored) {}
    }

    private boolean shelveHostShip(CampaignFleetAPI hostFleet, FleetMemberAPI m, String forRider) {
        if (hostFleet == null || m == null) return false;
        try {
            CargoAPI cargo = hostFleet.getCargo();
            if (cargo == null) return false;
            if (cargo.getMothballedShips() == null) {
                cargo.initMothballedShips(com.fs.starfarer.api.impl.campaign.ids.Factions.PLAYER);
            }
            com.fs.starfarer.api.campaign.FleetDataAPI store = cargo.getMothballedShips();
            if (store == null) return false;
            String name = safeName(m);
            hostFleet.getFleetData().removeFleetMember(m);
            store.addFleetMember(m);
            List<String> ids = readShelvedIds(hostFleet);
            if (!ids.contains(m.getId())) ids.add(m.getId());
            writeShelvedIds(hostFleet, ids);
            saveShelvedBackup(hostFleet, m);
            shelvedLive.put(m.getId(), m);
            log.info("Multiplayer: shelved Host ship " + m.getId() + " '" + name + "' to make room for rider " + forRider
                    + " (fleet " + countFleetShips(hostFleet) + "/" + fleetShipCap() + ", shelved total " + ids.size() + ")");
            return true;
        } catch (RuntimeException e) {
            log.warn("Multiplayer: failed to shelve Host ship " + m.getId(), e);
            return false;
        }
    }

    /** Host side: bring shelved ships back while the fleet has room under the cap. */
    private void restoreShelvedShipsOnHost(SectorAPI sector, MultiplayerSession session, CampaignFleetAPI hostFleet) {
        List<String> ids = readShelvedIds(hostFleet);
        if (ids.isEmpty()) return;
        CargoAPI cargo = hostFleet.getCargo();
        com.fs.starfarer.api.campaign.FleetDataAPI store = cargo == null ? null : cargo.getMothballedShips();
        int cap = fleetShipCap();
        boolean changed = false;
        for (String id : new ArrayList<String>(ids)) {
            if (countFleetShips(hostFleet) >= cap) break;
            FleetMemberAPI found = null;
            if (store != null) {
                for (FleetMemberAPI m : store.getMembersListCopy()) {
                    if (m != null && id.equals(m.getId())) { found = m; break; }
                }
            }
            ids.remove(id);
            changed = true;
            if (found == null) {
                // Already moved back by the Host from storage: nothing to restore.
                if (findRiderMember(hostFleet, id, "") != null) continue;
                log.info("Multiplayer: shelved Host ship " + id + " is no longer in storage, dropping its shelved record");
                continue;
            }
            String name = safeName(found);
            store.removeFleetMember(found);
            hostFleet.getFleetData().addFleetMember(found);
            log.info("Multiplayer: restored shelved Host ship " + id + " '" + name + "' (fleet "
                    + countFleetShips(hostFleet) + "/" + cap + ")");
            CampaignUIAPI ui = sector.getCampaignUI();
            MultiplayerChatUI.recordSystemNotice(name + " returned from shelved storage.");
            if (ui != null) ui.addMessage("Multiplayer: " + name + " returned from shelved storage.", Misc.getPositiveHighlightColor());
        }
        if (changed) writeShelvedIds(hostFleet, ids);
    }

    /** Guest side: handle the Host's approval decision. */
    private void receiveJoinDecisionOnGuest(SectorAPI sector, MultiplayerSession session, MultiplayerMessage m) {
        RiderProtocol.RiderJoinDecision d = RiderProtocol.RiderJoinDecision.fromMessage(m);
        String me = session.localPeerId();
        if (!d.riderPeerId.isEmpty() && me != null && !me.isEmpty() && !d.riderPeerId.equals(me)) return;
        if (d.isWaiting()) {
            guestWaitingForApproval = true;
            log.info("Multiplayer: rider join request is waiting for the Host's approval");
            CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
            if (ui != null) ui.addMessage("Multiplayer: Waiting for the Host to approve your request to ride in their fleet.",
                    Misc.getHighlightColor());
            return;
        }
        guestWaitingForApproval = false;
        if (d.isApproved()) {
            log.info("Multiplayer: Host approved rider join request");
            return;
        }
        guestDeclinedPending = true;
        log.info("Multiplayer: Host declined rider join request, offering ship options again");
        CampaignUIAPI ui = sector == null ? null : sector.getCampaignUI();
        if (ui != null) {
            MultiplayerChatUI.recordSystemNotice(RiderProtocol.declinedNotice());
            ui.addMessage("Multiplayer: " + RiderProtocol.declinedNotice(), Misc.getNegativeHighlightColor());
        }
    }

    /** Guest side: after a decline, show the ship options again so the rider can pick another option. */
    private void maybeShowDeclinedChoiceOnGuest(SectorAPI sector, MultiplayerSession session) {
        if (!guestDeclinedPending) return;
        if (activeRejoinChoiceDialog != null) return;
        CampaignUIAPI ui = sector.getCampaignUI();
        if (ui == null || ui.isShowingMenu() || sector.getPlayerFleet() == null) return;
        InteractionDialogAPI open = ui.getCurrentInteractionDialog();
        if (open != null) {
            if (open.getPlugin() instanceof GuestFleetSetupDialogPlugin) {
                open.dismiss();
                if (ui.getCurrentInteractionDialog() != null) return;
            } else {
                return;
            }
        }
        RiderRejoinChoiceDialogPlugin d = new RiderRejoinChoiceDialogPlugin(session.getRiderRejoinStatus(), true);
        if (ui.showInteractionDialog(d, sector.getPlayerFleet())) {
            guestDeclinedPending = false;
            activeRejoinChoiceDialog = d;
            rejoinChoiceOffered = true;
            log.info("Multiplayer: rider ship options shown again after the Host declined");
        }
    }
}
