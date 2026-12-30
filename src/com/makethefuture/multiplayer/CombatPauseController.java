package com.makethefuture.multiplayer;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import com.makethefuture.multiplayer.combat.CombatAttribution;
import com.makethefuture.multiplayer.net.CombatProtocol;
import com.makethefuture.multiplayer.net.MultiplayerMessage;

/**
 * 1.1.0 Time-Control Matrix: combat pause.
 *
 * - Co-op combat (Host + rider shared-fleet combat and co-op Own-Fleet combat): any battle
 *   participant pauses immediately ("Paused by <Name> — press Space to resume"), and any
 *   participant can unpause immediately.
 * - PvP combat (real or simulated): every participant must press Space to pause, and every
 *   participant must press Space again to resume.
 * - Solo battles keep vanilla pause and are never touched here.
 *
 * Pause requests travel as CB_TIME messages (latest request per player, re-sent periodically so a
 * late packet can never leave two screens out of step).
 */
public final class CombatPauseController {
    public static final String MSG_TIME = "CB_TIME";

    private static final CombatPauseController INSTANCE = new CombatPauseController();
    public static CombatPauseController get() { return INSTANCE; }

    private final Map<String, Boolean> remotePauseRequests = new LinkedHashMap<String, Boolean>();
    private final Map<String, Long> remoteSeq = new LinkedHashMap<String, Long>();
    private final Map<String, String> remoteNames = new LinkedHashMap<String, String>();
    private boolean localPauseRequest = false;
    private long localSeq = 0L;
    private boolean paused = false;
    private String pausedBy = "";
    private long lastSendMs = 0L;
    private String battleKey = "";
    /** Co-op only: increases on every "anyone resumes" so older pause requests are ignored. */
    private long resumeEpoch = 0L;
    private long localEpochAtRequest = 0L;
    private final Map<String, Long> remoteEpoch = new LinkedHashMap<String, Long>();

    private CombatPauseController() {}

    /** Pure result of evaluating combat pause requests. */
    public static final class Decision {
        public final boolean paused;
        public final String pausedBy;
        public final int requestCount;
        public final int participants;
        Decision(boolean paused, String pausedBy, int requestCount, int participants) {
            this.paused = paused;
            this.pausedBy = pausedBy;
            this.requestCount = requestCount;
            this.participants = participants;
        }
    }

    /**
     * Pure: co-op pauses while anyone asks for pause; PvP pauses only while everyone asks for pause.
     * Requests made while paused mean "still holding pause"; a participant who pressed Space while
     * paused clears their request (ready to resume).
     */
    public static Decision evaluate(boolean pvp, boolean wasPaused, String previousPausedBy,
                                    String localId, String localName, boolean localRequest,
                                    Map<String, Boolean> remoteRequests, Map<String, String> remoteNames,
                                    Set<String> participants) {
        Set<String> ids = new LinkedHashSet<String>();
        if (participants != null) ids.addAll(participants);
        ids.add(localId);
        int total = ids.size();
        int count = 0;
        String firstRemote = "";
        for (String id : ids) {
            boolean req;
            if (id.equals(localId)) {
                req = localRequest;
            } else {
                Boolean b = remoteRequests == null ? null : remoteRequests.get(id);
                req = b != null && b.booleanValue();
            }
            if (req) {
                count++;
                if (!id.equals(localId) && firstRemote.isEmpty()) {
                    String n = remoteNames == null ? null : remoteNames.get(id);
                    firstRemote = n == null || n.trim().isEmpty() ? "Your partner" : n.trim();
                }
            }
        }
        boolean nowPaused;
        if (pvp) {
            nowPaused = wasPaused ? count > 0 : count == total;
        } else {
            nowPaused = count > 0;
        }
        String by = "";
        if (nowPaused) {
            if (wasPaused && previousPausedBy != null && !previousPausedBy.isEmpty()) {
                by = previousPausedBy;
            } else if (localRequest) {
                by = localName == null || localName.trim().isEmpty() ? "You" : localName.trim();
            } else {
                by = firstRemote.isEmpty() ? "Your partner" : firstRemote;
            }
        }
        return new Decision(nowPaused, by, count, total);
    }

