package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.BattleAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CargoAPI;
import com.fs.starfarer.api.campaign.EngagementResultForFleetAPI;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.InteractionDialogPlugin;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.combat.BattleCreationContext;
import com.fs.starfarer.api.combat.EngagementResultAPI;
import com.fs.starfarer.api.fleet.CrewCompositionAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.impl.campaign.FleetEncounterContext;
import com.fs.starfarer.api.util.Misc;

/**
 * Lightweight dialog that hosts a live Multiplayer battle (PvP or co-op join).
 *
 * Vanilla CampaignState.prepare only completes a campaign battle when an encounter dialog is open and
 * dialogType is set: it destroys the combat engine, clears the saved "campaign battle result" and calls
 * backFromEngagement(). Launching the battle from this dialog keeps that path intact.
 *
 * backFromEngagement() applies only this player's own ship losses: destroyed or disabled members that are
 * actually in the local player fleet. Opponent ships (temporary copies in the opponent fleet) are never
 * copied into the player's losses. It never runs vanilla reputation changes. Simulated PvP is restored
 * afterwards from the pre-battle snapshot.
 */
public final class LiveBattleDialogPlugin implements InteractionDialogPlugin {
    private static final Logger log = Global.getLogger(LiveBattleDialogPlugin.class);

    static final String OPT_CONTINUE = "mp_pvp_summary_continue";

    private final BattleCreationContext ctx;
    private final boolean pvp;
    private final CampaignFleetAPI foe; // nplayer-ok: the single temporary opponent fleet of this 1v1 live battle dialog
    private final boolean spectatorObserver;
    private InteractionDialogAPI dialog;
    private boolean started = false;
    private boolean showingSummary = false;

    /** Pure summary model for the PvP post-battle screen. */
    public static final class PvpBattleSummary {
        public final String headline;
        public final String ownLine;
        public final String foeLine;
        public final String simulatedNote;

        public PvpBattleSummary(String headline, String ownLine, String foeLine, String simulatedNote) {
            this.headline = headline;
            this.ownLine = ownLine;
            this.foeLine = foeLine;
            this.simulatedNote = simulatedNote;
        }
    }

    /** Pure: determines whether an Own-Fleet co-op joiner exited early while allies/enemies are still fighting. */
    public static boolean isEarlyCoopWithdrawal(boolean pvp, boolean coopBattleStillOngoing,
                                                int ownRetreated, int foeSurviving) {
        if (pvp) return false;
        return coopBattleStillOngoing || (ownRetreated > 0 && foeSurviving > 0);
    }

    /** Pure: formats the post-battle outcome headline and casualty summary lines for PvP or Own-Fleet co-op joiners. */
    public static PvpBattleSummary formatBattleSummary(boolean pvp,
                                                       Boolean playerWon,
                                                       boolean simulatedPvp,
                                                       boolean withdrewEarly,
                                                       int ownSurviving, int ownRetreated,
                                                       int ownDisabled, int ownDestroyed, int ownCrewLost,
                                                       String foeName, int foeSurviving, int foeDisabled, int foeDestroyed) {
        boolean sim = pvp && simulatedPvp;
        String headline;
        if (!pvp && withdrewEarly) {
            headline = "Withdrew from Battle";
        } else if (Boolean.TRUE.equals(playerWon)) {
            headline = pvp ? (sim ? "Simulated PvP Victory" : "PvP Victory") : "Victory";
        } else if (Boolean.FALSE.equals(playerWon)) {
            headline = pvp ? (sim ? "Simulated PvP Defeat" : "PvP Defeat") : "Defeat";
        } else {
            headline = pvp ? (sim ? "Simulated PvP Battle Complete" : "PvP Battle Complete") : "Battle Complete";
        }
        String retreatedPart = ownRetreated > 0 ? (" (" + ownRetreated + " retreated)") : "";
        String ownLine = "Your fleet: " + Math.max(0, ownSurviving) + " surviving" + retreatedPart + ", "
                + Math.max(0, ownDisabled) + " disabled, " + Math.max(0, ownDestroyed) + " destroyed"
                + (!sim && ownCrewLost > 0 ? (" (" + ownCrewLost + " crew lost)") : "") + ".";
        String defaultFoe = pvp ? "Opponent fleet" : "Enemy fleet";
        String opp = (foeName == null || foeName.trim().isEmpty()) ? defaultFoe : foeName.trim();
        String foeLine = opp + ": " + Math.max(0, foeSurviving) + " surviving, "
                + Math.max(0, foeDisabled) + " disabled, " + Math.max(0, foeDestroyed) + " destroyed.";
        String extraNote;
        if (sim) {
            extraNote = "Simulated PvP: your fleet, crew, and combat readiness will be restored when you continue.";
        } else if (!pvp && withdrewEarly) {
            extraNote = "Your teammates can continue the battle without interruption.";
        } else {
            extraNote = "";
        }
        return new PvpBattleSummary(headline, ownLine, foeLine, extraNote);
    }

