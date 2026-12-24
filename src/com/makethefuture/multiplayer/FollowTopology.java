package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import com.makethefuture.multiplayer.net.MultiplayerMessage;

/**
 * N-player follow graph (follower -> leader), generic for any number of players.
 *
 * - Fan-in: several followers of one leader are all kept; each mirrors that leader.
 * - Transitive chains: A -> B -> C is walked to any depth.
 * - Circles (A -> B -> C -> A): every cycle is broken deterministically by dropping the outgoing edge of the
 *   lexicographically largest peer id in the cycle, so every game resolves the same circle the same way and
 *   convoy Sustained Burn never deadlocks or oscillates.
 */
public final class FollowTopology {
    private FollowTopology() {}

    /** One follow link, follower -> leader. */
    public static final class Link {
        public final String follower; // nplayer-ok: one end of a single follow link record
        public final String leader; // nplayer-ok: one end of a single follow link record
        public Link(String follower, String leader) { this.follower = follower; this.leader = leader; }
        @Override public String toString() { return follower + "->" + leader; }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Link)) return false;
            Link l = (Link) o;
            return follower.equals(l.follower) && leader.equals(l.leader);
        }
        @Override public int hashCode() { return follower.hashCode() * 31 + leader.hashCode(); }
    }

    /** Reads the follow target reported in a remote player's FLEET_STATE, or null when not following. */
    public static String followTargetOf(MultiplayerMessage st) {
        if (st == null || !st.getBool("fol", false)) return null;
        String to = st.get("folTo", "");
        if (to == null || to.isEmpty()) to = MultiplayerSession.HOST_PEER_ID;
        return to;
    }

    /**
     * Builds the raw follow graph from the local player and every remote player's last state.
     * Self-follows and links to unknown/disconnected peers are ignored.
     */
    public static Map<String, String> buildGraph(String localPeerId, String localFollowTarget,
                                                 Map<String, MultiplayerMessage> remoteStates) {
        Map<String, String> g = new LinkedHashMap<String, String>();
        Set<String> known = new LinkedHashSet<String>();
        if (localPeerId != null && !localPeerId.isEmpty()) known.add(localPeerId);
        if (remoteStates != null) known.addAll(remoteStates.keySet());
        if (localPeerId != null && !localPeerId.isEmpty() && localFollowTarget != null
                && !localFollowTarget.isEmpty() && !localFollowTarget.equals(localPeerId)
                && known.contains(localFollowTarget)) {
            g.put(localPeerId, localFollowTarget);
        }
        if (remoteStates != null) {
            for (Map.Entry<String, MultiplayerMessage> e : remoteStates.entrySet()) {
                String pid = e.getKey();
                if (pid == null || pid.isEmpty() || pid.equals(localPeerId)) continue;
                String to = followTargetOf(e.getValue());
                if (to == null || to.equals(pid) || !known.contains(to)) continue;
                g.put(pid, to);
            }
        }
        return g;
    }

    /** Returns a copy of the graph with every cycle broken (largest peer id in the cycle loses its outgoing edge). */
    public static Map<String, String> resolveCycles(Map<String, String> graph) {
        Map<String, String> g = new LinkedHashMap<String, String>();
        if (graph != null) g.putAll(graph);
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 10000) {
            changed = false;
            for (String start : new ArrayList<String>(new TreeSet<String>(g.keySet()))) {
                List<String> path = new ArrayList<String>();
                Set<String> onPath = new HashSet<String>();
                String cur = start;
                while (cur != null && g.containsKey(cur)) {
                    if (onPath.contains(cur)) {
                        List<String> cycle = path.subList(path.indexOf(cur), path.size());
                        String drop = Collections.max(cycle);
                        g.remove(drop);
                        changed = true;
                        break;
                    }
                    path.add(cur);
                    onPath.add(cur);
                    cur = g.get(cur);
                }
                if (changed) break;
            }
        }
        return g;
    }

    /** All active follow links of the resolved graph, in deterministic order. */
    public static List<Link> links(Map<String, String> resolved) {
        List<Link> out = new ArrayList<Link>();
        if (resolved == null) return out;
        for (String f : new TreeSet<String>(resolved.keySet())) out.add(new Link(f, resolved.get(f)));
        return out;
    }

    /** Walks follower -> leader transitively (cycle-safe via visited set) and returns the chain, follower first. */
    public static List<String> chainFrom(Map<String, String> resolved, String peer) {
        List<String> chain = new ArrayList<String>();
        if (peer == null || resolved == null) return chain;
        Set<String> visited = new HashSet<String>();
        String cur = peer;
        while (cur != null && visited.add(cur)) {
            chain.add(cur);
            cur = resolved.get(cur);
        }
        return chain;
    }

    /** The root leader at the end of peer's follow chain (peer itself when it follows nobody). */
    public static String rootLeader(Map<String, String> resolved, String peer) {
        List<String> c = chainFrom(resolved, peer);
        return c.isEmpty() ? peer : c.get(c.size() - 1);
    }

    /** Every peer that follows leader directly or transitively (arbitrary depth), excluding leader. */
    public static Set<String> transitiveFollowers(Map<String, String> resolved, String leader) {
        Set<String> out = new LinkedHashSet<String>();
        if (resolved == null || leader == null) return out;
        for (String f : resolved.keySet()) {
            if (f.equals(leader)) continue;
            List<String> chain = chainFrom(resolved, f);
            if (chain.size() > 1 && leader.equals(chain.get(chain.size() - 1)) || chain.contains(leader) && !f.equals(leader)) {
                out.add(f);
            }
        }
        return out;
    }

    /** Direct followers of leader (fan-in). */
    public static Set<String> directFollowers(Map<String, String> resolved, String leader) {
        Set<String> out = new LinkedHashSet<String>();
        if (resolved == null || leader == null) return out;
        for (Map.Entry<String, String> e : resolved.entrySet()) if (leader.equals(e.getValue())) out.add(e.getKey());
        return out;
    }

    /** True when the raw graph contains at least one cycle. */
    public static boolean hasCycle(Map<String, String> graph) {
        if (graph == null) return false;
        return resolveCycles(graph).size() != graph.size();
    }
}