    /** Pure: co-op resume counter. A pause request only counts if it was sent at or after the latest resume. */
    public static boolean coopRequestStillCounts(boolean request, long requestEpoch, long latestResumeEpoch) {
        return request && requestEpoch >= latestResumeEpoch;
    }

    /** Pure: combat speed-up is disabled in PvP (real or simulated). */
    public static boolean combatSpeedUpAllowed(boolean pvp) {
        return !pvp;
    }

    /** Pure: on-screen combat pause notice. */
    public static String pausedNotice(String pausedBy, boolean pvp, int ready, int total) {
        String who = pausedBy == null || pausedBy.trim().isEmpty() ? "a player" : pausedBy.trim();
        if (pvp && total >= 2) {
            return "Paused by agreement — " + ready + " of " + total + " ready to resume — press Space";
        }
        return "Paused by " + who + " — press Space to resume";
    }

    public synchronized boolean isPaused() { return paused; }
    public synchronized String getPausedBy() { return pausedBy; }
    public synchronized boolean isLocalPauseRequested() { return localPauseRequest; }

    public synchronized void reset() {
        remotePauseRequests.clear();
        remoteSeq.clear();
        remoteNames.clear();
        lastPauseActor = "";
        lastPauseActorPaused = false;
        localPauseRequest = false;
        paused = false;
        pausedBy = "";
        battleKey = "";
        resumeEpoch = 0L;
        remoteEpoch.clear();
    }

    /** Space pressed in a live multiplayer battle. */
    public synchronized void onSpacePressed(MultiplayerSession session, LiveCombatController c, long nowMs) {
        if (session == null || c == null) return;
        if (paused) {
            // Ready to resume (co-op: anyone resumes for everyone; PvP: clears own vote).
            localPauseRequest = false;
            if (!c.isPvp()) resumeEpoch++;
        } else {
            localPauseRequest = !localPauseRequest;
            localEpochAtRequest = resumeEpoch;
        }
        localSeq++;
        lastPauseActor = session.getMyPeerId();
        lastPauseActorPaused = localPauseRequest;
        send(session, c);
        lastSendMs = nowMs;
    }

    public synchronized void onRemote(MultiplayerMessage m) {
        if (m == null) return;
        String from = m.get("from", "");
        if (from.isEmpty()) return;
        long seq = m.getLong("seq", 0L);
        Long prev = remoteSeq.get(from);
        if (prev != null && seq < prev.longValue()) return;
        remoteSeq.put(from, Long.valueOf(seq));
        long re = m.getLong("re", 0L);
        Long prevRe = remoteEpoch.get(from);
        if (prevRe == null || re > prevRe.longValue()) remoteEpoch.put(from, Long.valueOf(re));
        if (re > resumeEpoch) resumeEpoch = re;
        boolean requested = m.getBool("cp", false);
        Boolean previousRequest = remotePauseRequests.put(from, Boolean.valueOf(requested));
        if ((previousRequest == null && requested)
                || (previousRequest != null && previousRequest.booleanValue() != requested)) {
            lastPauseActor = from;
            lastPauseActorPaused = requested;
        }
        // Display names are resolved from the session when the pause state advances.
    }

    private void send(MultiplayerSession session, LiveCombatController c) {
        if (session == null || (!session.isHostSide() && session.isLocalSpectator())) return;
        try {
            MultiplayerMessage m = CombatProtocol.msg(MSG_TIME, c.getBattleId())
                    .put("from", session.getMyPeerId())
                    .put("name", MultiplayerSession.localPlayerDisplayName())
                    .put("cp", localPauseRequest)
                    .put("seq", localSeq)
                    .put("re", resumeEpoch);
            session.send(m);
        } catch (RuntimeException ignored) {}
    }