    /** Pure: formats the PvP post-battle outcome headline and casualty summary lines. */
    public static PvpBattleSummary formatPvpSummary(Boolean playerWon,
                                                    boolean simulatedPvp,
                                                    int ownSurviving, int ownDisabled, int ownDestroyed, int ownCrewLost,
                                                    String foeName, int foeSurviving, int foeDisabled, int foeDestroyed) {
        return formatBattleSummary(true, playerWon, simulatedPvp, false,
                ownSurviving, 0, ownDisabled, ownDestroyed, ownCrewLost,
                foeName, foeSurviving, foeDisabled, foeDestroyed);
    }

    /** Pure: true when post-battle should dismiss immediately and return a read-only spectator to the campaign. */
    public static boolean shouldDismissPostBattleDialogForSpectator(boolean rememberedObserver,
                                                                    boolean controllerObserver,
                                                                    boolean sessionSpectator) {
        return rememberedObserver || controllerObserver || sessionSpectator;
    }

    public LiveBattleDialogPlugin(BattleCreationContext ctx, boolean pvp, CampaignFleetAPI foe) {
        this.ctx = ctx;
        this.pvp = pvp;
        this.foe = foe;
        this.spectatorObserver = LiveCombatController.get().isLocalSpectatorObserver()
                || MultiplayerSession.get().isLocalSpectator();
    }

    public void init(InteractionDialogAPI dialog) {
        this.dialog = dialog;
        try {
            dialog.hideVisualPanel();
        } catch (RuntimeException ignored) {}
        if (started || ctx == null) return;
        started = true;
        try {
            Global.getSector().getCampaignUI().startBattle(ctx);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not start the live battle from its dialog", e);
            dialog.dismiss();
        }
    }

    public void optionSelected(String optionText, Object optionData) {
        if (showingSummary && OPT_CONTINUE.equals(optionData) && dialog != null) {
            showingSummary = false;
            dialog.dismiss();
        }
    }

    public void optionMousedOver(String optionText, Object optionData) {}
    public void advance(float amount) {}

    public void backFromEngagement(EngagementResultAPI battleResult) {
        if (shouldDismissPostBattleDialogForSpectator(
                spectatorObserver,
                LiveCombatController.get().isLocalSpectatorObserver(),
                MultiplayerSession.get().isLocalSpectator())) {
            log.info("Multiplayer: spectator post-battle | returning to campaign; spectator dialog dismissed");
            if (dialog != null) dialog.dismiss();
            return;
        }
        int crewLost = 0;
        try {
            crewLost = applyOwnLosses(battleResult);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not apply own battle losses", e);
        }
        SharedFleetMirrorController.get().restoreMirroredShipsAfterRiderBattle(Global.getSector());
        if (RiderFleetController.get().isLocalRider()) {
            // Pursuit, ship recovery and salvage stay on the Host's campaign encounter dialog; the rider only
            // reports its ship state (hull, CR, destroyed) back to the Host.
            log.info("Multiplayer: rider post-battle | pursuit/recovery/salvage deferred to Host; rider dialog dismissed");
            if (dialog != null) dialog.dismiss();
            return;
        }
        if (dialog != null) {
            showBattleSummary(battleResult, crewLost);
            return;
        }
    }

    private void showBattleSummary(EngagementResultAPI result, int crewLost) {
        showingSummary = true;
        LiveCombatController lc = LiveCombatController.get();
        boolean simulated = pvp && lc.isSimulatedPvp();
        boolean coopOngoing = !pvp && lc.isCoopBattleStillOngoing();
        CampaignFleetAPI me = Global.getSector() == null ? null : Global.getSector().getPlayerFleet();
        Boolean playerWon = null;
        EngagementResultForFleetAPI ownRes = null;
        EngagementResultForFleetAPI foeRes = null;
        if (result != null) {
            try {
                boolean won = result.didPlayerWin();
                playerWon = Boolean.valueOf(won);
                ownRes = won ? result.getWinnerResult() : result.getLoserResult();
                foeRes = won ? result.getLoserResult() : result.getWinnerResult();
            } catch (RuntimeException ignored) {}
        }
        int ownDisabled = ownRes != null && ownRes.getDisabled() != null ? ownRes.getDisabled().size() : 0;
        int ownDestroyed = ownRes != null && ownRes.getDestroyed() != null ? ownRes.getDestroyed().size() : 0;
        int ownRetreated = ownRes != null && ownRes.getRetreated() != null ? ownRes.getRetreated().size() : 0;
        int ownSurviving = ownRes != null && ownRes.getDeployed() != null
                ? Math.max(0, ownRes.getDeployed().size() - ownDisabled - ownDestroyed)
                : (me != null && me.getFleetData() != null ? me.getFleetData().getNumMembers() : 0);
        if (ownRes != null && ownRes.getReserves() != null) ownSurviving += ownRes.getReserves().size();
        ownSurviving += ownRetreated;

        int foeDisabled = foeRes != null && foeRes.getDisabled() != null ? foeRes.getDisabled().size() : 0;
        int foeDestroyed = foeRes != null && foeRes.getDestroyed() != null ? foeRes.getDestroyed().size() : 0;
        int foeSurviving = foeRes != null && foeRes.getDeployed() != null
                ? Math.max(0, foeRes.getDeployed().size() - foeDisabled - foeDestroyed)
                : (foe != null && foe.getFleetData() != null ? foe.getFleetData().getNumMembers() : 0);
        if (foeRes != null && foeRes.getReserves() != null) foeSurviving += foeRes.getReserves().size();
        if (foeRes != null && foeRes.getRetreated() != null) foeSurviving += foeRes.getRetreated().size();

        boolean withdrewEarly = isEarlyCoopWithdrawal(pvp, coopOngoing, ownRetreated, foeSurviving);
        LiveCombatPlugin.flushFinalShipStatesIfActive();
        com.makethefuture.multiplayer.net.CombatProtocol.Aftermath authAftermath = lc.getLastBattleAftermath();
        boolean localIsSide0 = !pvp || lc.isAuthority();
        BattleSummaryReconciler.ReconciledSummary reconciled = BattleSummaryReconciler.reconcileSummary(
                authAftermath, localIsSide0, withdrewEarly, playerWon,
                ownSurviving, ownRetreated, ownDisabled, ownDestroyed,
                foeSurviving, foeDisabled, foeDestroyed);
        playerWon = reconciled.playerWon;
        ownSurviving = reconciled.ownSurviving;
        ownRetreated = reconciled.ownRetreated;
        ownDisabled = reconciled.ownDisabled;
        ownDestroyed = reconciled.ownDestroyed;
        foeSurviving = reconciled.foeSurviving;
        foeDisabled = reconciled.foeDisabled;
        foeDestroyed = reconciled.foeDestroyed;
        // Never mark an ongoing co-op battle as finished when a joiner withdraws early; only stop local silent timers.
        lc.markLocalBattleReturned(pvp || !withdrewEarly);

        String foeName = foe != null && foe.getName() != null && !foe.getName().trim().isEmpty()
                ? foe.getName().trim() : (pvp ? "Opponent Fleet" : "Enemy Fleet");
        PvpBattleSummary summary = formatBattleSummary(pvp, playerWon, simulated, withdrewEarly,
                ownSurviving, ownRetreated, ownDisabled, ownDestroyed, crewLost,
                foeName, foeSurviving, foeDisabled, foeDestroyed);

        try {
            if (me != null && foe != null && dialog.getVisualPanel() != null) {
                com.fs.starfarer.api.campaign.FleetEncounterContextPlugin mirroredCtx =
                        withdrewEarly ? null : BattleSummaryReconciler.buildMirroredEncounterContext(authAftermath, me, foe);
                if (mirroredCtx != null) {
                    dialog.getVisualPanel().showFleetInfo("Your Fleet", me, foeName, foe, mirroredCtx);
                } else {
                    dialog.getVisualPanel().showFleetInfo("Your Fleet", me, foeName, foe);
                }
            }
        } catch (RuntimeException ignored) {}
        try {
            if (dialog.getTextPanel() != null) {
                dialog.getTextPanel().clear();
                java.awt.Color headColor = withdrewEarly
                        ? Misc.getHighlightColor()
                        : (Boolean.TRUE.equals(playerWon)
                                ? Misc.getPositiveHighlightColor()
                                : (Boolean.FALSE.equals(playerWon) ? Misc.getNegativeHighlightColor() : Misc.getHighlightColor()));
                dialog.getTextPanel().addPara(summary.headline, headColor);
                dialog.getTextPanel().addPara(summary.ownLine);
                dialog.getTextPanel().addPara(summary.foeLine);
                if (!summary.simulatedNote.isEmpty()) {
                    dialog.getTextPanel().addPara(summary.simulatedNote,
                            simulated ? Misc.getPositiveHighlightColor() : Misc.getTextColor());
                }
            }
            if (dialog.getOptionPanel() != null) {
                dialog.getOptionPanel().clearOptions();
                dialog.getOptionPanel().addOption("Continue", OPT_CONTINUE);
                dialog.setOptionOnEscape("Continue", OPT_CONTINUE);
            }
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not display PvP post-battle summary; dismissing dialog", e);
            showingSummary = false;
            dialog.dismiss();
        }
    }