    /** Per-frame update while a live battle is on screen. Returns true while combat must stay paused. */
    public synchronized boolean advance(MultiplayerSession session, LiveCombatController c, long nowMs) {
        if (session == null || c == null || !session.isLinked() || !c.isInLiveBattle()) {
            reset();
            return false;
        }
        String key = c.getBattleId() == null ? "" : c.getBattleId();
        if (!key.equals(battleKey)) {
            reset();
            battleKey = key;
        }
        Set<String> ids = new LinkedHashSet<String>();
        for (com.makethefuture.multiplayer.net.CombatProtocol.Participant p : c.getParticipants()) {
            if (p != null && p.peerId != null && !p.peerId.isEmpty()) {
                if (!p.active || p.conceded) continue; ids.add(p.peerId);
                String known = c.attributionName(p.peerId);
                if (known != null) {
                    String clean = CombatAttribution.sanitize(known, CombatAttribution.MAX_NAME_LENGTH);
                    remoteNames.put(p.peerId, clean.isEmpty() ? "A player" : clean);
                } else {
                    remoteNames.put(p.peerId, "A player");
                }
            }
        }
        String me = session.getMyPeerId();
        Map<String, Boolean> effective = new LinkedHashMap<String, Boolean>(remotePauseRequests);
        if (!c.isPvp()) {
            // Co-op: a pause request sent before the latest resume no longer counts.
            for (String k : effective.keySet()) {
                Long e = remoteEpoch.get(k);
                if (!coopRequestStillCounts(Boolean.TRUE.equals(effective.get(k)), e == null ? 0L : e.longValue(), resumeEpoch)) {
                    effective.put(k, Boolean.FALSE);
                }
            }
            if (!coopRequestStillCounts(localPauseRequest, localEpochAtRequest, resumeEpoch)) localPauseRequest = false;
        }
        String localKnown = c.attributionName(me);
        String localName = CombatAttribution.sanitize(localKnown, CombatAttribution.MAX_NAME_LENGTH);
        if (localName.isEmpty()) localName = "A player";
        Decision d = evaluate(c.isPvp(), paused, pausedBy, me, localName,
                localPauseRequest, effective, remoteNames, ids);
        boolean was = paused;
        paused = d.paused;
        pausedBy = d.pausedBy;
        if (was != paused) {
            String actor = "";
            if (!lastPauseActor.isEmpty() && lastPauseActorPaused == paused) actor = lastPauseActor;
            if (actor.isEmpty() && paused) {
                if (localPauseRequest) actor = me;
                else {
                    for (String id : ids) {
                        if (Boolean.TRUE.equals(effective.get(id))) { actor = id; break; }
                    }
                }
            }
            if (!actor.isEmpty()) {
                CombatAttribution.Event e = c.attribute(CombatAttribution.Action.PAUSE_TOGGLE, actor, null,
                        paused ? "paused" : "resumed", "pause");
                if (paused && e != null) pausedBy = e.actorName;
            }
        }
        if (was && !paused) {
            // Everyone resumed: clear stale requests so the next pause starts fresh.
            localPauseRequest = false;
            for (String k : new LinkedHashSet<String>(remotePauseRequests.keySet())) {
                remotePauseRequests.put(k, Boolean.FALSE);
            }
            localSeq++;
            send(session, c);
        } else if (nowMs - lastSendMs >= 500L) {
            send(session, c);
            lastSendMs = nowMs;
        }
        lastReady = Math.max(0, d.participants - d.requestCount);
        lastParticipants = d.participants;
        return paused;
    }

    private String lastPauseActor = "";
    private boolean lastPauseActorPaused = false;
    private int lastReady = 0;
    private int lastParticipants = 0;

    public synchronized String currentNotice(boolean pvp) {
        return pausedNotice(pausedBy, pvp, lastReady, lastParticipants);
    }
}