    private int applyOwnLosses(EngagementResultAPI result) {
        if (result == null || Global.getSector() == null) return 0;
        CampaignFleetAPI me = Global.getSector().getPlayerFleet();
        if (me == null || me.getFleetData() == null) return 0;
        List<FleetMemberAPI> lost = ownLostMembers(me.getFleetData().getMembersListCopy(),
                lostOf(result.getWinnerResult()), lostOf(result.getLoserResult()));
        int crewLost = applyOwnCrewLosses(result, me, lost);
        for (FleetMemberAPI m : lost) {
            me.getFleetData().removeFleetMember(m);
        }
        log.info("Multiplayer: combat backFromEngagement | mode=" + (pvp ? "pvp" : "coop")
                + " localLosses=" + lost.size() + " crewLosses=" + crewLost);
        return crewLost;
    }

    /**
     * Applies vanilla's own crew casualties for this engagement to the local player's cargo. Vanilla's
     * FleetEncounterContext.calculateAndApplyCrewLosses is run for both sides of the result with the local
     * player's battle attached, so the loss fractions (hull damage, lost fighters, Safety Overrides time,
     * crew-loss multipliers, random spread), the full crew of destroyed/disabled ships, recoverable crew and
     * the overflow crew lost when ships are gone all match a normal campaign battle exactly. Only the local
     * player's own cargo is kept changed: every other fleet in the battle has its cargo crew/marines and its
     * ships' crew put back afterwards, so opponent copies never lose crew. Any vanilla removal from the local
     * cargo is clamped to the crew actually there. Runs before the lost ships are removed so crew capacity
     * still reflects the pre-loss fleet, as in vanilla. Simulated PvP needs no guard here: its pre-battle
     * snapshot (ships, cargo and crew) is restored once back on the campaign map.
     * Returns the net crew removed from the local player fleet.
     */
    /** Pure: Simulated PvP restores the full pre-battle snapshot, so crew losses are skipped cleanly. */
    public static boolean shouldSkipCrewLossCalculation(boolean pvp, boolean simulatedPvp) {
        return pvp && simulatedPvp;
    }

    private int applyOwnCrewLosses(EngagementResultAPI result, CampaignFleetAPI me, List<FleetMemberAPI> ownLost) {
        if (shouldSkipCrewLossCalculation(pvp, LiveCombatController.get().isSimulatedPvp())) {
            return 0;
        }
        CargoAPI cargo = me.getCargo();
        if (cargo == null) return 0;
        int before = cargo.getCrew();
        List<CargoAPI> otherCargos = new ArrayList<CargoAPI>();
        List<Integer> otherCrew = new ArrayList<Integer>();
        List<Integer> otherMarines = new ArrayList<Integer>();
        List<CrewCompositionAPI> otherMembers = new ArrayList<CrewCompositionAPI>();
        List<Float> otherMemberCrew = new ArrayList<Float>();
        try {
            BattleAPI battle = result.getBattle();
            if (battle == null && me.getBattle() != null) battle = me.getBattle();
            if (battle == null) {
                float sum = 0f;
                if (ownLost != null) {
                    for (FleetMemberAPI m : ownLost) {
                        if (m != null && m.getCrewComposition() != null) sum += m.getCrewComposition().getCrew();
                    }
                }
                int removed = clampCrewLoss(Math.round(sum), before);
                if (removed > 0) cargo.removeCrew(removed);
                return removed;
            }
            result.setBattle(battle);
            FleetEncounterContext ctx = new FleetEncounterContext();
            ctx.setBattle(battle);

            // Every battle fleet except the local player's own fleet is put back afterwards, matched by identity
            // only: opponent copies or stand-ins that carry the player faction are still other fleets.
            List<CampaignFleetAPI> battleFleets = new ArrayList<CampaignFleetAPI>();
            if (battle.getBothSides() != null) battleFleets.addAll(battle.getBothSides());
            if (foe != null) battleFleets.add(foe);
            for (CampaignFleetAPI f : battleFleets) {
                if (f == null || isOwnFleet(f, me) || f.getCargo() == me.getCargo()
                        || f.getCargo() == null || otherCargos.contains(f.getCargo())) continue;
                otherCargos.add(f.getCargo());
                otherCrew.add(Integer.valueOf(f.getCargo().getCrew()));
                otherMarines.add(Integer.valueOf(f.getCargo().getMarines()));
                for (FleetMemberAPI m : f.getFleetData().getMembersListCopy()) {
                    if (m == null || m.getCrewComposition() == null) continue;
                    otherMembers.add(m.getCrewComposition());
                    otherMemberCrew.add(Float.valueOf(m.getCrewComposition().getCrew()));
                }
            }
            boolean involved = battle.isPlayerInvolved();
            if (result.getWinnerResult() != null) ctx.calculateAndApplyCrewLosses(result.getWinnerResult(), involved);
            if (result.getLoserResult() != null) ctx.calculateAndApplyCrewLosses(result.getLoserResult(), involved);
            ctx.recoverCrew(me);
        } catch (Throwable t) {
            // Vanilla calculation unavailable: use the crew carried by the local player's own lost ships.
            log.warn("Multiplayer: vanilla crew-loss calculation unavailable, using own lost ships' crew", t);
            float sum = 0f;
            if (ownLost != null) {
                for (FleetMemberAPI m : ownLost) {
                    if (m != null && m.getCrewComposition() != null) sum += m.getCrewComposition().getCrew();
                }
            }
            cargo.removeCrew(clampCrewLoss(Math.round(sum), before));
        } finally {
            // Always put every other battle fleet back, even if the vanilla calculation failed part-way.
            for (int i = 0; i < otherCargos.size(); i++) {
                CargoAPI c = otherCargos.get(i);
                c.removeCrew(c.getCrew());
                c.addCrew(otherCrew.get(i).intValue());
                c.removeMarines(c.getMarines());
                c.addMarines(otherMarines.get(i).intValue());
            }
            for (int i = 0; i < otherMembers.size(); i++) {
                otherMembers.get(i).setCrew(otherMemberCrew.get(i).floatValue());
            }
        }
        int after = cargo.getCrew();
        if (after < 0) {
            cargo.addCrew(-after);
            after = 0;
        }
        return netCrewLoss(before, after);
    }

    /** Pure: true only when the battle fleet is the local player's own fleet (same fleet object). */
    public static boolean isOwnFleet(CampaignFleetAPI fleet, CampaignFleetAPI me) {
        return fleet != null && fleet == me;
    }

    /** Pure: crew casualties actually removed, never more than the crew available and never negative. */
    public static int clampCrewLoss(int crewLost, int availableCrew) {
        if (crewLost <= 0 || availableCrew <= 0) return 0;
        return Math.min(crewLost, availableCrew);
    }

    /** Pure: net crew lost between two cargo crew counts (0 when crew was recovered back or gained). */
    public static int netCrewLoss(int before, int after) {
        return Math.max(0, before - Math.max(0, after));
    }

    private static List<FleetMemberAPI> lostOf(EngagementResultForFleetAPI r) {
        List<FleetMemberAPI> out = new ArrayList<FleetMemberAPI>();
        if (r == null) return out;
        if (r.getDestroyed() != null) out.addAll(r.getDestroyed());
        if (r.getDisabled() != null) out.addAll(r.getDisabled());
        return out;
    }

    /**
     * Pure casualty isolation: from the lost members reported by both sides, keep only those that are members of
     * the local player's own fleet (identity match). Opponent copies are never included.
     */
    public static List<FleetMemberAPI> ownLostMembers(List<FleetMemberAPI> ownMembers,
                                                      List<FleetMemberAPI> winnerLost,
                                                      List<FleetMemberAPI> loserLost) {
        List<FleetMemberAPI> out = new ArrayList<FleetMemberAPI>();
        if (ownMembers == null) return out;
        List<FleetMemberAPI> all = new ArrayList<FleetMemberAPI>();
        if (winnerLost != null) all.addAll(winnerLost);
        if (loserLost != null) all.addAll(loserLost);
        for (FleetMemberAPI m : all) {
            if (m == null || out.contains(m)) continue;
            boolean own = false;
            for (FleetMemberAPI o : ownMembers) {
                if (o == m) { own = true; break; }
            }
            if (own) out.add(m);
        }
        return out;
    }

    public Object getContext() { return null; }
    public Map<String, MemoryAPI> getMemoryMap() { return null; }
}
